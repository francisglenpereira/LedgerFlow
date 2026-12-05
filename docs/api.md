# API

`Authorization: Bearer <token>`. Amounts are integer paise; responses use strings. Endpoints marked * need
`Idempotency-Key`. Optional `X-Correlation-Id` (UUID) is carried into outbox events and logs.
Staff = ADMIN, OPERATIONS, AUDITOR. Operators = ADMIN, OPERATIONS.

| Method and path | Who |
|---|---|
| `POST /api/auth/login`, `POST /api/auth/logout` | anyone / signed in |
| `GET /api/me`, `/api/directory`, `/api/dashboard` | signed in |
| `POST /api/admin/users`, `PUT /api/admin/users/{id}/status` | ADMIN |
| `POST /api/wallets/{id}/fund` * | operators |
| `POST /api/wallets/transfers` * | CUSTOMER |
| `GET /api/wallets/{id}`, `/api/wallets/{id}/history` | owner, staff |
| `POST /api/payments` *, `/{id}/authorize` * | CUSTOMER |
| `POST /api/payments/{id}/capture` *, `/{id}/refunds` * | owning MERCHANT |
| `POST /api/payments/{id}/cancel` * | either party |
| `GET /api/payments`, `/api/payments/{id}` | parties, staff |
| `GET /api/journals`, `/api/events`, `/api/timeline/{id}`, `/api/processor`, `/api/verification` | staff |
| `POST /api/events/{id}/replay`, `/api/processor/plans` | operators |
| `GET /api/reconciliation/discrepancies` | staff |
| `POST /api/reconciliation/runs`, `/discrepancies/{id}/acknowledge` | operators |
| `GET /api/lab/scenarios`, `/api/lab/runs`, `/api/lab/runs/{id}` | staff |
| `POST /api/lab/scenarios/{id}/run` | operators, lab mode |
| `POST /api/webhooks/processor` | HMAC signature |
