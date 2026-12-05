[CmdletBinding()]
param(
  [switch]$SkipBuild,
  [int]$RequestTimeoutSec = 3,
  [string]$ResultPath,
  [string]$TempRoot
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$repoRoot = (Resolve-Path (Join-Path $packageRoot "..\..")).Path
$artifact = Join-Path $packageRoot "_build\native\release\build\cmd\main\main.exe"
$fixturePath = Join-Path $packageRoot "conformance\fixtures\http-basic.json"
$resultPath = if ([string]::IsNullOrWhiteSpace($ResultPath)) {
  Join-Path $packageRoot "conformance\results\http-basic.json"
} elseif ([System.IO.Path]::IsPathRooted($ResultPath)) {
  [System.IO.Path]::GetFullPath($ResultPath)
} else {
  [System.IO.Path]::GetFullPath((Join-Path $packageRoot $ResultPath))
}
$tempRoot = if ([string]::IsNullOrWhiteSpace($TempRoot)) {
  if (Test-Path -LiteralPath "G:\zeotmp") {
    Join-Path "G:\zeotmp" "task-1765"
  } else {
    Join-Path ([System.IO.Path]::GetTempPath()) "xh-moonbit-1765"
  }
} elseif ([System.IO.Path]::IsPathRooted($TempRoot)) {
  [System.IO.Path]::GetFullPath($TempRoot)
} else {
  [System.IO.Path]::GetFullPath((Join-Path $packageRoot $TempRoot))
}
New-Item -ItemType Directory -Force -Path $tempRoot | Out-Null
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $resultPath) | Out-Null

if (-not $SkipBuild) {
  & (Join-Path $PSScriptRoot "build.ps1")
  if ($LASTEXITCODE -ne 0) {
    throw "build failed"
  }
}
if (-not (Test-Path -LiteralPath $artifact)) {
  throw "artifact missing: $artifact"
}

$localMoon = Join-Path $packageRoot ".toolchain\moon-home\bin\moon.exe"
$userMoon = Join-Path $HOME ".moon\bin\moon.exe"
if ($env:XH_MOONBIT_HOME) {
  $moon = Join-Path $env:XH_MOONBIT_HOME "bin\moon.exe"
} elseif (Test-Path -LiteralPath $localMoon) {
  $moon = $localMoon
} elseif ($env:MOON_HOME) {
  $moon = Join-Path $env:MOON_HOME "bin\moon.exe"
} elseif (Test-Path -LiteralPath $userMoon) {
  $moon = $userMoon
} else {
  $command = Get-Command moon -ErrorAction SilentlyContinue
  if ($command) {
    $moon = $command.Source
  }
}
$moonVersion = if (Test-Path -LiteralPath $moon) {
  $raw = (& $moon version --all | Out-String)
  (($raw -split "`r?`n") | ForEach-Object {
    $_ -replace "\s+[A-Za-z]:\\.*$", ""
  }) -join "`n"
} else {
  "UNMEASURED"
}
$commit = (& git -C $repoRoot rev-parse HEAD).Trim()
$fixture = Get-Content -LiteralPath $fixturePath -Raw | ConvertFrom-Json
$token = "research-token"

function Get-FreePort {
  $listener = [System.Net.Sockets.TcpListener]::new(
    [System.Net.IPAddress]::Loopback,
    0
  )
  $listener.Start()
  try {
    return ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
  } finally {
    $listener.Stop()
  }
}

