package com.householdfinance.payroll;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/payroll")
public class PayrollController {
  private record Approval(Long revision) {}
  private final PayrollService service;
  private final ObjectMapper json;

  public PayrollController(PayrollService service, ObjectMapper mapper) {
    this.service = service;
    this.json = mapper.copy().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  private <T> T read(HttpServletRequest request, Class<T> type, int max) throws IOException {
    byte[] data = request.getInputStream().readNBytes(max + 1);
    try {
      if (data.length > max) throw new IllegalArgumentException("Payslip input exceeds the size limit");
      T value = json.readValue(data, type);
      if (value == null) throw new IllegalArgumentException("Payslip fields are required");
      return value;
    } catch (IOException e) {
      throw new IllegalArgumentException("Invalid payslip fields. Use whole cents, explicit choices and ISO dates");
    } finally { Arrays.fill(data, (byte)0); }
  }

  @GetMapping
  PayrollService.Workspace workspace() { return service.workspace(); }

  @PostMapping("/slips")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void save(HttpServletRequest request) throws IOException {
    service.save(read(request, PayrollService.Save.class, 230_000));
  }

  @PutMapping("/slips/{id}/baseline")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void approve(@PathVariable String id, HttpServletRequest request) throws IOException {
    service.approve(id, read(request, Approval.class, 512).revision());
  }

  @GetMapping("/slips/{id}/original")
  ResponseEntity<byte[]> original(@PathVariable String id) {
    var original = service.original(id);
    String suffix = switch (original.type()) {
      case "application/pdf" -> ".pdf";
      case "image/png" -> ".png";
      case "image/jpeg" -> ".jpg";
      default -> throw new IllegalStateException("Unsupported stored original");
    };
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"payslip" + suffix + "\"")
        .body(original.bytes());
  }

  @DeleteMapping("/slips/{id}/original")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void deleteOriginal(@PathVariable String id, @RequestParam long revision) {
    service.deleteOriginal(id, revision);
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String,String>> invalid(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
  }
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String,String>> denied(ResponseStatusException e) {
    return ResponseEntity.status(e.getStatusCode()).body(Map.of("error", e.getReason()));
  }
  @ExceptionHandler(DataIntegrityViolationException.class)
  ResponseEntity<Map<String,String>> conflict() {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Conflicting pay evidence. Reload and review before saving"));
  }
}
