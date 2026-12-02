[CmdletBinding()]
param(
  [switch]$CheckOnly
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$localMoonHome = Join-Path $packageRoot ".toolchain\moon-home"
$localMoon = Join-Path $localMoonHome "bin\moon.exe"
$userMoonHome = Join-Path $HOME ".moon"
$userMoon = Join-Path $userMoonHome "bin\moon.exe"

if ($env:XH_MOONBIT_HOME) {
  $moonHome = $env:XH_MOONBIT_HOME
  $moon = Join-Path $moonHome "bin\moon.exe"
  if (-not (Test-Path -LiteralPath $moon)) {
    throw "XH_MOONBIT_HOME does not contain bin\moon.exe: $moonHome"
  }
} elseif (Test-Path -LiteralPath $localMoon) {
  $moon = $localMoon
  $moonHome = $localMoonHome
} elseif ($env:MOON_HOME) {
  $moon = Join-Path $env:MOON_HOME "bin\moon.exe"
  $moonHome = $env:MOON_HOME
} elseif (Test-Path -LiteralPath $userMoon) {
  $moon = $userMoon
  $moonHome = $userMoonHome
} else {
  $command = Get-Command moon -ErrorAction SilentlyContinue
  if ($null -eq $command) {
    throw "moon not found. Set XH_MOONBIT_HOME or run scripts/bootstrap-toolchain.ps1."
  }
  $moon = $command.Source
  $moonHome = Split-Path -Parent (Split-Path -Parent $moon)
}

$oldMoonHome = $env:MOON_HOME
$oldPath = $env:Path
try {
  $env:MOON_HOME = $moonHome
  $env:Path = "$(Split-Path -Parent $moon);$oldPath"
  Push-Location $packageRoot
  try {
    & $moon check --deny-warn --target native
    if ($LASTEXITCODE -ne 0) {
      throw "moon check failed with $LASTEXITCODE"
    }
    if ($CheckOnly) {
      exit 0
    }
    & $moon test --target native
    if ($LASTEXITCODE -ne 0) {
      throw "moon test failed with $LASTEXITCODE"
    }
    & $moon build --release --target native
    if ($LASTEXITCODE -ne 0) {
      throw "moon build failed with $LASTEXITCODE"
    }
  } finally {
    Pop-Location
  }
} finally {
  $env:MOON_HOME = $oldMoonHome
  $env:Path = $oldPath
}

$artifact = Join-Path $packageRoot "_build\native\release\build\cmd\main\main.exe"
if (-not (Test-Path -LiteralPath $artifact)) {
  throw "build artifact missing: $artifact"
}
Write-Output "artifact=$artifact"
