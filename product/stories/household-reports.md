# Household reports

Open **Overview → Reports**. Pick **My records** or **Shared accounts**, then select a calendar month, custom dates of up to 35 days, or an exact saved budget or pay period. Choose **Run report**. Select **View activity** in a category row to inspect the transactions in that category. Filter the source table to see confirmed, pending or provisional rows.

| Measure | Basis |
| --- | --- |
| Reviewed income and net spending | Confirmed booked ledger activity only. Transfers, card settlements and reconciliation adjustments are outside both flows. Refunds or reversals change the original flow on their recorded dates. |
| Group and subcategory spending | Owned ledger category hierarchy. Split purchases and explicitly allocated refunds contribute their category amounts. Unsplit refunds use the reviewed original category when available. Unallocated contributions stay visible. |
| Budget variance | Original allocation less categorised actuals. Remaining is revised allocation plus rollover less categorised actuals. An exact owned saved period is required. |
| Booked balances | Ledger opening and booked activity through the actuals cutoff. Debt liabilities use negative ledger signs. Pending debits appear separately. |
| Recurring payments | Saved occurrence evidence. Due dates and matched payment dates are distinct. A matched occurrence does not add another expense. |
| Savings reservations | Current owned goal evidence only. Reservations earmark existing cash and are not extra assets. |

Actuals stop at today in Europe/Dublin. A future selection has no actuals. Allocations and commitments retain the full selected dates. Budget variance has no value when there is no evidence for actuals. Where evidence is incomplete, observed figures cover the records held by the app. A statement that was never added cannot be inferred. The previous window has the same number of observable calendar days. Changes only appear when the same account set has matching-revision reconciliations through both windows and unresolved activity, including transfers waiting for a counterpart, is absent. Payroll breakdown and net worth are unavailable.

**Downloads** contain the complete bounded scope shown in the preview. The readable text file includes calculations and coverage notes. CSV downloads include Accounts, Activity, Budgets and Recurring payments. My records also offers Allocations CSV, which joins to Activity CSV by `activity_id`. Activity CSV keeps one line per source and uses `Split` as its category for an allocated charge or credit. A metadata header and record precede the dataset header and rows, separated by a blank line. Amounts with a `_minor` suffix are integer EUR cents. Text that could begin a spreadsheet formula is escaped. Source transactions are exported for the full selected period and scope even when the preview table is locally filtered. If the selected dates contain more than 2,500 activity rows, choose a shorter range. Older transactions outside the selected dates do not count toward that limit. If evidence changes, run the report again before downloading. Report creation and export do not change financial records.

Shared-account reports omit transaction identities, narratives, sources, categorisation and relationship fields. Only expressly shared accounts contribute. Budgets, recurring commitments and savings reservations are owner-scoped. The debt decision export and encrypted workspace backup are separate features.
