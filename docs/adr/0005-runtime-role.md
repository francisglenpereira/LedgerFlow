# 0005: Separate migration and runtime database roles
Status: accepted.
Migrations run as the owner in a separate process (`--migrate`). The server logs in as `ledgerflow_app`. Journal writes go
through a `SECURITY DEFINER` function that validates account pairs, because granting INSERT would allow arbitrary
postings. Trade-off: part of the posting rule lives in SQL.