function Start-ResearchServer {
  param(
    [string]$Address,
    [int]$MaxRequests,
    [AllowNull()][string]$BuildCommit,
    [string]$Tag
  )
  $oldToken = $env:XH_MOON_CP_RESEARCH_TOKEN
  $oldCommit = $env:XH_MOON_CP_COMMIT
  $oldAddress = $env:XH_MOON_CP_ADDR
  $oldMax = $env:XH_MOON_CP_MAX_REQUESTS
  $stdout = Join-Path $tempRoot "$Tag.stdout.log"
  $stderr = Join-Path $tempRoot "$Tag.stderr.log"
  try {
    $env:XH_MOON_CP_RESEARCH_TOKEN = $token
    if ($null -eq $BuildCommit) {
      Remove-Item Env:XH_MOON_CP_COMMIT -ErrorAction SilentlyContinue
    } else {
      $env:XH_MOON_CP_COMMIT = $BuildCommit
    }
    $env:XH_MOON_CP_ADDR = $Address
    $env:XH_MOON_CP_MAX_REQUESTS = "$MaxRequests"
    $process = Start-Process -FilePath $artifact -PassThru -WindowStyle Hidden `
      -RedirectStandardOutput $stdout -RedirectStandardError $stderr
  } finally {
    $env:XH_MOON_CP_RESEARCH_TOKEN = $oldToken
    $env:XH_MOON_CP_COMMIT = $oldCommit
    $env:XH_MOON_CP_ADDR = $oldAddress
    $env:XH_MOON_CP_MAX_REQUESTS = $oldMax
  }
  return [pscustomobject]@{
    Process = $process
    Stdout = $stdout
    Stderr = $stderr
  }
}

function Get-ResponseText {
  param($Response)
  if ($Response.Content -is [byte[]]) {
    return [System.Text.Encoding]::UTF8.GetString($Response.Content)
  }
  return [string]$Response.Content
}

function Get-ContentType {
  param($Response)
  return (@($Response.Headers["Content-Type"]) -join ",")
}

function Get-ResponseHeaderValue {
  param($Response, [string]$Name)
  return (@($Response.Headers[$Name]) -join ",")
}

function Get-JsonPath {
  param($Value, [string]$Path)
  $current = $Value
  foreach ($segment in $Path.Split(".")) {
    if ($null -eq $current) {
      return $null
    }
    $property = $current.PSObject.Properties[$segment]
    if ($null -eq $property) {
      return $null
    }
    $current = $property.Value
  }
  return $current
}

function Test-JsonPath {
  param($Value, [string]$Path)
  $current = $Value
  foreach ($segment in $Path.Split(".")) {
    if ($null -eq $current) {
      return $false
    }
    $property = $current.PSObject.Properties[$segment]
    if ($null -eq $property) {
      return $false
    }
    $current = $property.Value
  }
  return $true
}

function Invoke-ResearchGet {
  param(
    [string]$BaseUri,
    [string]$Path,
    [string]$Method = "GET",
    [bool]$Auth = $true,
    [AllowNull()][string]$AuthHeader
  )
  $headers = @{}
  if ($Auth) {
    $headers.Authorization = "Bearer $token"
  } elseif ($null -ne $AuthHeader -and $AuthHeader -ne "") {
    $headers.Authorization = $AuthHeader
  }
  $response = Invoke-WebRequest -UseBasicParsing -SkipHttpErrorCheck `
    -Uri "$BaseUri$Path" -Method $Method -Headers $headers `
    -TimeoutSec $RequestTimeoutSec
  $text = Get-ResponseText $response
  $json = $null
  try {
    $json = $text | ConvertFrom-Json
  } catch {
    $json = $null
  }
  return [pscustomobject]@{
    Response = $response
    Text = $text
    Json = $json
  }
}

function Wait-Health {
  param([string]$BaseUri, [int]$TimeoutSec = 10)
  $deadline = (Get-Date).AddSeconds($TimeoutSec)
  while ((Get-Date) -lt $deadline) {
    try {
      $response = Invoke-WebRequest -UseBasicParsing `
        -Uri "$BaseUri/api/v1/health" -TimeoutSec 1
      if ($response.StatusCode -eq 200) {
        return $true
      }
    } catch {
    }
  }
  return $false
}

