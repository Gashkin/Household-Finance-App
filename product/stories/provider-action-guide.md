# Guided provider actions (GBD-41)

In **Planning → Contracts & subscriptions**, open a term with review enabled and record a **Renew**, **Switch** or **Cancel** decision. Choose **Continue with provider**. Select the actual biller from your receipt or agreement; it may differ from the service name. Confirm that you checked the billing channel, then prepare the guidance.

The guide covers Netflix directly, Spotify directly, Google Play, Apple/App Store and PayPal automatic payments. **Another provider or billing partner** gives a manual route without inventing an external link. All links are fixed, official generic pages; no contract name, private identifier or financial details are appended. Links open in a new tab with no referrer. Guidance is dated so a changed provider journey is visible as a limitation.

Preparing or opening guidance does not submit a cancellation, renewal or switch. Complete and approve that action yourself with the correct provider. PayPal automatic-payment cancellation does not establish that a service contract was terminated. Review fees, notice periods and the effective date, and resolve an unclear provider result before repeating an action.

Return to **Log what I attempted** to record an actual request. If no request was made, leave the attempt history alone. Use **Record evidence received from provider** only after reviewing the provider's response, reference and effective date. This reuses the existing owner-recorded confirmation workflow; the app does not independently verify the evidence. Review linked recurring bills separately. Contract guidance never changes ledger transactions, balances or forecast schedules.

## Access and recovery

Only the contract owner with edit access can prepare guidance. The server checks the saved revision, latest unconfirmed term, enabled review, actionable decision, billing-channel allowlist and explicit acknowledgement. Stale or invalid requests cannot write contract history or financial records. Unknown fields and arbitrary redirect targets are rejected.

No provider credentials, new database tables, background tasks or outbound backend requests are introduced. A guide is temporary UI state; navigating away or reloading clears it. Repeated preparation and restart cannot replay an external action. Actual attempts and confirmations retain GBD-32 persistence and encrypted-backup recovery. Existing records and archive format remain unchanged.

## Provider feasibility checked 30 November 2026

The original API-only release requirement was an executor assumption. The owner's instruction to unblock led to this usable assisted journey. It is not an automated provider integration. No supported general consumer lifecycle API was established in the inspected sources; merchant/developer APIs do not establish control over household purchases from other companies. Unsupported automated writes are excluded from this delivery.

- [Netflix cancellation and billing-partner guidance](https://help.netflix.com/en/node/407)
- [Spotify cancellation, plan-manager and partner guidance](https://support.spotify.com/us/article/cancel-premium/)
- [Google Play subscription management](https://support.google.com/googleplay/answer/7018481)
- [Apple subscriptions and billing](https://support.apple.com/en-ie/billing), [cancellation](https://support.apple.com/en-ie/118428)
- [PayPal Ireland automatic payments](https://www.paypal.com/ie/cshelp/article/what-is-an-automatic-payment-and-how-do-i-update-or-cancel-one-help240)
- [Spotify profile reference: deprecated subscription level](https://developer.spotify.com/documentation/web-api/reference/get-current-users-profile)
- [PayPal merchant subscriptions](https://developer.paypal.com/subscriptions/about/)
- [Google Play developer access](https://developers.google.com/android-publisher/getting_started)
- [Apple Server API: purchases within the developer's app](https://developer.apple.com/documentation/appstoreserverapi)

Synthetic HTTP tests assert denied/stale/invalid/repeated requests and unchanged contract, ledger, audit and forecast state. Desktop/mobile tests inspect the allowlisted link without visiting or acting in a real provider account, then exercise attempted-action and confirmation recording. These tests do not prove a real provider accepted an action or that every regional/account-specific journey matches the guidance.
