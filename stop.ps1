# Stops LedgerFlow containers. Volumes and the development database are kept. Never uses "down -v".
Set-Location $PSScriptRoot
docker compose --profile full --profile lab --profile observability --profile app stop
