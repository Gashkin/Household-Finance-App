# Pay & pension

Sign in with an Editor role and open **Planning → Pay & pension**. Each editor sees their own pay evidence. Use the existing local installation or the development commands in the [README](../../README.md).

## Review a payslip

1. Enter a manual slip or select a local PDF, PNG or JPEG up to 1 MiB. The reader examines page one. Use the original to review any other pages. Unreadable or ambiguous lines can be entered manually. A layout name remembers field labels you choose for later slips.
2. Enter the job, pay frequency, pay date and slip reference. Keep an off-cycle bonus separate from a regular run even when the pay dates coincide. Enter period values in euro. Blank means unknown. Enter zero only when the evidence supports it. Regular gross is cash pay before deductions, excluding bonus, reimbursements and noncash benefits. Other deductions include payroll taxes and exclude the separately entered employee pension. A payroll tax refund can make other deductions negative. The arithmetic difference compares reported net against regular gross + bonus + reimbursement − other deductions − employee pension.
3. Choose an eligible deposit in your cash account to compare received pay with the slip. A difference stays visible. The match points to an existing bank entry. Refresh to see later changes. If a receipt changes while you edit, review its current date, description and amount before confirming the link. Saving payroll evidence cannot post cash to the ledger.
4. Save the reviewed slip. Approve a regular pay baseline explicitly when its gross should become the comparison point for the same job and pay frequency. Employee and employer contributions describe movements into a pension. Valuation needs separate evidence.

## Offline document readers

PDF text uses Poppler. Image and scanned-page extraction use Tesseract with English language data. Make the native command-line tools available on the backend process's PATH. On Windows, install trusted Windows builds of Poppler and Tesseract, add their executable directories to the environment for the account running the Finance App, and restart the backend. On Debian/Ubuntu the packages are `poppler-utils`, `tesseract-ocr` and `tesseract-ocr-eng`. Check availability on the pay page. Manual entry remains available without the readers. The app does not download tools, language data or remote AI models when reading a payslip.

Original retention is off by default. To preserve a source of up to 160 KiB, opt in when saving the slip. You can later download or remove that copy. Removing it keeps the reviewed figures and clears the active workspace's copy. Backups made before deletion may still contain it. Workspaces and temporary files depend on the host's storage protections. The recovery custodian controls encrypted workspace backups, including retained originals.

## Compare a pension contribution

Select a reviewed slip and enter a dated 2026 Irish employee pension scenario. Use annual earnings from the relevant employment, prior eligible employee contributions for that year, an additional contribution, the applicable income-tax rate assumption and the evidence source. Mark whether the inputs are confirmed or estimated. The result shows the cost before relief and the estimated cost if relief is realised. The estimate applies one marginal rate within the age and earnings limits. Mixed rate bands, available tax liability and actual payroll timing may change realised relief.

Save the comparison to **Financial plans** to keep a proposal with its source figures, dates, assumptions and alternatives. A later payslip correction leaves that saved evidence intact. Saving the proposal does not claim relief, change regular pay, move money or change the cash forecast.

Revenue published both [the pension relief overview](https://www.revenue.ie/en/jobs-and-pensions/pension/relief/index.aspx) and [the age and earnings limits](https://www.revenue.ie/en/jobs-and-pensions/pension/relief/tax-relief-limits.aspx) on 15 October 2026.
