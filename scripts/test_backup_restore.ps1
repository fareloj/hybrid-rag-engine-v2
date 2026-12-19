# Tests for scripts/backup.ps1 and scripts/restore.ps1 using a stub docker.
# Works on Windows PowerShell 5.1 and PowerShell 7 (Windows or Unix).
# No real containers, volumes, bind mounts, or .env files are touched:
# the PowerShell scripts use JSON `docker inspect` and bind-mounted backup
# directories; the stub simulates both (writing mock archives into the
# bind-mounted host directory, validating them by content prefix).
[CmdletBinding(PositionalBinding = $false)]
param()

Set-StrictMode -Version 2.0

$script:ScriptRoot = $PSScriptRoot
if (-not $script:ScriptRoot) {
  $script:ScriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
}
$script:RepoRoot = Split-Path -Parent $script:ScriptRoot
$script:BackupPath = Join-Path $script:ScriptRoot 'backup.ps1'
$script:RestorePath = Join-Path $script:ScriptRoot 'restore.ps1'
$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

$isWindowsVar = Get-Variable -Name IsWindows -ValueOnly -ErrorAction SilentlyContinue
$script:IsUnix = ($PSVersionTable.PSEdition -eq 'Core') -and (-not $isWindowsVar)

$script:Pass = 0
$script:Fail = 0
$script:CaseNum = 0
$script:TmpRoot = $null
$script:CaseDir = $null
$script:DockerLog = $null
$script:OutFile = $null
$script:BinDir = $null
$script:StubPs1 = $null
$script:HostExecutable = $null

function Write-TextFile {
  param([string]$Path, [string]$Text)
  [System.IO.File]::WriteAllText($Path, $Text, $script:Utf8NoBom)
}

function Read-TextFile {
  param([string]$Path)
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return '' }
  return [System.IO.File]::ReadAllText($Path, $script:Utf8NoBom)
}

function Add-Pass { param([string]$Label) $script:Pass++; Write-Output "ok - $Label" }
function Add-Fail { param([string]$Label) $script:Fail++; Write-Output "not ok - $Label" }

function Check-Eq {
  param([string]$Label, [string]$Actual, [string]$Expected)
  if ($Actual -ceq $Expected) { Add-Pass $Label } else { Add-Fail ("{0} (expected '{1}', got '{2}')" -f $Label, $Expected, $Actual) }
}

function Check-True {
  param([string]$Label, [bool]$Condition)
  if ($Condition) { Add-Pass $Label } else { Add-Fail $Label }
}

function Check-Contains {
  param([string]$Label, [string]$File, [string]$Pattern)
  $text = Read-TextFile $File
  if ((Test-Path -LiteralPath $File -PathType Leaf) -and ($text.IndexOf($Pattern, [System.StringComparison]::Ordinal) -ge 0)) {
    Add-Pass $Label
  } else {
    Add-Fail ("{0} (missing '{1}')" -f $Label, $Pattern)
  }
}

function Check-NotContains {
  param([string]$Label, [string]$File, [string]$Pattern)
  $text = Read-TextFile $File
  if ((Test-Path -LiteralPath $File -PathType Leaf) -and ($text.IndexOf($Pattern, [System.StringComparison]::Ordinal) -ge 0)) {
    Add-Fail ("{0} (unexpected '{1}')" -f $Label, $Pattern)
  } else {
    Add-Pass $Label
  }
}

function Resolve-HostExecutable {
  if ($PSVersionTable.PSEdition -eq 'Core') {
    if ($script:IsUnix) { $name = 'pwsh' } else { $name = 'pwsh.exe' }
  } else {
    $name = 'powershell.exe'
  }
  $candidate = Join-Path $PSHOME $name
  if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
  $cmd = Get-Command $name -ErrorAction SilentlyContinue
  if ($cmd) { return $cmd.Source }
  return $name
}

function ConvertTo-ProcessArgument {
  param([string]$Value)
  if ($Value -eq '') { return '""' }
  if ($Value.IndexOfAny(@(' ', '"', "`t")) -lt 0) { return $Value }
  $escaped = $Value -replace '"', '\"'
  return '"' + $escaped + '"'
}

function New-Case {
  $script:CaseNum++
  $script:CaseDir = Join-Path $script:TmpRoot ("case" + $script:CaseNum)
  [void](New-Item -ItemType Directory -Path $script:CaseDir -Force)
  $script:DockerLog = Join-Path $script:CaseDir 'docker.log'
  $script:OutFile = Join-Path $script:CaseDir 'output.txt'
  Write-TextFile $script:DockerLog ''
}

function Clear-DockerLog { Write-TextFile $script:DockerLog '' }

function Invoke-ScriptClean {
  param([string]$ScriptPath, [string[]]$ScriptArgs, [hashtable]$ExtraEnv = @{})
  $psi = New-Object System.Diagnostics.ProcessStartInfo
  $psi.FileName = $script:HostExecutable
  $argList = @('-NoProfile')
  if (-not $script:IsUnix) { $argList += @('-ExecutionPolicy', 'Bypass') }
  $argList += @('-File', $ScriptPath)
  if ($ScriptArgs) { $argList += $ScriptArgs }
  $quoted = @()
  foreach ($a in $argList) { $quoted += (ConvertTo-ProcessArgument ([string]$a)) }
  $psi.Arguments = ($quoted -join ' ')
  $psi.UseShellExecute = $false
  $psi.RedirectStandardInput = $true
  $psi.RedirectStandardOutput = $true
  $psi.RedirectStandardError = $true
  $psi.CreateNoWindow = $true
  $psi.WorkingDirectory = $script:RepoRoot

  foreach ($name in @('COMPOSE_PROJECT_NAME', 'DOCKER_STUB_LOG', 'DOCKER_STUB_PS1',
      'STUB_GATEWAY_ID', 'STUB_RUST_ID', 'STUB_OLLAMA_ID', 'STUB_PROJECT_LABEL',
      'STUB_GATEWAY_VOLUME', 'STUB_RUST_VOLUME', 'STUB_OLLAMA_VOLUME',
      'STUB_GATEWAY_RUNNING', 'STUB_RUST_RUNNING', 'STUB_OLLAMA_RUNNING',
      'STUB_GATEWAY_STOPPED_ID', 'STUB_RUST_STOPPED_ID',
      'STUB_FAIL_TAR_FOR', 'STUB_FAIL_EXTRACT', 'STUB_FAIL_STOP_FOR', 'STUB_FAIL_START_FOR')) {
    if ($psi.EnvironmentVariables.ContainsKey($name)) { $psi.EnvironmentVariables.Remove($name) }
  }
  $basePath = $psi.EnvironmentVariables['PATH']
  if ($null -eq $basePath) { $basePath = '' }
  $psi.EnvironmentVariables['PATH'] = $script:BinDir + [System.IO.Path]::PathSeparator + $basePath
  $psi.EnvironmentVariables['DOCKER_STUB_LOG'] = $script:DockerLog
  if ($script:StubPs1) { $psi.EnvironmentVariables['DOCKER_STUB_PS1'] = $script:StubPs1 }
  foreach ($k in $ExtraEnv.Keys) { $psi.EnvironmentVariables[[string]$k] = [string]$ExtraEnv[$k] }

  $proc = New-Object System.Diagnostics.Process
  $proc.StartInfo = $psi
  [void]$proc.Start()
  $proc.StandardInput.Close()
  $outTask = $proc.StandardOutput.ReadToEndAsync()
  $errTask = $proc.StandardError.ReadToEndAsync()
  $proc.WaitForExit()
  $out = $outTask.Result
  $err = $errTask.Result
  $combined = $out
  if ($err) { $combined += $err }
  Write-TextFile $script:OutFile $combined
  return $proc.ExitCode
}

