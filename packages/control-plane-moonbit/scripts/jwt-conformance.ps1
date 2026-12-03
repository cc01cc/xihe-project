[CmdletBinding()]
param()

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
$fixture = Join-Path $repoRoot "spec\fixtures\auth-policy\jwt-vectors.json"
$result = Join-Path $packageRoot "conformance\results\jwt-fixtures.json"
$oldMoonHome = $env:MOON_HOME
$oldPath = $env:Path
$oldFixture = $env:XH_MOON_CP_JWT_FIXTURE
$oldResult = $env:XH_MOON_CP_JWT_RESULT
try {
  $env:MOON_HOME = $moonHome
  $env:Path = "$(Split-Path -Parent $moon);$oldPath"
  $env:XH_MOON_CP_JWT_FIXTURE = $fixture
  $env:XH_MOON_CP_JWT_RESULT = $result
  Push-Location $packageRoot
  try {
    & $moon build --target native cmd/jwt-conformance
    if ($LASTEXITCODE -ne 0) {
      throw "jwt fixture build failed with $LASTEXITCODE"
    }
    $exe = Join-Path $packageRoot "_build\native\debug\build\cmd\jwt-conformance\jwt-conformance.exe"
    & $exe | Out-Host
    if ($LASTEXITCODE -ne 0) {
      throw "jwt fixture run failed with $LASTEXITCODE"
    }
  } finally {
    Pop-Location
  }
} finally {
  $env:MOON_HOME = $oldMoonHome
  $env:Path = $oldPath
  $env:XH_MOON_CP_JWT_FIXTURE = $oldFixture
  $env:XH_MOON_CP_JWT_RESULT = $oldResult
}
Write-Output "result=$result"
