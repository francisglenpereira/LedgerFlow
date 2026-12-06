# Release readiness (2026-12-06)

Audit of branch `feature/ledgerflow-complete-platform` after commit `3defef7`. Everything below was run in this audit
unless it says otherwise. Not pushed; GitHub Actions has **never run**.

## Verified features

| Area | Evidence |
|---|---|
| Double-entry ledger, payments, refunds, transfers, idempotency | 8 core + 7 recovery integration tests |
| Outbox, Kafka, consumer dedup, DLQ, webhooks, reconciliation, 10 LedgerProof scenarios | 15 platform tests; all 10 scenarios also run from the UI (10 PASS) |
| Runtime database role | 31 tests, connecting as the real `ledgerflow_app` login |
| React UI against the real API | Clicked through as customer, merchant, operations, auditor and admin (below) |
| Containerized start | `docker compose --profile app up` built the image; health UP, UI served, 108 JSON log lines |

## Tests and environments

| Check | Result | Environment |
|---|---|---|
| Backend `./mvnw verify` | **61 passed**, 0 failed | JDK 21, Testcontainers PostgreSQL 16 + Kafka 3.7 |
| Frontend `npm test` | **3 passed** (money parsing) | Node 24, vitest |
| `javac -Xlint:all -Werror` | clean | in the build |
| SpotBugs (effort max, threshold medium) | 0 bugs after fixing 6 | `spotbugs:check` |
| ESLint + TypeScript | 0 errors, 0 warnings | `npm run lint`, `tsc --noEmit` |
| `npm audit` | 0 vulnerabilities | |
| Java dependencies vs OSV | 0 open advisories (3 accepted, see below) | `scripts/osv_check.py`, 101 dependencies |
| Secret scan | no leaks, 5 commits | gitleaks 8.30.1 plus a regex scan of all history |
| Workflow lint | clean | actionlint 1.7.12 |

Windows 11 only. Linux and macOS were not run locally; CI targets `ubuntu-latest` but has not run.

## Security findings

1. **Fixed: the runtime role could post a payment journal without the matching payment state.** `post_journal` checked
   the payment status, but the consistency trigger fired only when a payment row was written. A compromised application
   could therefore commit a `CAPTURE` (moving held money to a merchant) while the payment stayed `AUTHORIZED`, or post
   `CAPTURE` and `RELEASE` for one payment. A failing test proved it; migration `V4` adds a deferred trigger on the
   journal. Every journal stayed balanced; what could diverge was payment state versus postings, which the
   verifier's `payment_postings_match_state` check would flag after the fact.
2. **Fixed: 11 vulnerable Java packages** (Tomcat, Jackson, PostgreSQL driver, OpenTelemetry, Log4j, lz4, snappy)
   upgraded; tests re-run.
3. **Accepted: 3 Spring Framework 6.2.19 advisories** (SSE with view fragments, XsltView, escaped binding errors). No
   Spring 6.2 release fixes them; the application uses none of those features (JSON API and static files). Moving to
   Spring Boot 4 is the real fix and is not done.
4. **No secrets in tracked files or history.** `.env` is ignored and was never committed; `.env.example` holds
   placeholders. `scripts/env.ps1` now warns when a placeholder password is still in use.
5. **Commit metadata is public on push.** All 5 commits carry the author's real name and a personal email address.
   Decide before pushing whether to use a GitHub `noreply` address; changing it rewrites history and was not done.
6. The container runs as a non-root user, receives no schema-owner password, and publishes only on `127.0.0.1`.

Still true (see [security.md](security.md)): the runtime role can still fund or transfer sandbox money and write outbox
rows, there is no login rate limiting, no TLS, and no secret rotation.

## CI status

`.github/workflows/ci.yml`: secret scan, backend (tests, SpotBugs, OSV), frontend (lint, tests, build, audit), and an
image job that builds and starts the stack with throwaway passwords. Actions are pinned to commit SHAs;
`.github/dependabot.yml` keeps them current. **Not run on GitHub.** Each step was run locally except the `image` job,
whose steps were run by hand against a separate compose project.

## Performance (fresh, 2026-12-06)

Same method as the earlier baseline: lab mode, disposable in-memory database, 10 virtual users, 60 s, create +
authorize + capture, everything on one laptop (Ryzen 7 7840HS, 15.3 GB, k6 in Docker).