function Docker-LogText { return (Read-TextFile $script:DockerLog) }

function Invoke-StubDockerText {
  param([string[]]$StubArgs)
  $oldPath = $env:PATH
  $oldStubPs1 = $env:DOCKER_STUB_PS1
  try {
    $env:PATH = $script:BinDir + [System.IO.Path]::PathSeparator + $oldPath
    if ($script:StubPs1) { $env:DOCKER_STUB_PS1 = $script:StubPs1 }
    $out = & docker @StubArgs 2>&1
    $lines = @()
    foreach ($item in @($out)) { if ($null -ne $item) { $lines += [string]$item } }
    return (($lines -join "`n").Trim())
  } finally {
    $env:PATH = $oldPath
    if ($null -eq $oldStubPs1) { Remove-Item Env:DOCKER_STUB_PS1 -ErrorAction SilentlyContinue } else { $env:DOCKER_STUB_PS1 = $oldStubPs1 }
  }
}

function Log-Contains {
  param([string]$Pattern)
  return ((Docker-LogText).IndexOf($Pattern, [System.StringComparison]::Ordinal) -ge 0)
}

function Latest-BackupDir {
  param([string]$OutputDir)
  if (-not (Test-Path -LiteralPath $OutputDir)) { return '' }
  $dirs = @(Get-ChildItem -LiteralPath $OutputDir -Directory -Filter 'ragv2-backup-*' -ErrorAction SilentlyContinue | Sort-Object Name)
  if ($dirs.Count -eq 0) { return '' }
  return $dirs[$dirs.Count - 1].FullName
}

function Get-Manifest {
  param([string]$BackupDir)
  $path = Join-Path $BackupDir 'manifest.json'
  if (-not (Test-Path -LiteralPath $path)) { return $null }
  return (Read-TextFile $path | ConvertFrom-Json)
}

function Fix-ManifestFile {
  param([string]$BackupDir, [string]$Name)
  $mpath = Join-Path $BackupDir 'manifest.json'
  $m = (Read-TextFile $mpath | ConvertFrom-Json)
  $fpath = Join-Path $BackupDir $Name
  $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $fpath).Hash.ToLowerInvariant()
  $len = [System.IO.FileInfo]::new($fpath).Length
  foreach ($f in @($m.files)) {
    if ($f.name -eq $Name) { $f.bytes = $len; $f.sha256 = $hash }
  }
  Write-TextFile $mpath (($m | ConvertTo-Json -Depth 10) + "`n")
}

function Make-ValidBackup {
  param([string]$BaseDir)
  [void](New-Item -ItemType Directory -Path $BaseDir -Force)
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $BaseDir 'backups'), '-Yes')
  if ($rc -ne 0) { return '' }
  return (Latest-BackupDir (Join-Path $BaseDir 'backups'))
}

function Expect-RestoreRejected {
  param([string]$Label, [string]$Dir)
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $Dir, '-Yes')
  Check-True "$Label`: exits non-zero" ($rc -ne 0)
  Check-True "$Label`: no docker stop before validation" (-not (Log-Contains 'stop '))
}

