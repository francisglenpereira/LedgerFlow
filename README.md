# LedgerFlow

Financial correctness, even when infrastructure fails.

A production-inspired **sandbox** payment and double-entry ledger platform with **LedgerProof**, a lab that injects
failures and checks financial invariants independently. Synthetic data and a simulated processor only. No real money,
no real payment provider, and no PCI-DSS, banking or regulatory compliance claim.

Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Kafka 3.7 (KRaft) · React 19 + TypeScript

Status: verified locally on Windows; GitHub Actions has not run yet. See [docs/RELEASE_READINESS.md](docs/RELEASE_READINESS.md).

## Run (Windows, Docker Desktop, JDK 21, Node 24)

```powershell
Copy-Item .env.example .env
```

Set the passwords in `.env` (12+ letters/digits), then:

```powershell
.\run.ps1
```

Open http://127.0.0.1:8090 and sign in as `admin`.

| Command | What starts |
|---|---|
| `.\run.ps1 -Mode core` | PostgreSQL + app. Events queue in the outbox. |
| `.\run.ps1` (`full`) | + Kafka |
| `.\run.ps1 -Mode lab` | Disposable in-memory database + Kafka, LedgerProof enabled |
| add `-Observability` | + Prometheus :9090, Grafana :3000, Jaeger :16686 |
| `.\stop.ps1` | Stops containers; keeps volumes and data |

Add `-JsonLogs` for structured JSON logs (implied by `-Observability`) and `-SkipBuild` to reuse the last build.
Ctrl+C stops the application. Do not use `docker compose down -v`: it deletes the development database.

### Containerized start (alternative, same port and database)

Needs only Docker and `.env`. Builds the image, migrates as a one-shot container, then runs the application without
the schema-owner password:

```powershell
. .\scripts\env.ps1; docker compose --profile app up -d --build --wait kafka app
```

`.\stop.ps1` stops it. LedgerProof lab and the Windows scripts still use host mode. Observability with the containerized
app: add `--profile observability` and start only `prometheus grafana` (Jaeger is optional and costs memory).

## Demo

With `full` running, in a second terminal:

```powershell
.\scripts\seed-demo.ps1
```

1. `demo_alice` → Payments: create a payment to `demo_shop`, authorize.
2. `demo_shop` → Payments: capture, then refund part of it.
3. `demo_ops` → Events, Processor sim, Reconciliation, Integrity, and the payment Timeline.
4. Stop, start `.\run.ps1 -Mode lab`, sign in as `admin` → LedgerProof lab → run experiments and download evidence.

## Test

Docker must be running; set `JAVA_HOME` to a JDK 21. 61 backend integration tests (Testcontainers PostgreSQL + Kafka):

```powershell
cd backend; .\mvnw.cmd verify
```

Static analysis and Java dependency advisories:

```powershell
cd backend; .\mvnw.cmd -DskipTests verify spotbugs:check
```

```powershell
cd frontend; npm ci; npm run lint; npm test; npm run build; npm audit
```

CI (`.github/workflows/ci.yml`) runs all of this plus a secret scan and a containerized smoke start. Details:
[docs/test-report.md](docs/test-report.md).

## Measured performance

Re-measured 2026-12-06 on an AMD Ryzen 7 7840HS laptop (15.3 GB RAM; application, k6, PostgreSQL and Kafka all on it,
CPU near 100%), **lab database in memory (tmpfs)**, so disk durability cost is not included. 10 virtual users for 60 s,
each iteration = create + authorize + capture (`loadtest/payments.js`).

| Measure | Result (3 runs of current code) |
|---|---|
| Payment lifecycles | 67.6, 93.6, 98.3 per second |
| HTTP requests | 203, 281, 296 per second; 0 failed in two runs, **11 of 18,532 failed in the first** (cause unknown) |
| Latency p50 / p95 / p99 | 21.5-23.5 ms / 83-89 ms / 129-142 ms |
| Settlement | about 42/s, all captured payments settled 60-90 s after the load ended; 0 dead letters |
| Ledger verification after load | PASS every run |

The previous commit re-run the same way gave 96.6 lifecycles/s and p95 86.6 ms. Full table, resource use and caveats:
[docs/RELEASE_READINESS.md](docs/RELEASE_READINESS.md). Earlier figures (96.8/s, 290.8 req/s) were from 2026-12-05.

Reproduce against lab mode only:

```powershell
docker run --rm -e ADMIN_PASSWORD=$env:LEDGERFLOW_ADMIN_PASSWORD -v "${PWD}\loadtest:/s:ro" grafana/k6:1.2.3 run /s/payments.js
```

(load `.env` first with `. .\scripts\env.ps1`).

## Documentation

- [Release readiness: verified, found, not done](docs/RELEASE_READINESS.md)
- [Architecture, data model and event flows](docs/architecture.md)
- [Database invariants](docs/database-invariants.md)
- [Security model](docs/security.md)
- [Failure, recovery, reconciliation and LedgerProof](docs/operations.md)
- [API reference](docs/api.md)
- [Demo script](docs/demo.md)
- [Test report](docs/test-report.md)
- [Status and limitations](docs/status.md)
- [Full project documentation (PDF)](docs/LedgerFlow-Documentation.pdf)
- [Decision records](docs/adr)
