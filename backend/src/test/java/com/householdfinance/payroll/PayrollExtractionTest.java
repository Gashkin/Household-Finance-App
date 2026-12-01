package com.householdfinance.payroll;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.OwnerFixture;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OwnerFixture.class)
class PayrollExtractionTest {
  private final PayrollExtractionTools local = new PayrollExtractionTools();

  @Test void uncertainColumnsDuplicatesAndSignedOrMissingAmountsStayForReview() {
    var aliases = Map.of("basic pay","regularMinor","net pay","netMinor");
    var simple = PayrollExtraction.parse("Basic pay: EUR 1,200.21\nNet pay 0.00",aliases,"");
    assertEquals(120021L,simple.fields().get("regularMinor").minor());
    assertEquals(0L,simple.fields().get("netMinor").minor());
    assertNull(simple.fields().get("employerMinor").minor());
    for (String text : List.of("Net pay 800.00 9,600.00","Net pay 800.00\nNet pay 780.00",
        "YTD\nNet pay 800.00","Cumulative totals\nNet pay 800.00","Taxable pay to date\nNet pay 800.00",
        "Y T D\nNet pay 800.00","Net pay 200.00-","Net pay −200.00","Net pay -200.00","Net pay (200.00)","Net pay 500,14")) {
      var candidate = PayrollExtraction.parse(text,aliases,"").fields().get("netMinor");
      assertNull(candidate.minor(),text);
      assertTrue(candidate.ambiguous(),text);
    }
    var ytdOnly = PayrollExtraction.parse("Totals to date\nEmployee pension 2400.00",
        Map.of("employee pension","employeeMinor"),"");
    assertTrue(ytdOnly.lines().contains("Employee pension 2400.00"));
    assertTrue(ytdOnly.fields().get("employeeMinor").ambiguous());
    assertNull(ytdOnly.fields().get("employeeMinor").minor());
  }

