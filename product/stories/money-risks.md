# Money risks (GBD-48)

Open **Overview → Money risks**. Each warning shows the relevant account, date and reason. Expand **Calculation and evidence** or **Why this needs review** to see the inputs. Use the source links to check the balance, match a payment or correct a schedule. Return to the inbox and choose **Refresh risks** after making changes.

The inbox covers your own accounts. Sharing an account never shares the owner's risk history. Readers can inspect their own risks. Editors can change settings, acknowledge or snooze warnings, reopen them and opt into email. An Admin role alone gives no financial access.

## What the numbers mean

The default window runs from today through 30 days ahead in Europe/Dublin. **Horizon and buffer** accepts 1–90 days ahead and a single €0–€1,000,000 threshold applied to each cash account individually. The default buffer is zero.

- Opening cash is booked cash less pending debits. The forecast reserves a matched pending debit once. Credit limits and unused overdrafts contribute nothing. Record and link actual payments in **Review & reconcile**. An unmatched bill or card payment may still be reserved until its evidence is linked.
- **Plan ahead** supplies dated commitments and expected income. It applies outgoings before income, excludes late unconfirmed pay and uncertain income, and treats transfers on each affected account separately. Separate manual plans and hypothetical comparisons are excluded.
- A continuous period below the buffer produces one warning until the account recovers. The gap measures the distance from the lowest projected cash to the chosen buffer. A positive balance below a buffer is distinct from negative cash.
- The first projection day includes past-due obligations, today and tomorrow. Card minimums due through today are checked before tomorrow's bills. For example, €50 in cash, a €40 statement and minimum due today and a €30 bill tomorrow give a €20 projected gap. Today's €40 minimum is covered.
- The statement reservation already includes the minimum. Confirmed linked payments reduce the outstanding amount once. On a shared due date, the check compares known minimums together against cash left after other outgoings. An unknown minimum stays unknown. A missed minimum can require review even with enough cash. When the card contributes to a cash warning, its explanation appears in that warning.
- An unreconciled balance, unresolved activity, missing or inconsistent statements, a statement over 45 days old and overdue income can make affordability unreliable. A broken commitment match or a statement that predates a corrected opening balance suspends the cash projection. Independently known overdue payments and evidence issues remain visible. Fix the match in **Plan ahead** or correct the opening date in **Money position** to resume the projection. The absence of a warning cannot prove every obligation was entered.

## Decisions and recovery

**Acknowledge** quiets the current version. **Snooze** hides it from Open until the chosen Dublin date, from tomorrow to 90 days ahead. Reopen either from **Acknowledged & snoozed**. Material changes can reopen an item early. Repeated checks of the same version preserve the decision. Once a successful calculation no longer finds the risk within the chosen window, it closes. **History** keeps event times, types, risk dates and decisions without saving historical account names or balances. A closed warning can recur.

Risk decisions never post transactions, edit budgets, move money or pay a lender. If a save is interrupted, reload the inbox before deciding again. A stale change returns HTTP 409. The app recalculates on access, on startup for saved inboxes and at Dublin midnight. The app must be running for background checks.

The current encrypted workspace backup includes inbox settings, versions and decision history in the existing ledger review records. Older archives without inbox records start with defaults. Restore into an empty workspace before editing settings. Recovery clears risk email consent and pending batches and resets destination verification. Verify again and explicitly opt in if desired. Keep the live database on a protected, encrypted device. See [workspace recovery](private-workspace.md).

## Optional email

Email starts off. Follow [the existing provider setup](external-review-reminders.md) for the sending-only credential and sender address. Under **Risk emails**, follow **Verify an email address** to **Contracts & subscriptions**. Enter the code, return to Money risks and choose **Enable risk emails** for the verified address. Contract reminders have independent consent. Requesting another code, even for the same address, or losing editing access switches off risk delivery. **Disable risk emails** works when the provider is unavailable. If the inbox fails to load, a signed-in editor can still use this control to revoke consent and cancel pending delivery without a working forecast.

The provider receives an email address, a generic prompt to open Money risks and an opaque delivery key. No account identifier, amount, institution, statement or debt details are sent. Checks run on startup and approximately once per minute while configured. New occurrences may share a single message. The queue records its reservation before sending and rechecks permissions, destination, consent and current open risks at dispatch. A temporarily incomplete forecast pauses a pending retry without extending its deadline. Temporary provider failures reuse the same key with exponential backoff, at most eight attempts within twelve hours. An interruption can delay or prevent delivery. Check the in-app inbox independently. Reopening an already notified version does not send it again.

## Local verification

With the existing development setup and synthetic data, run these commands from the repository root.

```sh
(cd backend && mvn -s ../.mvn/settings.xml -Dtest='MoneyRisk*Test,RiskEmailsTest,ReviewEmailsTest,HouseholdAccessTest' test)
(cd frontend && npm run build && npm run test:e2e -- e2e/money-risks.spec.ts)
```

The browser tests exercise the real workspace on desktop and mobile. Provider tests intercept outbound requests. They do not establish real email receipt or bank connectivity.
