[CmdletBinding()]
param(
  [string]$RunId
)

$ErrorActionPreference = "Stop"
$goRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$packagesRoot = Split-Path -Parent $goRoot
$a03Root = Split-Path -Parent $packagesRoot
$moonbitRoot = Join-Path $packagesRoot "control-plane-moonbit"
$manifestPath = Join-Path $goRoot "conformance\capabilities.json"
$manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
$allowedStatuses = @("PASS", "KNOWN_GAP", "SKIP", "KNOWN_DIFF", "UNSUPPORTED", "FAIL")
$script:hasFailure = $false
$script:hasDrift = $false

if ($manifest.schemaVersion -ne 1 -or $manifest.scope -ne "research-only") {
  throw "Unsupported conformance capability manifest."
}
if ($manifest.aggregateConformanceClaim -ne $false) {
  throw "Research inventory must not claim aggregate conformance."
}

function Get-PackageRoot {
  param([string]$Language)
  switch ($Language) {
    "go" { return $goRoot }
    "moonbit" { return $moonbitRoot }
    default { throw "Unknown implementation language: $Language" }
  }
}

function Get-CaseOutcomes {
  param($Node)
  $outcomes = [System.Collections.Generic.List[object]]::new()
  Add-CaseOutcomes -Node $Node -Outcomes $outcomes
  return @($outcomes | Sort-Object key, status)
}

function Add-CaseOutcomes {
  param(
    $Node,
    [System.Collections.Generic.List[object]]$Outcomes
  )
  if ($null -eq $Node) {
    return
  }
  if ($Node -is [System.Array]) {
    foreach ($item in $Node) {
      Add-CaseOutcomes -Node $item -Outcomes $Outcomes
    }
    return
  }
  if ($Node -isnot [pscustomobject]) {
    return
  }

  $statusProperty = $Node.PSObject.Properties["status"]
  $idProperty = $Node.PSObject.Properties["id"]
  $nameProperty = $Node.PSObject.Properties["name"]
  if ($null -ne $statusProperty -and
    [string]$statusProperty.Value -in $allowedStatuses) {
    $caseId = if ($null -ne $idProperty) {
      [string]$idProperty.Value
    } elseif ($null -ne $nameProperty) {
      [string]$nameProperty.Value
    } else {
      "result"
    }
    if ($caseId) {
      $Outcomes.Add([pscustomobject]@{
        key = $caseId
        status = [string]$statusProperty.Value
      })
    }
  }

  foreach ($property in $Node.PSObject.Properties) {
    if ($property.Name -ne "status") {
      Add-CaseOutcomes -Node $property.Value -Outcomes $Outcomes
    }
  }
}

function Get-OutcomeCounts {
  param([object[]]$Outcomes)
  $counts = [ordered]@{
    total = @($Outcomes).Count
    pass = @($Outcomes | Where-Object { $_.status -eq "PASS" }).Count
    knownGap = @($Outcomes | Where-Object { $_.status -eq "KNOWN_GAP" }).Count
    skip = @($Outcomes | Where-Object { $_.status -eq "SKIP" }).Count
    knownDiff = @($Outcomes | Where-Object { $_.status -eq "KNOWN_DIFF" }).Count
    unsupported = @($Outcomes | Where-Object { $_.status -eq "UNSUPPORTED" }).Count
    fail = @($Outcomes | Where-Object { $_.status -eq "FAIL" }).Count
  }
  return $counts
}

function Read-Result {
  param([string]$Path)
  try {
    return Get-Content -LiteralPath $Path -Raw | ConvertFrom-Json
  } catch {
    throw "Invalid result JSON at '$Path': $($_.Exception.Message)"
  }
}

function Compare-CaseStatuses {
  param(
    [object[]]$Current,
    [object[]]$Previous
  )
  $currentRows = @($Current | ForEach-Object { "$($_.key)|$($_.status)" })
  $previousRows = @($Previous | ForEach-Object { "$($_.key)|$($_.status)" })
  $difference = @(Compare-Object -ReferenceObject $previousRows -DifferenceObject $currentRows)
  return [pscustomobject]@{
    matches = $difference.Count -eq 0
    differences = $difference
  }
}

$runRoots = @{
  go = if ($RunId) {
    Join-Path $goRoot "conformance\results\raw\$RunId"
  } else {
    $null
  }
  moonbit = if ($RunId) {
    Join-Path $moonbitRoot "conformance\results\raw\$RunId"
  } else {
    $null
  }
}

Write-Output "research-only capability status; source HEAD=$((& git -C $a03Root rev-parse HEAD).Trim())"
Write-Output "conformance claim: none; each slice and gap is reported separately"

