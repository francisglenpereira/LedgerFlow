# 0003: Idempotency in PostgreSQL
Status: accepted.
The key record, postings, outbox row and response commit together. A concurrent duplicate blocks on the unique
index. `journal (type, business_ref)` is unique as a second, permanent guard. Redis is not involved.
