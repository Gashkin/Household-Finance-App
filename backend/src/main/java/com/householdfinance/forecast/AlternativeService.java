package com.householdfinance.forecast;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.forecast.AlternativeCalculator.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class AlternativeService {
  public record Input(String id, Long revision, String name, String basis, List<Assumption> assumptions) {}
  public record Item(String id, String name, String basis, long revision) {}
  public record Detail(String id, String name, String basis, long revision, List<Assumption> assumptions,
                       Comparison comparison, List<String> warnings) {}

  private final AlternativeRepository repository;
  private final AlternativeCalculator calculator;
  private final ObjectMapper json;
  private final TransactionTemplate evidenceRead;

  public AlternativeService(AlternativeRepository repository, AlternativeCalculator calculator, ObjectMapper json,
                            PlatformTransactionManager transactions) {
    this.repository = repository;
    this.calculator = calculator;
    this.json = json;
    // Source access can fail after a grant changes. An unsuccessful read must
    // not roll back an owner's separate transaction to remove assumptions.
    evidenceRead = new TransactionTemplate(transactions);
    evidenceRead.setReadOnly(true);
    evidenceRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    evidenceRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  public List<Item> list() {
    AccessContext.requireRead();
    return repository.findAllByOwnerIdOrderByNameAsc(AccessContext.userId()).stream()
        .map(row -> new Item(row.id, row.name, row.basis, row.revision)).toList();
  }

  public Sources sources(String basis) {
    AccessContext.requireRead();
    return evidenceRead.execute(tx -> calculator.sources(basis));
  }

  private Result evaluate(String basis, List<Assumption> assumptions) {
    return evidenceRead.execute(tx -> calculator.evaluate(basis, assumptions));
  }

  private AlternativeEntity owned(String id) {
    return repository.findById(id).filter(row -> AccessContext.userId().equals(row.ownerId))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Alternative unavailable"));
  }

  private List<Assumption> decode(String payload) {
    try {
      return json.readValue(payload, new TypeReference<List<Assumption>>() {});
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot read saved assumptions", e);
    }
  }

  private String encode(List<Assumption> assumptions) {
    try {
      return json.writeValueAsString(assumptions);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot save assumptions", e);
    }
  }

  public Detail open(String id) {
    AccessContext.requireRead();
    var row = owned(id);
    var assumptions = decode(row.payload);
    try {
      return compared(row, assumptions, evaluate(row.basis, assumptions));
    } catch (IllegalArgumentException | ResponseStatusException e) {
      // Only offer identifiable targets which are still visible. The private
      // alternative itself remains available for repair and deletion.
      Set<String> visible;
      try {
        visible = sources(row.basis).targets().stream().map(Target::id).collect(Collectors.toSet());
      } catch (IllegalArgumentException | ResponseStatusException unavailable) {
        visible = Set.of();
      }
      var safe = new ArrayList<Assumption>();
      for (var a : assumptions) {
        safe.add(a.target() == null || visible.contains(a.target()) ? a
            : new Assumption(a.action(), null, null, null, null, null));
      }
      return new Detail(row.id, row.name, row.basis, row.revision, safe, null,
          List.of("Starting evidence or a target is unavailable or changed. Review sources, remove unavailable assumptions or delete this alternative."));
    }
  }

  private Detail compared(AlternativeEntity row, List<Assumption> assumptions, Result result) {
    var warnings = new ArrayList<>(result.warnings());
    if (!Objects.equals(row.fingerprint, result.fingerprint()))
      warnings.add("Source evidence changed since this alternative was saved. These figures use the latest permitted sources.");
    return new Detail(row.id, row.name, row.basis, row.revision, assumptions, result.comparison(), warnings);
  }

  private static void expectRevision(long actual, Long expected) {
    if (expected == null || expected != actual)
      throw new OptimisticLockingFailureException("Alternative changed. Reopen before editing.");
  }

  @Transactional
  public Detail save(Input input) {
    AccessContext.requireEdit();
    if (input.id() == null || !UUID.fromString(input.id()).toString().equals(input.id())
        || input.revision() == null || input.revision() < 0 || input.name() == null
        || input.name().isBlank() || input.name().strip().length() > 80)
      throw new IllegalArgumentException("Choose a name of up to 80 characters and a valid alternative revision");
    String owner = AccessContext.userId();
    var prior = input.revision() == 0 ? null : owned(input.id());
    if (prior != null) {
      expectRevision(prior.revision, input.revision());
      if (!prior.basis.equals(input.basis())) throw new IllegalArgumentException("Create a new alternative to change its basis");
    }
    AlternativeCalculator.validate(input.basis(), input.assumptions());
    Result result;
    try {
      result = evaluate(input.basis(), input.assumptions());
    } catch (IllegalArgumentException | ResponseStatusException unavailable) {
      // Removing saved assumptions must remain possible when their sources
      // disappear. Never accept new or modified assumptions on this path.
      if (prior == null) throw unavailable;
      var remaining = new ArrayList<>(decode(prior.payload));
      if (remaining.size() <= input.assumptions().size()) throw unavailable;
      for (var retained : input.assumptions()) {
        if (!remaining.remove(retained)) throw unavailable;
      }
      result = null;
    }
    String name = input.name().strip();
    String payload = encode(input.assumptions());
    if (prior == null) {
      try {
        repository.insertNew(input.id(), owner, name, input.basis(), payload, result.fingerprint());
      } catch (DataIntegrityViolationException collision) {
        throw new OptimisticLockingFailureException("Cannot create this alternative. Reload before retrying.", collision);
      }
    } else {
      String fingerprint = result == null ? prior.fingerprint : result.fingerprint();
      requireChanged(repository.updateAtRevision(input.id(), owner, input.revision(), name, payload, fingerprint));
    }
    return result == null ? open(input.id()) : compared(owned(input.id()), input.assumptions(), result);
  }

  private static void requireChanged(int rows) {
    if (rows != 1) throw new OptimisticLockingFailureException("Alternative changed. Reopen before editing.");
  }

  @Transactional
  public void delete(String id, Long revision) {
    AccessContext.requireEdit();
    var row = owned(id);
    expectRevision(row.revision, revision);
    requireChanged(repository.deleteAtRevision(id, AccessContext.userId(), revision));
  }
}
