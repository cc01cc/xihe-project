[CmdletBinding()]
param(
  [string]$Container = "xihe-stack-8-postgres-1",
  [string]$DbAdminUser = "xihe",
  [string]$Database = "moon_probe_1766_codex",
  [string]$Password = "",
  [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$repoRoot = (Resolve-Path (Join-Path $packageRoot "..\..")).Path
$probeRoot = Join-Path $packageRoot "probes\pg-probe"
$artifact = Join-Path $probeRoot "_build\native\release\build\cmd\main\main.exe"
$resultPath = Join-Path $packageRoot "conformance\results\pg-probe.json"

if ($Database -notmatch "^moon_probe_1766_[A-Za-z0-9_]+$") {
  throw "refusing database without moon_probe_1766_ prefix: $Database"
}
if ($DbAdminUser -notmatch "^[A-Za-z_][A-Za-z0-9_]*$") {
  throw "invalid database admin user: $DbAdminUser"
}
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
  throw "docker is required"
}
$running = (& docker inspect -f "{{.State.Running}}" $Container).Trim()
if ($running -ne "true") {
  throw "container is not running: $Container"
}

$moon = $null
foreach ($candidate in @(
    (Join-Path $env:USERPROFILE ".moon\bin\moon.exe"),
    (Join-Path $packageRoot ".toolchain\moon-home\bin\moon.exe")
  )) {
  if (Test-Path -LiteralPath $candidate) {
    $moon = $candidate
    break
  }
}
if (-not $moon) {
  $command = Get-Command moon -ErrorAction SilentlyContinue
  if ($command) { $moon = $command.Source }
}
if (-not $moon) { throw "moon.exe not found" }

$commit = (& git -C $repoRoot rev-parse HEAD).Trim()
$moonVersion = ((& $moon version --all | Out-String) -split "`r?`n" |
  ForEach-Object { $_ -replace "\s+(?:[A-Za-z]:\\|~\\).*$", "" }) -join "`n"

if (-not $SkipBuild) {
  Push-Location $probeRoot
  try {
    & $moon build --release --target native cmd/main
    if ($LASTEXITCODE -ne 0) { throw "probe build exit $LASTEXITCODE" }
  } finally {
    Pop-Location
  }
}
if (-not (Test-Path -LiteralPath $artifact)) {
  throw "probe artifact missing: $artifact"
}

$mapping = (& docker port $Container 5432/tcp | Select-Object -First 1).Trim()
$portMatch = [regex]::Match($mapping, ":(\d+)$")
if (-not $portMatch.Success) { throw "cannot resolve host port from: $mapping" }
$hostPort = [int]$portMatch.Groups[1].Value
$serverVersion = (& docker exec $Container psql -U $DbAdminUser -d postgres -Atqc "select version();").Trim()
$pgvectorVersion = (& docker exec $Container psql -U $DbAdminUser -d postgres -Atqc "select default_version from pg_available_extensions where name='vector';").Trim()
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrEmpty($pgvectorVersion)) {
  throw "container does not expose pgvector: $Container"
}

