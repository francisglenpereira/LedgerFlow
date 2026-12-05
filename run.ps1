# Starts PostgreSQL and the API on loopback, port 8080 (set SERVER_PORT in .env to change it).
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
if (-not (Test-Path .env)) { throw 'Copy .env.example to .env and set both passwords.' }
Get-Content .env | Where-Object { $_ -match '^\s*[A-Z_]+=' } | ForEach-Object {
    $name, $value = $_ -split '=', 2
    Set-Item "env:$($name.Trim())" $value
}
if (Test-Path 'C:\Program Files\Java\jdk-21') { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21' }
$env:LEDGERFLOW_DB_URL = 'jdbc:postgresql://localhost:5433/ledgerflow'
docker compose up -d --wait
Set-Location backend
.\mvnw.cmd spring-boot:run
