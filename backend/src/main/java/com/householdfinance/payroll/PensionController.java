package com.householdfinance.payroll;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payroll")
public class PensionController {
  private final PensionPlanService service;
  private final ObjectMapper json;

  public PensionController(PensionPlanService service, ObjectMapper json) {
    this.service = service;
    this.json = json.copy()
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  private PensionComparison.Input body(HttpServletRequest request) throws IOException {
    byte[] data = request.getInputStream().readNBytes(8193);
    if (data.length > 8192) throw new IllegalArgumentException("Comparison input is too large.");
    try {
      return json.readValue(data, PensionComparison.Input.class);
    } catch (IOException error) {
      throw new IllegalArgumentException("Provide a complete pension comparison with whole numeric inputs.");
    }
  }

  @PostMapping("/compare")
  public PensionComparison.Result compare(HttpServletRequest request) throws IOException {
    return service.compare(body(request));
  }

  @PostMapping("/plan")
  public PensionPlanService.SavedPlan plan(HttpServletRequest request) throws IOException {
    return service.save(body(request));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<Map<String,String>> invalid(IllegalArgumentException error) {
    return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
  }
}
