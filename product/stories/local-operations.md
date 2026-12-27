# GBD-27 — Local health, backup and recovery

The original workspace custodian can open Settings → Backup & recovery to configure a daily encrypted backup, run one immediately, verify an archive, download an encrypted copy and export redacted diagnostics. Confirm the current workspace password for sensitive actions. The backup passphrase is separate and must be kept somewhere safe. There is no passphrase reset.

## Installed operation

The Windows launcher places operations state and scheduled archives under the private instance data directory. The passphrase is protected using Windows DPAPI for the current Windows user. Software running as that user can access it. Protect the Windows account and device. An unavailable DPAPI identity prevents backup creation and requires configuration again. Disable the schedule to remove the protected passphrase. Changing the custodian revision revokes the delegated schedule.

Daily scheduling runs only while the application is open. The next launch catches up a missed run. A powered-off computer cannot back up. Interactive startup remains the default because a privileged service would add another identity and access boundary. Keep an encrypted copy on an independent device and the passphrase separately. Copy using Save encrypted copy. Manual downloads and external copies are never pruned by the scheduler.

Retention defaults to 30 days and can be set to 1–365 days. Only previously registered, unchanged scheduled files are eligible for deletion after a new backup verifies. Changed or missing files are skipped safely. A failed backup leaves earlier copies in place. Interrupted publication can leave an unregistered encrypted file, which is never deleted automatically.

## Recovery

Verify a downloaded file or registered archive with its original passphrase. Verification authenticates and checks the current archive manifest. It does not prove a full relational restore. To recover, preserve the original instance and use a fresh empty workspace with its own owner password. Choose the encrypted file, supply its original passphrase, confirm recovery and unlock again. The fresh owner's password is retained. Other members are disabled until reviewed. Bank connection references and credentials are excluded and require separate authorization. Saved retained source records follow their existing lifecycle in the live workspace. Existing encrypted backups retain the records present when they were created until those copies are removed. Deleting a source in the app cannot erase independent copies.

Before an update, create and verify a backup and retain the previous package identity. The installer preserves the data directory and requires explicit backup confirmation before switching versions. A newer database schema blocks an older application from starting. Keep the data and recover using the matching release or a fresh workspace from a verified backup. Do not edit migration history or overwrite the live database. Failed startup and unclean shutdown details are available after restarting in the redacted support export. If the application cannot start, retain the instance directory and use the installer’s release identity and the last verified backup to recover on a fresh instance.

The support export contains only bounded event codes, timestamps, random correlation identifiers, startup state and release identity. It excludes financial records, passwords and account identifiers. The local operations audit retains the latest 200 events. Financial provenance and access audit retention remain governed by their existing rules. No telemetry or automatic update is enabled.
