# Loads .env into this process and selects a JDK 21 if the usual Windows location exists.
if (-not (Test-Path "$PSScriptRoot\..\.env")) { throw 'Copy .env.example to .env and set the passwords.' }
Get-Content "$PSScriptRoot\..\.env" | Where-Object { $_ -match '^\s*[A-Z_]+=' } | ForEach-Object {
    $name, $value = $_ -split '=', 2
    Set-Item "env:$($name.Trim())" $value.Trim()
}
if (Test-Path 'C:\Program Files\Java\jdk-21') { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21' }
