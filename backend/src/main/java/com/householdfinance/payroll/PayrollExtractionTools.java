package com.householdfinance.payroll;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.stereotype.Component;

/** Local, stdin/stdout-only tools. Uploaded names and labels never enter process arguments. */
@Component
public class PayrollExtractionTools {
  static final int MAX_FILE = 1024 * 1024;
  private static final int MAX_TEXT = 64 * 1024;
  private static final Duration TIMEOUT = Duration.ofSeconds(8);
  private static final Set<String> READER_ENV = Set.of("SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP",
      "TMPDIR", "LANG", "LC_ALL", "TESSDATA_PREFIX", "FONTCONFIG_PATH");
  private static final String MANUAL = "Enter the amounts manually or try a clearer first page.";
  record Text(String text,String notice) {}
  public record Status(boolean pdf,boolean ocr) {}

  private final Path pdfText;
  private final Path pdfImage;
  private final Path tesseract;

  public PayrollExtractionTools() {
    this(executable("pdftotext"),executable("pdftoppm"),executable("tesseract"));
  }

  PayrollExtractionTools(Path pdfText, Path pdfImage, Path tesseract) {
    this.pdfText = pdfText;
    this.pdfImage = pdfImage;
    this.tesseract = tesseract;
  }

  private static Path executable(String name) {
    boolean windows = System.getProperty("os.name","").toLowerCase(Locale.ROOT).startsWith("windows");
    var directories = new ArrayList<String>();
    if (!windows) directories.add("/usr/bin");
    directories.addAll(Arrays.asList(System.getenv().getOrDefault("PATH","").split(File.pathSeparator)));
    for (String dir : directories) {
      if (dir.isBlank()) continue;
      Path parent = Path.of(dir);
      if (!parent.isAbsolute()) continue;
      Path candidate = parent.resolve(windows ? name + ".exe" : name);
      if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
    }
    return null;
  }

  public Status status() { return new Status(pdfText != null && pdfImage != null,tesseract != null); }

  Text read(byte[] doc,String type) {
    if (doc == null || doc.length == 0 || doc.length > MAX_FILE)
      throw new IllegalArgumentException("Select a PDF, PNG or JPEG up to 1 MiB.");
    try {
      if ("application/pdf".equals(type)) {
        if (!startsWith(doc,"%PDF-".getBytes(StandardCharsets.US_ASCII)))
          throw new IllegalArgumentException("File contents do not match a PDF.");
        if (pdfText == null) return new Text("","Local PDF tools unavailable. " + MANUAL);
        byte[] text = run(pdfText,List.of("-f","1","-l","1","-layout","-nopgbrk","-enc","UTF-8","-","-"),doc,MAX_TEXT);
        String extracted = new String(text,StandardCharsets.UTF_8);
        return new Text(extracted,"First PDF page only. Check each amount against the payslip.");
      }
      byte[] magic = switch (Objects.toString(type,"")) {
        case "image/png" -> new byte[]{(byte)137,80,78,71,13,10,26,10};
        case "image/jpeg" -> new byte[]{(byte)255,(byte)216,(byte)255};
        default -> throw new IllegalArgumentException("Select a PDF, PNG or JPEG.");
      };
      if (!startsWith(doc,magic)) throw new IllegalArgumentException("File contents do not match the image type.");
      verifyDimensions(doc);
      if (tesseract == null) return new Text("","Local image recognition unavailable. " + MANUAL);
      return recognise(doc,"Locally recognised image.");
    } catch (IOException | TimeoutException e) {
      return new Text("","Local extraction could not read this page within its limits. " + MANUAL);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Text("","Local extraction interrupted. " + MANUAL);
    }
  }

  Text scanFirstPage(byte[] doc) {
    if (pdfImage == null || tesseract == null)
      return new Text("","Local scan recognition unavailable. " + MANUAL);
    try {
      byte[] image = run(pdfImage,List.of("-f","1","-l","1","-singlefile","-scale-to","2000","-gray","-png","-"),
          doc,6 * MAX_FILE);
      return recognise(image,"First scanned PDF page only.");
    } catch (IOException | TimeoutException e) {
      return new Text("","Local scan recognition could not read this page within its limits. " + MANUAL);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Text("","Local scan recognition interrupted. " + MANUAL);
    }
  }

  private Text recognise(byte[] image,String notice) throws IOException,TimeoutException,InterruptedException {
    byte[] text = run(tesseract,List.of("stdin","stdout","-l","eng","--psm","6"),image,MAX_TEXT);
    String extracted = new String(text,StandardCharsets.UTF_8);
    return new Text(extracted,notice + (extracted.isBlank() ? " No readable text. " + MANUAL :
        " Check each recognised amount against the payslip."));
  }

  private static boolean startsWith(byte[] doc,byte[] magic) {
    return doc.length >= magic.length && Arrays.equals(doc,0,magic.length,magic,0,magic.length);
  }

  private static void verifyDimensions(byte[] doc) throws IOException {
    try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(doc))) {
      var readers = ImageIO.getImageReaders(stream);
      if (!readers.hasNext()) throw new IllegalArgumentException("Unreadable image header.");
      var reader = readers.next();
      try {
        reader.setInput(stream,true,true);
        int width = reader.getWidth(0), height = reader.getHeight(0);
        if (width <= 0 || height <= 0 || width > 8000 || height > 8000 || (long) width * height > 12_000_000L)
          throw new IllegalArgumentException("Image exceeds the 8,000-pixel side or 12-megapixel limit.");
      } finally { reader.dispose(); }
    }
  }

  private static byte[] run(Path executable,List<String> args,byte[] input,int max)
      throws IOException,TimeoutException,InterruptedException {
    var command = new ArrayList<String>();
    command.add(executable.toString());
    command.addAll(args);
    var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
    // Readers need OS paths and language data. Keep workspace and provider credentials
    // out of the child process environment.
    var env = builder.environment();
    env.keySet().removeIf(key -> !READER_ENV.contains(key.toUpperCase(Locale.ROOT)));
    env.put("OMP_THREAD_LIMIT","1");
    var process = builder.start();
    // Pump both pipes concurrently. A tool may start producing output before
    // accepting the last input bytes. Limit memory even if it never exits.
    var output = new FutureTask<byte[]>(() -> {
      try (var stream = process.getInputStream()) {
        byte[] bytes = stream.readNBytes(max + 1);
        if (bytes.length > max) {
          process.destroyForcibly();
          throw new IOException("Local extraction output limit reached");
        }
        return bytes;
      }
    });
    Thread.startVirtualThread(output);
    Thread.startVirtualThread(() -> {
      try (var stdin = process.getOutputStream()) { stdin.write(input); }
      catch (IOException ignored) { /* Process may reject the input early. */ }
    });
    try {
      if (!process.waitFor(TIMEOUT.toMillis(),TimeUnit.MILLISECONDS)) throw new TimeoutException();
      if (process.exitValue() != 0) throw new IOException("Local extraction failed");
      return output.get(1,TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw new IOException("Local extraction failed",e);
    } finally {
      process.destroyForcibly();
    }
  }
}
