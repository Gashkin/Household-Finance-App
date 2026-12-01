package com.householdfinance.ledger;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class NetWorthService {
  public enum Scope { VISIBLE, SHARED }
  public enum Kind { PROPERTY, PENSION, OTHER_ASSET, LIABILITY }
  public record Valuation(LocalDate date, String amountEuro, String source, Boolean verified) {}
  public record Create(String name, Kind kind, String slipId, Valuation valuation) {}
  public record Update(Long revision, Valuation valuation) {}
  public record Sharing(Long revision, Boolean shared) {}
  public record Observation(long revision, LocalDate date, long amountMinor, String source, boolean verified) {}
  public record Holding(String id, String name, Kind kind, long revision, boolean shared, String slipId) {}
  public record PayReference(String id, String label) {}
  public record Editor(List<Holding> holdings, List<PayReference> payslips) {}
  public record Value(long signedMinor, LocalDate date, String state, boolean stale, String source) {}
  public record Row(String name, String kind, Value start, Value end, long changeMinor, List<String> references) {}
  public record Total(long assetsMinor, long liabilitiesMinor, long netMinor) {}
  public record Report(String currency, LocalDate from, LocalDate to, Scope scope, Total start, Total end,
      long firstRecordedMinor, long comparableChangeMinor, long changeMinor, List<Row> rows) {}

  private final JdbcTemplate db;
  private final LedgerService ledger;
  private final GoalService goals;
  private final DebtService debts;
  private final AccessService access;
  public NetWorthService(JdbcTemplate db, LedgerService ledger, GoalService goals, DebtService debts, AccessService access) {
    this.db = db; this.ledger = ledger; this.goals = goals; this.debts = debts; this.access = access;
  }

  private static LocalDate today() { return LocalDate.now(ZoneId.of("Europe/Dublin")); }
  private static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(message);
  }
  private static Holding holding(ResultSet rs, int index) throws SQLException {
    return new Holding(rs.getString("id"), rs.getString("name"), Kind.valueOf(rs.getString("kind")),
        rs.getLong("revision"), rs.getBoolean("shared"), rs.getString("slip_id"));
  }
  private Holding owned(String id) {
    return db.query("select * from wealth_holdings where id=? and owner_id=?", NetWorthService::holding,
        id, AccessContext.userId()).stream().findFirst().orElseThrow(() ->
            new ResponseStatusException(HttpStatus.NOT_FOUND, "Holding unavailable"));
  }
  private static Observation observation(ResultSet rs) throws SQLException {
    return new Observation(rs.getLong("revision"), rs.getObject("valued_on", LocalDate.class),
        rs.getLong("amount_minor"), rs.getString("evidence"), rs.getBoolean("verified"));
  }

  @Transactional(readOnly=true)
  public Editor editor() {
    AccessContext.requireEdit();
    String owner = AccessContext.userId();
    var holdings = db.query("select * from wealth_holdings where owner_id=? order by name,id", NetWorthService::holding, owner);
    var slips = db.query("select id, job, pay_date, reference from payroll_slips where owner_id=? order by pay_date desc,id",
        (rs,i) -> new PayReference(rs.getString(1), rs.getString(2) + " · " + rs.getDate(3) + " · " + rs.getString(4)), owner);
    return new Editor(holdings, slips);
  }
  @Transactional(readOnly=true)
  public List<Observation> history(String id) {
    AccessContext.requireEdit();
    owned(id);
    return db.query("select * from wealth_valuations where holding_id=? order by revision desc",
        (rs,i) -> observation(rs), id);
  }
  @Transactional
  public void create(String id, Create input) {
    AccessContext.requireEdit();
    requireCanonicalId(id);
    require(input != null && input.kind() != null && input.name() != null && !input.name().isBlank()
        && input.name().strip().length() <= 100, "Choose a holding type and a name up to 100 characters");
    String slip = input.slipId();
    if (slip != null) {
      require(input.kind() == Kind.PENSION && db.queryForObject(
          "select count(*) from payroll_slips where owner_id=? and id=?", Integer.class, AccessContext.userId(), slip) == 1,
          "Choose an owned payslip for this pension");
    }
    db.update("insert into wealth_holdings(id,owner_id,name,kind,revision,slip_id) values(?,?,?,?,1,?)",
        id, AccessContext.userId(), input.name().strip(), input.kind().name(), slip);
    insertValue(id, 1, input.valuation());
  }
  private void insertValue(String id, long revision, Valuation input) {
    require(input != null && input.date() != null && !input.date().isAfter(today()) && input.verified() != null,
        "A past or current valuation date and verification choice are required");
    require(input.source() != null && !input.source().isBlank() && input.source().strip().length() <= 200,
        "Describe the valuation source in up to 200 characters");
    long amount = LedgerService.money(input.amountEuro());
    require(amount >= 0, "Enter a positive value or zero for a disposed or settled holding");
    db.update("insert into wealth_valuations(holding_id,revision,valued_on,amount_minor,evidence,verified) values(?,?,?,?,?,?)",
        id, revision, input.date(), amount, input.source().strip(), input.verified());
  }

  private Holding checked(String id, Long revision) {
    AccessContext.requireEdit();
    var h = owned(id);
    if (!Objects.equals(revision, h.revision()))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Holding changed. Refresh and compare before saving");
    return h;
  }
  @Transactional
  public void value(String id, Update input) {
    var h = checked(id, input.revision());
    long next = Math.incrementExact(h.revision());
    insertValue(id, next, input.valuation());
    db.update("update wealth_holdings set revision=? where id=?", next, id);
  }
  @Transactional
  public void share(String id, Sharing input) {
    var h = checked(id, input.revision());
    require(input.shared() != null, "Choose a visibility");
    if (input.shared() == h.shared()) return;
    db.update("update wealth_holdings set shared=?, revision=revision+1 where id=?", input.shared(), id);
    access.scopeChanged();
  }

  private Map<String, Value> accounts(LocalDate date, Scope scope, Map<String, String> names,
      Map<String, String> kinds) {
    var ledgerView = scope == Scope.SHARED ? ledger.sharedPosition(date) : ledger.position(date);
    var values = new LinkedHashMap<String, Value>();
    for (var a : ledgerView.accounts()) {
      names.put(a.id(), a.name()); kinds.put(a.id(), a.kind());
      boolean privateEvidence = scope == Scope.VISIBLE && a.owned();
      String evidence = privateEvidence ? (a.reconciled() ? a.reconciledSource() : "Opening source: " + a.source()) : "Shared ledger account";
      values.put(a.id(), new Value(a.bookedMinor(), date, a.reconciled() ? "RECONCILED" : "BOOKED", false, evidence));
    }
    return values;
  }
  private static Value manual(Observation o, Kind kind, LocalDate date, boolean showSource) {
    return new Value(kind == Kind.LIABILITY ? -o.amountMinor() : o.amountMinor(), o.date(),
        o.verified() ? "VERIFIED" : "ESTIMATED", o.date().isBefore(date.minusDays(365)),
        showSource ? o.source() : "Shared valuation");
  }

  @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
  public Report report(LocalDate from, LocalDate to, Scope scope) {
    AccessContext.requireRead();
    require(from != null && to != null && !from.isAfter(to) && !to.isAfter(today())
        && from.getYear() >= 1 && scope != null, "Choose two ordered dates through today and a valid scope");
    var names = new LinkedHashMap<String,String>();
    var kinds = new HashMap<String,String>();
    var start = accounts(from, scope, names, kinds);
    var end = accounts(to, scope, names, kinds);
    var refs = new HashMap<String,List<String>>();
    boolean editor = scope == Scope.VISIBLE && AccessContext.actor().edits();
    if (editor) { goals.addAccountReferences(refs); debts.addAccountReferences(refs); }
    // A holding is a separate identity namespace from a ledger account. Never join on its display name.
    db.query("""
        select h.id,h.name,h.kind,h.owner_id,h.slip_id,p.reference as pay_reference,
               v.revision,v.valued_on,v.amount_minor,v.evidence,v.verified
        from wealth_holdings h join wealth_valuations v on v.holding_id=h.id
        left join payroll_slips p on p.id=h.slip_id and p.owner_id=h.owner_id
        where (h.shared=true or (h.owner_id=? and ?=false)) and v.valued_on<=?
        order by h.id,v.valued_on,v.revision
        """, rs -> {
          String key = "holding/" + rs.getString("id");
          Kind kind = Kind.valueOf(rs.getString("kind"));
          boolean ownEvidence = scope == Scope.VISIBLE && AccessContext.owns(rs.getString("owner_id"));
          var o = observation(rs);
          names.put(key, rs.getString("name")); kinds.put(key, kind.name());
          if (!o.date().isAfter(from)) start.put(key, manual(o, kind, from, ownEvidence));
          end.put(key, manual(o, kind, to, ownEvidence));
          if (editor && ownEvidence && rs.getString("slip_id") != null)
            refs.put(key, List.of("Payslip: " + rs.getString("pay_reference") + " (contributions excluded)"));
        }, AccessContext.userId(), scope == Scope.SHARED, to);
    var rows = new ArrayList<Row>();
    long firstRecorded = 0, comparable = 0;
    for (var entry : names.entrySet()) {
      String key = entry.getKey();
      Value a = start.get(key), b = end.get(key);
      long change = Math.subtractExact(b.signedMinor(), a == null ? 0 : a.signedMinor());
      if (a == null) firstRecorded = Math.addExact(firstRecorded, change);
      else comparable = Math.addExact(comparable, change);
      rows.add(new Row(entry.getValue(), kinds.get(key), a, b, change, refs.getOrDefault(key, List.of())));
    }
    rows.sort(Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER));
    return new Report("EUR", from, to, scope, total(start.values()), total(end.values()),
        firstRecorded, comparable, Math.addExact(firstRecorded, comparable), rows);
  }
  private static Total total(Collection<Value> values) {
    long assets = 0, liabilities = 0;
    for (var value : values) {
      if (value.signedMinor() >= 0) assets = Math.addExact(assets, value.signedMinor());
      else liabilities = Math.subtractExact(liabilities, value.signedMinor());
    }
    return new Total(assets, liabilities, Math.subtractExact(assets, liabilities));
  }

  private static void requireCanonicalId(String id) {
    try {
      if (UUID.fromString(id).toString().equals(id)) return;
    } catch (IllegalArgumentException ignored) {
      // Invalid text and noncanonical UUIDs both make a holding unreachable from its API.
    }
    throw new IllegalArgumentException("Holding ID must be a canonical UUID");
  }

  public static void validateRestored(JdbcTemplate db) {
    db.queryForList("select id from wealth_holdings", String.class).forEach(NetWorthService::requireCanonicalId);
    int invalid = db.queryForObject("""
        select count(*) from wealth_holdings h where not exists
        (select 1 from wealth_valuations v where v.holding_id=h.id and v.revision=1)
        or exists (select 1 from wealth_valuations v where v.holding_id=h.id
          and (v.revision>h.revision or v.valued_on>?))
        """, Integer.class, today());
    require(invalid == 0, "Invalid holding valuation history in backup");
  }
}
