# Test report (2026-12-06)

Commands: `cd backend; .\mvnw.cmd verify` and `cd frontend; npm test`. Docker must be running: each backend test class
shares one disposable PostgreSQL 16 and one Kafka 3.7 container started by Testcontainers. Tests connect as the real
restricted runtime role, never as the owner (the owner is used only for fixtures and deliberate corruption).

| Suite | Tests | What it proves |
|---|---|---|
| `LedgerFlowIT` | 8 | ledger consistency, full lifecycle with partial refunds, concurrent overspend, concurrent duplicates and refunds, decline/cancel/expiry release, access control and validation, database rejects tampering, verifier detects corruption |
| `PlatformIT` | 15 | all 10 LedgerProof scenarios (one test each), HMAC webhook rejection and dedup, redelivery and replay have no second effect, **real Kafka outage** (paused container), poison message to dead letter, read APIs and metrics |
| `RecoveryIT` | 7 | duplicate funding credits once, rollback leaves no journal and no outbox row, expired lease of a dead publisher recovered, declined settlement reported then cleared by refund, temporary vs terminal processor failure, each reconciliation detection, unpublished-event detection |
| `RuntimeRoleIT` | 31 | 28 forbidden statements refused by PostgreSQL for the runtime login, `post_journal` refuses arbitrary movements, **payment journals cannot commit without matching payment state** (added in this audit; failed before migration V4), the role is not privileged |
| Frontend (vitest) | 3 | money parsing and formatting |
| **Total** | **61 backend + 3 frontend** | 0 failures |

Static checks: `javac -Xlint:all` with warnings as errors; SpotBugs (`spotbugs:check`, effort max); ESLint with
`--max-warnings 0`; `tsc --noEmit`; `npm audit`; `scripts/osv_check.py` (Java advisories).

Outside the automated suite, done by hand and recorded in [RELEASE_READINESS.md](RELEASE_READINESS.md): a real crash and
restart under load (app force-killed mid-run: 0 unpublished, 1106/1106 consumed, 545/545 settled afterwards, no
duplicate processor records), UI walkthroughs, Grafana panels and load tests.

Gaps: no browser automation suite, no property-based tests, no mutation testing, tests run on Windows only so far, and
The GitHub Actions workflow passed on its first run (2026-12-07).