foreach ($capability in $manifest.capabilities) {
  if ($capability.implementationStatus -notin @("implemented", "known_gap", "unverified")) {
    throw "Invalid implementationStatus for $($capability.id)"
  }
  if ($null -eq $capability.implemented -or
    $null -eq $capability.knownGaps -or
    $null -eq $capability.unverified) {
    throw "Capability $($capability.id) must declare implemented, knownGaps, and unverified arrays."
  }

  $prefix = "$($capability.language) / $($capability.name)"
  if ($capability.implementationStatus -eq "implemented") {
    Write-Output "[IMPLEMENTED] $prefix"
    foreach ($item in $capability.implemented) {
      Write-Output "  slice: $item"
    }
  } elseif ($capability.implementationStatus -eq "known_gap") {
    Write-Output "[KNOWN_GAP] $prefix"
    foreach ($item in $capability.implemented) {
      Write-Output "  present: $item"
    }
  } else {
    Write-Output "[UNVERIFIED] $prefix"
  }

  $currentResultPath = $null
  if ($capability.runnerResult) {
    $packageRoot = Get-PackageRoot -Language $capability.language
    if ($RunId) {
      $currentResultPath = Join-Path $runRoots[$capability.language] $capability.runnerResult
    }

    if ($currentResultPath -and (Test-Path -LiteralPath $currentResultPath)) {
      $currentResult = Read-Result -Path $currentResultPath
      $currentOutcomes = Get-CaseOutcomes -Node $currentResult
      $counts = Get-OutcomeCounts -Outcomes $currentOutcomes
      Write-Output "  current runner: total=$($counts.total) PASS=$($counts.pass) KNOWN_GAP=$($counts.knownGap) SKIP=$($counts.skip) KNOWN_DIFF=$($counts.knownDiff) UNSUPPORTED=$($counts.unsupported) FAIL=$($counts.fail)"
      if ($counts.fail -gt 0) {
        $script:hasFailure = $true
        Write-Output "  [FAIL] current runner result contains failing cases"
      }

      if ($capability.canonicalResult) {
        $canonicalPath = Join-Path $packageRoot $capability.canonicalResult
        if (Test-Path -LiteralPath $canonicalPath) {
          $canonicalResult = Read-Result -Path $canonicalPath
          $canonicalOutcomes = Get-CaseOutcomes -Node $canonicalResult
          $comparison = Compare-CaseStatuses `
            -Current $currentOutcomes -Previous $canonicalOutcomes
          if ($comparison.matches) {
            Write-Output "  result consistency: case IDs and statuses match canonical evidence"
          } else {
            $script:hasDrift = $true
            foreach ($item in $comparison.differences) {
              Write-Output "  case-status drift ($($item.SideIndicator)): $($item.InputObject)"
            }
            Write-Output "  [DRIFT] case IDs or statuses differ from canonical evidence"
          }
        } else {
          $script:hasDrift = $true
          Write-Output "  [DRIFT] canonical result is missing: $canonicalPath"
        }
      }
    } else {
      $canonicalPath = Join-Path (Get-PackageRoot -Language $capability.language) $capability.canonicalResult
      if ($RunId) {
        $script:hasDrift = $true
        Write-Output "  [DRIFT] fresh runner output is missing: $currentResultPath"
      } elseif ($capability.canonicalResult -and (Test-Path -LiteralPath $canonicalPath)) {
        $historicalResult = Read-Result -Path $canonicalPath
        $historicalOutcomes = Get-CaseOutcomes -Node $historicalResult
        $counts = Get-OutcomeCounts -Outcomes $historicalOutcomes
        Write-Output "  [UNVERIFIED] no current-run result supplied; historical artifact cases=$($counts.total), PASS=$($counts.pass), KNOWN_GAP=$($counts.knownGap), SKIP=$($counts.skip), KNOWN_DIFF=$($counts.knownDiff), UNSUPPORTED=$($counts.unsupported), FAIL=$($counts.fail)"
      } else {
        Write-Output "  [UNVERIFIED] no current-run result artifact"
      }
    }
  } elseif ($capability.canonicalResult) {
    $canonicalPath = Join-Path (Get-PackageRoot -Language $capability.language) $capability.canonicalResult
    if (Test-Path -LiteralPath $canonicalPath) {
      $historicalResult = Read-Result -Path $canonicalPath
      $historicalOutcomes = Get-CaseOutcomes -Node $historicalResult
      $counts = Get-OutcomeCounts -Outcomes $historicalOutcomes
      Write-Output "  [UNVERIFIED] database result is historical only; cases=$($counts.total), PASS=$($counts.pass), KNOWN_GAP=$($counts.knownGap), SKIP=$($counts.skip), KNOWN_DIFF=$($counts.knownDiff), UNSUPPORTED=$($counts.unsupported), FAIL=$($counts.fail)"
    } else {
      Write-Output "  [UNVERIFIED] historical evidence file is missing"
    }
  }

  foreach ($gap in $capability.knownGaps) {
    Write-Output "  [KNOWN_GAP] $gap"
  }
  foreach ($item in $capability.unverified) {
    Write-Output "  [UNVERIFIED] $item"
  }
}

if ($script:hasFailure -or $script:hasDrift) {
  exit 1
}
