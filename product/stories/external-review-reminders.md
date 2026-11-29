# Email reminders for contract reviews (GBD-40)

Open **Planning → Contracts & subscriptions → Email reminders**. Reminders start off.
Enter your email address, request a verification code, enter the eight-digit code from
the email, then explicitly select **Enable email reminders**. Verification alone does
not turn sending on. Verification codes expire after ten minutes and five guesses;
another code can be requested after ten minutes. Requesting another address disables
the previous consent and suppresses pending messages.

Only named users with current financial editing access can opt in. The service checks
their current permissions and visible contracts at enqueue and immediately before
each send. Losing editing access disables consent. A dismissal, snooze, completed
review, changed deadline or loss of visibility suppresses a pending send. Reading an
in-app review does not dismiss its external reminder. There is at most one provider
acceptance per user, contract, term and review timing. Reopening, toggling consent or
changing address does not reset that occurrence's delivery history. A materially
changed review target/cutoff is a new occurrence.

The email says a review is due and asks the recipient to open the app. It contains
no provider, plan, cost, balance, account/transaction identifier, contract name, direct
financial link or record-specific metadata. Sending discloses the destination address
and generic message to the configured mail provider. It never cancels a contract,
changes forecasts, calls a contract provider or initiates payments.

## Operator configuration

This release uses the Resend HTTPS email API. Provision a verified sending domain and
a sending-only key for that domain in your own Resend account. Set these two process
environment variables for the installed app under its operating Windows identity:

- `REMINDER_EMAIL_API_KEY`: the provider's sending credential.
- `REMINDER_EMAIL_FROM`: a verified plain sender address, for example `reviews@example.test`.

Use a real verified domain for operation; `.test` above is a synthetic example. Keep
the credential outside source control, workspace data and backups. Do not use an
administrator key or reuse banking credentials. Restart the app after configuration.
Do not change the configured sender while sends are retrying: provider replay requires
the same payload. No arbitrary endpoint, redirects or SMTP server are accepted.

Without configuration the UI explains the missing setup and no mail is sent. The app
must be running with internet access. Evaluation runs at startup and every minute;
it catches up on due reviews using the existing household time zone, normally
`Europe/Dublin`. Sleep or shutdown delays delivery; this is not an always-on hosted
notification service. Provider account limits and sender verification still apply.

## Retry and recovery

The database commits an outbox record and first-attempt time before IO. Each attempt
uses `review-reminder/<stable occurrence hash>` as its provider idempotency key.
The provider adapter accepts only generic reminder or verification inputs. A send
holds the app's existing write admission guard for its bounded five-second request,
so a completed opt-out cannot race with a later queued send. A message already accepted
by the provider cannot be recalled.

The service retries temporary failures with exponential delay, at most eight attempts
and only within twelve hours of the first reservation. Resend retains idempotency
keys for 24 hours: https://resend.com/changelog/idempotency-keys . A restart beyond
the local retry window, or a backwards clock, marks an outstanding send **unknown**
instead of risking another send after the provider forgets its key. Keep the operating
system clock synchronized. Terminal records are retained; do not delete/requeue them
to force another send.

The settings panel shows state totals for the signed-in user:

| State | Meaning |
| --- | --- |
| Ready / retry | Waiting for an eligible attempt |
| Accepted | Provider accepted the email; inbox delivery is not established |
| Failed | Provider rejected the message permanently |
| Unknown | Confirmation is unavailable and automatic retries have stopped |
| Suppressed | Consent, access or review eligibility no longer allowed sending |

Check provider configuration and its dashboard for failed/unknown messages; do not
claim a review reminder reached an inbox solely from an accepted API response. The
in-app review inbox remains authoritative. Verification-delivery uncertainty is shown
immediately and requires another explicit request after the cooldown.

Migration V6 adds preferences and delivery history. Encrypted archive version 9 includes
both, while versions 1–8 remain accepted. Recovery clears destination verification and
consent and suppresses all pending sends; the user must verify the address and opt in
again. Provider credentials are never included. Restoring a backup is not permission
to send email. Real provider commissioning remains an operator step; automated tests
use synthetic addresses and a fake transport, with no real mail or provider spend.

