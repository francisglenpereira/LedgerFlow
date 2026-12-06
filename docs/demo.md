# Demo script (10 minutes)

Synthetic money only. Start the stack and seed demo users:

```powershell
.\run.ps1
```

```powershell
.\scripts\seed-demo.ps1
```

Sign in at http://127.0.0.1:8090. Demo users share `LEDGERFLOW_DEMO_PASSWORD` from your `.env`.

1. **Money moves** (`demo_alice`): Payments → create ₹20 to `demo_shop` → Authorize. Wallets shows ₹20 held.
2. **Capture and refund** (`demo_shop`): Capture, then Refund ₹5 and the remaining ₹15. Try ₹16 first: it is rejected.
3. **Follow one payment** (`demo_ops`): Payments → Timeline shows request, state changes, outbox event, Kafka publish
   and consumption with one correlation id. Events & outbox, Processor sim (settlement and signed webhooks).
4. **Check the books** (`demo_ops`): Integrity → all 11 checks PASS. Reconciliation → run; nothing open.
5. **Break things on purpose**: stop the app (Ctrl+C) and `.\stop.ps1`, then `.\run.ps1 -Mode lab`. Sign in as `admin` →
   LedgerProof lab → run "Duplicate payment requests", then "Ledger integrity violation (rolled back)".
   Open the evidence, download JSON or Markdown, or Print / PDF.
6. **Observability** (optional, about 1.5 GB more memory): `.\run.ps1 -Observability` then Grafana on :3000 (password
   `LEDGERFLOW_GRAFANA_PASSWORD`), Prometheus :9090, Jaeger :16686.

Talking points: the application cannot edit the ledger even if compromised (the runtime role is refused by
PostgreSQL); a crash between commit and publish loses nothing (outbox); duplicates are harmless (idempotency keys,
consumer dedup); every claim in LedgerProof is checked by independent SQL.