function Invoke-AllCases {
  # 1. backup -DryRun: discovery only, no files, no stop/start.
  New-Case
  $outDir = Join-Path $script:CaseDir 'out'
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', $outDir, '-DryRun')
  Check-Eq 'backup dry-run exits 0' ([string]$rc) '0'
  Check-True 'backup dry-run creates no files' (-not (Test-Path -LiteralPath $outDir))
  Check-True 'backup dry-run never stops' (-not (Log-Contains 'stop '))
  Check-True 'backup dry-run discovers via compose ps --all' (Log-Contains 'ps --all -q gateway-java')
  Check-Contains 'backup dry-run prints volume plan' $script:OutFile 'ragv2_gateway_data'
  Check-Contains 'backup dry-run uses forward-slash bind plan or volume mount' $script:OutFile ':/backup'

  # 2. backup without -Yes and redirected stdin fails.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'))
  Check-True 'backup without -Yes non-interactive fails' ($rc -ne 0)
  Check-Contains 'backup non-interactive message' $script:OutFile 'Use --yes for non-interactive backup.'
  Check-True 'backup non-interactive never stops' (-not (Log-Contains 'stop '))

  # 3. backup -Yes: gateway running only; manifest + restart-only-running.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes') -ExtraEnv @{ STUB_RUST_RUNNING = 'false' }
  Check-Eq 'backup -Yes exits 0' ([string]$rc) '0'
  $bdir = Latest-BackupDir (Join-Path $script:CaseDir 'out')
  Check-True 'backup creates timestamped dir' ($bdir -ne '')
  Check-True 'backup writes gateway archive' (Test-Path -LiteralPath (Join-Path $bdir 'gateway-data.tar.gz'))
  Check-True 'backup writes rust archive' (Test-Path -LiteralPath (Join-Path $bdir 'rust-index-data.tar.gz'))
  Check-True 'backup does not archive .env' (-not (Test-Path -LiteralPath (Join-Path $bdir '.env')))
  $m = Get-Manifest $bdir
  Check-Eq 'manifest format_version' ([string]$m.format_version) '1'
  Check-Eq 'manifest gateway volume' ([string]$m.volumes.'gateway-java') 'ragv2_gateway_data'
  Check-Eq 'manifest rust volume' ([string]$m.volumes.'engine-rust') 'ragv2_rust_index_data'
  Check-True 'manifest include_ollama false' (-not [bool]$m.include_ollama)
  $running = @($m.services_running) -join ','
  Check-Eq 'manifest services_running gateway only' $running 'gateway-java'
  $gwHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $bdir 'gateway-data.tar.gz')).Hash.ToLowerInvariant()
  $manifestText = Read-TextFile (Join-Path $bdir 'manifest.json')
  Check-True 'manifest gateway sha256 matches' ($manifestText.IndexOf($gwHash, [System.StringComparison]::Ordinal) -ge 0)
  Check-True 'backup stops only running gateway' (Log-Contains 'stop gw-container-1')
  Check-True 'backup does not stop stopped rust' (-not (Log-Contains 'stop rust-container-1'))
  Check-True 'backup restarts only previously running gateway' (Log-Contains 'start gw-container-1')
  Check-True 'backup does not start rust' (-not (Log-Contains 'start rust-container-1'))
  Check-True 'backup bind mount uses forward slashes' (Log-Contains ':/backup')
  $logText = Docker-LogText
  $hasBackslashBind = $logText -match '[A-Za-z]:\\[^ ]*:/backup'
  Check-True 'backup bind mount has no backslash host path' (-not $hasBackslashBind)
  Check-True 'backup never runs down -v' (-not (Log-Contains 'down'))
  Check-True 'backup archives via tar -czf /backup in container' (Log-Contains '-czf /backup/gateway-data.tar.gz')

  # 4. backup -IncludeOllama.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes', '-IncludeOllama')
  Check-Eq 'backup -IncludeOllama exits 0' ([string]$rc) '0'
  $bdir = Latest-BackupDir (Join-Path $script:CaseDir 'out')
  Check-True 'backup writes ollama archive' (Test-Path -LiteralPath (Join-Path $bdir 'ollama-data.tar.gz'))
  $m = Get-Manifest $bdir
  Check-True 'manifest include_ollama true' ([bool]$m.include_ollama)
  Check-Eq 'manifest ollama volume' ([string]$m.volumes.ollama) 'ragv2_ollama_data'
  Check-True 'ollama discovered by label filter' (Log-Contains 'label=com.docker.compose.service=ollama')
  Check-True 'ollama stopped when running' (Log-Contains 'stop ollama-container-1')

  # 5. backup -IncludeOllama without an ollama container fails before stops.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes', '-IncludeOllama') -ExtraEnv @{ STUB_OLLAMA_ID = '__EMPTY__' }
  Check-True 'backup -IncludeOllama without container fails' ($rc -ne 0)
  Check-True 'missing ollama never stops gateway' (-not (Log-Contains 'stop gw-container-1'))

  # 6. backup archive failure restarts previously running.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes') -ExtraEnv @{ STUB_FAIL_TAR_FOR = 'rust_index_data' }
  Check-True 'backup archive failure exits non-zero' ($rc -ne 0)
  Check-True 'backup failure restarts previously running' (Log-Contains 'start gw-container-1')

  # 7. -Project forwarding.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes', '-Project', 'customproj')
  Check-Eq 'backup -Project exits 0' ([string]$rc) '0'
  Check-True 'backup -Project forwards -p customproj' (Log-Contains '-p customproj')
  Check-True 'backup --project-directory points at repo root' (Log-Contains "--project-directory $($script:RepoRoot)")

  # 8. COMPOSE_PROJECT_NAME forwarding.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes') -ExtraEnv @{ COMPOSE_PROJECT_NAME = 'envproj' }
  Check-Eq 'backup COMPOSE_PROJECT_NAME exits 0' ([string]$rc) '0'
  Check-True 'backup forwards COMPOSE_PROJECT_NAME as -p' (Log-Contains '-p envproj')

  # 9. restore -DryRun validates without stop/start/extract.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Check-True 'fixture backup created' ($bdir -ne '')
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-DryRun')
  Check-Eq 'restore dry-run exits 0' ([string]$rc) '0'
  Check-True 'restore dry-run never stops' (-not (Log-Contains 'stop '))
  Check-True 'restore dry-run never starts' (-not (Log-Contains 'start '))
  Check-True 'restore dry-run never extracts' (-not (Log-Contains '-xzf /backup/'))

  # 10. restore missing manifest.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', (Join-Path $script:CaseDir 'nope'), '-Yes')
  Check-True 'restore missing manifest fails' ($rc -ne 0)
  Check-True 'restore missing manifest never stops' (-not (Log-Contains 'stop '))

  # 11. restore wrong format_version.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  $mpath = Join-Path $bdir 'manifest.json'
  $m = (Read-TextFile $mpath | ConvertFrom-Json)
  $m.format_version = 2
  Write-TextFile $mpath (($m | ConvertTo-Json -Depth 10) + "`n")
  Expect-RestoreRejected 'restore wrong format_version' $bdir

  # 12. restore checksum mismatch (same-length mutation).
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  $fpath = Join-Path $bdir 'gateway-data.tar.gz'
  $bytes = [System.IO.File]::ReadAllBytes($fpath)
  $bytes[0] = [byte][char]'X'
  [System.IO.File]::WriteAllBytes($fpath, $bytes)
  Expect-RestoreRejected 'restore checksum mismatch' $bdir
  Check-Contains 'restore checksum mismatch message' $script:OutFile 'Checksum mismatch'

  # 13. restore byte-size mismatch.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  $fs = [System.IO.File]::OpenWrite((Join-Path $bdir 'gateway-data.tar.gz'))
  try { $fs.Seek(0, [System.IO.SeekOrigin]::End) | Out-Null; $fs.Write([byte[]]([char[]]'extra'), 0, 5) } finally { $fs.Close() }
  Expect-RestoreRejected 'restore byte-size mismatch' $bdir

  # 14. restore corrupt tar (manifest fixed to match the corrupt bytes).
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Write-TextFile (Join-Path $bdir 'rust-index-data.tar.gz') 'not-a-real-tar-archive-content!!'
  Fix-ManifestFile $bdir 'rust-index-data.tar.gz'
  Expect-RestoreRejected 'restore corrupt tar' $bdir
  Check-Contains 'restore corrupt tar message' $script:OutFile 'integrity'

  # 15. restore volume mismatch abort before stop.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_GATEWAY_VOLUME = 'otherproj_gateway_data' }
  Check-True 'restore volume mismatch exits non-zero' ($rc -ne 0)
  Check-True 'restore volume mismatch never stops' (-not (Log-Contains 'stop '))
  Check-Contains 'volume mismatch error names both' $script:OutFile "Backup volume name 'ragv2_gateway_data' does not match current volume 'otherproj_gateway_data' for gateway-java."

  # 16. restore -Yes: stops/extracts/restarts only previously running; chown 10001.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_RUST_RUNNING = 'false' }
  Check-Eq 'restore -Yes exits 0' ([string]$rc) '0'
  Check-True 'restore stops running gateway' (Log-Contains 'stop gw-container-1')
  Check-True 'restore does not stop stopped rust' (-not (Log-Contains 'stop rust-container-1'))
  Check-True 'restore restarts only previously running' (Log-Contains 'start gw-container-1')
  Check-True 'restore does not start rust' (-not (Log-Contains 'start rust-container-1'))
  Check-True 'restore chowns 10001' (Log-Contains 'chown -R 10001:10001 /data')
  Check-True 'restore extract helper propagates errors (set -e)' (Log-Contains 'set -e;')
  Check-True 'restore extracts from /backup in container' (Log-Contains '-xzf /backup/gateway-data.tar.gz')
  Check-True 'restore never runs down -v' (-not (Log-Contains 'down'))

  # 17. restore with ollama data (no chown for ollama).
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out2'), '-Yes', '-IncludeOllama')
  $bdir = Latest-BackupDir (Join-Path $script:CaseDir 'out2')
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes')
  Check-Eq 'restore with ollama exits 0' ([string]$rc) '0'
  Check-True 'restore ollama extracted under /root/.ollama' (Log-Contains '/root/.ollama')
  Check-True 'restore stops ollama when running' (Log-Contains 'stop ollama-container-1')

  # 18. restore without -Yes non-interactive fails.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir)
  Check-True 'restore without -Yes non-interactive fails' ($rc -ne 0)
  Check-Contains 'restore non-interactive message' $script:OutFile 'Use --yes for non-interactive restore.'
  Check-True 'restore non-interactive never stops' (-not (Log-Contains 'stop '))

  # 19. restore -Project forwarding.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes', '-Project', 'customproj')
  Check-Eq 'restore -Project exits 0' ([string]$rc) '0'
  Check-True 'restore -Project forwards -p customproj' (Log-Contains '-p customproj')

  # 20. help / parameter errors.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Help')
  Check-Eq 'backup -Help exits 0' ([string]$rc) '0'
  Check-Contains 'backup help shows usage' $script:OutFile 'Usage:'
  Check-Contains 'backup help mentions -IncludeOllama' $script:OutFile '-IncludeOllama'

  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', 'dummy', '-Help')
  Check-Eq 'restore -Help exits 0' ([string]$rc) '0'
  Check-Contains 'restore help shows usage' $script:OutFile 'Usage:'
  Check-Contains 'restore help mentions -From' $script:OutFile '-From'

  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @()
  Check-True 'restore without -From fails' ($rc -ne 0)

  # 21. backup stop failure (rust) aborts before archive; gateway restarted.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes') -ExtraEnv @{ STUB_FAIL_STOP_FOR = 'rust-container-1' }
  Check-True 'backup stop failure exits non-zero' ($rc -ne 0)
  Check-True 'backup stop failure never archives' (-not (Log-Contains '-czf /backup/'))
  Check-True 'backup stop failure restarts already-stopped gateway' (Log-Contains 'start gw-container-1')
  Check-NotContains 'backup stop failure prints no success' $script:OutFile 'Backup created:'

  # 22. restore stop failure (rust) aborts before extract; gateway restarted.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_FAIL_STOP_FOR = 'rust-container-1' }
  Check-True 'restore stop failure exits non-zero' ($rc -ne 0)
  Check-True 'restore stop failure never extracts' (-not (Log-Contains '-xzf /backup/'))
  Check-True 'restore stop failure restarts already-stopped gateway' (Log-Contains 'start gw-container-1')
  Check-NotContains 'restore stop failure prints no success' $script:OutFile 'Restore complete'

  # 23. restore extraction failure propagates (set -e) and restarts running.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_FAIL_EXTRACT = '1' }
  Check-True 'restore extract failure exits non-zero' ($rc -ne 0)
  Check-True 'restore extract failure restarts previously running' (Log-Contains 'start gw-container-1')
  Check-True 'restore extract helper propagates errors (set -e)' (Log-Contains 'set -e;')
  Check-NotContains 'restore extract failure prints no success' $script:OutFile 'Restore complete'

  # 24. restore COMPOSE_PROJECT_NAME forwarding.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ COMPOSE_PROJECT_NAME = 'envproj' }
  Check-Eq 'restore COMPOSE_PROJECT_NAME exits 0' ([string]$rc) '0'
  Check-True 'restore forwards COMPOSE_PROJECT_NAME as -p' (Log-Contains '-p envproj')

  # 25. restore with missing Ollama container aborts before stop.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out2'), '-Yes', '-IncludeOllama')
  $bdir = Latest-BackupDir (Join-Path $script:CaseDir 'out2')
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_OLLAMA_ID = '__EMPTY__' }
  Check-True 'restore missing ollama container exits non-zero' ($rc -ne 0)
  Check-True 'restore missing ollama never stops' (-not (Log-Contains 'stop '))
  Check-Contains 'restore missing ollama error mentions ollama' $script:OutFile 'Ollama container not found'

  # 26. restore Ollama extract omits chown (gateway/rust keep chown 10001).
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out2'), '-Yes', '-IncludeOllama')
  $bdir = Latest-BackupDir (Join-Path $script:CaseDir 'out2')
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes')
  Check-Eq 'restore ollama (review) exits 0' ([string]$rc) '0'
  $ollamaExtractLines = @()
  foreach ($line in ((Docker-LogText) -split "`n")) {
    if ($line.IndexOf('-xzf', [System.StringComparison]::Ordinal) -ge 0 -and $line.IndexOf('ollama-data.tar.gz', [System.StringComparison]::Ordinal) -ge 0) {
      $ollamaExtractLines += $line
    }
  }
  $ollamaChowned = $false
  foreach ($line in $ollamaExtractLines) {
    if ($line.IndexOf('chown', [System.StringComparison]::Ordinal) -ge 0) { $ollamaChowned = $true }
  }
  Check-True 'restore ollama extract omits chown' (($ollamaExtractLines.Count -ge 1) -and (-not $ollamaChowned))
  Check-True 'restore ollama extract propagates errors (set -e)' (Log-Contains 'set -e;')

  # 27. restore start failure is fatal (no success message).
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_FAIL_START_FOR = 'gw-container-1' }
  Check-True 'restore start failure exits non-zero' ($rc -ne 0)
  Check-NotContains 'restore start failure prints no success' $script:OutFile 'Restore complete'

  # 28. Stub emulates docker compose ps: stopped containers only with --all.
  New-Case
  $oldGwRunning = $env:STUB_GATEWAY_RUNNING
  try {
    $env:STUB_GATEWAY_RUNNING = 'false'
    $composeBaseArgs = @('compose', '--project-directory', $script:RepoRoot, '-f', (Join-Path $script:RepoRoot 'compose.yaml'))
    $runningOut = Invoke-StubDockerText -StubArgs ($composeBaseArgs + @('ps', '-q', 'gateway-java'))
    $allOut = Invoke-StubDockerText -StubArgs ($composeBaseArgs + @('ps', '--all', '-q', 'gateway-java'))
    Check-Eq 'stub compose ps omits stopped container without --all' $runningOut ''
    Check-Eq 'stub compose ps --all includes stopped container' $allOut 'gw-container-1'
  } finally {
    if ($null -eq $oldGwRunning) { Remove-Item Env:STUB_GATEWAY_RUNNING -ErrorAction SilentlyContinue } else { $env:STUB_GATEWAY_RUNNING = $oldGwRunning }
  }

  # 29. backup with stopped gateway discovers, archives, stops/restarts only rust.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes') -ExtraEnv @{ STUB_GATEWAY_RUNNING = 'false' }
  Check-Eq 'backup with stopped gateway exits 0' ([string]$rc) '0'
  $bdir = Latest-BackupDir (Join-Path $script:CaseDir 'out')
  Check-True 'backup with stopped gateway writes gateway archive' (Test-Path -LiteralPath (Join-Path $bdir 'gateway-data.tar.gz'))
  $m = Get-Manifest $bdir
  Check-Eq 'backup with stopped gateway manifest rust only' (@($m.services_running) -join ',') 'engine-rust'
  Check-True 'backup stopped gateway is not stopped' (-not (Log-Contains 'stop gw-container-1'))
  Check-True 'backup running rust is stopped' (Log-Contains 'stop rust-container-1')
  Check-True 'backup running rust is restarted' (Log-Contains 'start rust-container-1')
  Check-True 'backup stopped gateway is not started' (-not (Log-Contains 'start gw-container-1'))
  Check-True 'backup discovery includes stopped containers' (Log-Contains 'ps --all -q gateway-java')

  # 30. restore with stopped gateway discovers, stops/restarts only rust.
  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_GATEWAY_RUNNING = 'false' }
  Check-Eq 'restore with stopped gateway exits 0' ([string]$rc) '0'
  Check-True 'restore stopped gateway is not stopped' (-not (Log-Contains 'stop gw-container-1'))
  Check-True 'restore running rust is stopped' (Log-Contains 'stop rust-container-1')
  Check-True 'restore running rust is restarted' (Log-Contains 'start rust-container-1')
  Check-True 'restore stopped gateway is not started' (-not (Log-Contains 'start gw-container-1'))
  Check-True 'restore discovery includes stopped containers' (Log-Contains 'ps --all -q gateway-java')

  # 31. Multiple container IDs: prefer the running container for backup/restore.
  New-Case
  $rc = Invoke-ScriptClean -ScriptPath $script:BackupPath -ScriptArgs @('-Output', (Join-Path $script:CaseDir 'out'), '-Yes') -ExtraEnv @{ STUB_GATEWAY_STOPPED_ID = 'gw-stopped-0' }
  Check-Eq 'backup prefers running container among multiple IDs' ([string]$rc) '0'
  Check-True 'backup stops running gateway not stopped duplicate' (Log-Contains 'stop gw-container-1')
  Check-True 'backup never stops stopped duplicate' (-not (Log-Contains 'stop gw-stopped-0'))
  Check-True 'backup restarts running gateway' (Log-Contains 'start gw-container-1')

  New-Case
  $bdir = Make-ValidBackup $script:CaseDir
  Clear-DockerLog
  $rc = Invoke-ScriptClean -ScriptPath $script:RestorePath -ScriptArgs @('-From', $bdir, '-Yes') -ExtraEnv @{ STUB_GATEWAY_STOPPED_ID = 'gw-stopped-0' }
  Check-Eq 'restore prefers running container among multiple IDs' ([string]$rc) '0'
  Check-True 'restore stops running gateway not stopped duplicate' (Log-Contains 'stop gw-container-1')
  Check-True 'restore never stops stopped duplicate' (-not (Log-Contains 'stop gw-stopped-0'))
  Check-True 'restore restarts running gateway' (Log-Contains 'start gw-container-1')
}

