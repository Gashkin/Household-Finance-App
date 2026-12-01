package com.householdfinance.payroll;

import com.householdfinance.access.AccessContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class PayrollService {
  public record Amounts(Long regularMinor, Long bonusMinor, Long reimbursementMinor, Long deductionsMinor,
      Long employeeMinor, Long employerMinor, Long netMinor, Long bikMinor) {
    Long variance() {
      if (regularMinor == null || bonusMinor == null || reimbursementMinor == null ||
          deductionsMinor == null || employeeMinor == null || netMinor == null) return null;
      return netMinor - (regularMinor + bonusMinor + reimbursementMinor - deductionsMinor - employeeMinor);
    }
    void validate() {
      var values = Arrays.asList(regularMinor, bonusMinor, reimbursementMinor, employeeMinor, employerMinor,
          netMinor, bikMinor);
      require(deductionsMinor != null || values.stream().anyMatch(Objects::nonNull), "Enter at least one reviewed amount");
      require(values.stream().filter(Objects::nonNull).allMatch(v -> v >= 0 && v <= 100_000_000_000L),
          "Enter non-negative EUR amounts up to one billion euros per field, except other deductions");
      require(deductionsMinor == null || (deductionsMinor >= -100_000_000_000L && deductionsMinor <= 100_000_000_000L),
          "Other deductions must be within one billion euros of zero");
    }
  }

  public record Save(String id, Long revision, String job, String frequency, String reference,
      LocalDate date, Boolean regularRun, String layout, Amounts amounts, String receiptId,
      String originalBase64, String originalType, Receipt expectedReceipt, Boolean confirmReceiptChange) {}
  public record Receipt(String id, LocalDate date, String description, long amountMinor) {}
  public record Baseline(String job, String frequency, long regularMinor, String slipId,
      LocalDate date, Instant approvedAt) {}
  public record Slip(String id, long revision, String job, String frequency, String reference,
      LocalDate date, boolean regularRun, String layout, Amounts amounts, String receiptId, Receipt receipt,
      String bankState, Long varianceMinor, Long arithmeticVarianceMinor, Long baselineDeltaMinor,
      boolean hasOriginal) {}
  public record Workspace(List<Slip> slips, List<Receipt> receipts, List<Baseline> baselines,
      long employeeTotalMinor, long employerTotalMinor) {}
  public record Original(String type, byte[] bytes) {}

  private static final String RECEIPTS = """
      select e.id,e.activity_date,e.description,e.amount_minor
      from ledger_entries e join ledger_accounts a on a.id=e.account_id
      where a.owner_id=? and a.kind='CASH' and e.status='BOOKED' and e.kind='ACTIVITY'
      and e.amount_minor>0 and e.link_type is null and e.linked_entry_id is null
      and not exists (select 1 from ledger_entries r where r.linked_entry_id=e.id
                       and r.link_type='REVERSAL' and r.status<>'VOID')
      """;
  private static final String FIELDS = """
      select id,revision,job,frequency,reference,pay_date,regular_run,layout,
        regular_minor,bonus_minor,reimbursement_minor,deductions_minor,employee_minor,employer_minor,
        net_minor,bik_minor,receipt_id,observed_date,observed_description,observed_minor,
        original_type is not null as has_original
      from payroll_slips where owner_id=?
      """;
  private static final String BASELINES = """
      select * from payroll_baselines where owner_id=? order by pay_date desc,approved_at desc,id desc
      """;
  private static final Set<String> FREQUENCIES = Set.of("WEEKLY", "FORTNIGHTLY", "MONTHLY", "OTHER");
  static final int MAX_ORIGINAL = 160 * 1024;
  private final JdbcTemplate db;

  public PayrollService(JdbcTemplate db) { this.db = db; }

  private static void require(boolean value, String message) {
    if (!value) throw new IllegalArgumentException(message);
  }
  private static String owner() { AccessContext.requireEdit(); return AccessContext.userId(); }
  private static String text(String value, String field) {
    require(value != null && !value.isBlank() && value.length() <= 80 && value.chars().noneMatch(Character::isISOControl),
        field + " is required, maximum 80 characters");
    return value.strip();
  }
  private static Amounts amounts(ResultSet r) throws SQLException {
    return new Amounts(r.getObject("regular_minor", Long.class), r.getObject("bonus_minor", Long.class),
        r.getObject("reimbursement_minor", Long.class), r.getObject("deductions_minor", Long.class),
        r.getObject("employee_minor", Long.class), r.getObject("employer_minor", Long.class),
        r.getObject("net_minor", Long.class), r.getObject("bik_minor", Long.class));
  }
  private static Receipt receipt(ResultSet r, int index) throws SQLException {
    return new Receipt(r.getString("id"), r.getObject("activity_date", LocalDate.class),
        r.getString("description"), r.getLong("amount_minor"));
  }
  private List<Baseline> baselines(String owner) {
    return db.query(BASELINES, (r,i) -> new Baseline(r.getString("job"), r.getString("frequency"),
        r.getLong("regular_minor"), r.getString("slip_id"), r.getObject("pay_date", LocalDate.class),
        r.getTimestamp("approved_at").toInstant()), owner);
  }
  private List<Slip> views(String owner, List<Baseline> approvals, Map<String,Receipt> receipts, String id) {
    String suffix = id == null ? " order by pay_date desc,job,reference" : " and id=?";
    return db.query(FIELDS + suffix, (r,i) -> {
      var values = amounts(r);
      var date = r.getObject("pay_date", LocalDate.class);
      var job = r.getString("job");
      var frequency = r.getString("frequency");
      var regular = r.getBoolean("regular_run");
      Long baselineDelta = null;
      if (regular && values.regularMinor() != null) {
        baselineDelta = approvals.stream().filter(b -> b.job().equalsIgnoreCase(job)
            && frequency.equals(b.frequency()) && !b.date().isAfter(date))
            .findFirst().map(b -> values.regularMinor() - b.regularMinor()).orElse(null);
      }
      String receiptId = r.getString("receipt_id");
      Receipt current = receiptId == null ? null : receipts.get(receiptId);
      Long variance = current != null && values.netMinor() != null ? current.amountMinor() - values.netMinor() : null;
      String state;
      if (receiptId == null) state = "UNMATCHED";
      else if (current == null) state = "INVALIDATED";
      else if (current.amountMinor() != r.getLong("observed_minor") ||
          !current.date().equals(r.getObject("observed_date", LocalDate.class)) ||
          !current.description().equals(r.getString("observed_description"))) state = "CHANGED";
      else if (variance == null) state = "NET_UNKNOWN";
      else state = variance == 0 ? "MATCHED" : "VARIANCE";
      return new Slip(r.getString("id"), r.getLong("revision"), job, frequency, r.getString("reference"),
          date, regular, r.getString("layout"), values, receiptId, current, state, variance, values.variance(),
          baselineDelta, r.getBoolean("has_original"));
    }, id == null ? new Object[]{owner} : new Object[]{owner,id});
  }
  private Map<String,Receipt> receiptMap(String owner) {
    var receipts = new LinkedHashMap<String,Receipt>();
    for (var item : db.query(RECEIPTS + " order by e.activity_date desc,e.id", PayrollService::receipt, owner))
      receipts.put(item.id(), item);
    return receipts;
  }
  public Workspace workspace() {
    String owner = owner();
    var receipts = receiptMap(owner);
    var approvals = baselines(owner);
    var slips = views(owner, approvals, receipts, null);
    long employee = 0, employer = 0;
    for (var slip : slips) {
      employee += Objects.requireNonNullElse(slip.amounts().employeeMinor(), 0L);
      employer += Objects.requireNonNullElse(slip.amounts().employerMinor(), 0L);
    }
    return new Workspace(slips, List.copyOf(receipts.values()), approvals, employee, employer);
  }
  public Slip slip(String id) {
    String owner = owner();
    if (id == null || id.isBlank()) throw missing();
    return views(owner, baselines(owner), receiptMap(owner), id).stream().findFirst().orElseThrow(PayrollService::missing);
  }
  private static ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "Payslip or original unavailable");
  }
  private static void revision(Slip slip, Long version) {
    if (version == null || version != slip.revision())
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Payslip changed. Reload before saving");
  }
  static byte[] validateOriginal(String type, String base64) {
    require(type != null && base64 != null && base64.length() <= 4 * ((MAX_ORIGINAL + 2) / 3),
        "Keep a PDF, PNG or JPEG up to 160 KiB, or save without its original");
    byte[] data;
    try { data = Base64.getDecoder().decode(base64); }
    catch (IllegalArgumentException e) { throw new IllegalArgumentException("Invalid encoded original"); }
    byte[] signature = switch (type) {
      case "application/pdf" -> new byte[]{37,80,68,70,45};
      case "image/png" -> new byte[]{-119,80,78,71,13,10,26,10};
      case "image/jpeg" -> new byte[]{-1,-40,-1};
      default -> throw new IllegalArgumentException("Choose a PDF, PNG or JPEG original");
    };
    require(data.length <= MAX_ORIGINAL && data.length > signature.length &&
        Arrays.equals(data, 0, signature.length, signature, 0, signature.length), "Original type or size is invalid");
    return data;
  }

  @Transactional
  public void save(Save input) {
    String owner = owner();
    require(input != null && input.regularRun() != null && input.amounts() != null,
        "Choose the run type and enter reviewed amounts");
    var job = text(input.job(), "Pay source");
    var reference = text(input.reference(), "Slip reference");
    var layout = input.layout() == null || input.layout().isBlank() ? "Manual" : text(input.layout(), "Layout");
    require(input.frequency() != null && FREQUENCIES.contains(input.frequency()), "Choose a pay frequency");
    require(input.date() != null && !input.date().isAfter(LocalDate.now(ZoneId.of("Europe/Dublin"))),
        "The pay date must be today or earlier");
    var amount = input.amounts();
    amount.validate();
    if (input.originalType() != null || input.originalBase64() != null)
      validateOriginal(input.originalType(), input.originalBase64());

    boolean creating = input.id() == null;
    Slip existing = null;
    String id;
    if (creating) {
      require(input.revision() == null, "New payslips have no previous revision");
      id = UUID.randomUUID().toString();
    } else {
      id = input.id();
      existing = slip(id);
      revision(existing, input.revision());
    }
    require(db.queryForObject("""
        select count(*) from payroll_slips where owner_id=? and job=? and pay_date=? and reference=? and id<>?
        """, Integer.class, owner, job, input.date(), reference, id) == 0,
        "A payslip with that pay source, date and reference already exists. Open it to correct it");
    Receipt receipt = null;
    if (input.receiptId() != null) {
      receipt = db.query(RECEIPTS + " and e.id=?", PayrollService::receipt, owner, input.receiptId()).stream()
          .findFirst().orElse(null);
      if (receipt == null || !receipt.equals(input.expectedReceipt()))
        throw new ResponseStatusException(HttpStatus.CONFLICT,
            "The reviewed bank line changed or is unavailable. Reload and review your selection");

      require(db.queryForObject("select count(*) from payroll_slips where receipt_id=? and id<>?",
          Integer.class, receipt.id(), id) == 0, "This bank receipt is already linked to a different payslip");
      // An unrelated payslip correction can keep its link without accepting a bank correction.
      if (existing != null && receipt.id().equals(existing.receiptId()) && "CHANGED".equals(existing.bankState())
          && !Boolean.TRUE.equals(input.confirmReceiptChange())) {
        receipt = db.queryForObject("""
            select receipt_id as id,observed_date as activity_date,
              observed_description as description,observed_minor as amount_minor
            from payroll_slips where owner_id=? and id=?
            """, PayrollService::receipt, owner, id);
      }
    } else {
      require(input.expectedReceipt() == null, "Remove the bank evidence when unlinking the receipt");
    }
    var params = new ArrayList<Object>(Arrays.asList(job, input.frequency(), reference, input.date(), input.regularRun(),
        layout, amount.regularMinor(), amount.bonusMinor(), amount.reimbursementMinor(), amount.deductionsMinor(),
        amount.employeeMinor(), amount.employerMinor(), amount.netMinor(), amount.bikMinor(), input.receiptId(),
        receipt == null ? null : receipt.date(), receipt == null ? null : receipt.description(),
        receipt == null ? null : receipt.amountMinor()));
    if (creating) {
      params.addAll(Arrays.asList(input.originalType(), input.originalBase64(), owner, id));
      db.update("""
          insert into payroll_slips(job,frequency,reference,pay_date,regular_run,layout,regular_minor,
          bonus_minor,reimbursement_minor,deductions_minor,employee_minor,employer_minor,net_minor,bik_minor,
          receipt_id,observed_date,observed_description,observed_minor,original_type,original_base64,owner_id,id,revision)
          values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1)
          """, params.toArray());
    } else {
      params.addAll(Arrays.asList(input.originalType(), input.originalBase64(), owner, id, input.revision()));
      int count = db.update("""
          update payroll_slips set job=?,frequency=?,reference=?,pay_date=?,regular_run=?,layout=?,regular_minor=?,
          bonus_minor=?,reimbursement_minor=?,deductions_minor=?,employee_minor=?,employer_minor=?,net_minor=?,bik_minor=?,
          receipt_id=?,observed_date=?,observed_description=?,observed_minor=?,
          original_type=coalesce(?,original_type),original_base64=coalesce(?,original_base64),revision=revision+1
          where owner_id=? and id=? and revision=?
          """, params.toArray());
      require(count == 1, "Payslip changed. Reload before saving");
    }
  }

  @Transactional
  public void approve(String id, Long version) {
    var slip = slip(id);
    revision(slip, version);
    require(slip.regularRun() && !"OTHER".equals(slip.frequency()) && slip.amounts().regularMinor() != null,
        "A baseline needs reviewed regular cash gross and a comparable regular pay frequency");
    require(!Objects.equals(slip.baselineDeltaMinor(), 0L), "This regular amount is already the approved baseline");
    db.update("""
        insert into payroll_baselines(id,owner_id,slip_id,job,frequency,regular_minor,pay_date,approved_at)
        values(?,?,?,?,?,?,?,?)
        """, UUID.randomUUID().toString(), owner(), id, slip.job(), slip.frequency(), slip.amounts().regularMinor(),
        slip.date(), Instant.now());
    db.update("update payroll_slips set revision=revision+1 where owner_id=? and id=?", owner(), id);
  }
  public Original original(String id) {
    return db.query("""
        select original_type,original_base64 from payroll_slips where owner_id=? and id=? and original_type is not null
        """, (r,i) -> new Original(r.getString(1), Base64.getDecoder().decode(r.getString(2))), owner(), id)
        .stream().findFirst().orElseThrow(PayrollService::missing);
  }
  @Transactional
  public void deleteOriginal(String id, Long version) {
    var slip = slip(id);
    revision(slip, version);
    if (!slip.hasOriginal()) return;
    db.update("update payroll_slips set original_type=null,original_base64=null,revision=revision+1 where owner_id=? and id=?", owner(), id);
  }

  /** Within the restore transaction, including references which have since become ineligible for matching. */
  public static void validateRestored(JdbcTemplate db) {
    require(db.queryForObject("""
        select count(*) from payroll_slips s join ledger_entries e on e.id=s.receipt_id
        left join ledger_accounts a on a.id=e.account_id where a.id is null or a.owner_id<>s.owner_id
        """, Integer.class) == 0, "Backup contains a payroll reference outside the owning account");
    db.query("select * from payroll_slips", r -> {
      amounts(r).validate();
      text(r.getString("job"), "Pay source");
      text(r.getString("reference"), "Slip reference");
      text(r.getString("layout"), "Layout");
      if (r.getString("original_type") != null) validateOriginal(r.getString("original_type"), r.getString("original_base64"));
    });
  }
}
