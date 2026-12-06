# Status and limitations (2026-12-06)

Full evidence, numbers and caveats: [RELEASE_READINESS.md](RELEASE_READINESS.md).

## Verified

- 61 backend integration tests (8 core, 7 recovery, 15 platform, 31 runtime-role) and 3 frontend tests pass.
- SpotBugs, `javac -Xlint:all`, ESLint and `tsc` are clean; `npm audit` and the Java OSV scan have no unaccepted advisories.
- No secrets in tracked files or in the 5 commits of history (gitleaks and a regex scan).
- All 10 LedgerProof scenarios pass from the UI; evidence JSON and Markdown download.
- UI flows for every role against real backends (see release readiness for the list).
- Containerized start (`--profile app`), host start (`run.ps1`), Grafana panels, Prometheus and Jaeger.
- Real crash and restart under load recovered with no loss or duplication.
- Load test re-run: about 94-98 lifecycles/s in two of three runs of the current code (one run had 11 failed requests).

## Not verified

- GitHub Actions (nothing has been pushed).
- The browser print dialog; the fixed Grafana retries/dead-letter panel; Linux and macOS.
- The development database accepting migration V4 (verified only on disposable databases).
- The cause of the 11 failed requests in one load run.

## Not built

- Merchant-facing outbound webhooks (subscriptions, delivery history, replay).
- Configurable scenario builder (customer counts, seeds, failure percentages); scenarios are fixed.
- Redis, login rate limiting, OpenAPI/Swagger, TLS.
- Tailwind/shadcn, charts, Playwright tests, property-based tests, Spring Modulith.
- Kubernetes, container image scanning, Spring Boot 4 migration.
- Withdrawals/payouts, partial capture, profile management, merchant search.
- Kafka offset-lag dashboard (event processing delay is measured instead).

## Known weaknesses

- Single application instance assumed (callback delivery is not claimed across instances).
- At-least-once delivery with idempotent consumers; not exactly-once end to end.
- Settlement is the throughput bottleneck (about 42/s; one batch transaction, sequential submissions).
- The verifier scans whole tables; it will slow as data grows.
- The single sandbox cash row serializes funding.
- Kafka data lives in the container; removing the container loses unconsumed messages (replay from the outbox).
- Lab mode gives the application the owner password of the disposable database.
- Three Spring Framework 6.2.19 advisories are accepted (unused features, no fixed release on this line).
- The runtime role can still fund or transfer sandbox money and forge outbox rows if the application is compromised.