$created = $false
$probeExit = 1
$probeOutput = ""
try {
  & docker exec $Container psql -U $DbAdminUser -d postgres -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS $Database WITH (FORCE);" | Out-Null
  if ($LASTEXITCODE -ne 0) { throw "drop existing database exit $LASTEXITCODE" }
  & docker exec $Container psql -U $DbAdminUser -d postgres -v ON_ERROR_STOP=1 -c "CREATE DATABASE $Database OWNER $DbAdminUser;" | Out-Null
  if ($LASTEXITCODE -ne 0) { throw "create database exit $LASTEXITCODE" }
  $created = $true

  $oldHost = $env:PGHOST
  $oldPort = $env:PGPORT
  $oldUser = $env:PGUSER
  $oldDatabase = $env:PGDATABASE
  $oldPassword = $env:PGPASSWORD
  try {
    $env:PGHOST = "127.0.0.1"
    $env:PGPORT = "$hostPort"
    $env:PGUSER = $DbAdminUser
    $env:PGDATABASE = $Database
    if ([string]::IsNullOrEmpty($Password)) {
      Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
    } else {
      $env:PGPASSWORD = $Password
    }
    $probeOutput = (& $artifact 2>&1 | Out-String).Trim()
    $probeExit = $LASTEXITCODE
  } finally {
    if ($null -eq $oldHost) { Remove-Item Env:PGHOST -ErrorAction SilentlyContinue } else { $env:PGHOST = $oldHost }
    if ($null -eq $oldPort) { Remove-Item Env:PGPORT -ErrorAction SilentlyContinue } else { $env:PGPORT = $oldPort }
    if ($null -eq $oldUser) { Remove-Item Env:PGUSER -ErrorAction SilentlyContinue } else { $env:PGUSER = $oldUser }
    if ($null -eq $oldDatabase) { Remove-Item Env:PGDATABASE -ErrorAction SilentlyContinue } else { $env:PGDATABASE = $oldDatabase }
    if ($null -eq $oldPassword) { Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue } else { $env:PGPASSWORD = $oldPassword }
  }
} finally {
  if ($created) {
    & docker exec $Container psql -U $DbAdminUser -d postgres -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS $Database WITH (FORCE);" | Out-Null
    if ($LASTEXITCODE -ne 0) {
      Write-Warning "temporary database was not dropped: $Database"
    }
  }
}

$match = [regex]::Match(
  $probeOutput,
  "PG_PROBE_OK commit=(\d+) rollback=(\d+) visible_a=(\d+) visible_b=(\d+) cross_denied=(true|false) vectors=(\d+) dims=(\d+) hnsw_index=(\d+) nearest=(\S+)"
)
$checks = if ($match.Success) {
  [ordered]@{
    connect = $true
    txCommit = [int]$match.Groups[1].Value
    txRollback = [int]$match.Groups[2].Value
    visibleWorkspaceA = [int]$match.Groups[3].Value
    visibleWorkspaceB = [int]$match.Groups[4].Value
    crossWorkspaceDenied = [bool]::Parse($match.Groups[5].Value)
    vectorRows = [int]$match.Groups[6].Value
    vectorDims = [int]$match.Groups[7].Value
    hnswIndex = [int]$match.Groups[8].Value
    nearest = $match.Groups[9].Value
  }
} else {
  $null
}
$passed = $probeExit -eq 0 -and
  $null -ne $checks -and
  $checks.txCommit -eq 1 -and
  $checks.txRollback -eq 0 -and
  $checks.visibleWorkspaceA -eq 1 -and
  $checks.visibleWorkspaceB -eq 1 -and
  $checks.crossWorkspaceDenied -and
  $checks.vectorRows -eq 2 -and
  $checks.vectorDims -eq 768 -and
  $checks.hnswIndex -eq 1 -and
  $checks.nearest -eq "one"
$status = if ($passed) { "PASS" } else { "FAIL" }

$result = [ordered]@{
  contract = "postgres/pgvector"
  version = 1
  implementation = "moonbit"
  research = $true
  generatedAt = (Get-Date).ToUniversalTime().ToString("o")
  moonVersion = $moonVersion
  commit = $commit
  container = $Container
  host = "127.0.0.1"
  port = $hostPort
  database = $Database
  serverVersion = $serverVersion
  pgvectorVersion = $pgvectorVersion
  status = $status
  probeExit = $probeExit
  output = $probeOutput
  checks = $checks
  limitations = @(
    "plaintext localhost connection; TLS not verified",
    "trust/non-password localhost auth; SCRAM not verified",
    "RLS uses SET ROLE on one connection; separate non-superuser login not verified",
    "production Flyway schema and pool concurrency not verified",
    "probe module depends on moonbit-community/postgres@0.1.4; main package has no DB dependency"
  )
}
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $resultPath) | Out-Null
$json = ($result | ConvertTo-Json -Depth 12).Replace("`r`n", "`n")
[System.IO.File]::WriteAllText(
  $resultPath,
  "$json`n",
  [System.Text.UTF8Encoding]::new($false)
)

Write-Output "results=$resultPath"
Write-Output "status=$status"
Write-Output $probeOutput
if (-not $passed) { exit 1 }
