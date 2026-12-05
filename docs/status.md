# Status and limitations (2026-12-05)

## Verified

- 53 backend tests: 8 core, 15 platform (10 lab scenarios, webhooks, redelivery, real broker pause, dead letters,
  read APIs), 30 runtime-role checks.
- 3 frontend unit tests; type check and production build; `npm audit` clean at the time of the run.
- `run.ps1` in core, full and lab modes; existing development data survived migration V1 → V3.
- Browser check of login, every screen, a customer create/authorize, one lab run, and a 375 px layout.
- Prometheus target up; traces visible as a service in Jaeger; Grafana healthy.

## Not verified

- GitHub Actions workflow (nothing has been pushed).
- Grafana dashboard panels (not viewed), evidence download and print buttons (not clicked).
- Ubuntu; the scripts are PowerShell.
- Merchant capture, refund and transfer through the UI (covered by API tests only).

## Not built

- Merchant-facing outbound webhooks (subscriptions, delivery history, replay).
- Configurable scenario builder (customer counts, seeds, failure percentages); scenarios are fixed.
- Redis (nothing here needs it yet), login rate limiting, OpenAPI/Swagger.
- Tailwind/shadcn, charts, Playwright tests, property-based tests, Spring Modulith.
- Application container image, Kubernetes, Trivy scanning.
- Withdrawals/payouts, partial capture, profile management, merchant search.
- Kafka offset-lag dashboard (event processing delay is measured instead).

## Known weaknesses

- Single application instance assumed (callback delivery is not claimed across instances).
- Settlement is the throughput bottleneck (one batch transaction, sequential submissions).
- The verifier scans whole tables; it will slow as data grows.
- The single sandbox cash row serializes funding.
- Kafka data lives in the container; removing the container loses unconsumed messages (replay from the outbox).
- Lab mode gives the application the owner password of the disposable database.
