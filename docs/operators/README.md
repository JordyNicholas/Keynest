# Operations and deployment

| Task | Guide |
| --- | --- |
| Try the app or run a development stack | [Local setup](local-setup.md) |
| Deploy an isolated test or production stack | [Manager deployment](deployment.md) |
| Check the selected HTTPS ingress response contracts | [Opt-in HTTPS ingress verification](https-ingress.md) |
| Run a private test deployment on Vercel, Render and Supabase, with the browser-session switch and walkthrough | [Private test deployment](test-deployment.md) |
| Re-test the wake-up sign-in, passphrase prompt and session-failure fixes on that deployment, and check the keyring stays off there | [Test deployment re-test checklist](test-deployment-retest.md) |
| Build and serve the Angular frontend | [Web deployment and API connectivity](web-deployment.md) |
| Back up, migrate, or restore PostgreSQL and the matching vault key | [Database migrations and recovery](database-migrations.md) |
| Configure the keyring and the Keynest state directory (on by default; off only on hosts without a persistent disk) | [Keyring and state directory](keyring.md) |
| Run more than one API instance on one database (keyring off) | [Running more than one instance](multi-instance.md) |
| Configure probes and investigate saturation or session issues | [Runtime operations](runtime.md) |
| Configure two-step sign-in, keep the clock right, or remove it for an owner who lost the authenticator and every recovery code | [Two-step sign-in](second-factor.md) |
| Set the passkey RP ID, move an installation that has passkeys, or roll back past passkeys | [Passkeys](passkeys.md) |
| Let owners save their AI provider keys, and know when those are deleted | [Saved AI provider keys](saved-ai-keys.md) |
| Add an AI model of your own, at home or on a rented server | [A model of your own](ai-own-server.md) |
| Let owners connect AI agents that read public password rules, and set the proxy for it | [Agent tools](agent-tools.md) |
| Let owners make run tokens for scripts and CI, and know when those end | [Run tokens](run-tokens.md) |
| Check that item details are sealed, restore an older database, or go back to a release before sealed item details | [Sealed item details](metadata-sealing.md) |
| Change how long deleted Vault items are kept, follow the purge job, or go back to a release before Recently deleted | [Recently deleted](recently-deleted.md) |
| Know what the bundled site rules list does, or update it | [Site rules list](site-rules.md) |
| Refuse common passwords under the length-and-blocklist preset | [Common passwords file](common-passwords.md) |
| Go back to the previous release after the browser companion build, and make backups it can restore | [Rolling back the browser companion build](companion-rollback.md) |
| Rehearse expiry reminders with the console adapter | [Expiry reminders](expiry-reminders.md) |
| Read or configure sanitized security event logging | [Security events](../security/events.md) |

[Vault backup and restore](../manager/backup-and-restore.md) explains the separate `.keynest` file workflow for moving items between compatible accounts or installations.

- [Account activation transition](account-activation.md): unreleased signup pause, retained-owner eligibility, upgrade and compatible rollback.

The unreleased [verified-email journey](../api/account-verification.md) requires complete installation [SMTP settings](verification-mail.md) for onboarding and enables queued delivery after readiness. Existing-owner access remains available without mail.
