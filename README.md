# LedgerFlow

Financial correctness, even when infrastructure fails.

A production-inspired **sandbox** ledger and payment platform. Synthetic data only. It processes no real money and
claims no PCI-DSS, banking or regulatory compliance.

## Status

Implemented and covered by tests:

- Double-entry ledger in PostgreSQL. The database itself enforces balanced journals, append-only entries,
  non-negative balances, one posting per business operation, and legal payment state transitions.
- Wallet funding (balanced against sandbox cash) and wallet-to-wallet transfers.
- Payments: create, authorize, decline, capture, cancel, expire; full and partial refunds.
- Durable idempotency for all financial mutation endpoints.
- Opaque bearer tokens, BCrypt, role checks, resource ownership checks, admin audit records.
- Outbox rows written atomically with each posting and payment outcome.
- Read-only integrity verifier (`GET /api/verification`).

**Not implemented yet:** Kafka publisher and consumers, simulated processor, webhooks, reconciliation workflow,
LedgerProof scenarios, fault injection and evidence reports, frontend, Redis rate limiting, OpenAPI,
metrics/tracing, application container image, CI, property-based, end-to-end and load tests.
No performance numbers have been measured.

## Requirements

JDK 21 and Docker Desktop (Windows) or Docker Engine (Ubuntu).

## Run

```powershell
Copy-Item .env.example .env
```

Edit `.env`, then:

```powershell
.\run.ps1
```

The first start creates user `admin` with `LEDGERFLOW_ADMIN_PASSWORD`.

## Test

From `backend` (needs Docker; set `JAVA_HOME` to a JDK 21):

```powershell
.\mvnw.cmd verify
```

## API

Send `Authorization: Bearer <token>`; amounts are integer paise. Endpoints marked * require `Idempotency-Key`.

| Method and path | Who |
|---|---|
| `POST /api/auth/login`, `POST /api/auth/logout` | anyone / signed in |
| `POST /api/admin/users`, `PUT /api/admin/users/{id}/status` | ADMIN |
| `POST /api/wallets/{id}/fund` * | ADMIN, OPERATIONS |
| `POST /api/wallets/transfers` * | CUSTOMER |
| `GET /api/wallets/{id}`, `GET /api/wallets/{id}/history` | owner, staff |
| `POST /api/payments` *, `/{id}/authorize` * | CUSTOMER |
| `POST /api/payments/{id}/capture` *, `/{id}/refunds` * | owning MERCHANT |
| `POST /api/payments/{id}/cancel` * | either party |
| `GET /api/payments`, `GET /api/payments/{id}` | parties, staff |
| `GET /api/verification` | ADMIN, OPERATIONS, AUDITOR |

## Known limitations

- The application connects as the schema owner, which can disable triggers. A least-privilege runtime role is needed.
- No login rate limiting. Expired tokens are not purged.
- Idempotency records are kept forever; failed (rolled back) requests do not consume their key.
- Outbox events are stored but not published.
- Plain HTTP, for local use only.

See [docs/adr](docs/adr) for design decisions.
