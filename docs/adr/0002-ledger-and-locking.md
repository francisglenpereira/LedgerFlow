# 0002: Explicit SQL, row locks, database-enforced invariants
Status: accepted.
- JdbcClient instead of JPA, so locks and statement order are visible.
- READ COMMITTED with `SELECT ... FOR UPDATE`. Order: payment row, then ledger accounts by id.
  Transient concurrency failures are retried at most 3 times.
- The journal is authoritative. `ledger_account.balance` is a projection maintained by a trigger and re-derived by
  the verifier.
- Triggers enforce balance, immutability and state transitions, so an application bug cannot silently violate them.
- Trade-off: the single sandbox cash account row serializes funding.
