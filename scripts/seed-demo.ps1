# Creates synthetic demo accounts through the API (application must be running). Safe to repeat.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\env.ps1"
$base = 'http://127.0.0.1:8090/api'
if (-not $env:LEDGERFLOW_DEMO_PASSWORD) { throw 'Set LEDGERFLOW_DEMO_PASSWORD (12+ characters) in .env' }

function Invoke-Api($path, $body, $headers = @{}) {
    Invoke-RestMethod "$base$path" -Method Post -ContentType 'application/json' -Headers $headers -Body ($body | ConvertTo-Json)
}
$token = (Invoke-Api '/auth/login' @{ username = 'admin'; password = $env:LEDGERFLOW_ADMIN_PASSWORD }).token
$auth = @{ Authorization = "Bearer $token" }
$accounts = @{ demo_alice = 'CUSTOMER'; demo_bob = 'CUSTOMER'; demo_shop = 'MERCHANT'; demo_ops = 'OPERATIONS'; demo_auditor = 'AUDITOR' }
foreach ($name in $accounts.Keys) {
    try {
        $id = (Invoke-Api '/admin/users' @{ username = $name; password = $env:LEDGERFLOW_DEMO_PASSWORD; role = $accounts[$name] } $auth).id
        if ($name -eq 'demo_alice') {
            Invoke-Api "/wallets/$id/fund" @{ amountMinor = '1000000' } ($auth + @{ 'Idempotency-Key' = "seed-$id" }) | Out-Null
        }
        "created $name ($($accounts[$name]))"
    } catch {
        if ($_.Exception.Response.StatusCode.value__ -ne 409) { throw }
        "$name already exists"
    }
}
'Sign in at http://127.0.0.1:8090 with LEDGERFLOW_DEMO_PASSWORD from .env.'
