# Hybrid RAG Engine v2 validated restore (PowerShell).
# Validates the manifest (format, byte sizes, host SHA-256, tar integrity
# via a helper container) and requires manifest volume names to equal the
# currently discovered volumes BEFORE stopping anything. Then stops only
# previously running stateful services, extracts archives from the
# bind-mounted backup directory (clearing each volume first, restoring
# 10001:10001 ownership for gateway/rust), and restarts exactly the
# services that were running. Never runs `down -v`.
# PowerShell 5.1-compatible; uses native ConvertFrom-Json (no Python needed).
[CmdletBinding(PositionalBinding = $false)]
param(
  [Parameter(Mandatory = $true)][string]$From,
  [string]$Project,
  [switch]$DryRun,
  [switch]$Yes,
  [switch]$Help
)

Set-StrictMode -Version 2.0

$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$scriptDir = $PSScriptRoot
if (-not $scriptDir) {
  $scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
}
$script:RepoRoot = Split-Path -Parent $scriptDir
$script:ExitCode = 0
$script:Stopped = $false
$script:Restarted = $false
$script:LastDockerOutput = ''
$script:LastDockerCode = 0

function Die {
  param([string]$Message)
  throw (New-Object System.InvalidOperationException -ArgumentList $Message)
}

function Write-Usage {
  Write-Output @'
Usage: scripts/restore.ps1 -From DIR [options]

Restore gateway-java and engine-rust data volumes from a backup directory
created by scripts/backup.ps1. Validation (manifest format, sizes,
checksums, tar integrity, current-volume match) happens before any
service is stopped.

Options:
  -From DIR            Backup directory containing manifest.json (required)
  -Project NAME        Compose project name (default: $env:COMPOSE_PROJECT_NAME or auto-discovered)
  -DryRun              Validate and print actions without stopping or extracting
  -Yes                 Do not prompt (required for non-interactive runs)
  -Help                Show this help

Requires Docker Compose v2.
'@
}

function Invoke-Docker {
  param([string[]]$DockerArgs)
  $output = & docker @DockerArgs 2>&1
  $code = $LASTEXITCODE
  if ($null -eq $code) { $code = 0 }
  $script:LastDockerCode = [int]$code
  $lines = @()
  foreach ($item in @($output)) {
    if ($null -ne $item) { $lines += [string]$item }
  }
  $script:LastDockerOutput = ($lines -join "`n").Trim()
  return $script:LastDockerOutput
}

function Get-FirstLine {
  param([string]$Text)
  if (-not $Text) { return '' }
  foreach ($line in ($Text -split "`n")) {
    $trimmed = $line.Trim()
    if ($trimmed -ne '') { return $trimmed }
  }
  return ''
}

function Resolve-ProjectName {
  param([string]$Requested)
  if ($Requested -and $Requested.Trim() -ne '') { return $Requested.Trim() }
  $fromEnv = [Environment]::GetEnvironmentVariable('COMPOSE_PROJECT_NAME')
  if ($fromEnv -and $fromEnv.Trim() -ne '') { return $fromEnv.Trim() }
  return ''
}

function Get-ComposeArgs {
  param([string]$ResolvedProject, [string]$Service)
  $argsList = @('compose', '--project-directory', $script:RepoRoot)
  if ($ResolvedProject -ne '') { $argsList += @('-p', $ResolvedProject) }
  $argsList += @('-f', (Join-Path $script:RepoRoot 'compose.yaml'), 'ps', '--all', '-q', $Service)
  return $argsList
}

function Get-ContainerId {
  param([string]$Service, [string]$ResolvedProject)
  $composeArgs = Get-ComposeArgs -ResolvedProject $ResolvedProject -Service $Service
  $output = Invoke-Docker $composeArgs
  if ($script:LastDockerCode -ne 0) {
    Die "docker compose ps failed for service '$Service'."
  }
  $ids = @()
  if ($output) {
    foreach ($line in ($output -split "`n")) {
      $trimmed = $line.Trim()
      if ($trimmed -ne '') { $ids += $trimmed }
    }
  }
  if ($ids.Count -eq 0) {
    Die "Container for service '$Service' not found. Is the stack running (docker compose ps --all)?"
  }
  foreach ($candidate in $ids) {
    try {
      $inspect = Get-InspectObject $candidate
      if (Test-InspectRunning $inspect) { return $candidate }
    } catch {
      # Ignore stale/inaccessible candidates while looking for a running one.
    }
  }
  return $ids[0]
}