$unixStub = @'
#!/bin/sh
if [ -n "${DOCKER_STUB_LOG:-}" ]; then printf '%s\n' "$*" >> "$DOCKER_STUB_LOG"; fi
last=""
for a in "$@"; do last="$a"; done
case "${1:-}" in
  compose)
    all=0
    for a in "$@"; do case "$a" in --all|-a) all=1 ;; esac; done
    case "$last" in
      gateway-java)
        id="${STUB_GATEWAY_ID:-gw-container-1}"
        stopped="${STUB_GATEWAY_STOPPED_ID:-}"
        running="${STUB_GATEWAY_RUNNING:-true}" ;;
      engine-rust)
        id="${STUB_RUST_ID:-rust-container-1}"
        stopped="${STUB_RUST_STOPPED_ID:-}"
        running="${STUB_RUST_RUNNING:-true}" ;;
      *) echo "stub docker: unknown compose service $last" >&2; exit 1 ;;
    esac
    if [ "$all" = "1" ] && [ -n "$stopped" ]; then printf '%s\n' "$stopped"; fi
    if [ "$running" = "true" ] || [ "$all" = "1" ]; then if [ -n "$id" ]; then printf '%s\n' "$id"; fi; fi ;;
  ps)
    if [ "${STUB_OLLAMA_ID:-}" = "__EMPTY__" ]; then :;
    elif [ -n "${STUB_OLLAMA_ID+x}" ]; then printf '%s\n' "$STUB_OLLAMA_ID";
    else printf '%s\n' "ollama-container-1"; fi ;;
  inspect)
    fmt=""
    prev=""
    for a in "$@"; do if [ "$prev" = "-f" ]; then fmt="$a"; fi; prev="$a"; done
    id="$last"
    if [ -z "$fmt" ]; then
      case "$id" in
        "${STUB_GATEWAY_STOPPED_ID:-__none__}") vol="${STUB_GATEWAY_VOLUME:-ragv2_gateway_data}"; dest="/data"; run="false" ;;
        "${STUB_RUST_STOPPED_ID:-__none__}") vol="${STUB_RUST_VOLUME:-ragv2_rust_index_data}"; dest="/data"; run="false" ;;
        "${STUB_GATEWAY_ID:-gw-container-1}") vol="${STUB_GATEWAY_VOLUME:-ragv2_gateway_data}"; dest="/data"; run="${STUB_GATEWAY_RUNNING:-true}" ;;
        "${STUB_RUST_ID:-rust-container-1}") vol="${STUB_RUST_VOLUME:-ragv2_rust_index_data}"; dest="/data"; run="${STUB_RUST_RUNNING:-true}" ;;
        "${STUB_OLLAMA_ID:-ollama-container-1}") vol="${STUB_OLLAMA_VOLUME:-ragv2_ollama_data}"; dest="/root/.ollama"; run="${STUB_OLLAMA_RUNNING:-true}" ;;
        *) vol="stub_data"; dest="/data"; run="true" ;;
      esac
      if [ "$run" = "true" ]; then runjson="true"; else runjson="false"; fi
      printf '{"Id":"%s","Image":"stub-gateway-image","Config":{"Labels":{"com.docker.compose.project":"%s"}},"Mounts":[{"Type":"volume","Name":"%s","Destination":"%s"}],"State":{"Running":%s,"Status":"running","Health":{"Status":"healthy"}}}\n' "$id" "${STUB_PROJECT_LABEL:-ragv2}" "$vol" "$dest" "$runjson"
      exit 0
    fi
    case "$fmt" in
      *".Image"*) printf '%s\n' "stub-gateway-image" ;;
      *"com.docker.compose.project"*) printf '%s\n' "${STUB_PROJECT_LABEL:-ragv2}" ;;
      *".Mounts"*)
        case "$id" in
          "${STUB_GATEWAY_STOPPED_ID:-__none__}") printf '%s:/data\n' "${STUB_GATEWAY_VOLUME:-ragv2_gateway_data}" ;;
          "${STUB_RUST_STOPPED_ID:-__none__}") printf '%s:/data\n' "${STUB_RUST_VOLUME:-ragv2_rust_index_data}" ;;
          "${STUB_GATEWAY_ID:-gw-container-1}") printf '%s:/data\n' "${STUB_GATEWAY_VOLUME:-ragv2_gateway_data}" ;;
          "${STUB_RUST_ID:-rust-container-1}") printf '%s:/data\n' "${STUB_RUST_VOLUME:-ragv2_rust_index_data}" ;;
          *) printf '%s:/root/.ollama\n' "${STUB_OLLAMA_VOLUME:-ragv2_ollama_data}" ;;
        esac ;;
      *".State.Running"*)
        case "$id" in
          "${STUB_GATEWAY_STOPPED_ID:-__none__}"|"${STUB_RUST_STOPPED_ID:-__none__}") printf '%s\n' "false" ;;
          "${STUB_GATEWAY_ID:-gw-container-1}") printf '%s\n' "${STUB_GATEWAY_RUNNING:-true}" ;;
          "${STUB_RUST_ID:-rust-container-1}") printf '%s\n' "${STUB_RUST_RUNNING:-true}" ;;
          *) printf '%s\n' "${STUB_OLLAMA_RUNNING:-true}" ;;
        esac ;;
      *"State.Health"*) printf '%s\n' "healthy" ;;
      *) echo "stub docker: unsupported inspect format $fmt" >&2; exit 1 ;;
    esac ;;
  stop)
    if [ -n "${STUB_FAIL_STOP_FOR:-}" ]; then
      case "$*" in *"$STUB_FAIL_STOP_FOR"*) exit 1 ;; esac
    fi ;;
  start)
    if [ -n "${STUB_FAIL_START_FOR:-}" ]; then
      case "$*" in *"$STUB_FAIL_START_FOR"*) exit 1 ;; esac
    fi ;;
  run)
    joined="$*"
    entry=""; prev=""
    for a in "$@"; do if [ "$prev" = "--entrypoint" ]; then entry="$a"; fi; prev="$a"; done
    bind=""; volarg=""; prev=""
    for a in "$@"; do
      if [ "$prev" = "-v" ]; then
        case "$a" in *":/backup"*) bind="${a%%:/backup*}" ;; *) volarg="$a" ;; esac
      fi
      prev="$a"
    done
    if [ "$entry" = "tar" ]; then
      case "$joined" in
        *"-czf /backup/"*)
          arch=""; prev=""
          for a in "$@"; do if [ "$prev" = "-czf" ]; then arch="$a"; fi; prev="$a"; done
          fname="${arch##*/}"
          if [ -n "${STUB_FAIL_TAR_FOR:-}" ]; then
            case "$volarg" in *"$STUB_FAIL_TAR_FOR"*) exit 1 ;; esac
          fi
          case "$volarg" in
            *gateway_data*) content="RAGV2STUBTAR:gateway-data" ;;
            *rust_index_data*) content="RAGV2STUBTAR:rust-index-data" ;;
            *ollama_data*) content="RAGV2STUBTAR:ollama-data" ;;
            *) content="RAGV2STUBTAR:generic" ;;
          esac
          printf '%s\n' "$content" > "$bind/$fname"
          exit 0 ;;
        *"-tzf /backup/"*)
          arch=""; prev=""
          for a in "$@"; do if [ "$prev" = "-tzf" ]; then arch="$a"; fi; prev="$a"; done
          fname="${arch##*/}"
          [ -f "$bind/$fname" ] || exit 1
          prefix="$(head -c 13 "$bind/$fname")"
          [ "$prefix" = "RAGV2STUBTAR:" ] || exit 1
          exit 0 ;;
      esac
    fi
    if [ "$entry" = "sh" ]; then
      case "$joined" in
        *"-xzf /backup/"*)
          fname="$(printf '%s' "$joined" | sed -n 's/.*-xzf \/backup\/\([A-Za-z0-9._-]*\).*/\1/p')"
          [ -n "$fname" ] || exit 1
          [ -f "$bind/$fname" ] || exit 1
          prefix="$(head -c 13 "$bind/$fname")"
          [ "$prefix" = "RAGV2STUBTAR:" ] || exit 1
          if [ "${STUB_FAIL_EXTRACT:-0}" = "1" ]; then exit 1; fi
          exit 0 ;;
      esac
    fi
    echo "stub docker: unsupported run: $joined" >&2; exit 1 ;;
  *) echo "stub docker: unsupported command $*" >&2; exit 1 ;;
