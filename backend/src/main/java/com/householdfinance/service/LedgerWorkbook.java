package com.householdfinance.service;

import com.householdfinance.ledger.LedgerCsv;
import com.householdfinance.ledger.LedgerService;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Mapping v1 uses one explicitly chosen sheet and four distinct 1-based columns. */
@Component
public class LedgerWorkbook {
  public record Mapping(int version, int sheet, int header, int reference, int date, int description, int amount) {}
  public record Layout(String name, List<String> headers) {}
  public record Result(Layout layout, LedgerCsv.ParsedStatement statement) {}
  private static final class InvalidSheet extends IllegalArgumentException {
    InvalidSheet(String message) { super(message); }
  }
  private final boolean enabled;
  public LedgerWorkbook(@Value("${workbook.import.enabled:true}") boolean enabled) {
    this.enabled = enabled;
  }

  public void requireEnabled() {
    if (!enabled) throw new InvalidSheet(
        "Workbook imports are disabled. Export the selected sheet to reference,date,description,amount CSV.");
  }

  public byte[] decode(String data) {
    requireEnabled();
    if (data != null && data.length() <= 700_000) {
      try {
        byte[] bytes = Base64.getDecoder().decode(data);
        if (bytes.length <= 512 * 1024) return bytes;
      } catch (IllegalArgumentException ignored) {}
    }
    throw new InvalidSheet("Select an XLSX file of at most 512 KiB");
  }

  public Result parse(byte[] bytes, Mapping m) {
    requireEnabled();
    if (m == null || m.version != 1 || m.sheet < 1 || m.header < 1 || m.header > 10000)
      throw new InvalidSheet("Choose a sheet and header row with mapping version 1");
    var columns = List.of(m.reference, m.date, m.description, m.amount);
    if (new HashSet<>(columns).size() != 4 || columns.stream().anyMatch(c -> c < 1 || c > 256))
      throw new InvalidSheet("Choose four different column numbers from 1 to 256");
    try (var book = WorkbookSafety.open(bytes)) {
      if (!(book instanceof XSSFWorkbook) || m.sheet > book.getNumberOfSheets())
        throw new InvalidSheet("Check the XLSX sheet number");
      Sheet sheet = book.getSheetAt(m.sheet-1);
      Row header = sheet.getRow(m.header-1);
      if (header == null) throw new InvalidSheet("Select the row containing column headings");
      var headers = columns.stream().map(c -> text(header.getCell(c-1))).toList();
      if (headers.stream().anyMatch(h -> h.isBlank() || h.length() > 160))
        throw new InvalidSheet("Each mapped column needs a short text heading");
      var records = new ArrayList<LedgerCsv.SourceRow>();
      var errors = new ArrayList<LedgerCsv.Issue>();
      for (Row row : sheet) {
        if (row.getRowNum() < m.header) continue;
        if (columns.stream().map(c -> row.getCell(c-1))
            .allMatch(c -> c == null || c.getCellType() == CellType.BLANK)) continue;
        if (records.size() + errors.size() >= 500)
          throw new InvalidSheet("Split the sheet into groups of at most 500 records");
        int line = row.getRowNum()+1;
        try {
          String reference = text(row.getCell(m.reference-1));
          String description = text(row.getCell(m.description-1));
          Cell dateCell = row.getCell(m.date-1);
          LocalDate date;
          String originalDate;
          if (dateCell instanceof XSSFCell x && x.getCellType() == CellType.NUMERIC
              && DateUtil.isCellDateFormatted(x)) {
            originalDate = x.getRawValue();
            new BigDecimal(originalDate).intValueExact();
            date = x.getLocalDateTimeCellValue().toLocalDate();
          } else {
            originalDate = text(dateCell);
            date = LocalDate.parse(originalDate.strip());
          }
          Cell amountCell = row.getCell(m.amount-1);
          String amount = amountCell instanceof XSSFCell x && x.getCellType() == CellType.NUMERIC
              && !DateUtil.isCellDateFormatted(x) ? x.getRawValue() : text(amountCell).strip();
          var fact = new LedgerService.Row(reference, date, description, amount, "BOOKED", "ACTIVITY");
          records.add(new LedgerCsv.SourceRow(line, originalDate, description, null, fact));
        } catch (RuntimeException e) {
          errors.add(new LedgerCsv.Issue(line, "Use literal text references and descriptions, dates and signed EUR. No formulas."));
        }
      }
      return new Result(new Layout(sheet.getSheetName(), headers),
          new LedgerCsv.ParsedStatement("XLSX", "XLSX_V1", LedgerCsv.digest(bytes), null, null,
              records, errors, null, null, false));
    } catch (InvalidSheet e) {
      throw e;
    } catch (Exception e) {
      throw new InvalidSheet("Unsupported XLSX. Use a simple sheet or CSV export.");
    }
  }

  private static String text(Cell cell) {
    if (cell == null || cell.getCellType() != CellType.STRING)
      throw new InvalidSheet("Mapped text must be literal, without formulas");
    return cell.getStringCellValue();
  }
}