function Get-InspectObject {
  param([string]$ContainerId)
  $output = Invoke-Docker @('inspect', $ContainerId)
  if ($script:LastDockerCode -ne 0) {
    Die "docker inspect failed for container $ContainerId."
  }
  if (-not $output) { Die "docker inspect returned no data for container $ContainerId." }
  $parsed = $null
  try {
    $parsed = $output | ConvertFrom-Json
  } catch {
    Die "docker inspect returned invalid JSON for container $ContainerId."
  }
  $arr = @($parsed)
  if ($arr.Count -eq 0) { Die "docker inspect returned no data for container $ContainerId." }
  return $arr[0]
}

function Get-ProjectLabel {
  param($Inspect)
  if ($null -eq $Inspect) { return '' }
  $configProp = $Inspect.PSObject.Properties['Config']
  if ($null -eq $configProp -or $null -eq $Inspect.Config) { return '' }
  $labels = $Inspect.Config.Labels
  if ($null -eq $labels) { return '' }
  $prop = $labels.PSObject.Properties['com.docker.compose.project']
  if ($null -eq $prop) { return '' }
  return [string]$prop.Value
}

function Get-VolumeForDestination {
  param($Inspect, [string]$Destination, [string]$ServiceName)
  $mountsProp = $Inspect.PSObject.Properties['Mounts']
  if ($null -ne $mountsProp -and $null -ne $Inspect.Mounts) {
    foreach ($mount in @($Inspect.Mounts)) {
      if ($mount.Type -eq 'volume' -and $mount.Destination -eq $Destination) {
        return [string]$mount.Name
      }
    }
  }
  Die "No volume mounted at '$Destination' for service '$ServiceName'."
}

function Test-InspectRunning {
  param($Inspect)
  if ($null -eq $Inspect) { return $false }
  $stateProp = $Inspect.PSObject.Properties['State']
  if ($null -eq $stateProp -or $null -eq $Inspect.State) { return $false }
  $runProp = $Inspect.State.PSObject.Properties['Running']
  if ($null -eq $runProp) { return $false }
  return [bool]$Inspect.State.Running
}

function Wait-Healthy {
  param([string]$ContainerId, [string]$ServiceName)
  $waited = 0
  while ($waited -lt 120) {
    $inspect = Get-InspectObject $ContainerId
    $status = ''
    $healthProp = $null
    if ($null -ne $inspect.State) { $healthProp = $inspect.State.PSObject.Properties['Health'] }
    if ($null -ne $healthProp -and $null -ne $inspect.State.Health) {
      $status = [string]$inspect.State.Health.Status
    } elseif ($null -ne $inspect.State) {
      $status = [string]$inspect.State.Status
    }
    if ($status -eq 'healthy' -or $status -eq 'running') { return }
    Start-Sleep -Seconds 2
    $waited += 2
  }
  Die "Timed out waiting for $ServiceName to become healthy."
}

function Restart-PreviouslyRunning {
  $startFailedFor = ''
  if ($script:GatewayRunning) {
    $null = Invoke-Docker @('start', $script:GatewayId)
    if ($script:LastDockerCode -ne 0 -and $startFailedFor -eq '') { $startFailedFor = 'gateway-java' }
  }
  if ($script:RustRunning) {
    $null = Invoke-Docker @('start', $script:RustId)
    if ($script:LastDockerCode -ne 0 -and $startFailedFor -eq '') { $startFailedFor = 'engine-rust' }
  }
  if ($script:HasOllama -and $script:OllamaRunning) {
    $null = Invoke-Docker @('start', $script:OllamaId)
    if ($script:LastDockerCode -ne 0 -and $startFailedFor -eq '') { $startFailedFor = 'ollama' }
  }
  $script:Restarted = $true
  if ($startFailedFor -ne '') {
    Die "Failed to start container for service '$startFailedFor'."
  }
  if ($script:GatewayRunning) { Wait-Healthy $script:GatewayId 'gateway-java' }
  if ($script:RustRunning) { Wait-Healthy $script:RustId 'engine-rust' }
  if ($script:HasOllama -and $script:OllamaRunning) { Wait-Healthy $script:OllamaId 'ollama' }
}

