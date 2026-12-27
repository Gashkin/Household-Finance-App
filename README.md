# Household-Finance-App

## Dated cash evidence → debt decision (current product slice)

First configure `WORKSPACE_PASSWORD` (16–256 characters) in the backend environment. This seeds the named `owner` account on its first sign-in. Then run the Java 21 / Spring Boot backend with `cd backend && mvn -s ../.mvn/settings.xml spring-boot:run`. In another terminal run
`cd frontend && npm ci && npm run dev`, then open http://localhost:5173.

The **Debt decision** workspace lets you save a dated household cash position (cash accounts, next 30 days'
commitments, source/status and protected reserve), then explicitly apply that position to the loan comparison.
Both the cash totals and loan calculation run in the backend. Saved snapshots remain in local H2 storage;
the comparison itself is not saved. See [the journey and API notes](product/dated-cash-position-journey.md).

**Security boundary:** one local household workspace with named users, combined roles, private accounts and explicit sharing. Use a private OS profile and encrypted disk: the live H2 database is not application-encrypted, and application permissions do not isolate people who can read its files. Loopback access only; remote or public deployment is unsupported. See [named access and recovery](product/stories/household-access.md) and [encrypted backup setup](product/stories/private-workspace.md).

Open **Overview → Money position** for the current position. Use the [workspace navigation guide](product/stories/module-navigation.md) to find other pages and see which roles can use them.

**Overview → Money risks** shows near-term cash shortfalls, missed card minimums and evidence that needs attention. [Calculations, snooze, email and recovery](product/stories/money-risks.md).

**Overview → Net worth** compares booked balances and dated external valuations. [Valuations, sharing and historical comparisons](product/stories/net-worth.md).

**Spending & purchases** gives named members a shared-only spending report, personal purchase plans, auditable shared requests, explicit actual-transaction matching and local preferences. [Setup, financial rules, permissions and recovery](product/stories/member-spending.md).

**Activity → Shared expenses** lets a payer propose a split, record member responses and match partial payments to reviewed ledger evidence. [Splits, settlements and recovery](product/stories/shared-expenses.md).

**Plan ahead** maintains recurring bills and expected income, reviews explicit payment matches and explains six-month household/account cash risk. Existing dated/manual plans remain available separately. [Schedules, payroll, CSV updates and recovery](product/stories/recurring-bills.md).

**Planning → Claims & reimbursements** tracks submitted expenses, partial approvals and the reviewed bank receipts that settle them. [Claims walkthrough](product/stories/reimbursements.md).

**Planning → Pay & pension** lets an editor review a payslip, match the bank deposit and save a dated Irish pension comparison to Financial plans. [Payslip setup and walkthrough](product/stories/pay-and-pension.md).

## OKF Knowledge Model

This repository uses an OKF-first knowledge model for contributor and agent context.

- Start here: `knowledge/okf/index.md`
- Day-to-day usage: `knowledge/okf/quickstart.md`
- Validation command: `.venv/Scripts/python.exe AnalysisScripts/validate_okf.py`

Rule of use:
- Use OKF concepts first, then consult legacy docs (`spec/`, `ops/`, `adr/`, `backlog/`) only when verification or gap resolution is needed.

## Importing saved account and commitment data

Use the authenticated **Planner** and **Migrater** workspaces for imports. The historical `AnalysisScripts/load_extracted_data.py` helper predates workspace sessions and cannot write to the protected backend; its unauthenticated requests now receive 401. Do not disable the workspace gate to run it.

## Portable debt decision reports

Use the Debt decision workspace to record cash evidence, compare repayment options, review the report and download its JSON record. See [GBD-7 local use, report contract and verification](product/stories/debt-report.md). This is a local-development application; see [security limitations](SECURITY.md) before entering real household data.

## Autonomous delivery coordination

See [claim, publish, recover and verify a story](delivery/README.md). Run `python -m delivery.demo` for a credential-free two-worker lifecycle demonstration. CI independently checks story identity/reviews and verifies that human-merged capabilities actually reach main.

## Review source evidence before updating cash

The Debt decision workspace can turn a short source excerpt into editable, cited cash/bill suggestions, then save and apply only explicitly reviewed facts. [Evidence intake setup, manual walkthrough and optional model configuration](product/stories/evidence-intake.md). Intake is locked until the local instance owner configures its access key; external model extraction is off by default.

## Private records and recovery

Unlock once to access financial workspaces; lock when finished. **Backup & recovery** downloads a passphrase-encrypted archive and restores it into an empty local workspace without overwriting existing records. [Configuration, restart/recovery walkthrough and limits](product/stories/private-workspace.md).

## Reviewed household money position

Open **Money position** to record account evidence, review manual/CSV activity, reconcile a closing statement, and reuse reconciled cash in the debt report. Pending payments, transfers, overdrafts and corrections stay explicit. [Workflow, import format, backup compatibility and banking boundary](product/stories/reviewed-money-position.md).


## GBD-10 sandbox connection

Read-only Enable Banking SANDBOX / Mock ASPSP connection is included in the same GBD-10 PR: [setup, consent, review and protection details](product/stories/enable-banking-sandbox.md). Synthetic protocol/browser evidence is distinct from an owner-run external sandbox smoke test. Live banking activation remains deferred and disabled; it is not part of local statement operation.

## Dated affordability

Open **Plan ahead** to save a dated cash plan, see bill/payday shortfalls and compare an unsaved purchase or income delay. Use reconciled cash-ledger evidence or an explicitly labelled manual estimate. Expected income stays separate from bank cash. [Financial rules, source staleness and operation](product/stories/dated-affordability.md). Encrypted backup payload v3 includes the plan and retains complete v1/v2 restore compatibility.

## Local Windows instance and statement updates

Use **Overview → Money position** to review statement files, pasted rows and supported sheets. [GBD-28 source formats, duplicate decisions, workbook undo and encrypted originals](product/stories/ledger-source-migration.md) includes a synthetic reconciliation exercise and the CSV fallback for Windows.

Open **Planning → Contracts & subscriptions** to track renewals, cancellation windows and discounted terms. [Contract reviews, provider confirmation and backup compatibility](product/stories/contract-reviews.md).

[GBD-30 installation, account boundary, AIB statement import, balance correction, backup, update and recovery guide](product/stories/local-finance-instance.md). The Windows release bundles the app and Java runtime, persists records outside the checkout, and preserves configuration across updates. It supports directly reviewed AIB current-account/card CSV exports and has live banking disabled.


## Read-only ChatGPT connection

GBD-33 adds an optional, disabled-by-default current-financial-period MCP connection with OAuth validation and one-use local approval for each read. See [setup and security](ops/mcp-connection.md) and [tool contract](product/stories/current-financial-month-mcp.md). The actual GBD-30 installation and owner ChatGPT acceptance remain required before claiming operational delivery.
