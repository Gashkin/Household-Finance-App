package com.householdfinance.workspace;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.OwnerFixture;
import jakarta.servlet.http.Cookie;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {
    "workspace.password=synthetic-payroll-owner-password",
    "spring.datasource.url=jdbc:h2:mem:payroll-recovery;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ExtendWith(OwnerFixture.class)
class PayrollRecoveryTest {
  private static final String PASSWORD = "synthetic-payroll-archive-passphrase";
  private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired WorkspaceBackupService backup;
  @Autowired JdbcTemplate jdbc;
  Cookie session;

  private void login() throws Exception {
    var response = mvc.perform(post("/api/workspace/unlock").header("X-Workspace-Request", "1")
        .contentType("application/json").content("{\"password\":\"synthetic-payroll-owner-password\"}"))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    session = new Cookie("workspace_session", response.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1]);
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body) throws Exception {
    request.cookie(session).header("X-Workspace-Request", "1");
    if (body != null) request.contentType("application/json").content(json.writeValueAsBytes(body));
    var res = mvc.perform(request).andExpect(status().is2xxSuccessful()).andReturn().getResponse();
    return res.getContentAsByteArray().length == 0 ? json.nullNode() : json.readTree(res.getContentAsByteArray());
  }

  private void emptyWorkspace() {
    jdbc.update("DELETE FROM PAYROLL_LAYOUTS");
    jdbc.update("DELETE FROM PAYROLL_BASELINES");
    jdbc.update("DELETE FROM PAYROLL_SLIPS");
  }

  @Test void archivesRespectOriginalDeletionAndRestoreReviewedFactsAndOlderWorkspaces() throws Exception {
    login();
    var png = new ByteArrayOutputStream();
    ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "png", png);
    var input = json.createObjectNode();
    input.put("job", "Synthetic job").put("frequency", "MONTHLY").put("reference", "Synthetic period")
        .put("date", "2026-03-20").put("regularRun", true).put("layout", "Synthetic layout")
        .put("originalType", "image/png").put("originalBase64", Base64.getEncoder().encodeToString(png.toByteArray()));
    input.set("amounts", json.valueToTree(Map.of("regularMinor", 200000, "employeeMinor", 10000,
        "employerMinor", 15000, "netMinor", 195000, "deductionsMinor", -5000,
        "bonusMinor", 0, "reimbursementMinor", 0, "bikMinor", 0)));
    call(post("/api/payroll/slips"), input);
    call(put("/api/payroll/layout"), Map.of("layout", "Synthetic layout", "labels", Map.of("regularMinor", "Basic salary")));
    JsonNode slip = call(get("/api/payroll"), null).get("slips").get(0);
    String path = "/api/payroll/slips/" + slip.get("id").asText();
    call(put(path + "/baseline"), Map.of("revision", slip.get("revision").asLong()));
    byte[] retained = backup.exportBackup(PASSWORD);
    slip = call(get("/api/payroll"), null).get("slips").get(0);
    call(delete(path + "/original").param("revision", slip.get("revision").asText()), null);
    byte[] deleted = backup.exportBackup(PASSWORD);
    var archive = json.readValue(BackupCrypto.decrypt(deleted, PASSWORD), WorkspaceBackupService.Archive.class);
    assertEquals(16, archive.version());
    var old = new WorkspaceBackupService.Archive(10, archive.createdAt(), LegacyArchiveFixture.tables(archive, 10));
    byte[] legacy = BackupCrypto.encrypt(json.writeValueAsBytes(old), PASSWORD);

    emptyWorkspace();
    backup.restore(retained, PASSWORD, CONFIRM);
    login();
    var download = mvc.perform(get(path + "/original").cookie(session)).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsByteArray();
    assertArrayEquals(png.toByteArray(), download);

    emptyWorkspace();
    backup.restore(deleted, PASSWORD, CONFIRM);
    login();
    var workspace = call(get("/api/payroll"), null);
    var recovered = workspace.get("slips").get(0);
    assertFalse(recovered.get("hasOriginal").asBoolean());
    assertEquals(-5000L, recovered.at("/amounts/deductionsMinor").asLong());
    assertEquals(0L, recovered.get("arithmeticVarianceMinor").asLong());
    assertEquals(0L, backup.counts().get("LEDGER_ENTRIES"));
    assertEquals(200000, workspace.get("baselines").get(0).get("regularMinor").asLong());
    assertEquals(10000, workspace.get("employeeTotalMinor").asLong());
    assertEquals(1L, backup.counts().get("PAYROLL_LAYOUTS"));
    mvc.perform(get(path + "/original").cookie(session)).andExpect(status().is4xxClientError());

    emptyWorkspace();
    backup.restore(legacy, PASSWORD, CONFIRM);
    assertEquals(0L, backup.counts().get("PAYROLL_SLIPS"));
    assertEquals(0L, backup.counts().get("PAYROLL_LAYOUTS"));
  }
}
