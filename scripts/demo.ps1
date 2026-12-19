# TradeEngine demo for Windows PowerShell (SIMULATION ONLY: synthetic accounts, no real orders).
# Build first: .\mvnw.cmd -B package -DskipTests
# Usage: powershell -ExecutionPolicy Bypass -File scripts\demo.ps1 [-NoWait]
param([switch]$NoWait)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")

$core = "engine-core\target\tradeengine-core.jar"
$service = "exchange-service\target\tradeengine-exchange.jar"
$walk = "walkthrough\target\tradeengine-walkthrough.jar"
foreach ($jar in @($core, $service, $walk)) {
  if (-not (Test-Path $jar)) { Write-Error "Missing $jar. Run: .\mvnw.cmd -B package -DskipTests" }
}

$base = "http://127.0.0.1:8074"
$data = "target\demo-data"
if (Test-Path $data) { Remove-Item -Recurse -Force $data }
New-Item -ItemType Directory -Force -Path $data, "target\demo-logs" | Out-Null
$bytes = New-Object byte[] 24
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$env:TRADEENGINE_ADMIN_TOKEN = "demo-" + (($bytes | ForEach-Object { $_.ToString("x2") }) -join "")

function Start-Exchange {
  $p = Start-Process java -ArgumentList "-jar", $service, "--tradeengine.data-dir=$data" -PassThru -NoNewWindow `
    -RedirectStandardOutput "target\demo-logs\exchange.log" -RedirectStandardError "target\demo-logs\exchange.err.log"
  for ($i = 0; $i -lt 60; $i++) {
    try { if ((Invoke-RestMethod "$base/api/v1/health").status -eq "UP") { return $p } } catch { }
    Start-Sleep -Seconds 1
  }
  Stop-Process $p -ErrorAction SilentlyContinue
  Write-Error "The exchange service did not start; see target\demo-logs\"
}

$proc = $null
try {
  Write-Host "== 1. Engine only: the plan's worked example, then an independent audit"
  java -jar $core demo
  Write-Host "`n== 2. Exchange service on $base"
  $proc = Start-Exchange
  java -jar $walk run --base $base --state "$data\walkthrough-state.json" --lab 2000
  if ($LASTEXITCODE -ne 0) { throw "walkthrough failed" }
  Write-Host "`n== 3. Restart and verify"
  Stop-Process $proc; $proc.WaitForExit()
  $proc = Start-Exchange
  java -jar $walk verify --base $base --state "$data\walkthrough-state.json"
  if ($LASTEXITCODE -ne 0) { throw "restart check failed" }
  Write-Host "`n== 4. Sample data: import an offline journal, run the evidence and recovery drills"
  $auth = @{ Authorization = "Bearer $env:TRADEENGINE_ADMIN_TOKEN" }
  Invoke-RestMethod -Method Post -Uri "$base/api/v1/runs/import" -Headers $auth -ContentType "application/x-ndjson" `
    -InFile "samples\lab-mixed-seed42.ndjson" | Out-Null
  Write-Host "    imported samples\lab-mixed-seed42.ndjson as run lab-42"
  $snap = Invoke-RestMethod -Method Post -Uri "$base/api/v1/runs/lab-42/snapshots" -Headers $auth
  Write-Host "    snapshot at seq $($snap.seq)"
  $rec = Invoke-RestMethod -Method Post -Uri "$base/api/v1/runs/lab-42/recover" -Headers $auth
  Write-Host "    recovery drill: from seq $($rec.fromSeq), replayed $($rec.replayed)"
  Invoke-WebRequest -Uri "$base/api/v1/runs/lab-42/evidence" -Headers $auth -OutFile "$data\lab-42-evidence.zip" | Out-Null
  java -jar $core verify-bundle "$data\lab-42-evidence.zip"
  if ($LASTEXITCODE -ne 0) { throw "evidence bundle check failed" }
  Write-Host "`n== 5. Try it in the browser"
  java -jar $walk try --base $base
  if (-not $NoWait) {
    Write-Host "`nThe service is running at $base/ . Operator token for this session: $env:TRADEENGINE_ADMIN_TOKEN"
    Write-Host "Press Ctrl+C to stop it."
    $proc.WaitForExit()
  }
} finally {
  if ($proc -and -not $proc.HasExited) { Stop-Process $proc }
}
