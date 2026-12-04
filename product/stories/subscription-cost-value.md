# Subscription cost and value (GBD-42)

Open Planning → Contracts & subscriptions → a subscription → Cost & value.
Select a spend period, recalculate to load booked confirmed activity from accounts you own,
filter by account/description and explicitly select charges and refunds. A selected subset
is not complete history. Empty or inaccessible evidence produces unavailable actuals;
a genuine selected debit/refund net of zero remains zero. Ledger amounts are EUR.
Reported uses cover exactly the spend dates shown; the result is recorded spend per
reported use, not inferred usage or a complete economic cost. Zero uses is undefined.

The separate future horizon counts occurrences from the recorded next-charge anchor.
Month-end schedules retain the original day (31 January → 28/29 February → 31 March).
Annual run-rate uses weekly ×52, monthly ×12, quarterly ×4, yearly ×1. One-off prices
have no recurring run-rate. Prices need effective dates; trials and promotion boundaries
must have known coverage. Missing prices/anchors and mixed currencies stay unavailable.
Known fixed-term expiry without replacement coverage also makes a later forecast unavailable.
Price revision recording dates are not price-effective dates. No FX conversion occurs.
Promotional expiry is treated as the last discounted day. An explicitly recorded gap or
overlap with the standard-price start date is unavailable during the conflicting interval.

Keep, downgrade and cancel forecasts use owner assumptions. Enter an effective date,
alternative price/frequency and an assumed one-time exit/change fee. Blank means unknown;
zero explicitly assumes no fee. Alternative billing starts on the change date; fees are
charged once then. A known missed notice deadline blocks claimed savings for that date.
Savings can be negative. They remain estimates until provider confirmation and actual
charges substantiate them. The app never contacts a provider from this panel.

Save analysis inputs to retain period/evidence/usage/assumptions. Explicitly choose the
existing lifecycle decision to record a reviewed comparison: Renew for a same-provider
plan change, Switch for a provider change, Cancel for intent. This does not log an attempt
or confirmation. GBD-41's Continue with provider journey remains the next step.
Decision evidence copies the choice, horizon, estimated cost and assumptions to the
contract's lifecycle history, which follows the contract's sharing setting. Private charge
IDs, actuals, usage counts and usage notes are never included in that shared evidence.
Each compared decision also retains immutable structured dates, alternative price/frequency,
fee and a reference-free copy of the contract price basis. This works without first saving
analysis inputs, survives later analysis edits and encrypted recovery, and is visible under
Reviewed comparison assumptions in decision history. It never includes private charge IDs
or dated usage counts, and is historical evidence rather than a current-cost claim.

Selected activity and usage inputs are owner-private, including on shared contracts and
JSON exports. Shared readers see term-based annual estimates and price history only.
An analysis export recalculates saved inputs; it does not export unsaved form changes.
It includes selected charge evidence only, excluding unrelated eligible activity.
Every decision binds to current contract revision, actor, date, selected ledger contents
and input fingerprint. Changes require recalculation. Saves use the contract CAS, so a
simultaneous or repeated write cannot silently overwrite a newer revision.

Inputs live as optional metadata in the existing contract JSON. All lifecycle paths preserve
them. Encrypted archive version 9 remains unchanged; versions 1–9 remain supported.
Missing analysis fields load as null. Restore validates input bounds and ownership of
existing references. Deleted evidence is retained as unavailable; totals/tokens are not
stored or replayed. A dated comparison must be moved to a current horizon before a new
decision. Development and verification use synthetic records only.

Canonical story and approved Implementation Plan v2 with separate Product Owner exchange:
https://www.notion.so/423d3419fef0815a9e23d46617c91f0b
