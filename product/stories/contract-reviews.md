# Contract and subscription reviews (GBD-32)

Open **Planning → Contracts & subscriptions**. Add the provider, plan and current term. Use a rolling term for an open-ended subscription. Clear **Review this term** for a record with no household action. New contracts are private. The record owner can share a record with household readers after confirming their password in Household access. Shared terms, assessments and notes are visible to readers. Linked bill and transaction identifiers remain visible only to the contract owner.

Record term end, notice deadline, promotion expiry, price-change date and next charge independently. Mark a verified date only when you can cite the source. The app suggests a review 30 calendar days before the earliest verified term end, notice, promotion or price-change cutoff. Enter an internal review date when you want an earlier review or when the cutoff is uncertain. A date for the next charge is billing evidence. Price changes within a term preserve earlier saved versions.

## Review and update a contract

- Open **Review inbox** or use the unread review link in the workspace header. Open the term directly from the alert. You can mark it read, snooze, dismiss or reopen it. Dismissing an alert keeps the review in the inbox with its disposition.
- Record your decision and any attempted provider action. For a renewal, switch or cancellation, record provider confirmation separately with its evidence and effective date. A renewal or switch creates a replacement term. A future outcome takes effect on its recorded date. Closed records can be reactivated with a new term.
- After recording Renew, Switch or Cancel, use **Continue with provider** for [official billing-channel guidance](provider-action-guide.md). Preparing a link does not send an action. Complete the provider journey yourself and return to record what actually happened; provider confirmation is owner-recorded evidence, not an automated verification.
- Link an existing recurring bill or supporting transaction when relevant. Once you have confirmed a change, open the linked bill in **Plan ahead**. Preview and apply the relevant effective-dated change there. The contract register does not write forecast charges, update schedules or contact the provider.

## Calendar and recovery

The server evaluates date-only reviews in `WORKSPACE_TIME_ZONE` (default `Europe/Dublin`). It evaluates at startup, on relevant changes and once a minute while running. After a stop or sleep it catches up on the current date. You can see alerts when you open the app. Optional email reminders are configured under **Email reminders**; see [external delivery setup and recovery](external-review-reminders.md).

Migration V5 adds contract and review alert records in place. Archive version 8 introduced those records; current archive version 9 also includes email preferences and delivery history. Current releases restore versions 1–8. **Export visible contracts** downloads the contracts your account can read. Use the encrypted workspace backup for recovery; restored email reminders require fresh verification and opt-in.

## Find likely subscriptions

The **Subscription candidates** panel looks at the last 14 months of booked, confirmed expenses in cash accounts you own. It groups similar merchant descriptions within each account and suggests a weekly or monthly pattern only after at least three charges with a repeated interval and amounts within a 30% spread. It excludes pending, void, unreviewed, transfer, adjustment and likely refund/reversal activity. Active recurring schedules and existing visible contract/subscription records are checked to reduce duplicates.

These are deterministic hints, not proof that a charge is a subscription. Merchant names can vary between statements, and irregular or annual charges are not detected. Review the dates and amounts, then choose **Review as subscription** to inspect a prefilled form. Saving is an explicit action; it creates only the subscription record. It does not create a bill or forecast, change ledger activity, make a decision or contact a provider. The panel recalculates from currently authorized ledger data when loaded.

Merchant deduplication compares contract name and provider separately as whole normalized
token sequences (for example Netflix matches Netflix.com, while Net does not match Netflix).
An explicitly linked different account does not suppress the candidate. Only uncancelled
recurring expense schedules effective and started by today, with no past end date, cover
current candidates. Future, ended and one-off schedules do not hide historical suggestions.
Leaving a candidate form or saving it clears its prefill before manual creation.
