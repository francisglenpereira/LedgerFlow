<#
  Starts LedgerFlow on http://127.0.0.1:8090 (Ctrl+C stops the application; .\stop.ps1 stops containers).
    core : PostgreSQL only. Events accumulate in the outbox; no settlement.
    full : + Kafka. Default.
    lab  : disposable in-memory database + Kafka, LedgerProof enabled. Never touches development data.
#>
param(
    [ValidateSet('core', 'full', 'lab')][string]$Mode = 'full',
    [switch]$Observability,
    [switch]$JsonLogs,
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
. .\scripts\env.ps1

function Assert-Ok($what) { if ($LASTEXITCODE -ne 0) { throw "$what failed" } }

$services = @('postgres')
$profiles = @()
if ($Mode -eq 'full') { $profiles += 'full'; $services += 'kafka' }
if ($Mode -eq 'lab') { $profiles += 'lab'; $services = @('postgres-lab', 'kafka') }
if ($Observability) { $profiles += 'observability'; $services += 'prometheus', 'grafana', 'jaeger' }
$composeArgs = @(); foreach ($p in $profiles) { $composeArgs += '--profile', $p }
docker compose @composeArgs up -d --wait @services; Assert-Ok 'docker compose up'

if (-not $SkipBuild) {
    Push-Location frontend
    if (-not (Test-Path node_modules)) { npm ci --no-audit --no-fund; Assert-Ok 'npm ci' }
    npm run build; Assert-Ok 'UI build'
    Pop-Location
    Push-Location backend
    .\mvnw.cmd -q -B -DskipTests package; Assert-Ok 'backend build'
    Pop-Location
}

$database = if ($Mode -eq 'lab') { 'localhost:5434/ledgerflow_lab' } else { 'localhost:5433/ledgerflow' }
$env:LEDGERFLOW_DB_URL = "jdbc:postgresql://$database"
$env:LEDGERFLOW_DB_USER = 'ledgerflow'
$env:LEDGERFLOW_EVENTS = if ($Mode -eq 'core') { 'false' } else { 'true' }
$env:LEDGERFLOW_LAB = if ($Mode -eq 'lab') { 'true' } else { 'false' }
$env:LEDGERFLOW_TOPIC = if ($Mode -eq 'lab') { 'ledgerflow.lab.events' } else { 'ledgerflow.events' }
$env:LEDGERFLOW_LAB_OWNER_USER = if ($Mode -eq 'lab') { 'ledgerflow' } else { '' }
$env:LEDGERFLOW_LAB_OWNER_PASSWORD = if ($Mode -eq 'lab') { $env:LEDGERFLOW_DB_PASSWORD } else { '' }
$env:LEDGERFLOW_TRACING = "$([bool]$Observability)".ToLower()
$env:LEDGERFLOW_GIT_COMMIT = (git rev-parse --short HEAD)
# Structured (ECS JSON) console logs, including correlationId.
if ($JsonLogs -or $Observability) { $env:LOGGING_STRUCTURED_FORMAT_CONSOLE = 'ecs' }
else { Remove-Item env:LOGGING_STRUCTURED_FORMAT_CONSOLE -ErrorAction SilentlyContinue }

$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
Push-Location backend
$jar = 'target\ledgerflow-0.2.0.jar'
& $java -jar $jar --migrate; Assert-Ok 'database migration'
# The serving process never receives the schema owner password (except the disposable lab).
Remove-Item env:LEDGERFLOW_DB_PASSWORD
try { & $java -Xmx512m -jar $jar } finally { Pop-Location }
