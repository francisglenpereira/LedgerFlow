# Architecture

```mermaid
flowchart LR
  UI[React UI] -->|bearer token| API[Spring Boot modular monolith :8090]
  API -->|role ledgerflow_app| PG[(PostgreSQL)]
  PG -. outbox rows .-> PUB[Outbox publisher]
  PUB --> K[(Kafka)]
  K --> CON[Idempotent consumer]
  CON --> PG
  CON -. pending settlement .-> SUB[Settlement worker]
  SUB --> SIM[Simulated processor]
  SIM -->|HMAC-signed callback| API
  API --> REC[Reconciliation] --> PG
  API --> VER[Integrity verifier] --> PG
```

Packages (by feature): `identity`, `ledger`, `wallet`, `payment`, `event`, `processor`, `reconciliation`, `verify`,
`lab`, `query`, `common`.

## Database

| Table | Purpose |
|---|---|
| `ledger_account` | Accounts and balance projection (`CUSTOMER_AVAILABLE`, `CUSTOMER_HELD`, `MERCHANT_PAYABLE`, `SANDBOX_CASH`) |
| `journal`, `journal_entry` | Authoritative, append-only double entry; unique `(type, business_ref)` |
| `payment`, `payment_transition`, `refund` | State machine and history |
| `idempotency_record` | Request fingerprint and stored response |
| `outbox_event`, `processed_event`, `event_log`, `dead_letter` | Event delivery |
| `settlement`, `webhook_event` | Our view of processor outcomes |
| `processor_plan`, `processor_record`, `processor_callback` | The simulator's own data |
| `discrepancy`, `lab_run`, `audit_event` | Investigation and evidence |

## Posting

All money moves through `post_journal(...)`: lock both accounts in id order, check the account pair and business record
for the journal type, insert journal, two entries and the outbox event. Triggers keep the projection, require balance
at commit and forbid edits. A deferred trigger rejects a payment whose state does not match its postings; since migration V4 it also runs when an
AUTH, CAPTURE or RELEASE journal is inserted, so postings cannot commit without the payment change. See
[database-invariants.md](database-invariants.md).

## Events (at-least-once)

1. The business change and `outbox_event` commit together.
2. The publisher claims rows with a 30 s lease (`SKIP LOCKED`), sends with `acks=all`, then marks them published.
   A crash in between republishes after the lease expires.
3. Failures back off exponentially (cap 60 s); after 20 attempts the row is dead-lettered and can be replayed.
4. The consumer inserts `processed_event` in the same transaction as its effects, so redelivery does nothing.
5. Consumer errors retry 4 times with backoff, then go to `dead_letter` and the `.DLT` topic.

Messages are keyed by aggregate id. A retried event can still be overtaken, so consumers do not depend on order.
There is no end-to-end exactly-once claim: business outcomes are effectively once because of unique constraints.

## Deployment

Host mode (`run.ps1`) runs the jar on the host against Dockerized PostgreSQL and Kafka. Container mode (`--profile app`)
adds a `migrate` one-shot container (the only one holding the schema-owner password) and the `app` container. Kafka has
two listeners, `localhost:9092` for the host and `kafka:29092` for containers. Everything is bound to 127.0.0.1.

## Settlement

`PENDING → ACCEPTED → SETTLED | DECLINED`, or `FAILED` when submission is terminal or retries are exhausted. A late
`ACCEPTED` is recorded as `STALE`; a contradicting terminal callback or wrong amount is `REJECTED`. Settlement never
moves ledger money: a failed settlement is a discrepancy, corrected by a normal refund.
