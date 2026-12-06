# Failure, recovery, reconciliation, LedgerProof

| Failure | Behaviour |
|---|---|
| Crash before commit | Nothing persisted; retry with the same key |
| Crash after commit, before response | Retry returns the stored response |
| Broker down | Business operations continue; outbox backs off and drains later |
| Publisher dies after ack | Republished after lease; consumer ignores duplicate |
| Consumer fails before commit | Redelivered |
| Processor timeout / temporary failure | Retried with backoff; processor is idempotent by payment id |
| Duplicate, late or contradictory callback | Duplicate / stale / rejected, recorded |

Verified by a real crash: with a disposable database, the application was force-killed 12 s into a 20 s, 10-user load
test and restarted. At the kill, 261 of 545 captured payments' events were unpublished and 76 of 244 created
settlements were settled; about 90 s after restart 0 were unpublished, 1106/1106 events were consumed, 545/545
settlements were settled, the processor held no duplicate transactions, and the verifier passed. One run, not a proof.

## Reconciliation

Run from the UI or `POST /api/reconciliation/runs`. It compares captures, settlements, processor statement, callbacks,
outbox/consumption and ledger integrity, with a 30 s settling window. Each discrepancy has severity, evidence and a next
action. It never edits financial data. A discrepancy resolves only when a later run no longer observes it. Runs are
manual; nothing schedules them.

## LedgerProof

Only enabled when the database name ends in `_lab` (the application refuses to start otherwise).

| Scenario | Fault type |
|---|---|
| duplicate-payment, concurrent-insufficient-funds, duplicate-refund | real concurrency |
| processor-timeout, duplicate-webhook, out-of-order, reconciliation-mismatch | simulated processor |
| publisher-interruption, consumer-retry | simulated, in-process hooks |
| ledger-tampering | runtime role refused; owner corruption inside a rolled-back transaction |

Each run creates fresh synthetic accounts, calls the real HTTP API, waits at most 30 s for asynchronous work
(otherwise `INCOMPLETE`), runs the verifier and reconciliation, and stores an immutable report. Reports are hash-chained
to detect accidental change; this is **not** tamper-proofing. Export JSON or Markdown, or print to PDF from the browser.

A **real** broker outage (paused Kafka container) is covered by `PlatformIT.eventsSurviveRealBrokerOutage`, not by a
lab button.
