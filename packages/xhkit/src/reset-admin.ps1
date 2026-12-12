[CmdletBinding()]
param(
    [string]$Email = "admin@xihe.local",
    [string]$StackId,
    [switch]$DryRun,
    [switch]$WriteBack
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "../../..")).Path  # A03-xihe/
$cpDir = Join-Path $root "packages/control-plane"
$cpCache = Join-Path $cpDir "target/reset-admin-classpath.txt"

$effectiveStack = if ($StackId) { $StackId } elseif ($env:XIHE_STACK_ID) { $env:XIHE_STACK_ID } else { "stack-1" }
if ($effectiveStack -ne "stack-1") {
    Write-Host "[reset-admin] stack=$effectiveStack （经 stack-run env-json 派生目标库）"
    $derivedJson = node (Join-Path $root "packages/xhkit/src/stack-run.mts") env-json --stack $effectiveStack
    if ($LASTEXITCODE -ne 0) { Write-Error "stack-run env-json 失败（非法或未登记栈？）"; exit 2 }
    $derived = $derivedJson | ConvertFrom-Json
    $envMap = $derived.env
    if (-not $env:XIHE_PG_PORT -and $envMap.XIHE_PG_PORT) { $env:XIHE_PG_PORT = $envMap.XIHE_PG_PORT }
    if (-not $env:POSTGRES_DB -and $envMap.POSTGRES_DB) { $env:POSTGRES_DB = $envMap.POSTGRES_DB }
    if (-not $env:XIHE_CP_DATASOURCE_URL -and $envMap.XIHE_CP_DATASOURCE_URL) { $env:XIHE_CP_DATASOURCE_URL = $envMap.XIHE_CP_DATASOURCE_URL }
}

if (-not (Test-Path $cpCache) -or (Get-Item $cpCache).LastWriteTime -lt (Get-Item (Join-Path $cpDir "pom.xml")).LastWriteTime) {
    Write-Host "[reset-admin] 导出 maven classpath ..."
    Push-Location $cpDir
    try {
        mvn -q dependency:build-classpath "-Dmdep.outputFile=target/reset-admin-classpath.txt"
        if ($LASTEXITCODE -ne 0) { Write-Error "classpath 导出失败"; exit 1 }
    }
    finally {
        Pop-Location
    }
}
$classpath = (Get-Content $cpCache -Raw).Trim()

$javaArgs = @("--class-path=$classpath", (Join-Path $cpDir "scripts/ResetAdmin.java"), "--email", $Email)
$resolvedPassword = $null
$passwordSource = "unknown"
if ($env:XIHE_RESET_ADMIN_PASSWORD) {
    $resolvedPassword = $env:XIHE_RESET_ADMIN_PASSWORD.Trim()
    $passwordSource = "env"
} elseif ($DryRun) {
    $prevRoot = $env:XIHE_CHECKOUT_ROOT
    $env:XIHE_CHECKOUT_ROOT = $root
    try {
        $dryDesc = (node (Join-Path $root "packages/xhkit/src/lib/dev-admin-password.mts") --describe) | ConvertFrom-Json
        $passwordSource = "single-source:" + $dryDesc.source
    }
    catch {
        $dryDesc = $null
        Write-Warning "[reset-admin] dry-run 无法读取单源解析结果（--describe 失败）：$($_.Exception.Message)"
    }
    finally {
        if ($null -eq $prevRoot) { Remove-Item Env:XIHE_CHECKOUT_ROOT -ErrorAction SilentlyContinue } else { $env:XIHE_CHECKOUT_ROOT = $prevRoot }
    }
} elseif (-not $DryRun) {
    $resolvedPassword = (node (Join-Path $root "packages/xhkit/src/lib/dev-admin-password.mts") --ensure)
    if ($LASTEXITCODE -ne 0 -or -not $resolvedPassword) {
        Write-Error "[reset-admin] 解析 dev 管理员密码失败（--ensure 非 0）"
        exit 2
    }
    $resolvedPassword = $resolvedPassword.Trim()
    $passwordSource = "single-source"
}
if ($resolvedPassword) { $env:XIHE_RESET_ADMIN_PASSWORD = $resolvedPassword }
if ($DryRun) { $javaArgs += "--dry-run" }

java @javaArgs
if ($LASTEXITCODE -ne 0) { Write-Error "java 执行失败 (exit=$LASTEXITCODE)"; exit $LASTEXITCODE }

if ($DryRun -and $dryDesc) {
    Write-Host ("[reset-admin] dry-run: 实际来源 source={0} hasFile={1}（上面 java 的 not-provided 只表示未传值，本轮不会生成）；值不打印" -f $dryDesc.source, $dryDesc.hasFile)
}

if ($WriteBack -and -not $DryRun -and $resolvedPassword) {
    $written = $resolvedPassword | node (Join-Path $root "packages/xhkit/src/lib/dev-admin-password.mts") --write-stdin
    if ($LASTEXITCODE -eq 0 -and $written) {
        Write-Host "[reset-admin] written=.local/dev/admin-password (source=$passwordSource；值不打印)"
    }
    else {
        Write-Warning "[reset-admin] 写回 .local/dev/admin-password 失败（DB 已更新，文件未同步 —— 下次 start 会以现有来源为准）"
    }
}