function Invoke-FixtureCase {
  param([string]$BaseUri, $Case, [string]$Commit)
  $isSkip = [bool]($Case.skip -and $Case.required -eq $false)
  $headers = @{}
  $sentRequestId = $null
  if ($Case.auth) {
    $headers.Authorization = "Bearer $token"
  } elseif ($Case.authHeader) {
    $headers.Authorization = [string]$Case.authHeader
  }
  if ($Case.requestIdHeader) {
    $requestIdValue = [string]$Case.requestIdHeader.value
    if ($null -ne $Case.requestIdHeader.repeat) {
      $requestIdValue = $requestIdValue * [int]$Case.requestIdHeader.repeat
    }
    $sentRequestId = $requestIdValue
    $headers["X-Request-Id"] = $requestIdValue
  }
  $response = Invoke-WebRequest -UseBasicParsing -SkipHttpErrorCheck `
    -Uri "$BaseUri$($Case.path)" -Method $Case.method -Headers $headers `
    -TimeoutSec $RequestTimeoutSec
  $text = Get-ResponseText $response
  $json = $null
  try {
    $json = $text | ConvertFrom-Json
  } catch {
    $json = $null
  }
  $failures = [System.Collections.Generic.List[string]]::new()
  if ($response.StatusCode -ne $Case.expect.status) {
    $failures.Add("status $($response.StatusCode) != $($Case.expect.status)")
  }
  $contentType = Get-ContentType $response
  if ($Case.expect.contentType -and
    -not $contentType.StartsWith($Case.expect.contentType)) {
    $failures.Add("content-type $contentType != $($Case.expect.contentType)")
  }
  foreach ($path in @($Case.expect.required)) {
    if ($path -and -not (Test-JsonPath $json $path)) {
      $failures.Add("missing field $path")
    }
  }
  if ($Case.expect.equals) {
    foreach ($property in $Case.expect.equals.PSObject.Properties) {
      $actual = Get-JsonPath $json $property.Name
      if ("$actual" -ne "$($property.Value)") {
        $failures.Add("$($property.Name) '$actual' != '$($property.Value)'")
      }
    }
  }
  if ($Case.expect.equalsEnv) {
    foreach ($property in $Case.expect.equalsEnv.PSObject.Properties) {
      $actual = Get-JsonPath $json $property.Name
      $expected = if ($property.Value -eq "XH_MOON_CP_COMMIT") {
        $Commit
      } else {
        [Environment]::GetEnvironmentVariable($property.Value)
      }
      if ("$actual" -ne "$expected") {
        $failures.Add("$($property.Name) '$actual' != env $($property.Value)")
      }
    }
  }
  if ($Case.expect.requestId) {
    $expectedRequestId = $Case.expect.requestId
    $actualRequestId = Get-ResponseHeaderValue $response "X-Request-Id"
    if ([string]::IsNullOrEmpty($actualRequestId)) {
      $failures.Add("missing response header X-Request-Id")
    }
    $equalsProperty = $expectedRequestId.PSObject.Properties["equals"]
    if ($null -ne $equalsProperty -and
      $actualRequestId -ne [string]$equalsProperty.Value) {
      $failures.Add(
        "X-Request-Id '$actualRequestId' != '$($equalsProperty.Value)'"
      )
    }
    $matchesSentProperty = $expectedRequestId.PSObject.Properties["matchesSent"]
    if ($null -ne $matchesSentProperty -and $matchesSentProperty.Value -and
      $actualRequestId -ne $sentRequestId) {
      $failures.Add(
        "X-Request-Id '$actualRequestId' != sent '$sentRequestId'"
      )
    }
    $uuidProperty = $expectedRequestId.PSObject.Properties["uuidV4"]
    if ($null -ne $uuidProperty -and $uuidProperty.Value -and
      $actualRequestId -notmatch
        '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$') {
      $failures.Add("X-Request-Id '$actualRequestId' is not uuid v4")
    }
    $matchesBodyProperty = $expectedRequestId.PSObject.Properties["matchesBody"]
    if ($null -ne $matchesBodyProperty -and $matchesBodyProperty.Value) {
      $bodyRequestId = [string](Get-JsonPath $json "requestId")
      if ($bodyRequestId -ne $actualRequestId) {
        $failures.Add(
          "body.requestId '$bodyRequestId' != X-Request-Id '$actualRequestId'"
        )
      }
    }
  }
  return [pscustomobject]@{
    id = $Case.id
    status = if ($failures.Count -gt 0) {
      "FAIL"
    } elseif ($isSkip) {
      "SKIP"
    } else {
      "PASS"
    }
    httpStatus = $response.StatusCode
    contentType = $contentType
    body = $json
    failures = @($failures)
    skipReason = if ($isSkip) { [string]$Case.skip } else { $null }
  }
}

$results = [ordered]@{
  version = 1
  generatedAt = (Get-Date).ToUniversalTime().ToString("o")
  moonVersion = $moonVersion
  commit = $commit
  cases = @()
  negatives = @()
}

$fixtureCases = @($fixture.cases)

$port = Get-FreePort
$baseUri = "http://127.0.0.1:$port"
$caseCount = $fixtureCases.Count
$server = Start-ResearchServer -Address "127.0.0.1:$port" `
  -MaxRequests (1 + $caseCount) -BuildCommit $commit -Tag "conformance"
try {
  if (-not (Wait-Health $baseUri)) {
    throw "research server did not become ready"
  }
  foreach ($case in $fixtureCases) {
    $results.cases += Invoke-FixtureCase $baseUri $case $commit
  }
  $exited = $server.Process.WaitForExit(5000)
  if (-not $exited) {
    Stop-Process -Id $server.Process.Id -Force
    $results.negatives += [pscustomobject]@{
      id = "bounded-shutdown"
      status = "FAIL"
      detail = "server did not exit after $($caseCount + 1) requests"
    }
  } elseif ($server.Process.ExitCode -ne 0) {
    $results.negatives += [pscustomobject]@{
      id = "bounded-shutdown"
      status = "FAIL"
      detail = "server exit $($server.Process.ExitCode)"
    }
  } else {
    $results.negatives += [pscustomobject]@{
      id = "bounded-shutdown"
      status = "PASS"
      detail = "server closed after $($caseCount + 1) requests"
    }
  }
} finally {
  if (-not $server.Process.HasExited) {
    Stop-Process -Id $server.Process.Id -Force
  }
}

$missingPort = Get-FreePort
$missingBaseUri = "http://127.0.0.1:$missingPort"
$missing = Start-ResearchServer -Address "127.0.0.1:$missingPort" `
  -MaxRequests 3 -BuildCommit $null -Tag "missing-metadata"