| Run | Lifecycles/s | Requests/s | p50 | p95 | p99 | Failed |
|---|---|---|---|---|---|---|
| Earlier baseline (previous session) | 96.8 | 290.8 | 22 ms | 86 ms | 143 ms | 0 |
| Previous commit `3defef7`, re-run today | 96.6 | 290.2 | 22.0 | 86.6 | 151.9 | 0 |
| Current code before the index fix | 87.0 | 261.5 | 22.9 | 95.6 | 220.8 | 0 |
| Current code before the index fix, JSON logs | 84.9 | 255.2 | 23.6 | 97.8 | 229.5 | 0 |
| **Current code, run 1** | 67.6 | 203.2 | 21.5 | 83.5 | 130.9 | **11 of 18,532** |
| **Current code, run 2** | 93.6 | 281.2 | 23.5 | 89.1 | 141.9 | 0 |
| **Current code, run 3** | 98.3 | 295.5 | 21.8 | 84.5 | 128.7 | 0 |

- The new journal trigger made the first version about 10% slower; `V4` now also indexes `journal(business_ref)` and
  `refund(payment_id)`, which restored the earlier figures.
- **Run 1 had 11 failed requests (0.05%) and one 30 s stall, and the cause was not found.** The app logged no errors;
  runs 2 and 3 and the baseline had none. Treat it as an open question, not noise.
- Settlement drains at about 42/s (41.6 to 42.7) and is the slowest stage: 60 to 90 s after the load ended, all
  captured payments were settled, with 0 unpublished events and 0 dead letters.
- Resources: whole-machine CPU 74 to 87% on average and 98 to 100% at peak (the laptop was saturated), the application
  14 to 18% of that (about 35% peak, heap at most 75 MB), PostgreSQL container up to about 270 to 330% of a core and
  310 to 340 MiB, Kafka container up to about 160 to 390% of a core and 385 to 450 MiB. Peaks are from 4 s samples.
- JSON logging cost about 2% of throughput in one pair of runs; that is within run-to-run variation here.
- Not measured: disk-backed PostgreSQL, a separate load generator, durations over 60 s.

## UI checks

Done against real backends (disposable databases): login, role-gated navigation; customer dashboard, wallet balances,
transfer, create and authorize payment, history; merchant dashboard, capture, partial refund, over-limit refund
rejected, full refund; operations: dashboard, journal, events and outbox, processor, timeline, reconciliation run,
acknowledging a planted discrepancy, integrity verification; auditor sees no write buttons; all 10 LedgerProof
experiments from the UI; evidence JSON and Markdown downloads (both produced, content read); Grafana: 7 of 8 panels
had data, and the 8th (retries/dead letters) showed "No data" until a failure happens, now fixed with `or vector(0)`.
Server-side permission probes: 11 of 11 returned the expected 401/403/404.

**Not done:** the browser's real print dialog was not opened (the print button was confirmed to call `print()`, and the
print stylesheet was applied on screen); the fixed Grafana panel was not re-viewed; a 375 px layout was checked in the
previous session only; no automated browser test suite exists.

## Known limitations

- Single application instance; callbacks and settlement are not designed for several.
- At-least-once delivery with idempotent consumers; **not** end-to-end exactly-once.
- Simulated processor and sandbox money only. No PCI-DSS, banking or regulatory claim.
- Reconciliation is manual; nothing schedules it.
- Missing: merchant outbound webhooks, scenario builder, OpenAPI, Playwright, rate limiting, TLS.
- Spring Boot 3.5 line with three accepted advisories.
- Kafka data lives in its container; recreating it loses unconsumed messages (replayable from the outbox).
- Switching an existing checkout to this commit recreates the Kafka container (it gains a second listener) and
  applies migration `V4` to the development database on next start (additive: a trigger and two indexes).

## Manual checks remaining

1. Push to a private branch or repository first and confirm the GitHub Actions run is green.
2. Decide on the commit author email (finding 5).
3. Open the print dialog once and look at the PDF.
4. Optionally run `.\run.ps1` against your own `.env` and confirm V4 applies cleanly to the development database.
5. Investigate run 1's failed requests if you repeat the load test regularly.
