[CmdletBinding()]
param(
  [string]$Version = "0.1.20261126"
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$moonHome = Join-Path $packageRoot ".toolchain\moon-home"
$moonBin = Join-Path $moonHome "bin"
$moonExe = Join-Path $moonBin "moon.exe"
$userMoonHome = Join-Path $HOME ".moon"
$userMoonExe = Join-Path $userMoonHome "bin\moon.exe"

function Update-MoonRegistry {
  $previousMoonHome = $env:MOON_HOME
  try {
    $env:MOON_HOME = $moonHome
    & $moonExe update
    if ($LASTEXITCODE -ne 0) {
      throw "moon update exited with $LASTEXITCODE"
    }
  } finally {
    $env:MOON_HOME = $previousMoonHome
  }
}

if (Test-Path -LiteralPath $moonExe) {
  $existing = (& $moonExe version --all | Out-String)
  if ($existing -match [regex]::Escape($Version)) {
    if (-not (Test-Path -LiteralPath (Join-Path $moonHome "registry"))) {
      Update-MoonRegistry
    }
    Write-Output "MoonBit toolchain already available at $moonHome"
    Write-Output $existing.Trim()
    exit 0
  }
}

if (Test-Path -LiteralPath $userMoonExe) {
  $existing = (& $userMoonExe version --all | Out-String)
  if ($existing -match [regex]::Escape($Version)) {
    $moonHome = $userMoonHome
    $moonBin = Join-Path $moonHome "bin"
    $moonExe = $userMoonExe
    if (-not (Test-Path -LiteralPath (Join-Path $moonHome "registry"))) {
      Update-MoonRegistry
    }
    Write-Output "Using user MoonBit toolchain at $moonHome"
    Write-Output $existing.Trim()
    exit 0
  }
}

$tempRoot = if (Test-Path -LiteralPath "G:\zeotmp") {
  Join-Path "G:\zeotmp" "task-1765"
} else {
  Join-Path ([System.IO.Path]::GetTempPath()) "xh-moonbit-1765"
}
New-Item -ItemType Directory -Force -Path $tempRoot | Out-Null
$installer = Join-Path $tempRoot "moon-install.ps1"
Invoke-WebRequest -UseBasicParsing `
  -Uri "https://cli.moonbitlang.com/install/powershell.ps1" `
  -OutFile $installer

$oldMoonHome = $env:MOON_HOME
$oldPath = $env:Path
$userPathBefore = [Environment]::GetEnvironmentVariable("PATH", "User")
try {
  $env:MOON_HOME = $moonHome
  Remove-Item Env:MOONBIT_INSTALL_VERSION -ErrorAction SilentlyContinue
  $env:Path = "$moonBin;$oldPath"
  & $installer
  if ($LASTEXITCODE -ne 0) {
    throw "MoonBit installer exited with $LASTEXITCODE"
  }
} finally {
  $env:MOON_HOME = $oldMoonHome
  $env:Path = $oldPath
}

$userPathAfter = [Environment]::GetEnvironmentVariable("PATH", "User")
if ($userPathAfter -ne $userPathBefore) {
  throw "MoonBit installer modified the user PATH; expected a workspace-local toolchain"
}
if (-not (Test-Path -LiteralPath $moonExe)) {
  throw "MoonBit installer did not produce $moonExe"
}

if (-not (Test-Path -LiteralPath (Join-Path $moonHome "registry"))) {
  Update-MoonRegistry
}
$actual = (& $moonExe version --all | Out-String)
if ($actual -notmatch [regex]::Escape($Version)) {
  throw "MoonBit latest has drifted from pinned $Version; refusing to continue: $($actual.Trim())"
}
Write-Output "MoonBit toolchain installed at $moonHome"
Write-Output $actual.Trim()
