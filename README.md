# LedgerFlow

Financial correctness, even when infrastructure fails.

A production-inspired **sandbox** payment and double-entry ledger platform with **LedgerProof**, a lab that injects
failures and checks financial invariants independently. Synthetic data and a simulated processor only. No real money,
no real payment provider, and no PCI-DSS, banking or regulatory compliance claim.

Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Kafka 3.7 (KRaft) · React 19 + TypeScript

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

Add `-JsonLogs` for structured JSON logs (implied by `-Observability`), `-SkipBuild` to reuse the last build. Ctrl+C stops the application. Do not use `docker compose down -v`: it deletes
the development database.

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

Docker must be running; set `JAVA_HOME` to a JDK 21.

```powershell
cd backend; .\mvnw.cmd verify
```

```powershell
cd frontend; npm ci; npm test; npm run build
```

## Measured performance

One run on 2026-12-05, AMD Ryzen 7 7840HS (8 cores/16 threads), 15.3 GB RAM, Docker limited to ~7.4 GiB. Application,
k6, PostgreSQL and Kafka all on the same laptop, **lab database in memory (tmpfs)**, so disk durability cost is not
included. 10 virtual users for 60 s, each iteration = create + authorize + capture (`loadtest/payments.js`).

| Measure | Value |
|---|---|
| Payment lifecycles | 6,233 (96.8/s) |
| HTTP requests | 18,734 (290.8/s), 0 failed |
| Request latency | median 22 ms, p95 86 ms, p99 143 ms, max 1.11 s |
| Ledger verification after load | PASS |
| Outbox unpublished at load end | 0 |
| Consumed at load end / 30 s later | 8,846 / 12,476 of 12,476 |
| Settlement | all 6,233 settled; about 43/s over 145 s — the slowest stage |

Reproduce against lab mode only:

```powershell
docker run --rm -e ADMIN_PASSWORD=$env:LEDGERFLOW_ADMIN_PASSWORD -v "${PWD}\loadtest:/s:ro" grafana/k6:1.2.3 run /s/payments.js
```

(load `.env` first with `. .\scripts\env.ps1`).

## Documentation

- [Architecture, data model and event flows](docs/architecture.md)
- [Security model](docs/security.md)
- [Failure, recovery, reconciliation and LedgerProof](docs/operations.md)
- [API reference](docs/api.md)
- [Status and limitations](docs/status.md)
- [Decision records](docs/adr)