try {
  if (-not (Wait-Health $missingBaseUri)) {
    throw "missing-metadata server did not become ready"
  }
  $version = Invoke-ResearchGet $missingBaseUri "/api/v1/version" "GET" $true
  $status = Invoke-ResearchGet $missingBaseUri "/api/v1/status" "GET" $true
  $missingFailures = [System.Collections.Generic.List[string]]::new()
  if ($null -ne $version.Json.commit) {
    $missingFailures.Add("version.commit is not null")
  }
  if ($null -ne $version.Json.modules.cp.commit) {
    $missingFailures.Add("modules.cp.commit is not null")
  }
  if (-not $status.Json.research) {
    $missingFailures.Add("status.research is not true")
  }
  $cpDetail = [string]$status.Json.services[0].detail
  if (-not $cpDetail.Contains("build metadata missing")) {
    $missingFailures.Add("status detail does not report missing metadata")
  }
  $missing.Process.WaitForExit(5000) | Out-Null
  $results.negatives += [pscustomobject]@{
    id = "missing-build-metadata"
    status = if ($missingFailures.Count -eq 0) { "PASS" } else { "FAIL" }
    detail = if ($missingFailures.Count -eq 0) {
      "commit is null and status is degraded"
    } else {
      @($missingFailures) -join "; "
    }
  }
} finally {
  if (-not $missing.Process.HasExited) {
    Stop-Process -Id $missing.Process.Id -Force
  }
}

$listener = [System.Net.Sockets.TcpListener]::new(
  [System.Net.IPAddress]::Loopback,
  0
)
$listener.Start()
try {
  $conflictPort = ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
  $conflict = Start-ResearchServer -Address "127.0.0.1:$conflictPort" `
    -MaxRequests 1 -BuildCommit $commit -Tag "port-conflict"
  $conflictExited = $conflict.Process.WaitForExit(5000)
  $stdout = if (Test-Path -LiteralPath $conflict.Stdout) {
    Get-Content -LiteralPath $conflict.Stdout -Raw
  } else {
    ""
  }
  $conflictFailures = [System.Collections.Generic.List[string]]::new()
  if (-not $conflictExited) {
    Stop-Process -Id $conflict.Process.Id -Force
    $conflictFailures.Add("server did not exit on port conflict")
  } elseif ($conflict.Process.ExitCode -eq 0) {
    $conflictFailures.Add("server exited 0 on port conflict")
  }
  if (-not $stdout.Contains("server failed")) {
    $conflictFailures.Add("failure was not reported")
  }
  $results.negatives += [pscustomobject]@{
    id = "port-conflict"
    status = if ($conflictFailures.Count -eq 0) { "PASS" } else { "FAIL" }
    detail = if ($conflictFailures.Count -eq 0) {
      "bind failure surfaced as a nonzero exit"
    } else {
      @($conflictFailures) -join "; "
    }
  }
} finally {
  $listener.Stop()
}

$json = ($results | ConvertTo-Json -Depth 12).Replace("`r`n", "`n")
[System.IO.File]::WriteAllText(
  $resultPath,
  "$json`n",
  [System.Text.UTF8Encoding]::new($false)
)

$all = @($results.cases) + @($results.negatives)
$failed = @($all | Where-Object { $_.status -eq "FAIL" })
$skipped = @($all | Where-Object { $_.status -eq "SKIP" })
$passed = @($all | Where-Object { $_.status -eq "PASS" })
Write-Output "results=$resultPath"
Write-Output "passed=$($passed.Count) skipped=$($skipped.Count) failed=$($failed.Count)"
if ($skipped.Count -gt 0) {
  $skipped | ForEach-Object {
    Write-Output "SKIP $($_.id): $($_.skipReason)"
  }
}
if ($failed.Count -gt 0) {
  $failed | ForEach-Object {
    $detail = if ($_.detail) { $_.detail } else { @($_.failures) -join "; " }
    Write-Output "FAIL $($_.id): $detail"
  }
  exit 1
}