esac
'@

$windowsStubPs1 = @'
$ErrorActionPreference = 'Continue'
$joined = ($args -join ' ')
$enc = New-Object System.Text.UTF8Encoding($false)
$log = [Environment]::GetEnvironmentVariable('DOCKER_STUB_LOG')
if ($log) { [System.IO.File]::AppendAllText($log, $joined + "`n", $enc) }
function Get-StubEnv([string]$Name, [string]$Default) {
  $v = [Environment]::GetEnvironmentVariable($Name)
  if ($null -eq $v) { return $Default }
  return $v
}
function Last-Arg { param([object[]]$Items) if ($null -eq $Items -or $Items.Count -eq 0) { return '' }; return [string]$Items[$Items.Count - 1] }
$cmd = ''
if ($args.Count -gt 0) { $cmd = [string]$args[0] }
if ($cmd -eq 'compose') {
  $all = $false
  foreach ($a in $args) {
    if ([string]$a -eq '--all' -or [string]$a -eq '-a') { $all = $true }
  }
  $svc = Last-Arg -Items $args
  if ($svc -eq 'gateway-java') {
    $id = Get-StubEnv 'STUB_GATEWAY_ID' 'gw-container-1'
    $stopped = Get-StubEnv 'STUB_GATEWAY_STOPPED_ID' ''
    $running = Get-StubEnv 'STUB_GATEWAY_RUNNING' 'true'
  } elseif ($svc -eq 'engine-rust') {
    $id = Get-StubEnv 'STUB_RUST_ID' 'rust-container-1'
    $stopped = Get-StubEnv 'STUB_RUST_STOPPED_ID' ''
    $running = Get-StubEnv 'STUB_RUST_RUNNING' 'true'
  } else {
    [Console]::Error.WriteLine("stub docker: unknown compose service $svc"); exit 1
  }
  $lines = @()
  if ($all -and $stopped -ne '') { $lines += $stopped }
  if (($running -eq 'true') -or $all) { if ($id -ne '') { $lines += $id } }
  if ($lines.Count -gt 0) { Write-Output ($lines -join "`n") }
  exit 0
}
if ($cmd -eq 'ps') {
  $v = [Environment]::GetEnvironmentVariable('STUB_OLLAMA_ID')
  if ($v -eq '__EMPTY__') { exit 0 }
  if ($null -ne $v) { Write-Output $v } else { Write-Output 'ollama-container-1' }
  exit 0
}
if ($cmd -eq 'inspect') {
  $id = Last-Arg -Items $args
  $gwId = Get-StubEnv 'STUB_GATEWAY_ID' 'gw-container-1'
  $rustId = Get-StubEnv 'STUB_RUST_ID' 'rust-container-1'
  $ollamaId = Get-StubEnv 'STUB_OLLAMA_ID' 'ollama-container-1'
  if ($ollamaId -eq '__EMPTY__') { $ollamaId = 'ollama-container-1' }
  $gwStoppedId = Get-StubEnv 'STUB_GATEWAY_STOPPED_ID' ''
  $rustStoppedId = Get-StubEnv 'STUB_RUST_STOPPED_ID' ''
  $fmt = ''
  for ($i = 0; $i -lt $args.Count; $i++) { if ([string]$args[$i] -eq '-f' -and ($i + 1) -lt $args.Count) { $fmt = [string]$args[$i + 1] } }
  if ($fmt -ne '') {
    if ($fmt.IndexOf('.Image') -ge 0) { Write-Output 'stub-gateway-image'; exit 0 }
    if ($fmt.IndexOf('com.docker.compose.project') -ge 0) { Write-Output (Get-StubEnv 'STUB_PROJECT_LABEL' 'ragv2'); exit 0 }
    if ($fmt.IndexOf('.Mounts') -ge 0) {
      if (($gwStoppedId -ne '' -and $id -eq $gwStoppedId) -or $id -eq $gwId) { Write-Output ((Get-StubEnv 'STUB_GATEWAY_VOLUME' 'ragv2_gateway_data') + ':/data') }
      elseif (($rustStoppedId -ne '' -and $id -eq $rustStoppedId) -or $id -eq $rustId) { Write-Output ((Get-StubEnv 'STUB_RUST_VOLUME' 'ragv2_rust_index_data') + ':/data') }
      else { Write-Output ((Get-StubEnv 'STUB_OLLAMA_VOLUME' 'ragv2_ollama_data') + ':/root/.ollama') }
      exit 0
    }
    if ($fmt.IndexOf('.State.Running') -ge 0) {
      if (($gwStoppedId -ne '' -and $id -eq $gwStoppedId) -or ($rustStoppedId -ne '' -and $id -eq $rustStoppedId)) { Write-Output 'false' }
      elseif ($id -eq $gwId) { Write-Output (Get-StubEnv 'STUB_GATEWAY_RUNNING' 'true') }
      elseif ($id -eq $rustId) { Write-Output (Get-StubEnv 'STUB_RUST_RUNNING' 'true') }
      else { Write-Output (Get-StubEnv 'STUB_OLLAMA_RUNNING' 'true') }
      exit 0
    }
    if ($fmt.IndexOf('State.Health') -ge 0) { Write-Output 'healthy'; exit 0 }
    [Console]::Error.WriteLine("stub docker: unsupported inspect format $fmt"); exit 1
  }
  $vol = 'stub_data'; $dest = '/data'; $runStr = 'true'
  if ($gwStoppedId -ne '' -and $id -eq $gwStoppedId) { $vol = Get-StubEnv 'STUB_GATEWAY_VOLUME' 'ragv2_gateway_data'; $runStr = 'false' }
  elseif ($rustStoppedId -ne '' -and $id -eq $rustStoppedId) { $vol = Get-StubEnv 'STUB_RUST_VOLUME' 'ragv2_rust_index_data'; $runStr = 'false' }
  elseif ($id -eq $gwId) { $vol = Get-StubEnv 'STUB_GATEWAY_VOLUME' 'ragv2_gateway_data'; $runStr = Get-StubEnv 'STUB_GATEWAY_RUNNING' 'true' }
  elseif ($id -eq $rustId) { $vol = Get-StubEnv 'STUB_RUST_VOLUME' 'ragv2_rust_index_data'; $runStr = Get-StubEnv 'STUB_RUST_RUNNING' 'true' }
  elseif ($id -eq $ollamaId) { $vol = Get-StubEnv 'STUB_OLLAMA_VOLUME' 'ragv2_ollama_data'; $dest = '/root/.ollama'; $runStr = Get-StubEnv 'STUB_OLLAMA_RUNNING' 'true' }
  $obj = [ordered]@{
    Id = $id
    Image = 'stub-gateway-image'
    Config = @{ Labels = @{ 'com.docker.compose.project' = (Get-StubEnv 'STUB_PROJECT_LABEL' 'ragv2') } }
    Mounts = @( @{ Type = 'volume'; Name = $vol; Destination = $dest } )
    State = @{ Running = ($runStr -eq 'true'); Status = 'running'; Health = @{ Status = 'healthy' } }
  }
  Write-Output (@($obj) | ConvertTo-Json -Depth 10 -Compress)
  exit 0
}
if ($cmd -eq 'stop') {
  $failStop = [Environment]::GetEnvironmentVariable('STUB_FAIL_STOP_FOR')
  if ($failStop -and $joined.IndexOf($failStop) -ge 0) { exit 1 }
  exit 0
}
if ($cmd -eq 'start') {
  $failStart = [Environment]::GetEnvironmentVariable('STUB_FAIL_START_FOR')
  if ($failStart -and $joined.IndexOf($failStart) -ge 0) { exit 1 }
  exit 0
}
if ($cmd -eq 'run') {
  $entry = ''
  $bind = ''
  $volarg = ''
  for ($i = 0; $i -lt $args.Count; $i++) {
    $a = [string]$args[$i]
    if ($a -eq '--entrypoint' -and ($i + 1) -lt $args.Count) { $entry = [string]$args[$i + 1] }
    if ($a -eq '-v' -and ($i + 1) -lt $args.Count) {
      $v = [string]$args[$i + 1]
      if ($v.EndsWith(':/backup') -or $v.IndexOf(':/backup') -ge 0) {
        $bind = $v.Substring(0, $v.IndexOf(':/backup'))
      } else { $volarg = $v }
    }
  }
  if ($entry -eq 'tar' -and $joined.IndexOf('-czf /backup/') -ge 0) {
    $arch = ''
    for ($i = 0; $i -lt $args.Count; $i++) { if ([string]$args[$i] -eq '-czf' -and ($i + 1) -lt $args.Count) { $arch = [string]$args[$i + 1] } }
    $fname = Split-Path -Leaf $arch
    $failFor = [Environment]::GetEnvironmentVariable('STUB_FAIL_TAR_FOR')
    if ($failFor -and $volarg.IndexOf($failFor) -ge 0) { exit 1 }
    $content = 'RAGV2STUBTAR:generic'
    if ($volarg.IndexOf('gateway_data') -ge 0) { $content = 'RAGV2STUBTAR:gateway-data' }
    elseif ($volarg.IndexOf('rust_index_data') -ge 0) { $content = 'RAGV2STUBTAR:rust-index-data' }
    elseif ($volarg.IndexOf('ollama_data') -ge 0) { $content = 'RAGV2STUBTAR:ollama-data' }
    [System.IO.File]::WriteAllText((Join-Path $bind $fname), $content + "`n", $enc)
    exit 0
  }
  if ($entry -eq 'tar' -and $joined.IndexOf('-tzf /backup/') -ge 0) {
    $arch = ''
    for ($i = 0; $i -lt $args.Count; $i++) { if ([string]$args[$i] -eq '-tzf' -and ($i + 1) -lt $args.Count) { $arch = [string]$args[$i + 1] } }
    $fname = Split-Path -Leaf $arch
    $p = Join-Path $bind $fname
    if (-not (Test-Path -LiteralPath $p)) { exit 1 }
    $text = [System.IO.File]::ReadAllText($p)
    if (-not $text.StartsWith('RAGV2STUBTAR:')) { exit 1 }
    exit 0
  }
  if ($entry -eq 'sh' -and $joined.IndexOf('-xzf /backup/') -ge 0) {
    $m = [regex]::Match($joined, '-xzf /backup/([A-Za-z0-9._-]+)')
    if (-not $m.Success) { exit 1 }
    $p = Join-Path $bind $m.Groups[1].Value
    if (-not (Test-Path -LiteralPath $p)) { exit 1 }
    $text = [System.IO.File]::ReadAllText($p)
    if (-not $text.StartsWith('RAGV2STUBTAR:')) { exit 1 }
    if ([Environment]::GetEnvironmentVariable('STUB_FAIL_EXTRACT') -eq '1') { exit 1 }
    exit 0
  }
  [Console]::Error.WriteLine("stub docker: unsupported run: $joined"); exit 1
}
[Console]::Error.WriteLine("stub docker: unsupported command: $joined"); exit 1
'@

