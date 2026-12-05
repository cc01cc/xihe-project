param(
    [string]$TargetDir,
    [switch]$CheckOnly
)

$ErrorActionPreference = 'Stop'
$mavenArgs = @($args)

function Fail-TargetDir {
    param(
        [string]$Value,
        [string]$Reason
    )
    [Console]::Error.WriteLine("[cp-mvn] 非法 xihe.target.dir：'$Value'")
    [Console]::Error.WriteLine("[cp-mvn] 原因：$Reason")
    [Console]::Error.WriteLine("[cp-mvn] 正确写法示例（PowerShell）：")
    [Console]::Error.WriteLine("[cp-mvn]   & scripts/cp-mvn.ps1 -TargetDir C:/zeotmp/cp-build-a test-compile")
    [Console]::Error.WriteLine("[cp-mvn] 相对后缀只允许单段，例如 -Dxihe.target.dir=target-lane")
    exit 1
}

function Test-TargetDirValue {
    param([string]$Value)

    if ([string]::IsNullOrWhiteSpace($Value)) {
        Fail-TargetDir -Value $Value -Reason '值为空；请给出正斜杠绝对路径或单段相对后缀'
    }

    if (-not [regex]::IsMatch($Value, $TargetDirPattern)) {
        Fail-TargetDir -Value $Value -Reason '不符合 POM guard 的唯一判据：只接受 / 分隔绝对路径或单段相对后缀；拒绝反斜杠、私用区/控制字符、冒号与仓内多段相对路径'
    }
}

$repoRoot = Split-Path -Parent $PSScriptRoot
$pomPath = Join-Path $repoRoot 'packages/control-plane/pom.xml'
if (-not (Test-Path -LiteralPath $pomPath -PathType Leaf)) {
    [Console]::Error.WriteLine("[cp-mvn] 找不到 POM：$pomPath")
    exit 1
}
[xml]$pom = Get-Content -LiteralPath $pomPath -Raw
$regexNodes = @($pom.GetElementsByTagName('regex'))
if ($regexNodes.Count -ne 1) {
    [Console]::Error.WriteLine("[cp-mvn] POM guard regex 数量应为 1，实际为 $($regexNodes.Count)；拒绝启动 Maven")
    exit 1
}
$TargetDirPattern = $regexNodes[0].InnerText

$seenTargetDirArg = $false
for ($i = 0; $i -lt $mavenArgs.Count; $i++) {
    $arg = [string]$mavenArgs[$i]
    $prefix = '-Dxihe.target.dir='
    if ($arg.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        $value = $arg.Substring($prefix.Length)
        Test-TargetDirValue -Value $value
        if ($seenTargetDirArg) {
            Fail-TargetDir -Value $value -Reason '重复的 -Dxihe.target.dir；包装器只接受 -TargetDir 一个来源'
        }
        $seenTargetDirArg = $true
        [Console]::Out.WriteLine("[cp-mvn] xihe.target.dir 校验通过：$value（作为 Maven 透传参数）")
        continue
    }
    if ($arg.Equals('-Dxihe.target.dir', [StringComparison]::OrdinalIgnoreCase)) {
        Fail-TargetDir -Value $arg -Reason '必须写成 -Dxihe.target.dir=<值>，不能只给属性名'
    }
}

if ($null -ne $TargetDir -and $TargetDir -ne '') {
    if ($seenTargetDirArg) {
        Fail-TargetDir -Value $TargetDir -Reason '与透传的 -Dxihe.target.dir 重复；包装器只接受 -TargetDir 一个来源'
    }
    Test-TargetDirValue -Value $TargetDir
    [Console]::Out.WriteLine("[cp-mvn] xihe.target.dir 校验通过：$TargetDir")
}
else {
    [Console]::Error.WriteLine('[cp-mvn] 缺少 -TargetDir；例如：')
    [Console]::Error.WriteLine('[cp-mvn]   & scripts/cp-mvn.ps1 -TargetDir C:/zeotmp/cp-build-a test-compile')
    exit 1
}

if ($CheckOnly) {
    exit 0
}

function Resolve-ActiveDockerHost {
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $hostValue = (& docker context inspect --format '{{.Endpoints.docker.Host}}' 2>$null) -join ''
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($hostValue)) {
            return $null
        }
        return $hostValue.Trim()
    }
    catch {
        return $null
    }
    finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
}

# Testcontainers 2.0.x may persist NpipeSocketClientProviderStrategy in
# ~/.testcontainers.properties. That strategy hard-codes \\.\pipe\docker_engine,
# which is not necessarily the active Docker Desktop context (desktop-linux uses
# \\.\pipe\dockerDesktopLinuxEngine). Use the environment strategy and bind it to
# the active context so every surefire fork sees the same reachable daemon.
if ([string]::IsNullOrWhiteSpace($env:TESTCONTAINERS_DOCKER_CLIENT_STRATEGY)) {
    $env:TESTCONTAINERS_DOCKER_CLIENT_STRATEGY = 'org.testcontainers.dockerclient.EnvironmentAndSystemPropertyClientProviderStrategy'
}
if ([string]::IsNullOrWhiteSpace($env:DOCKER_HOST)) {
    $activeDockerHost = Resolve-ActiveDockerHost
    if ($null -ne $activeDockerHost) {
        $env:DOCKER_HOST = $activeDockerHost
        [Console]::Out.WriteLine("[cp-mvn] DOCKER_HOST 使用活动 context：$activeDockerHost")
    }
    else {
        [Console]::Error.WriteLine('[cp-mvn] 无法解析 Docker context endpoint；Testcontainers 集成测试可能失败')
    }
}

$mavenArgs = @("-Dxihe.target.dir=$TargetDir") + $mavenArgs
& mvn @mavenArgs
exit $LASTEXITCODE
