# Security model

## Database roles

| Login | Used by | Rights |
|---|---|---|
| `ledgerflow` (owner) | migration step only (and the disposable lab) | everything |
| `ledgerflow_app` | the running application | listed grants only; no journal/entry insert, no balance update, no DDL, no temp tables |
| `ledgerflow_reader` | not enabled for login | selected read access |

The application refuses to start as a superuser or schema owner. `RuntimeRoleIT` connects with the real runtime login
and proves 28 forbidden statements are rejected, that `post_journal` refuses arbitrary account pairs, and (migration V4)
that a payment journal cannot commit unless the payment's status matches its postings. See
[database-invariants.md](database-invariants.md).

**What this does not protect against:** someone holding the runtime credential can still do what the application can:
fund or transfer sandbox money through `post_journal`, create users, read password hashes, forge outbox rows, and write
processor, settlement and discrepancy rows. The database owner can disable every protection.

## Application

- Opaque bearer tokens (SHA-256 stored), 30 minute expiry, immediate logout and suspension. BCrypt passwords.
- Role and ownership checks server side; other users' resources return 404.
- No cookies, CORS closed. The UI keeps the token in `sessionStorage`.
- Webhooks: HMAC-SHA256 over `timestamp.body`, 5 minute window, event-id deduplication, 4 KB limit. The callback
  destination is fixed to the application itself, so there is no user-supplied URL (no SSRF surface).
- Everything binds to 127.0.0.1. Plain HTTP: local use only.
- `/actuator/health` and `/actuator/prometheus` are unauthenticated.
- Secrets come from `.env` (ignored by Git).

## Gaps

No login rate limiting or lockout, no token cleanup, no TLS, no secret rotation. `.env.example` placeholders work as
passwords (`env.ps1` warns); Grafana falls back to a placeholder password if none is set.

## Supply chain

CI scans history for secrets (gitleaks), Java dependencies against OSV (`scripts/osv_check.py`) and npm (`npm audit`);
SpotBugs and ESLint run on every push; actions are pinned to commit SHAs. Three Spring Framework 6.2.19 advisories are
accepted in `scripts/osv_check.py` with reasons (no fixed 6.2 release; the affected features are unused). The container
image is not scanned. The container runs as a non-root user and holds no schema-owner password.
