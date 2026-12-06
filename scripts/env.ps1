# Loads .env into this process and selects a JDK 21 if the usual Windows location exists.
if (-not (Test-Path "$PSScriptRoot\..\.env")) { throw 'Copy .env.example to .env and set the passwords.' }
Get-Content "$PSScriptRoot\..\.env" | Where-Object { $_ -match '^\s*[A-Z_]+=' } | ForEach-Object {
    $name, $value = $_ -split '=', 2
    Set-Item "env:$($name.Trim())" $value.Trim()
}
# .env.example ships obvious placeholders; they work, so warn rather than start with a guessable password.
foreach ($name in 'LEDGERFLOW_DB_PASSWORD', 'LEDGERFLOW_APP_DB_PASSWORD', 'LEDGERFLOW_ADMIN_PASSWORD', 'LEDGERFLOW_DEMO_PASSWORD', 'LEDGERFLOW_GRAFANA_PASSWORD') {
    if ((Get-Item "env:$name" -ErrorAction SilentlyContinue).Value -like 'change-me*') { Write-Warning "$name still has the placeholder value from .env.example; choose your own." }
}
if (Test-Path 'C:\Program Files\Java\jdk-21') { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21' }
