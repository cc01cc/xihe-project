[CmdletBinding()]
param(
  [string]$ResultPath
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$repoRoot = (Resolve-Path (Join-Path $packageRoot "..\..")).Path
$moonHome = Join-Path $packageRoot ".toolchain\moon-home"
$moon = Join-Path $moonHome "bin\moon.exe"
if (-not (Test-Path -LiteralPath $moon)) {
  $moon = Join-Path $HOME ".moon\bin\moon.exe"
}
if (-not (Test-Path -LiteralPath $moon)) {
  throw "moon.exe not found in .toolchain or user install"
}
$fixture = Join-Path $repoRoot "spec\events\fixtures\manifest.json"
$result = if ([string]::IsNullOrWhiteSpace($ResultPath)) {
  Join-Path $packageRoot "conformance\results\event-automation.json"
} elseif ([System.IO.Path]::IsPathRooted($ResultPath)) {
  [System.IO.Path]::GetFullPath($ResultPath)
} else {
  [System.IO.Path]::GetFullPath((Join-Path $packageRoot $ResultPath))
}
[System.IO.Directory]::CreateDirectory((Split-Path -Parent $result)) | Out-Null
$commit = (& git -C $repoRoot rev-parse HEAD).Trim()
$worktreeStatus = @(& git -C $repoRoot status --short)
$worktreeDirty = $worktreeStatus.Count -gt 0
$moonVersion = ((& $moon version --all | Out-String) -split "`r?`n" |
  ForEach-Object { $_ -replace "\s+[A-Za-z]:\\.*$", "" }) -join "`n"
$oldMoonHome = $env:MOON_HOME
$oldPath = $env:Path
$oldFixture = $env:XH_MOON_CP_EVENT_FIXTURE
$oldResult = $env:XH_MOON_CP_EVENT_RESULT
try {
  $env:MOON_HOME = $moonHome
  $env:Path = "$(Split-Path -Parent $moon);$oldPath"
  $env:XH_MOON_CP_EVENT_FIXTURE = $fixture
  $env:XH_MOON_CP_EVENT_RESULT = $result
  Push-Location $packageRoot
  try {
    & $moon build --target native cmd/event-conformance
    if ($LASTEXITCODE -ne 0) {
      throw "event conformance build failed with $LASTEXITCODE"
    }
    $exe = Join-Path $packageRoot "_build\native\debug\build\cmd\event-conformance\event-conformance.exe"
    & $exe | Out-Host
    if ($LASTEXITCODE -ne 0) {
      throw "event conformance run failed with $LASTEXITCODE"
    }
  } finally {
    Pop-Location
  }
} finally {
  $env:MOON_HOME = $oldMoonHome
  $env:Path = $oldPath
  $env:XH_MOON_CP_EVENT_FIXTURE = $oldFixture
  $env:XH_MOON_CP_EVENT_RESULT = $oldResult
}

$raw = Get-Content -LiteralPath $result -Raw | ConvertFrom-Json
$enriched = [ordered]@{
  contract = $raw.contract
  version = $raw.version
  research = $raw.research
  implementation = $raw.implementation
  generatedAt = (Get-Date).ToUniversalTime().ToString("o")
  moonVersion = $moonVersion
  commit = $commit
  worktreeDirty = $worktreeDirty
  worktreeStatusCount = $worktreeStatus.Count
  fixture = "spec/events/fixtures/manifest.json"
  total = $raw.total
  pass = $raw.pass
  skip = $raw.skip
  fail = $raw.fail
  cases = @($raw.cases)
}
$jsonResult = ($enriched | ConvertTo-Json -Depth 12).Replace("`r`n", "`n")
[System.IO.File]::WriteAllText(
  $result,
  "$jsonResult`n",
  [System.Text.UTF8Encoding]::new($false)
)
Write-Output "result=$result"
