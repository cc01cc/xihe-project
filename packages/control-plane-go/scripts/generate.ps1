[CmdletBinding()]
param(
    [switch]$Check
)

$ErrorActionPreference = "Stop"
$ModuleRoot = Split-Path -Parent $PSScriptRoot
$RepoRoot = Split-Path -Parent (Split-Path -Parent $ModuleRoot)
$SpecPath = Join-Path $RepoRoot "spec/protocol/http/openapi.yaml"
$SpecHashPath = Join-Path $ModuleRoot "config/spec.sha256"
$GeneratedHashPath = Join-Path $ModuleRoot "config/generated.sha256"
$GeneratedRelative = "internal/openapi/api.gen.go"
$GeneratedPath = Join-Path $ModuleRoot $GeneratedRelative
$SpecArg = "../../spec/protocol/http/openapi.yaml"

function Get-Sha256([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Missing file: $Path"
    }
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Read-ExpectedHash([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Missing hash manifest: $Path"
    }
    $line = (Get-Content -LiteralPath $Path -Raw).Trim()
    if ($line -notmatch '^([0-9a-f]{64})(?:\s{2}.*)?$') {
        throw "Invalid hash manifest: $Path"
    }
    return $Matches[1]
}

function Invoke-Codegen([string]$OutputPath) {
    Push-Location $ModuleRoot
    try {
        & go tool oapi-codegen `
            --config config/oapi-codegen.yaml `
            -o $OutputPath `
            $SpecArg
        if ($LASTEXITCODE -ne 0) {
            throw "oapi-codegen failed with exit code $LASTEXITCODE"
        }
    }
    finally {
        Pop-Location
    }
}

function Write-HashManifest([string]$Path, [string]$Relative, [string]$Hash) {
    $content = "$Hash  $Relative`n"
    [System.IO.File]::WriteAllText($Path, $content, [System.Text.UTF8Encoding]::new($false))
}

$specHash = Get-Sha256 $SpecPath

if ($Check) {
    $expectedSpecHash = Read-ExpectedHash $SpecHashPath
    if ($specHash -ne $expectedSpecHash) {
        throw "Spec hash changed: expected $expectedSpecHash, got $specHash"
    }
    $expectedGeneratedHash = Read-ExpectedHash $GeneratedHashPath
    $currentGeneratedHash = Get-Sha256 $GeneratedPath
    if ($currentGeneratedHash -ne $expectedGeneratedHash) {
        throw "Checked-in generated code hash changed: expected $expectedGeneratedHash, got $currentGeneratedHash"
    }

    $tempRoot = if ($env:XH_GO_CP_TMP) {
        $env:XH_GO_CP_TMP
    }
    else {
        Join-Path ([System.IO.Path]::GetTempPath()) "xh-control-plane-go-codegen-check"
    }
    New-Item -ItemType Directory -Force -Path $tempRoot | Out-Null
    $tempGenerated = Join-Path $tempRoot "api.gen.go"
    Invoke-Codegen $tempGenerated
    $tempHash = Get-Sha256 $tempGenerated
    if ($tempHash -ne $currentGeneratedHash) {
        throw "Codegen is not reproducible: checked-in $currentGeneratedHash, regenerated $tempHash"
    }
    Write-Output "PASS spec=$specHash generated=$currentGeneratedHash"
    exit 0
}

Invoke-Codegen $GeneratedPath
$generatedHash = Get-Sha256 $GeneratedPath
Write-HashManifest $SpecHashPath $SpecArg $specHash
Write-HashManifest $GeneratedHashPath $GeneratedRelative $generatedHash
Write-Output "GENERATED spec=$specHash generated=$generatedHash"