  @Test void localTextPdfHasReviewableSourceAndRemembersOnlyThisEditorsLabels() throws Exception {
    Assumptions.assumeTrue(local.status().pdf());
    byte[] doc = pdf("BT /F1 22 Tf 20 40 Td (Ordinary earnings 1234.56) Tj ET",null);
    var database = new DriverManagerDataSource("jdbc:h2:mem:layout-"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
    var db = new JdbcTemplate(database);
    db.execute("CREATE TABLE household_users(id varchar(36) primary key)");
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V8_1__payroll_layouts.sql")).execute(database);
    db.update("INSERT INTO household_users VALUES ('owner'),('other')");
    var service = new PayrollExtraction(db,local);
    var input = new PayrollExtraction.Layout("Layout A",Map.of("regularMinor","Ordinary earnings"));
    service.remember(input);
    assertEquals(new PayrollExtraction.Layout("Layout A",Map.of("regularMinor","ordinary earnings")),
        service.layout("Layout A"));
    var result = service.extract(doc,"application/pdf","Layout A");
    assertTrue(result.lines().stream().anyMatch(s -> s.contains("1234.56")));
    assertEquals(123456L,result.fields().get("regularMinor").minor());
    assertThrows(IllegalArgumentException.class,() -> service.remember(
        new PayrollExtraction.Layout("Layout A",Map.of("regularMinor","Net pay"))));
    assertThrows(IllegalArgumentException.class,() -> service.remember(
        new PayrollExtraction.Layout("Layout A",Map.of("regularMinor","Pay 1234.56"))));
    AccessContext.enter(new AccessContext.Actor("other","other",Set.of("EDITOR"),0,false));
    assertTrue(service.layout("Layout A").labels().isEmpty());
    assertNull(service.extract(doc,"application/pdf","Layout A").fields().get("regularMinor").minor());
    PayrollExtraction.validateRestored(db);
    db.update("update payroll_layouts set label='net pay' where field_name='regularMinor'");
    assertThrows(IllegalArgumentException.class,() -> PayrollExtraction.validateRestored(db));
    AccessContext.enter(new AccessContext.Actor("other","other",Set.of("ADMIN"),0,false));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> service.layout("Layout A"));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> service.remember(input));
  }

  @Test void recognisesActualImageAndScannedFirstPdfPage() throws Exception {
    Assumptions.assumeTrue(local.status().ocr() && local.status().pdf());
    byte[] jpeg = image("jpeg");
    byte[] scanned = pdf("q 600 0 0 100 0 0 cm /Img Do Q",jpeg);
    for (var entry : Map.of("image/png",image("png"),"image/jpeg",jpeg,"application/pdf",scanned).entrySet()) {
      var reviewed = new PayrollExtraction(null,local).extract(entry.getValue(),entry.getKey(),null);
      assertTrue(reviewed.lines().stream().anyMatch(line -> line.contains("1234.56")),
          () -> entry.getKey() + " " + reviewed.notice() + " " + reviewed.lines());
      assertEquals(123456L,reviewed.fields().get("netMinor").minor());
    }
  }

  @Test void scannedPayWithDigitalFooterUsesVisiblePageAndPreservesConflicts() throws Exception {
    Assumptions.assumeTrue(local.status().ocr() && local.status().pdf());
    var extraction = new PayrollExtraction(null,local);
    byte[] jpeg = image("jpeg");
    String drawImage = "q 600 0 0 100 0 0 cm /Img Do Q ";
    String footer = "BT /F1 8 Tf 20 4 Td (Page 1 of 1 - Synthetic payroll) Tj ET";
    byte[] hybrid = pdf(drawImage + footer,jpeg);
    var result = extraction.extract(hybrid,"application/pdf",null);
    assertTrue(result.lines().stream().anyMatch(line -> line.contains("Page 1 of 1")),result.lines()::toString);
    assertEquals(123456L,result.fields().get("netMinor").minor(),result.lines()::toString);

    // Invisible stale text layer disagrees with the raster actually printed.
    String stale = "BT 3 Tr /F1 16 Tf 20 70 Td (Net pay 999.00) Tj ET ";
    var conflict = extraction.extract(pdf(drawImage + stale,jpeg),"application/pdf",null);
    assertNull(conflict.fields().get("netMinor").minor(),conflict.lines()::toString);
    assertTrue(conflict.fields().get("netMinor").ambiguous());

    String cumulative = "BT /F1 10 Tf 20 4 Td (Cumulative totals) Tj ET";
    var cumulativePage = extraction.extract(pdf(drawImage + cumulative,jpeg),"application/pdf",null);
    assertTrue(cumulativePage.fields().get("netMinor").ambiguous(),cumulativePage.lines()::toString);
    assertNull(cumulativePage.fields().get("netMinor").minor());
  }

  @Test void missingToolsAndUnsupportedDocumentsHaveManualRecovery() throws Exception {
    var absent = new PayrollExtractionTools(null,null,null);
    assertFalse(absent.status().pdf());
    assertTrue(absent.read(image("png"),"image/png").notice().contains("manually"));
    assertTrue(absent.read(pdf("",null),"application/pdf").text().isEmpty());
    assertThrows(IllegalArgumentException.class,() -> absent.read(new byte[]{1,2},"image/png"));
    assertThrows(IllegalArgumentException.class,() -> absent.read(new byte[1024*1024+1],"application/pdf"));
  }

  private static byte[] image(String type) throws Exception {
    var picture = new BufferedImage(1200,200,BufferedImage.TYPE_INT_RGB);
    var g = picture.createGraphics();
    g.setColor(Color.WHITE);
    g.fillRect(0,0,1200,200);
    g.setColor(Color.BLACK);
    g.setFont(new Font(Font.SANS_SERIF,Font.PLAIN,72));
    g.drawString("Net pay 1234.56",40,120);
    g.dispose();
    var output = new ByteArrayOutputStream();
    assertTrue(ImageIO.write(picture,type,output));
    return output.toByteArray();
  }

  private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

  // Construct a synthetic page with text, a raster image, or both layers.
  private static byte[] pdf(String content,byte[] jpeg) throws Exception {
    List<byte[]> objects = new ArrayList<>();
    objects.add(ascii("<< /Type /Catalog /Pages 2 0 R >>"));
    objects.add(ascii("<< /Type /Pages /Kids [3 0 R] /Count 1 >>"));
    String resources = "/Font << /F1 5 0 R >>" + (jpeg == null ? "" : " /XObject << /Img 6 0 R >>");
    objects.add(ascii("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 100] /Resources << "
        + resources + " >> /Contents 4 0 R >>"));
    objects.add(ascii("<< /Length "+ascii(content).length+" >>\nstream\n"+content+"\nendstream"));
    objects.add(ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"));
    if (jpeg != null) {
      var image = new ByteArrayOutputStream();
      image.write(ascii("<< /Type /XObject /Subtype /Image /Width 1200 /Height 200 /ColorSpace /DeviceRGB "
          +"/BitsPerComponent 8 /Filter /DCTDecode /Length "+jpeg.length+" >>\nstream\n"));
      image.write(jpeg);
      image.write(ascii("\nendstream"));
      objects.add(image.toByteArray());
    }
    var out = new ByteArrayOutputStream();
    out.write(ascii("%PDF-1.4\n"));
    List<Integer> positions = new ArrayList<>();
    for (byte[] object : objects) {
      positions.add(out.size());
      out.write(ascii(positions.size()+" 0 obj\n"));
      out.write(object);
      out.write(ascii("\nendobj\n"));
    }
    int start = out.size();
    out.write(ascii("xref\n0 "+(objects.size()+1)+"\n0000000000 65535 f \n"));
    for (int pos : positions) out.write(ascii(String.format(Locale.ROOT,"%010d 00000 n \n",pos)));
    out.write(ascii("trailer\n<< /Size "+(objects.size()+1)+" /Root 1 0 R >>\nstartxref\n"+start+"\n%%EOF\n"));
    return out.toByteArray();
  }
}
