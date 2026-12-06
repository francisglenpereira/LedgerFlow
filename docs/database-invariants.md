# Database invariants

What PostgreSQL itself enforces, and the test that tries to break it. "Runtime role" is `ledgerflow_app`, the login the
application uses ([security.md](security.md)). Tests: `RuntimeRoleIT` (as the runtime role), `LedgerFlowIT`,
`PlatformIT`, `RecoveryIT`.

| Invariant | Enforced by | Negative test |
|---|---|---|
| Journals and entries are never updated, deleted or truncated | `reject_mutation` triggers; no `UPDATE`/`DELETE`/`TRUNCATE` grant | `RuntimeRoleIT.forbidden` (UPDATE, DELETE, TRUNCATE on journal tables) |
| Every journal has at least two entries and debits equal credits | deferred constraint triggers on `journal` and `journal_entry`, checked at commit | `LedgerFlowIT` unbalanced posting is rolled back |
| Entries can only be added in the transaction that created the journal | `apply_entry` compares `created_txid` | insert into a posted journal rejected |
| Account balance equals the sum of its entries and is never negative | balance maintained only by the entry trigger; `guard_balance` rejects direct edits; `CHECK (balance >= 0)` | `UPDATE ledger_account SET balance = ...` refused; concurrent overspend test |
| One posting per business event | `UNIQUE (type, business_ref)` on `journal` | duplicate funding, capture and refund tests |
| The application can only post legal movements | it has no insert right on journal tables; it calls `post_journal`, which checks the account pair, owners, amount and payment status per type | `postingFunctionRejectsArbitraryMovements` |
| A payment's status matches its postings and refunds | deferred trigger on `payment` **and, since V4, on `journal`** | `paymentJournalCannotCommitWithoutTheMatchingPaymentState` |
| Payment transitions follow the state machine; terms are immutable | `payment_state` trigger; transitions logged append-only | illegal transition rejected |
| Refunds total at most the captured amount and each is posted | `CHECK`, `check_refund_posted`; refund rows are immutable | duplicate and competing refund scenarios |
| Audit, transition, outbox payload and LedgerProof rows are not editable | immutable triggers; column-level grants | `RuntimeRoleIT.forbidden` |
| The runtime role cannot change schema, disable triggers, create temp tables, or switch role | no DDL, `TEMPORARY` revoked, `REVOKE ... FROM PUBLIC` | `ALTER TABLE ... DISABLE TRIGGER`, `DROP TABLE`, `SET session_replication_role`, `SET ROLE`, `CREATE TEMP TABLE` all refused |
| The application refuses to start as a superuser or schema owner | `RuntimeRoleGuard` | covered by startup of every integration test |

## What this does not give you

- The database **owner** can disable every trigger. Protection is against the application and its credential, not
  against whoever administers the database.
- Hash-chained LedgerProof reports detect accidental change only.
- The runtime role can still do what the application can do: fund or transfer sandbox money through `post_journal`,
  create users, write outbox, settlement and processor rows. These are authorization limits of the application, not
  ledger-integrity limits, and they are listed as limitations.
- "Database-enforced immutability" here means the runtime role is refused by PostgreSQL in the tests above; it is not a
  claim about the owner role.

## Independent check

`GET /api/verification` runs 11 read-only SQL checks over one snapshot (balanced journals, balances match entries, no
negative balances, no duplicate postings, refunds within capture and posted, payment state matches postings, amounts
match, holds match authorizations, money supply matches funding, every journal has an outbox event).
