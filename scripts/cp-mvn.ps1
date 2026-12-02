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

    for ($i = 0; $i -lt $Value.Length; $i++) {
        $category = [System.Globalization.CharUnicodeInfo]::GetUnicodeCategory($Value[$i])
        if ($category -eq [System.Globalization.UnicodeCategory]::Control -or
            $category -eq [System.Globalization.UnicodeCategory]::Format -or
            $category -eq [System.Globalization.UnicodeCategory]::Surrogate -or
            $category -eq [System.Globalization.UnicodeCategory]::PrivateUse -or
            $category -eq [System.Globalization.UnicodeCategory]::OtherNotAssigned) {
            Fail-TargetDir -Value $Value -Reason '含控制字符、格式字符或私用区字符（Git Bash 常把反斜杠转义成这样）'
        }
    }

    if ($Value.Contains('\')) {
        Fail-TargetDir -Value $Value -Reason '含反斜杠；Maven 只接受正斜杠。Git Bash 会把 H:\... 转义成 H: + 控制/私用区字符'
    }

    $colon = $Value.IndexOf(':')
    if ($colon -ge 0) {
        if ($colon -ne 1 -or $Value.Length -lt 4 -or
            -not [char]::IsLetter($Value[0]) -or
            $Value[2] -ne '/') {
            Fail-TargetDir -Value $Value -Reason '冒号只允许出现在盘符后且紧跟 /，例如 C:/path；其他冒号一律拒绝'
        }
        if ($Value.IndexOf(':', 2) -ge 0) {
            Fail-TargetDir -Value $Value -Reason '路径中只允许一个盘符冒号'
        }
        return
    }

    if ($Value.StartsWith('/')) {
        if ($Value.Length -lt 2 -or $Value.Contains('//')) {
            Fail-TargetDir -Value $Value -Reason '绝对路径必须以单斜杠开头且不能为空'
        }
        return
    }

    if ($Value.Contains('/')) {
        Fail-TargetDir -Value $Value -Reason '相对后缀只允许单段；多段相对路径会落进仓库，例如 a/b 或 ../x'
    }
    if ($Value.StartsWith('.')) {
        Fail-TargetDir -Value $Value -Reason '相对后缀不能以 . 开头（拒绝 ./x 与 ../x）'
    }
}

for ($i = 0; $i -lt $mavenArgs.Count; $i++) {
    $arg = [string]$mavenArgs[$i]
    $prefix = '-Dxihe.target.dir='
    if ($arg.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        $value = $arg.Substring($prefix.Length)
        Test-TargetDirValue -Value $value
        [Console]::Out.WriteLine("[cp-mvn] xihe.target.dir 校验通过：$value")
        continue
    }
    if ($arg.Equals('-Dxihe.target.dir', [StringComparison]::OrdinalIgnoreCase)) {
        Fail-TargetDir -Value $arg -Reason '必须写成 -Dxihe.target.dir=<值>，不能只给属性名'
    }
}

if ($null -ne $TargetDir -and $TargetDir -ne '') {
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

$mavenArgs = @("-Dxihe.target.dir=$TargetDir") + $mavenArgs
& mvn @mavenArgs
exit $LASTEXITCODE
