package com.householdfinance.ledger;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDate;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/net-worth")
public class NetWorthController {
  private final NetWorthService service;
  private final ObjectMapper json;
  public NetWorthController(NetWorthService service, ObjectMapper mapper) {
    this.service = service;
    json = mapper.copy().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }
  private <T> T body(HttpServletRequest request, Class<T> type) throws IOException {
    byte[] data = request.getInputStream().readNBytes(4097);
    try {
      if (data.length > 4096) throw new IllegalArgumentException("Holding request too large");
      T value = json.readValue(data, type);
      if (value == null) throw new IllegalArgumentException("Holding details required");
      return value;
    } catch (IOException e) {
      throw new IllegalArgumentException("Invalid holding fields or types");
    } finally { Arrays.fill(data, (byte)0); }
  }
  @GetMapping
  NetWorthService.Report report(@RequestParam LocalDate from, @RequestParam LocalDate to, @RequestParam NetWorthService.Scope scope) {
    return service.report(from,to,scope);
  }
  @GetMapping("/export")
  ResponseEntity<NetWorthService.Report> export(@RequestParam LocalDate from, @RequestParam LocalDate to,
      @RequestParam NetWorthService.Scope scope) {
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=net-worth-" + to + ".json")
        .body(service.report(from,to,scope));
  }
  @GetMapping("/editor")
  NetWorthService.Editor editor() { return service.editor(); }
  @GetMapping("/holdings/{id}/history")
  List<NetWorthService.Observation> history(@PathVariable UUID id) { return service.history(id.toString()); }
  @PutMapping("/holdings/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void create(@PathVariable UUID id, HttpServletRequest r) throws IOException { service.create(id.toString(),body(r,NetWorthService.Create.class)); }
  @PostMapping("/holdings/{id}/valuations")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void value(@PathVariable UUID id, HttpServletRequest r) throws IOException { service.value(id.toString(),body(r,NetWorthService.Update.class)); }
  @PutMapping("/holdings/{id}/sharing")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void share(@PathVariable UUID id, HttpServletRequest r) throws IOException { service.share(id.toString(),body(r,NetWorthService.Sharing.class)); }
  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String,String>> invalid(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error",e.getMessage()));
  }
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String,String>> denied(ResponseStatusException e) {
    return ResponseEntity.status(e.getStatusCode()).body(Map.of("error",e.getReason()));
  }
  @ExceptionHandler(DataIntegrityViolationException.class)
  ResponseEntity<Map<String,String>> conflict() {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","Holding already exists or its evidence changed. Refresh before retrying"));
  }
}
