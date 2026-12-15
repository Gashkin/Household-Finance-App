# GBD-28 · Bring a statement or workbook into Money position

Use **Overview → Money position** with an editor account that owns the destination. Work with synthetic records until installation security and permission for real data are established. Nothing here contacts a bank, document converter or AI service. A supported CSV export is enough.

## Rehearse a migration

1. Create a test cash account with €100 at the start of 1 January 2026. **Correct opening balance and date** is available before use, subject to the existing reconciliation, publication, sharing and bank-link safeguards. **Rename this account** changes the label with a reason and keeps the account ID and history. Reload and verify the current revision before reconciling.
2. Open **Preview and review CSV activity**. Paste the following synthetic EUR statement. Enter a source label safe for shared readers, such as “January test”. Filenames stay in owner-only import history. Editing file text turns it into a new pasted source.

~~~csv
Posted Account,Posted Transactions Date,Description,Debit Amount,Credit Amount,Balance,Transaction Type
sample-0001,01/01/26,Test groceries,12.34,,87.66,Debit
sample-0001,02/01/26,Test refund,,2.00,89.66,Credit
~~~

3. Check the destination, masked posted account, row dates and signed EUR. Confirm the mapping only when they agree. The first accepted import binds that posted identifier to this account for this owner. An inconsistent binding or mixed posted accounts stop the import. Files without a posted account rely on your explicit destination choice.
4. Review the dry run. The net includes valid source rows before edits, including repeats and pending activity. Fix invalid rows in the source. Conflicts, protected rows and duplicates cannot be inserted. Investigate similar payments against the existing evidence before deliberately including any separate payment. Confirm replacements of pending entries. Approve only the reviewed selection. An invalid or stale selection writes nothing.
5. Check the booked balance against the dated closing statement. For the sample, select 2 January 2026 and €89.66. The difference should be zero. Confirm reconciliation separately. Multiple rows on the latest date, invalid rows or missing balances make a closing suggestion unsafe. Verify any suggested balance against the actual statement, especially after partial selection. Resolve discrepancies through sourced corrections or an explicit dated reconciliation adjustment. Pending activity stays out of the booked balance.
6. Re-preview the same bytes. Previously saved rows are excluded even if the filename changed. For a partially approved file, review the remaining rows. After a lost response, reload **Import history and originals** before retrying. Previews last ten minutes in memory and disappear at restart. Repeating an unchanged approval within its window returns the original result. Protected or stale writes require a fresh review.

## Supported sources

CSV and text use UTF-8, optional BOM, comma, semicolon or tab delimiters and standard doubled quotes. Keep the header order and spelling. Use up to 500 nonblank rows and 100,000 characters, with a 300,000-byte file picker limit. Blank lines and embedded quoted line breaks count towards physical row positions. A broken quote or unsupported header invalidates the file. A bad date, amount or field count can be isolated when the row boundaries are clear. A file with no usable rows is rejected.

| Profile | Header or mapping |
| --- | --- |
| AIB current account | Seven headers shown above. Day-first d/M/yy or d/M/yyyy, or ISO. Two-digit years start at 2000. One positive debit or credit, opposite column empty, optional balance. |
| AIB debit/credit | `Posted Date,Description,Debit Amount,Credit Amount,Balance` with optional trailing `Transaction Type` |
| AIB amount and direction | `Posted Date,Description,Amount,Transaction Type,Balance` with explicit debit/payment/withdrawal/paid out or credit/deposit/paid in |
| AIB grouped export | `Posted;Account;Posted;Transactions;Date;Description;Debit;Amount;Credit;Amount;Balance;Transaction;Type`. Values in columns 2, 5, 6, 8, 10, 11 and 13. |
| Ledger interchange | `reference,date,description,amount,status,kind` with BOOKED or PENDING and ACTIVITY or TRANSFER |
| Spreadsheet export or paste | `reference,date,description,amount` with BOOKED and ACTIVITY defaults |
| XLSX v1 | Choose a sheet number, header row and four distinct 1-based column positions for reference, date, description and signed EUR. Confirm the sheet and mapped headings in preview. |

For interchange, paste and sheet mappings, use stable text references, ISO dates, descriptions and nonzero signed amounts with at most two decimal places. XLSX also accepts whole-day date cells and underlying numeric amounts. Formulas, rounded display values that hide fractional cents and unsupported layouts do not authorise a load. Use a simple workbook up to 512 KiB. Existing OOXML safety checks apply. No tab names are inferred. The packaged Windows launcher disables XLSX parsing. Export those four columns to CSV or paste them with their header. PDFs are unsupported.

## Duplicate decisions and undo

A stable reference is unique within the selected account. A new booked version of a pending entry requires review. Different booked facts for the same reference need a separate correction. AIB exports without transaction IDs use file-specific row references. Equal date and amount or matching descriptions on the same day are review clues across files. The app cannot prove whether two similar transactions were separate. The check uses both the original source facts and the current saved payment, including after date corrections. After editing AIB rows, choose **Check edited activity**. Review any unchecked matches before choosing **Include as a separate payment**. Approval repeats the check against saved activity and the final selection.

The receipt records SHA-256, destination, source label, profile, sheet and mapping where applicable, batch ID, original date and description, normalised and approved facts and entry IDs. A repeated physical row on the same sheet is excluded even after remapping. The sheet number distinguishes different sheets. A workbook load adds new booked rows only. To reverse it within ten minutes, open the batch in **Import history and originals**, give a reason and choose **Undo workbook load**. This removes only its unchanged inserts, keeps the audit and receipt, and permits a deliberate new preview. A later account edit, reconciliation, classification, purchase match or other dependent link can block reversal. Use the normal correction process after that point. CSV and paste approvals use the normal correction process from the outset.

## Retention and recovery

By default, the database holds approved evidence and audit history. Skipped row contents and complete originals are discarded after the review window. Optional retention at approval covers **all source bytes**, including skipped rows and every sheet. Use a separate 16–256 character passphrase. The backend encrypts the original with the authenticated workspace envelope and stores no decryption key. Store the passphrase separately. Shared readers cannot open private receipts or originals. The account activity label is shared when the account is shared. The live H2 database still relies on device protection for normal ledger facts.

Unpinned originals expire after 30 days. Access is refused at expiry and scheduled cleanup removes expired copies while running. Pinning suspends expiry. Unpinning starts a new 30-day period. Downloads verify the original digest and leave an unencrypted local file. Retention, successful access, pin changes, expiry and deletion appear in account audit history. Each retained copy records the number and most recent time of encrypted backup inclusion. The workspace reserves space for backup timestamps and counters, expiry audits and recovery records. If approval exceeds capacity, retry with a smaller selection or without retaining the file.

In **Backup & recovery**, export with a separate workspace passphrase. Restore only into an empty installation. Compare the same account, dated closing balance, reconciliation and receipts after restart. An encrypted original still needs its own passphrase after recovery. Deleting it leaves reviewed facts, earlier backups and any downloaded copies intact. Protect and dispose of those separately.

## Verification

Run the repository backend verification and frontend build and browser tests described in the root README. Focused coverage lives in LedgerJourneyTest, SourceMigrationTest, ImportRecoveryTest and the source-migration Playwright journey. Recovery uses file-backed installations and application operations. These tests use synthetic data.
