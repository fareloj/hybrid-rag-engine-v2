# Hybrid RAG Engine v2 validated backup (PowerShell).
# Stops only the stateful services that are running, archives their named
# volumes with the gateway image as a root helper into a bind-mounted
# backup directory, writes checksummed archives plus manifest.json, and
# restarts exactly the services that were previously running. Never
# archives .env and never runs `down -v`.
# PowerShell 5.1-compatible; uses native ConvertTo-Json (no Python needed).
[CmdletBinding(PositionalBinding = $false)]
param(
  [string]$Output,
  [string]$Project,
  [switch]$IncludeOllama,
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
Usage: scripts/backup.ps1 [options]

Back up the gateway-java and engine-rust data volumes (with a brief stop
of the running stateful services) and write a checksummed manifest.

Options:
  -Output DIR          Parent directory for the timestamped backup (default: <repo>\backups)
  -Project NAME        Compose project name (default: $env:COMPOSE_PROJECT_NAME or auto-discovered)
  -IncludeOllama       Also back up the ollama model volume
  -DryRun              Print the plan without stopping services or writing files
  -Yes                 Do not prompt (required for non-interactive runs)
  -Help                Show this help

Requires Docker Compose v2. The .env file is never archived.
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
  if ($script:IncludeOllama -and $script:OllamaRunning) {
    $null = Invoke-Docker @('start', $script:OllamaId)
    if ($script:LastDockerCode -ne 0 -and $startFailedFor -eq '') { $startFailedFor = 'ollama' }
  }
  $script:Restarted = $true
  if ($startFailedFor -ne '') {
    Die "Failed to start container for service '$startFailedFor'."
  }
  if ($script:GatewayRunning) { Wait-Healthy $script:GatewayId 'gateway-java' }
  if ($script:RustRunning) { Wait-Healthy $script:RustId 'engine-rust' }
  if ($script:IncludeOllama -and $script:OllamaRunning) { Wait-Healthy $script:OllamaId 'ollama' }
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

$script:GatewayId = ''
$script:RustId = ''
$script:OllamaId = ''
$script:GatewayRunning = $false
$script:RustRunning = $false
$script:OllamaRunning = $false
$script:IncludeOllama = [bool]$IncludeOllama

try {
  if ($Help) {
    Write-Usage
    exit 0
  }
  if ($PSBoundParameters.ContainsKey('Output') -and ([string]::IsNullOrWhiteSpace($Output))) {
    Die 'Option -Output requires a value.'
  }
  if ($PSBoundParameters.ContainsKey('Project') -and ([string]::IsNullOrWhiteSpace($Project))) {
    Die 'Option -Project requires a value.'
  }
  $dockerCmd = Get-Command docker -ErrorAction SilentlyContinue
  if ($null -eq $dockerCmd) { Die 'Docker CLI is required.' }

  $resolvedProject = Resolve-ProjectName $Project
  $outputDir = $Output
  if ([string]::IsNullOrWhiteSpace($outputDir)) {
    $outputDir = Join-Path $script:RepoRoot 'backups'
  }
  $absOutput = Get-AbsoluteDir $outputDir
  $bind = $absOutput -replace '\\', '/'

  $script:GatewayId = Get-ContainerId 'gateway-java' $resolvedProject
  $script:RustId = Get-ContainerId 'engine-rust' $resolvedProject
  $gatewayInspect = Get-InspectObject $script:GatewayId
  $rustInspect = Get-InspectObject $script:RustId
  $image = [string]$gatewayInspect.Image
  if ($image -eq '') { Die "Could not determine the gateway image from container $($script:GatewayId)." }
  $actualProject = Get-ProjectLabel $gatewayInspect
  $resolvedForOllama = $resolvedProject
  if ($resolvedForOllama -eq '') { $resolvedForOllama = $actualProject }

  $gatewayVolume = Get-VolumeForDestination $gatewayInspect '/data' 'gateway-java'
  $rustVolume = Get-VolumeForDestination $rustInspect '/data' 'engine-rust'
  $script:GatewayRunning = Test-InspectRunning $gatewayInspect
  $script:RustRunning = Test-InspectRunning $rustInspect

  $ollamaVolume = ''
  if ($script:IncludeOllama) {
    $psOutput = Invoke-Docker @('ps', '-aq', '--filter', "label=com.docker.compose.project=$resolvedForOllama", '--filter', 'label=com.docker.compose.service=ollama')
    if ($script:LastDockerCode -ne 0) { Die 'docker ps failed while looking up the ollama container.' }
    $script:OllamaId = Get-FirstLine $psOutput
    if ($script:OllamaId -eq '') {
      Die "Ollama container not found for project '$resolvedForOllama' (-IncludeOllama requires a discoverable ollama service)."
    }
    $ollamaInspect = Get-InspectObject $script:OllamaId
    $ollamaVolume = Get-VolumeForDestination $ollamaInspect '/root/.ollama' 'ollama'
    $script:OllamaRunning = Test-InspectRunning $ollamaInspect
  }

  $servicesRunning = @()
  if ($script:GatewayRunning) { $servicesRunning += 'gateway-java' }
  if ($script:RustRunning) { $servicesRunning += 'engine-rust' }
  if ($script:IncludeOllama -and $script:OllamaRunning) { $servicesRunning += 'ollama' }

  if ($DryRun) {
    Write-Output 'Dry run: no services will be stopped and no files will be written.'
    if ($resolvedForOllama -ne '') {
      Write-Output "Project: $resolvedForOllama"
    } else {
      Write-Output 'Project: <auto>'
    }
    $planVolumes = "Volumes: gateway-java=$gatewayVolume engine-rust=$rustVolume"
    if ($script:IncludeOllama) { $planVolumes += " ollama=$ollamaVolume" }
    Write-Output $planVolumes
    $runningText = ($servicesRunning -join ', ')
    if ($runningText -eq '') { $runningText = '<none>' }
    Write-Output "Would stop running services: $runningText"
    Write-Output "Would archive gateway-data.tar.gz from ${gatewayVolume}:/data via bind mount ${bind}:/backup"
    Write-Output "Would archive rust-index-data.tar.gz from ${rustVolume}:/data via bind mount ${bind}:/backup"
    if ($script:IncludeOllama) {
      Write-Output "Would archive ollama-data.tar.gz from ${ollamaVolume}:/root/.ollama via bind mount ${bind}:/backup"
    }
    Write-Output "Would create a timestamped backup directory under $absOutput and write manifest.json."
    $script:Restarted = $true
    exit 0
  }

  if (-not $Yes) {
    if ([Console]::IsInputRedirected) {
      Die 'Use --yes for non-interactive backup.'
    }
    $promptText = 'Backup will briefly stop gateway-java and engine-rust'
    if ($script:IncludeOllama) { $promptText += ' and ollama' }
    $answer = Read-Host ($promptText + '. Proceed? [y/N]')
    if ($answer -notmatch '^(y|Y|yes|YES)$') { Die 'Aborted.' }
  }

  $createdAt = [DateTime]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ssZ')
  $timestamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
  [void](New-Item -ItemType Directory -Path $absOutput -Force)
  $backupDir = Join-Path $absOutput ("ragv2-backup-" + $timestamp)
  $suffix = 1
  while (Test-Path -LiteralPath $backupDir) {
    $backupDir = Join-Path $absOutput ("ragv2-backup-" + $timestamp + "-" + $suffix)
    $suffix++
  }
  [void](New-Item -ItemType Directory -Path $backupDir)
  $bind = $backupDir -replace '\\', '/'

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
  if ($script:IncludeOllama -and $script:OllamaRunning) {
    $null = Invoke-Docker @('stop', $script:OllamaId)
    if ($script:LastDockerCode -ne 0) { Die "Failed to stop container for service 'ollama'." }
    $script:Stopped = $true
  }

  Write-Output 'Archiving volumes...'
  $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'tar', '-v', "${bind}:/backup", '-v', "${gatewayVolume}:/data:ro", $image, '-C', '/data', '-czf', '/backup/gateway-data.tar.gz', '.')
  if ($script:LastDockerCode -ne 0) { Die 'Failed to archive the gateway-java volume.' }
  $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'tar', '-v', "${bind}:/backup", '-v', "${rustVolume}:/data:ro", $image, '-C', '/data', '-czf', '/backup/rust-index-data.tar.gz', '.')
  if ($script:LastDockerCode -ne 0) { Die 'Failed to archive the engine-rust volume.' }
  if ($script:IncludeOllama) {
    $null = Invoke-Docker @('run', '--rm', '--user', '0', '--entrypoint', 'tar', '-v', "${bind}:/backup", '-v', "${ollamaVolume}:/root/.ollama:ro", $image, '-C', '/root/.ollama', '-czf', '/backup/ollama-data.tar.gz', '.')
    if ($script:LastDockerCode -ne 0) { Die 'Failed to archive the ollama volume.' }
  }

  $files = @()
  $files += @{ name = 'gateway-data.tar.gz'; bytes = [long](New-Object System.IO.FileInfo((Join-Path $backupDir 'gateway-data.tar.gz'))).Length; sha256 = (Get-Sha256Hex (Join-Path $backupDir 'gateway-data.tar.gz')) }
  $files += @{ name = 'rust-index-data.tar.gz'; bytes = [long](New-Object System.IO.FileInfo((Join-Path $backupDir 'rust-index-data.tar.gz'))).Length; sha256 = (Get-Sha256Hex (Join-Path $backupDir 'rust-index-data.tar.gz')) }
  $volumesMap = [ordered]@{ 'gateway-java' = $gatewayVolume; 'engine-rust' = $rustVolume }
  if ($script:IncludeOllama) {
    $files += @{ name = 'ollama-data.tar.gz'; bytes = [long](New-Object System.IO.FileInfo((Join-Path $backupDir 'ollama-data.tar.gz'))).Length; sha256 = (Get-Sha256Hex (Join-Path $backupDir 'ollama-data.tar.gz')) }
    $volumesMap['ollama'] = $ollamaVolume
  }

  $manifest = [ordered]@{
    format_version = 1
    created_at = $createdAt
    volumes = $volumesMap
    files = $files
    include_ollama = [bool]$script:IncludeOllama
    services_running = $servicesRunning
  }
  $manifestJson = ($manifest | ConvertTo-Json -Depth 10) + "`n"
  $tmpManifest = Join-Path $backupDir 'manifest.json.tmp'
  $finalManifest = Join-Path $backupDir 'manifest.json'
  [System.IO.File]::WriteAllText($tmpManifest, $manifestJson, $script:Utf8NoBom)
  Move-Item -LiteralPath $tmpManifest -Destination $finalManifest

  Restart-PreviouslyRunning
  $script:Stopped = $false

  Write-Output "Backup created: $backupDir"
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
