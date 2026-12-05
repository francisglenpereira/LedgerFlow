# 0006: Polling outbox, at-least-once, inbox deduplication
Status: accepted.
No change-data-capture infrastructure on a 16 GB laptop. Leases plus SKIP LOCKED allow recovery and concurrent publishers.
Ordering is best effort per aggregate; consumers must tolerate duplicates and reordering.
