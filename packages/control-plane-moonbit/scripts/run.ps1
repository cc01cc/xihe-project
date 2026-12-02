[CmdletBinding()]
param(
  [string]$Address = ""
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$repoRoot = (Resolve-Path (Join-Path $packageRoot "..\..")).Path
$artifact = Join-Path $packageRoot "_build\native\release\build\cmd\main\main.exe"

if (-not $env:XH_MOON_CP_RESEARCH_TOKEN) {
  throw "Set XH_MOON_CP_RESEARCH_TOKEN before starting the research server."
}
if (-not (Test-Path -LiteralPath $artifact)) {
  & (Join-Path $PSScriptRoot "build.ps1")
}
if ($Address) {
  $env:XH_MOON_CP_ADDR = $Address
}
$env:XH_MOON_CP_COMMIT = (& git -C $repoRoot rev-parse HEAD).Trim()
$versionLine = Select-String -LiteralPath (Join-Path $packageRoot "moon.mod") `
  -Pattern '^version = "(.+)"$' | Select-Object -First 1
if ($versionLine) {
  $env:XH_MOON_CP_VERSION = $versionLine.Matches[0].Groups[1].Value
}

& $artifact
exit $LASTEXITCODE