function Get-AbsoluteDir {
  param([string]$Path)
  if ([System.IO.Path]::IsPathRooted($Path)) {
    return [System.IO.Path]::GetFullPath($Path)
  }
  return [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path $Path))
}

function Get-Sha256Hex {
  param([string]$Path)
  return (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant()
}

function Get-ManifestVolume {
  param($Manifest, [string]$Service)
  $volumesProp = $Manifest.PSObject.Properties['volumes']
  if ($null -eq $volumesProp -or $null -eq $Manifest.volumes) { return '' }
  $prop = $Manifest.volumes.PSObject.Properties[$Service]
  if ($null -eq $prop) { return '' }
  return [string]$prop.Value
}

$script:GatewayId = ''
$script:RustId = ''
$script:OllamaId = ''
$script:GatewayRunning = $false
$script:RustRunning = $false
$script:OllamaRunning = $false
$script:HasOllama = $false

try {
  if ($Help) {
    Write-Usage
    exit 0
  }
  if ($PSBoundParameters.ContainsKey('Project') -and ([string]::IsNullOrWhiteSpace($Project))) {
    Die 'Option -Project requires a value.'
  }
  if ([string]::IsNullOrWhiteSpace($From)) {
    Die 'Option -From requires a value.'
  }
  $dockerCmd = Get-Command docker -ErrorAction SilentlyContinue
  if ($null -eq $dockerCmd) { Die 'Docker CLI is required.' }

  $absFrom = Get-AbsoluteDir $From
  $bind = $absFrom -replace '\\', '/'
  if (-not (Test-Path -LiteralPath $absFrom -PathType Container)) {
    Die "Backup directory not found: $From"
  }
  $manifestPath = Join-Path $absFrom 'manifest.json'
  if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    Die "Backup manifest not found: $manifestPath"
  }

  $manifestText = [System.IO.File]::ReadAllText($manifestPath, $script:Utf8NoBom)
  $manifest = $null
  try {
    $manifest = $manifestText | ConvertFrom-Json
  } catch {
    Die ("Invalid backup manifest: " + $_.Exception.Message)
  }
  if ([int]$manifest.format_version -ne 1) {
    Die 'Unsupported backup manifest format_version (expected 1).'
  }
  $manifestGatewayVolume = Get-ManifestVolume $manifest 'gateway-java'
  $manifestRustVolume = Get-ManifestVolume $manifest 'engine-rust'
  if ($manifestGatewayVolume -eq '') { Die "Backup manifest is missing the 'gateway-java' volume." }
  if ($manifestRustVolume -eq '') { Die "Backup manifest is missing the 'engine-rust' volume." }

  $fileEntries = @{}
  if ($null -ne $manifest.files) {
    foreach ($entry in @($manifest.files)) {
      $fileEntries[[string]$entry.name] = $entry
    }
  }
  $manifestOllamaVolume = Get-ManifestVolume $manifest 'ollama'
  $script:HasOllama = $false
  $includeProp = $manifest.PSObject.Properties['include_ollama']
  if ($null -ne $includeProp -and [bool]$manifest.include_ollama) { $script:HasOllama = $true }
  if ($fileEntries.ContainsKey('ollama-data.tar.gz')) { $script:HasOllama = $true }
  if ($script:HasOllama -and $manifestOllamaVolume -eq '') {
    Die "Backup manifest is missing the 'ollama' volume."
  }

  $requiredFiles = @('gateway-data.tar.gz', 'rust-index-data.tar.gz')
  if ($script:HasOllama) { $requiredFiles += 'ollama-data.tar.gz' }
  foreach ($required in $requiredFiles) {
    if (-not $fileEntries.ContainsKey($required)) {
      Die "Backup manifest does not list required archive '$required'."
    }
    $entry = $fileEntries[$required]
    $archivePath = Join-Path $absFrom $required
    if (-not (Test-Path -LiteralPath $archivePath -PathType Leaf)) {
      Die "Backup archive missing: $required"
    }
    $actualBytes = [long](New-Object System.IO.FileInfo($archivePath)).Length
    if ([long]$entry.bytes -ne $actualBytes) {
      Die "Byte size mismatch for ${required}: manifest $($entry.bytes) != actual $actualBytes."
    }
    if ([string]$entry.sha256 -eq '') {
      Die "Backup manifest is missing sha256 for '$required'."
    }
  }

  $resolvedProject = Resolve-ProjectName $Project
  $script:GatewayId = Get-ContainerId 'gateway-java' $resolvedProject
  $script:RustId = Get-ContainerId 'engine-rust' $resolvedProject
  $gatewayInspect = Get-InspectObject $script:GatewayId
  $rustInspect = Get-InspectObject $script:RustId
  $image = [string]$gatewayInspect.Image
  if ($image -eq '') { Die "Could not determine the gateway image from container $($script:GatewayId)." }
  $actualProject = Get-ProjectLabel $gatewayInspect
  $resolvedForOllama = $resolvedProject
  if ($resolvedForOllama -eq '') { $resolvedForOllama = $actualProject }

  $currentGatewayVolume = Get-VolumeForDestination $gatewayInspect '/data' 'gateway-java'
  $currentRustVolume = Get-VolumeForDestination $rustInspect '/data' 'engine-rust'
  if ($manifestGatewayVolume -ne $currentGatewayVolume) {
    Die "Backup volume name '$manifestGatewayVolume' does not match current volume '$currentGatewayVolume' for gateway-java."
  }
  if ($manifestRustVolume -ne $currentRustVolume) {
    Die "Backup volume name '$manifestRustVolume' does not match current volume '$currentRustVolume' for engine-rust."
  }

  $currentOllamaVolume = ''
  if ($script:HasOllama) {
    $psOutput = Invoke-Docker @('ps', '-aq', '--filter', "label=com.docker.compose.project=$resolvedForOllama", '--filter', 'label=com.docker.compose.service=ollama')
    if ($script:LastDockerCode -ne 0) { Die 'docker ps failed while looking up the ollama container.' }
    $script:OllamaId = Get-FirstLine $psOutput
    if ($script:OllamaId -eq '') {
      Die "Ollama container not found for project '$resolvedForOllama' but the backup includes ollama data."
    }
    $ollamaInspect = Get-InspectObject $script:OllamaId
    $currentOllamaVolume = Get-VolumeForDestination $ollamaInspect '/root/.ollama' 'ollama'
    if ($manifestOllamaVolume -ne $currentOllamaVolume) {
      Die "Backup volume name '$manifestOllamaVolume' does not match current volume '$currentOllamaVolume' for ollama."
    }
    $script:OllamaRunning = Test-InspectRunning $ollamaInspect
  }

  $script:GatewayRunning = Test-InspectRunning $gatewayInspect
  $script:RustRunning = Test-InspectRunning $rustInspect

  foreach ($required in $requiredFiles) {
    $entry = $fileEntries[$required]
    $actualSha = Get-Sha256Hex (Join-Path $absFrom $required)
    $expectedSha = ([string]$entry.sha256).ToLowerInvariant()
    if ($actualSha -ne $expectedSha) {
      Die "Checksum mismatch for ${required}: manifest $expectedSha != actual $actualSha."
    }
  }

  foreach ($required in $requiredFiles) {
    $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'tar', '-v', "${bind}:/backup:ro", $image, '-tzf', "/backup/$required")
    if ($script:LastDockerCode -ne 0) {
      Die "Archive integrity check failed for $required (corrupt tar archive)."
    }
  }

  if ($DryRun) {
    Write-Output 'Dry run: validation passed; no services will be stopped and no data will be extracted.'
    $planVolumes = "Would restore from $absFrom into volumes gateway-java=$currentGatewayVolume engine-rust=$currentRustVolume"
    if ($script:HasOllama) { $planVolumes += " ollama=$currentOllamaVolume" }
    Write-Output $planVolumes
    Write-Output "Would stop gateway-java (running=$($script:GatewayRunning)) and engine-rust (running=$($script:RustRunning)) via bind mount ${bind}:/backup."
    $script:Restarted = $true
    exit 0
  }

  if (-not $Yes) {
    if ([Console]::IsInputRedirected) {
      Die 'Use --yes for non-interactive restore.'
    }
    $answer = Read-Host "Restore will overwrite gateway/engine data from $absFrom. Continue? [y/N]"
    if ($answer -notmatch '^(y|Y|yes|YES)$') { Die 'Aborted.' }
  }

  Write-Output 'Stopping running stateful services...'
  if ($script:GatewayRunning) {
    $null = Invoke-Docker @('stop', $script:GatewayId)
    if ($script:LastDockerCode -ne 0) { Die "Failed to stop container for service 'gateway-java'." }
    $script:Stopped = $true
  }
  if ($script:RustRunning) {
    $null = Invoke-Docker @('stop', $script:RustId)
    if ($script:LastDockerCode -ne 0) { Die "Failed to stop container for service 'engine-rust'." }
    $script:Stopped = $true
  }
  if ($script:HasOllama -and $script:OllamaRunning) {
    $null = Invoke-Docker @('stop', $script:OllamaId)
    if ($script:LastDockerCode -ne 0) { Die "Failed to stop container for service 'ollama'." }
    $script:Stopped = $true
  }

  Write-Output 'Extracting archives...'
  $gwExtract = 'set -e; rm -rf /data/* /data/.[!.]* /data/..?* 2>/dev/null || true; tar -C /data -xzf /backup/gateway-data.tar.gz; chown -R 10001:10001 /data'
  $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'sh', '-v', "${currentGatewayVolume}:/data", '-v', "${bind}:/backup", $image, '-c', $gwExtract)
  if ($script:LastDockerCode -ne 0) { Die 'Failed to extract the gateway-java archive.' }
  $rustExtract = 'set -e; rm -rf /data/* /data/.[!.]* /data/..?* 2>/dev/null || true; tar -C /data -xzf /backup/rust-index-data.tar.gz; chown -R 10001:10001 /data'
  $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'sh', '-v', "${currentRustVolume}:/data", '-v', "${bind}:/backup", $image, '-c', $rustExtract)
  if ($script:LastDockerCode -ne 0) { Die 'Failed to extract the engine-rust archive.' }
  if ($script:HasOllama) {
    $ollamaExtract = 'set -e; rm -rf /root/.ollama/* /root/.ollama/.[!.]* /root/.ollama/..?* 2>/dev/null || true; tar -C /root/.ollama -xzf /backup/ollama-data.tar.gz'
    $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'sh', '-v', "${currentOllamaVolume}:/root/.ollama", '-v', "${bind}:/backup", $image, '-c', $ollamaExtract)
    if ($script:LastDockerCode -ne 0) { Die 'Failed to extract the ollama archive.' }
  }

  Restart-PreviouslyRunning
  $script:Stopped = $false

  Write-Output "Restore complete from $absFrom"
} catch {
  $script:ExitCode = 1
  [Console]::Error.WriteLine("Error: " + $_.Exception.Message)
} finally {
  if ($script:Stopped -and -not $script:Restarted) {
    [Console]::Error.WriteLine('Restarting previously running services after failure...')
    try {
      Restart-PreviouslyRunning
    } catch {
      [Console]::Error.WriteLine("Error: failed to restart services: " + $_.Exception.Message)
    }
  }
}

exit $script:ExitCode
