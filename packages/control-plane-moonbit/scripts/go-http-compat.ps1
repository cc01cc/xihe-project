[CmdletBinding()]
param(
  [switch]$SkipBuild,
  [string]$ResultPath,
  [string]$TempRoot
)

$ErrorActionPreference = "Stop"
$packageRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$repoRoot = (Resolve-Path (Join-Path $packageRoot "..\..")).Path
$artifact = Join-Path $packageRoot "_build\native\release\build\cmd\main\main.exe"
$fixturePath = Join-Path $repoRoot "packages\control-plane-go\conformance\fixtures\http-basic.json"
$resultPath = if ([string]::IsNullOrWhiteSpace($ResultPath)) {
  Join-Path $packageRoot "conformance\results\go-http-compat.json"
} elseif ([System.IO.Path]::IsPathRooted($ResultPath)) {
  [System.IO.Path]::GetFullPath($ResultPath)
} else {
  [System.IO.Path]::GetFullPath((Join-Path $packageRoot $ResultPath))
}
$tempRoot = if ([string]::IsNullOrWhiteSpace($TempRoot)) {
  if (Test-Path -LiteralPath "G:\zeotmp") {
    Join-Path "G:\zeotmp" "task-1767"
  } else {
    Join-Path ([System.IO.Path]::GetTempPath()) "xh-moonbit-1767"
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
if (-not (Test-Path -LiteralPath $fixturePath)) {
  throw "Go HTTP fixture missing: $fixturePath"
}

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

function Get-JsonPath {
  param($Value, [string]$Path)
  $current = $Value
  foreach ($segment in $Path.Split(".")) {
    if ($null -eq $current) {
      return $null
    }
    if ($current -is [System.Array]) {
      $index = 0
      if (-not [int]::TryParse($segment, [ref]$index)) {
        return $null
      }
      if ($index -lt 0 -or $index -ge $current.Count) {
        return $null
      }
      $current = $current[$index]
      continue
    }
    $property = $current.PSObject.Properties[$segment]
    if ($null -eq $property) {
      return $null
    }
    $current = $property.Value
  }
  return $current
}

function Get-HeaderValue {
  param($Headers, [string]$Name)
  foreach ($key in $Headers.Keys) {
    if ([string]::Equals($key, $Name, [StringComparison]::OrdinalIgnoreCase)) {
      return (@($Headers[$key]) -join ",")
    }
  }
  return ""
}

function Test-NonEmpty {
  param($Value)
  if ($null -eq $Value) {
    return $false
  }
  if ($Value -is [string]) {
    return $Value.Length -gt 0
  }
  if ($Value -is [System.Array]) {
    return $Value.Count -gt 0
  }
  return $true
}

function Get-KnownDifference {
  param([string]$Name, [string[]]$Failures)
  if ($Name -eq "health is public") {
    $unexpected = @($Failures | Where-Object {
      -not $_.StartsWith("service '") -or
      -not $_.EndsWith("xh-go-cp-research'")
    })
    if ($unexpected.Count -eq 0) {
      return "service identity differs by implementation (Go=xh-go-cp-research, MoonBit=xh-moonbit-cp-research)"
    }
  }
  if ($Name -eq "invalid request id is replaced") {
    if ($Failures.Count -eq 1 -and
      $Failures[0].StartsWith("header X-Request-ID still equals")) {
      return "Go validates request-id characters; Java and MoonBit preserve any non-blank value up to 128 chars"
    }
  }
  if ($Name -eq "unimplemented system ingress is explicit") {
    $statusDiff = @($Failures | Where-Object {
      $_ -match "^status '?405'? != '?501'?$"
    }).Count
    $codeDiff = @($Failures | Where-Object { $_ -match "^\s*code 'METHOD_NOT_ALLOWED' != 'UNSUPPORTED'$" }).Count
    if ($Failures.Count -eq 3 -and $statusDiff -eq 2 -and $codeDiff -eq 1) {
      return "MoonBit has no generated-route catalog; non-GET routes are uniformly 405 instead of Go's 501"
    }
  }
  if ($Name -eq "generated but unimplemented operation is explicit") {
    $statusDiff = @($Failures | Where-Object {
      $_ -match "^status '?404'? != '?501'?$"
    }).Count
    $codeDiff = @($Failures | Where-Object { $_ -match "^\s*code 'NOT_FOUND' != 'UNSUPPORTED'$" }).Count
    if ($Failures.Count -eq 3 -and $statusDiff -eq 2 -and $codeDiff -eq 1) {
      return "MoonBit has no generated-route catalog; unknown GET routes are 404 instead of Go's 501"
    }
  }
  return $null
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
  $moon = if ($command) { $command.Source } else { $null }
}
$moonVersion = if ($moon -and (Test-Path -LiteralPath $moon)) {
  ((& $moon version --all | Out-String) -split "`r?`n" |
    ForEach-Object { $_ -replace "\s+[A-Za-z]:\\.*$", "" }) -join "`n"
} else {
  "UNMEASURED"
}
$commit = (& git -C $repoRoot rev-parse HEAD).Trim()
$fixture = Get-Content -LiteralPath $fixturePath -Raw | ConvertFrom-Json
$token = "research-token"
$port = Get-FreePort
$baseUri = "http://127.0.0.1:$port"
$stdout = Join-Path $tempRoot "go-http-compat.stdout.log"
$stderr = Join-Path $tempRoot "go-http-compat.stderr.log"
$oldToken = $env:XH_MOON_CP_RESEARCH_TOKEN
$oldCommit = $env:XH_MOON_CP_COMMIT
$oldStack = $env:XH_MOON_CP_STACK_ID
$oldAddr = $env:XH_MOON_CP_ADDR
$oldMax = $env:XH_MOON_CP_MAX_REQUESTS
try {
  $env:XH_MOON_CP_RESEARCH_TOKEN = $token
  $env:XH_MOON_CP_COMMIT = $commit
  $env:XH_MOON_CP_STACK_ID = "stack-1"
  $env:XH_MOON_CP_ADDR = "127.0.0.1:$port"
  $env:XH_MOON_CP_MAX_REQUESTS = "0"
  $server = Start-Process -FilePath $artifact -PassThru -WindowStyle Hidden `
    -RedirectStandardOutput $stdout -RedirectStandardError $stderr
} finally {
  $env:XH_MOON_CP_RESEARCH_TOKEN = $oldToken
  $env:XH_MOON_CP_COMMIT = $oldCommit
  $env:XH_MOON_CP_STACK_ID = $oldStack
  $env:XH_MOON_CP_ADDR = $oldAddr
  $env:XH_MOON_CP_MAX_REQUESTS = $oldMax
}

$cases = @()
try {
  if (-not (Wait-Health $baseUri)) {
    throw "MoonBit research server did not become ready"
  }
  foreach ($fixtureCase in @($fixture.cases)) {
    $headers = @{}
    if ($fixtureCase.headers) {
      foreach ($property in $fixtureCase.headers.PSObject.Properties) {
        $headers[$property.Name] = ([string]$property.Value).Replace(
          '${TOKEN}',
          $token
        )
      }
    }
    $request = @{
      UseBasicParsing = $true
      SkipHttpErrorCheck = $true
      Uri = "$baseUri$($fixtureCase.path)"
      Method = [string]$fixtureCase.method
      Headers = $headers
      TimeoutSec = 3
    }
    if ($null -ne $fixtureCase.body) {
      $request.Body = [string]$fixtureCase.body
      $request.ContentType = "application/json"
    }
    $response = Invoke-WebRequest @request
    $text = if ($response.Content -is [byte[]]) {
      [System.Text.Encoding]::UTF8.GetString($response.Content)
    } else {
      [string]$response.Content
    }
    $json = try {
      $text | ConvertFrom-Json
    } catch {
      $null
    }
    $failures = [System.Collections.Generic.List[string]]::new()
    $expect = $fixtureCase.expect
    if ($response.StatusCode -ne $expect.status) {
      $failures.Add("status $($response.StatusCode) != $($expect.status)")
    }
    $contentType = Get-HeaderValue $response.Headers "Content-Type"
    if ($expect.contentType -and
      -not $contentType.StartsWith([string]$expect.contentType)) {
      $failures.Add("content-type $contentType != $($expect.contentType)")
    }
    foreach ($name in @($expect.headerPresent)) {
      if ($name -and [string]::IsNullOrEmpty((Get-HeaderValue $response.Headers $name))) {
        $failures.Add("missing header $name")
      }
    }
    if ($expect.headerNotEqual) {
      foreach ($property in $expect.headerNotEqual.PSObject.Properties) {
        $actual = Get-HeaderValue $response.Headers $property.Name
        if ($actual -eq [string]$property.Value) {
          $failures.Add("header $($property.Name) still equals '$($property.Value)'")
        }
      }
    }
    if ($expect.jsonFields) {
      foreach ($property in $expect.jsonFields.PSObject.Properties) {
        $actual = Get-JsonPath $json $property.Name
        if ("$actual" -ne "$($property.Value)") {
          $failures.Add("$($property.Name) '$actual' != '$($property.Value)'")
        }
      }
    }
    foreach ($path in @($expect.nonEmpty)) {
      if ($path -and -not (Test-NonEmpty (Get-JsonPath $json $path))) {
        $failures.Add("$path is empty")
      }
    }
    $requestId = Get-HeaderValue $response.Headers "X-Request-ID"
    if ($response.StatusCode -ge 400) {
      if ($null -eq $json) {
        $failures.Add("problem response body is not JSON")
      } else {
        foreach ($field in @("type", "title", "code", "requestId")) {
          $property = $json.PSObject.Properties[$field]
          if ($null -eq $property -or [string]::IsNullOrEmpty(
              [string]$property.Value
            )) {
            $failures.Add("problem field $field is empty")
          }
        }
        if ("$($json.status)" -ne "$($response.StatusCode)") {
          $failures.Add(
            "problem status '$($json.status)' != HTTP $($response.StatusCode)"
          )
        }
      }
    }
    if ($null -ne $json) {
      $bodyRequestId = $json.PSObject.Properties["requestId"]
      if ($null -ne $bodyRequestId) {
        if ([string]::IsNullOrEmpty($requestId)) {
          $failures.Add("problem response is missing X-Request-ID")
        } elseif ($requestId -ne [string]$bodyRequestId.Value) {
          $failures.Add(
            "header X-Request-ID '$requestId' != body requestId " +
            "'$($bodyRequestId.Value)'"
          )
        }
      }
    }
    $knownDifference = Get-KnownDifference `
      -Name ([string]$fixtureCase.name) -Failures @($failures)
    $status = if ($failures.Count -eq 0) {
      "PASS"
    } elseif ($null -ne $knownDifference) {
      "KNOWN_DIFF"
    } else {
      "FAIL"
    }
    $cases += [pscustomobject]@{
      name = [string]$fixtureCase.name
      method = [string]$fixtureCase.method
      path = [string]$fixtureCase.path
      status = $status
      expectedStatus = $expect.status
      actualStatus = $response.StatusCode
      failures = @($failures)
      knownDifference = $knownDifference
    }
  }
} finally {
  if ($server -and -not $server.HasExited) {
    Stop-Process -Id $server.Id -Force
  }
}

$pass = @($cases | Where-Object { $_.status -eq "PASS" }).Count
$knownDiff = @($cases | Where-Object { $_.status -eq "KNOWN_DIFF" }).Count
$fail = @($cases | Where-Object { $_.status -eq "FAIL" }).Count
$results = [ordered]@{
  contract = "http"
  version = 1
  implementation = "moonbit"
  research = $true
  generatedAt = (Get-Date).ToUniversalTime().ToString("o")
  moonVersion = $moonVersion
  commit = $commit
  fixture = "packages/control-plane-go/conformance/fixtures/http-basic.json"
  cases = $cases
  summary = [ordered]@{
    total = $cases.Count
    pass = $pass
    knownDiff = $knownDiff
    fail = $fail
  }
}
$jsonResult = ($results | ConvertTo-Json -Depth 12).Replace("`r`n", "`n")
[System.IO.File]::WriteAllText(
  $resultPath,
  "$jsonResult`n",
  [System.Text.UTF8Encoding]::new($false)
)
Write-Output "results=$resultPath"
Write-Output "passed=$pass knownDiff=$knownDiff failed=$fail"
foreach ($case in $cases | Where-Object { $_.status -ne "PASS" }) {
  $detail = if ($null -ne $case.knownDifference) {
    $case.knownDifference
  } else {
    @($case.failures) -join "; "
  }
  Write-Output "$($case.status) $($case.name): $detail"
}
if ($fail -gt 0) {
  exit 1
}
