package com.householdfinance.payroll;

import com.householdfinance.access.AccessContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/payroll")
public class PayrollExtractionController {
  private final PayrollExtraction extraction;
  private final PayrollExtractionTools tools;

  private final ObjectMapper json;

  public PayrollExtractionController(PayrollExtraction extraction,PayrollExtractionTools tools,ObjectMapper mapper) {
    this.extraction = extraction;
    this.tools = tools;
    this.json = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  @GetMapping("/tools")
  public PayrollExtractionTools.Status tools() {
    AccessContext.requireEdit();
    return tools.status();
  }

  @PostMapping(value="/extract",consumes="multipart/form-data")
  public PayrollExtraction.Preview extract(@RequestParam("file") MultipartFile file,
      @RequestParam(value="layout",required=false) String layout) throws IOException {
    AccessContext.requireEdit();
    if (file.getSize() > PayrollExtractionTools.MAX_FILE)
      throw new IllegalArgumentException("Select a PDF, PNG or JPEG up to 1 MiB.");
    try (var stream = file.getInputStream()) {
      return extraction.extract(stream.readNBytes(PayrollExtractionTools.MAX_FILE + 1),file.getContentType(),layout);
    }
  }

  @GetMapping("/layout")
  public PayrollExtraction.Layout layout(@RequestParam("layout") String name) {
    return extraction.layout(name);
  }

  @PutMapping("/layout")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void remember(HttpServletRequest request) throws IOException {
    AccessContext.requireEdit();
    byte[] body = request.getInputStream().readNBytes(4097);
    if (body.length > 4096) throw new IllegalArgumentException("Remember only short field labels.");
    PayrollExtraction.Layout input;
    try {
      input = json.readValue(body,PayrollExtraction.Layout.class);
    } catch (IOException e) {
      throw new IllegalArgumentException("Supply a layout name and its field labels.");
    }
    extraction.remember(input);
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<Map<String,String>> invalid(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error",e.getMessage()));
  }
}
