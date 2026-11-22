# Restarts the gateway locally with the dev profile (Postgres and Fineract started if needed) and waits until
# it is healthy.
# Usage: powershell -ExecutionPolicy Bypass -File scripts/dev-restart.ps1 [-TimeoutSeconds 180]
# Log: target/dev-server.log (stdout) and target/dev-server.err.log (stderr).
param([int]$TimeoutSeconds = 180)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$port = 8080
$health = "http://localhost:$port/actuator/health"

# Postgres and Fineract (docker compose services) must be up first. Fineract's first start takes minutes.
# docker writes progress to stderr; with 'Stop', PowerShell 5.1 turns that into an error when the caller
# redirects stderr, so only the exit code decides here.
$ErrorActionPreference = 'Continue'
& docker compose -f (Join-Path $root 'docker-compose.yml') --profile fineract up -d --wait --wait-timeout 600 `
    postgres fineract-db fineract 2>&1 | Out-Null
$ErrorActionPreference = 'Stop'
if ($LASTEXITCODE -ne 0) { throw "docker compose could not start Postgres and Fineract" }

# Stop a running gateway, but only if the process on the port really is the gateway.
$listener = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listener) {
    $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($listener.OwningProcess)"
    if ($proc.CommandLine -notmatch 'com\.mobilemoney\.gateway\.GatewayApplication') {
        throw "Port $port is held by another program ($($proc.Name), PID $($proc.ProcessId)). Not stopping it."
    }
    Write-Host "Stopping gateway (PID $($proc.ProcessId))"
    Stop-Process -Id $proc.ProcessId -Force
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) -and (Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 500
    }
}

$target = Join-Path $root 'target'
New-Item -ItemType Directory -Force $target | Out-Null
$log = Join-Path $target 'dev-server.log'
$errLog = Join-Path $target 'dev-server.err.log'

Write-Host "Starting gateway (log: $log)"
$started = Start-Process -FilePath (Join-Path $root 'mvnw.cmd') `
    -ArgumentList 'spring-boot:run', '-Dspring-boot.run.profiles=dev' `
    -WorkingDirectory $root -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput $log -RedirectStandardError $errLog

$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
while ((Get-Date) -lt $deadline) {
    if ($started.HasExited) {
        Get-Content $log -Tail 40
        throw "Gateway exited during startup (exit code $($started.ExitCode)). See $log"
    }
    try {
        $r = Invoke-RestMethod -Uri $health -TimeoutSec 3
        if ($r.status -eq 'UP') {
            Write-Host "Gateway is UP on port $port"
            exit 0
        }
    } catch { }
    Start-Sleep -Seconds 2
}
Get-Content $log -Tail 40
throw "Gateway not healthy after $TimeoutSeconds s. See $log"