$exitCode = 0
try {
  if (-not (Test-Path -LiteralPath $script:BackupPath -PathType Leaf)) {
    Add-Fail "backup.ps1 exists: $($script:BackupPath)"
  }
  if (-not (Test-Path -LiteralPath $script:RestorePath -PathType Leaf)) {
    Add-Fail "restore.ps1 exists: $($script:RestorePath)"
  }
  if ((Test-Path -LiteralPath $script:BackupPath -PathType Leaf) -and (Test-Path -LiteralPath $script:RestorePath -PathType Leaf)) {
    $script:HostExecutable = Resolve-HostExecutable
    $script:TmpRoot = Join-Path ([System.IO.Path]::GetTempPath()) ('ragv2-backup-ps-' + [Guid]::NewGuid().ToString('N'))
    [void](New-Item -ItemType Directory -Path $script:TmpRoot -Force)
    $script:BinDir = Join-Path $script:TmpRoot 'bin'
    [void](New-Item -ItemType Directory -Path $script:BinDir -Force)

    if ($script:IsUnix) {
      $dockerStub = Join-Path $script:BinDir 'docker'
      Write-TextFile $dockerStub ($unixStub + "`n")
      & chmod +x $dockerStub
    } else {
      $script:StubPs1 = Join-Path $script:BinDir 'docker-stub.ps1'
      Write-TextFile $script:StubPs1 ($windowsStubPs1 + "`n")
      $shim = "@echo off`r`npowershell -NoProfile -ExecutionPolicy Bypass -File `"%DOCKER_STUB_PS1%`" %*`r`nexit /b %ERRORLEVEL%`r`n"
      Write-TextFile (Join-Path $script:BinDir 'docker.cmd') $shim
    }

    Invoke-AllCases
  }
} catch {
  Add-Fail ("unexpected test error: " + $_.Exception.Message)
} finally {
  if ($script:TmpRoot -and (Test-Path -LiteralPath $script:TmpRoot)) {
    Remove-Item -LiteralPath $script:TmpRoot -Recurse -Force -ErrorAction SilentlyContinue
  }
}

Write-Output ''
Write-Output ("{0} passed, {1} failed" -f $script:Pass, $script:Fail)
if ($script:Fail -gt 0) { $exitCode = 1 }
exit $exitCode
