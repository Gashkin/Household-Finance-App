# Variable bill estimates (GBD-47)

In **Planning → Plan ahead → Upcoming**, review a recurring **estimated expense**.
Select explicitly matched complete comparable bill payments, confirm they are full
payments, and preview. Accept or edit the suggested amount for this occurrence, or
dismiss it. A decision reason is required. Acceptance retains the due-date override.
Existing manual amounts remain until explicit acceptance.

The Java backend calculates the median of 3–12 selected payments from the previous
year. Even medians round half-up to a cent. The panel shows sample dates, selected
range, method, exclusions and selected periods versus scheduled periods.
This is **not statement coverage**, a seasonal model or a tariff prediction.
Missing/skipped periods never count as zero. Large ranges/outliers are flagged and
retained. Selection is the owner's assertion that bills are complete; partial
payments and unlinked credits cannot be inferred.

Only the target's effective rule regime is comparable. Changed terms/cadence reset
that window. Pending, changed, void or missing matches are excluded, as are payments
with linked refunds/reversals. Use a manual amount for those cases. The latest
selected nominal period must be within max(90 days, three cadence intervals), with
intervals of 7, 14 or 31 days. More distant target dates carry a warning. Acceptance
requires an unmatched, unskipped occurrence from today through twelve months ahead.

Suggestions do not create schedules, contracts or ledger entries. Server fingerprints
cover source revisions, evidence, selection, date and decision history. Stale input
is rejected. The workspace's authenticated write lock serialises HTTP mutations;
source account locks protect the decision transaction. Amount override, decision
snapshot and audit commit together. Exact operation-ID retries recover completed
decisions; changed payloads cannot reuse an ID. If the response is lost, use
**Recover estimate decision** before making another decision.

Decision history retains the suggestion, chosen amount, prior amount, date, samples,
limits and reason. Once an actual is matched, the backend shows actual minus each
particular accepted decision. A later manual edit may supersede an older decision;
history does not claim that every saved decision remained operative.

Decisions use owner-scoped LEDGER_REVIEW_RECORDS (BILL_ESTIMATES), already included
in encrypted recovery. No new archive format or external inference is needed.
Recovery validates payloads before insertion. Source access is rechecked on every
read/save. Up to 100 decisions are retained per owner, after which the app requires
retaining the plan rather than silently deleting history.

API under /api/forecast/commitments:

- GET /estimates?id=<occurrence>: evidence and history.
- POST /estimates/preview: occurrence ID, selected complete occurrence IDs and
  explicit full-payment confirmation.
- POST /estimates/decision: preview fingerprint/revision, operation UUID, action,
  chosen amount (accept only), reason and the exact reviewed selection.

All development and verification data are synthetic. Human PR integration is required.
