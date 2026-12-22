# Tests for scripts/setup.ps1. Uses only temporary env files and a stub docker.
# Works on Windows PowerShell 5.1 and PowerShell 7 (Windows or Unix).

$script:ScriptRoot = $PSScriptRoot
if (-not $script:ScriptRoot) {
  $script:ScriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
}
$script:RepoRoot = Split-Path -Parent $script:ScriptRoot
$script:SetupPath = Join-Path $script:ScriptRoot 'setup.ps1'
$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

$isWindowsVar = Get-Variable -Name IsWindows -ValueOnly -ErrorAction SilentlyContinue
$script:IsUnix = ($PSVersionTable.PSEdition -eq 'Core') -and (-not $isWindowsVar)

$script:Pass = 0
$script:Fail = 0
$script:CaseNum = 0
$script:TmpRoot = $null
$script:CaseDir = $null
$script:EnvFile = $null
$script:OriginalEnv = $null
$script:DockerLog = $null
$script:OutFile = $null
$script:BinDir = $null
$script:HostExecutable = $null

$script:CleanEnvVars = @(
  'AI_MODE', 'EMBEDDING_PROVIDER', 'LLM_PROVIDER', 'OLLAMA_BASE_URL', 'OLLAMA_EMBEDDING_MODEL',
  'OPENCODE_GO_KEY', 'LLM_API_KEY', 'EMBEDDING_API_KEY', 'LLM_CHAT_URL', 'LLM_MODEL',
  'EMBEDDING_URL', 'EMBEDDING_MODEL', 'GATEWAY_PORT', 'GATEWAY_BIND', 'GATEWAY_HOST',
  'RAG_API_KEY', 'RAG_AUTH_MODE', 'ENDPOINT_OPENCODE', 'ENDPOINT_TEXT_OPENCODE',
  'EMBEDDING', 'TEXT_MODEL', 'DOCKER_STUB_LOG', 'DOCKER_STUB_FAIL_COMPOSE_VERSION',
  'DOCKER_STUB_ENV_LOG', 'DOCKER_STUB_ENVFILE_LOG', 'DOCKER_STUB_FAIL_DAEMON'
)

function Write-TextFile {
  param([string]$Path, [string]$Text)
  [System.IO.File]::WriteAllText($Path, $Text, $script:Utf8NoBom)
}

function Read-TextFile {
  param([string]$Path)
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return '' }
  return [System.IO.File]::ReadAllText($Path, $script:Utf8NoBom)
}

function Add-Pass {
  param([string]$Label)
  $script:Pass++
  Write-Output "ok - $Label"
}

function Add-Fail {
  param([string]$Label)
  $script:Fail++
  Write-Output "not ok - $Label"
}

function Check-Eq {
  param([string]$Label, [string]$Actual, [string]$Expected)
  if ($Actual -ceq $Expected) {
    Add-Pass $Label
  } else {
    Add-Fail ("{0} (expected '{1}', got '{2}')" -f $Label, $Expected, $Actual)
  }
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

function Files-Equal {
  param([string]$PathA, [string]$PathB)
  if (-not (Test-Path -LiteralPath $PathA -PathType Leaf)) { return $false }
  if (-not (Test-Path -LiteralPath $PathB -PathType Leaf)) { return $false }
  $a = [System.IO.File]::ReadAllBytes($PathA)
  $b = [System.IO.File]::ReadAllBytes($PathB)
  return ([Convert]::ToBase64String($a) -ceq [Convert]::ToBase64String($b))
}

function Test-NoUtf8Bom {
  param([string]$Path)
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
  $bytes = [System.IO.File]::ReadAllBytes($Path)
  if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
    return $false
  }
  return $true
}

function Get-EnvFileValue {
  param([string]$File, [string]$Key)
  $text = Read-TextFile $File
  if ($text.Length -eq 0) { return '' }
  $value = ''
  foreach ($raw in ($text -split "`n")) {
    $line = $raw
    if ($line.EndsWith("`r")) { $line = $line.Substring(0, $line.Length - 1) }
    if ($line.StartsWith("$Key=", [System.StringComparison]::Ordinal)) {
      $value = $line.Substring($Key.Length + 1)
    }
  }
  return $value
}

function Get-EnvActiveCount {
  param([string]$File, [string]$Key)
  $text = Read-TextFile $File
  $count = 0
  if ($text.Length -eq 0) { return 0 }
  foreach ($raw in ($text -split "`n")) {
    $line = $raw
    if ($line.EndsWith("`r")) { $line = $line.Substring(0, $line.Length - 1) }
    if ($line.StartsWith("$Key=", [System.StringComparison]::Ordinal)) { $count++ }
  }
  return $count
}

function Check-EnvValue {
  param([string]$Label, [string]$File, [string]$Key, [string]$Expected)
  $actual = Get-EnvFileValue $File $Key
  if ($actual -ceq $Expected) {
    Add-Pass $Label
  } else {
    Add-Fail ("{0} (value mismatch for {1})" -f $Label, $Key)
  }
}

function Check-NoSecretInOutput {
  param([string]$Label, [string]$Secret)
  $text = Read-TextFile $script:OutFile
  if ($text.IndexOf($Secret, [System.StringComparison]::Ordinal) -ge 0) {
    Add-Fail $Label
  } else {
    Add-Pass $Label
  }
}

function Get-BackupPaths {
  param([string]$EnvPath)
  $dir = [System.IO.Path]::GetDirectoryName($EnvPath)
  $leaf = [System.IO.Path]::GetFileName($EnvPath)
  $prefix = $leaf + '.bak.'
  $result = New-Object System.Collections.ArrayList
  if (Test-Path -LiteralPath $dir -PathType Container) {
    foreach ($item in (Get-ChildItem -LiteralPath $dir -Force)) {
      if ((-not $item.PSIsContainer) -and $item.Name.StartsWith($prefix, [System.StringComparison]::Ordinal)) {
        [void]$result.Add($item.FullName)
      }
    }
  }
  return $result.ToArray()
}

function Check-BackupMatches {
  param([string]$Label, [string]$Original, [string]$EnvPath)
  $backups = @(Get-BackupPaths $EnvPath)
  if ($backups.Count -ne 1) {
    Add-Fail ("{0} (expected 1 backup, found {1})" -f $Label, $backups.Count)
    return
  }
  if (Files-Equal $Original $backups[0]) {
    Add-Pass $Label
  } else {
    Add-Fail ("{0} (backup content differs from original)" -f $Label)
  }
}

function Check-NoBackups {
  param([string]$Label, [string]$EnvPath)
  $backups = @(Get-BackupPaths $EnvPath)
  Check-Eq $Label ([string]$backups.Count) '0'
}

function Get-DockerCallCount {
  if (-not (Test-Path -LiteralPath $script:DockerLog -PathType Leaf)) { return 0 }
  $text = Read-TextFile $script:DockerLog
  if ($text.Length -eq 0) { return 0 }
  $trimmed = $text.TrimEnd([char[]]@([char]13, [char]10))
  if ($trimmed.Length -eq 0) { return 0 }
  return @($trimmed -split '\r?\n').Count
}

function Get-DockerCallLine {
  param([int]$Index)
  if (-not (Test-Path -LiteralPath $script:DockerLog -PathType Leaf)) { return '' }
  $text = Read-TextFile $script:DockerLog
  if ($text.Length -eq 0) { return '' }
  $lines = @($text.TrimEnd([char[]]@([char]13, [char]10)) -split '\r?\n')
  if ($Index -ge 1 -and $Index -le $lines.Count) { return $lines[$Index - 1] }
  return ''
}

function Line-Has {
  param([string]$Line, [string]$Needle)
  return ($Line.IndexOf($Needle, [System.StringComparison]::Ordinal) -ge 0)
}

function Line-Lacks {
  param([string]$Line, [string]$Needle)
  return ($Line.IndexOf($Needle, [System.StringComparison]::Ordinal) -lt 0)
}

function Get-UnmanagedText {
  param([string]$File, [string[]]$Keys)
  $text = Read-TextFile $File
  $escaped = @()
  foreach ($k in $Keys) { $escaped += [regex]::Escape($k) }
  $pattern = '^(?:' + ($escaped -join '|') + ')='
  $builder = New-Object System.Text.StringBuilder
  foreach ($chunk in [regex]::Split($text, '(?<=\n)')) {
    if ($chunk.Length -eq 0) { continue }
    $line = $chunk
    if ($line.EndsWith("`r`n")) {
      $line = $line.Substring(0, $line.Length - 2)
    } elseif ($line.EndsWith("`n")) {
      $line = $line.Substring(0, $line.Length - 1)
    }
    if ([regex]::IsMatch($line, $pattern)) { continue }
    [void]$builder.Append($chunk)
  }
  return $builder.ToString()
}

function ConvertTo-ProcessArgument {
  param([string]$Arg)
  if ($null -eq $Arg) { return '""' }
  if ($Arg.Length -eq 0) { return '""' }
  if ($Arg -notmatch '[\s"]') { return $Arg }
  $builder = New-Object System.Text.StringBuilder
  [void]$builder.Append('"')
  $backslashes = 0
  for ($i = 0; $i -lt $Arg.Length; $i++) {
    $c = $Arg[$i]
    if ($c -eq '\') {
      $backslashes++
    } elseif ($c -eq '"') {
      [void]$builder.Append(('\' * ($backslashes * 2 + 1)))
      [void]$builder.Append('"')
      $backslashes = 0
    } else {
      if ($backslashes -gt 0) {
        [void]$builder.Append(('\' * $backslashes))
        $backslashes = 0
      }
      [void]$builder.Append([string]$c)
    }
  }
  if ($backslashes -gt 0) {
    [void]$builder.Append(('\' * ($backslashes * 2)))
  }
  [void]$builder.Append('"')
  return $builder.ToString()
}

function Resolve-HostExecutable {
  try {
    $proc = Get-Process -Id $PID -ErrorAction Stop
    if ($proc.Path) { return $proc.Path }
  } catch { }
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

function New-Case {
  $script:CaseNum++
  $script:CaseDir = Join-Path $script:TmpRoot ("case" + $script:CaseNum)
  [void](New-Item -ItemType Directory -Path $script:CaseDir -Force)
  $script:EnvFile = Join-Path $script:CaseDir '.env'
  $script:OriginalEnv = Join-Path $script:CaseDir 'original.env'
  $script:DockerLog = Join-Path $script:CaseDir 'docker.log'
  $script:DockerEnvLog = Join-Path $script:CaseDir 'docker-env.log'
  $script:DockerEnvFileLog = Join-Path $script:CaseDir 'docker-envfile.log'
  $script:OutFile = Join-Path $script:CaseDir 'output.txt'
}

function New-DemoRepoCase {
  $script:CaseNum++
  $script:CaseDir = Join-Path $script:TmpRoot ("case" + $script:CaseNum)
  $repo = Join-Path $script:CaseDir 'repo'
  $scriptsDir = Join-Path $repo 'scripts'
  [void](New-Item -ItemType Directory -Path $scriptsDir -Force)
  Copy-Item -LiteralPath $script:SetupPath -Destination (Join-Path $scriptsDir 'setup.ps1')
  Copy-Item -LiteralPath (Join-Path $script:RepoRoot '.env.example') -Destination (Join-Path $repo '.env.example')
  Copy-Item -LiteralPath (Join-Path $script:RepoRoot 'compose.yaml') -Destination (Join-Path $repo 'compose.yaml')
  Copy-Item -LiteralPath (Join-Path $script:RepoRoot 'compose.dev.yaml') -Destination (Join-Path $repo 'compose.dev.yaml')
  $script:EnvFile = Join-Path $repo '.env'
  $script:OriginalEnv = Join-Path $script:CaseDir 'original.env'
  $script:DockerLog = Join-Path $script:CaseDir 'docker.log'
  $script:DockerEnvLog = Join-Path $script:CaseDir 'docker-env.log'
  $script:DockerEnvFileLog = Join-Path $script:CaseDir 'docker-envfile.log'
  $script:OutFile = Join-Path $script:CaseDir 'output.txt'
  return (Join-Path $scriptsDir 'setup.ps1')
}

function Save-OriginalEnv {
  [System.IO.File]::Copy($script:EnvFile, $script:OriginalEnv, $true)
}

function Invoke-SetupClean {
  param([string[]]$SetupArgs, [hashtable]$ExtraEnv = @{}, [string]$SetupScript = $script:SetupPath)
  $psi = New-Object System.Diagnostics.ProcessStartInfo
  $psi.FileName = $script:HostExecutable
  $argList = @('-NoProfile')
  if (-not $script:IsUnix) {
    $argList += @('-ExecutionPolicy', 'Bypass')
  }
  $argList += @('-File', $SetupScript)
  if ($SetupArgs) { $argList += $SetupArgs }
  $quoted = @()
  foreach ($a in $argList) { $quoted += (ConvertTo-ProcessArgument ([string]$a)) }
  $psi.Arguments = ($quoted -join ' ')
  $psi.UseShellExecute = $false
  $psi.RedirectStandardInput = $true
  $psi.RedirectStandardOutput = $true
  $psi.RedirectStandardError = $true
  $psi.CreateNoWindow = $true
  $psi.WorkingDirectory = $script:RepoRoot

  foreach ($name in $script:CleanEnvVars) {
    if ($psi.EnvironmentVariables.ContainsKey($name)) {
      $psi.EnvironmentVariables.Remove($name)
    }
  }
  $basePath = $psi.EnvironmentVariables['PATH']
  if ($null -eq $basePath) { $basePath = '' }
  $psi.EnvironmentVariables['PATH'] = $script:BinDir + [System.IO.Path]::PathSeparator + $basePath
  $psi.EnvironmentVariables['DOCKER_STUB_LOG'] = $script:DockerLog
  $psi.EnvironmentVariables['DOCKER_STUB_ENV_LOG'] = $script:DockerEnvLog
  $psi.EnvironmentVariables['DOCKER_STUB_ENVFILE_LOG'] = $script:DockerEnvFileLog
  foreach ($k in $ExtraEnv.Keys) {
    $psi.EnvironmentVariables[[string]$k] = [string]$ExtraEnv[$k]
  }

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

function Assert-UnchangedAfterFailure {
  param([string]$Label)
  Check-True "$Label`: env unchanged" (Files-Equal $script:OriginalEnv $script:EnvFile)
  Check-NoBackups "$Label`: no backup created" $script:EnvFile
  Check-Eq "$Label`: no docker calls" ([string](Get-DockerCallCount)) '0'
}

function Get-PosixMode {
  param([string]$Path)
  try {
    $statCommand = Get-Command stat -ErrorAction SilentlyContinue
    if ($statCommand) {
      $out = & $statCommand.Source -c '%a' $Path 2>$null
      if ($LASTEXITCODE -eq 0 -and $out) { return ([string]$out).Trim() }
      $out = & $statCommand.Source -f '%Lp' $Path 2>$null
      if ($LASTEXITCODE -eq 0 -and $out) { return ([string]$out).Trim() }
    }
  } catch { }
  try {
    $item = Get-Item -LiteralPath $Path
    if ($item.PSObject.Properties['UnixMode']) { return [string]$item.UnixMode }
  } catch { }
  return ''
}

function Test-RestrictedAcl {
  param([string]$Path)
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
  try {
    $acl = Get-Acl -LiteralPath $Path
    if (-not $acl.AreAccessRulesProtected) { return $false }
    $rules = @($acl.Access)
    if ($rules.Count -ne 1) { return $false }
    $rule = $rules[0]
    if ($rule.IsInherited) { return $false }
    if ($rule.AccessControlType -ne [System.Security.AccessControl.AccessControlType]::Allow) { return $false }
    $currentSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    $ruleSid = $rule.IdentityReference.Translate([System.Security.Principal.SecurityIdentifier]).Value
    if ($ruleSid -ne $currentSid) { return $false }
    $required = [System.Security.AccessControl.FileSystemRights]::FullControl
    if (($rule.FileSystemRights -band $required) -ne $required) { return $false }
    return $true
  } catch {
    return $false
  }
}

function Invoke-AllCases {
  # -------------------------------------------------------------------------
  # 1. local + demo against existing .env with unrelated settings and old cloud keys
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    '# User-managed settings (must stay byte-for-byte)',
    'RAG_API_KEY=rag-existing-secret-key-0123456789abcdef',
    'GATEWAY_BIND=127.0.0.1',
    'GATEWAY_PORT=9090',
    'RAG_AUTH_MODE=api_key',
    'RAG_MAX_FILE_BYTES=123456',
    'CHUNK_SIZE=500',
    '',
    '# Old cloud settings left over from an earlier attempt',
    'AI_MODE=external',
    'EMBEDDING_PROVIDER=cloud',
    'LLM_PROVIDER=cloud',
    'LLM_API_KEY=sk-old-llm-secret-value',
    'LLM_CHAT_URL=https://old.example.invalid/v1/chat/completions',
    'LLM_MODEL=old-chat-model',
    'EMBEDDING_API_KEY=sk-old-embedding-secret',
    'EMBEDDING_URL=https://old.example.invalid/v1/embeddings',
    'EMBEDDING_MODEL=old-embedding-model',
    'OPENCODE_GO_KEY=sk-old-opencode-secret',
    'OLLAMA_BASE_URL=http://host.docker.internal:11434'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '0.6b', '-Generation', 'demo')
  Check-Eq '1: local+demo exits 0' ([string]$rc) '0'
  Check-BackupMatches '1: backup preserves original content' $script:OriginalEnv $script:EnvFile
  Check-EnvValue '1: AI_MODE=auto' $script:EnvFile 'AI_MODE' 'auto'
  Check-EnvValue '1: EMBEDDING_PROVIDER=ollama' $script:EnvFile 'EMBEDDING_PROVIDER' 'ollama'
  Check-EnvValue '1: LLM_PROVIDER=demo' $script:EnvFile 'LLM_PROVIDER' 'demo'
  Check-EnvValue '1: OLLAMA_BASE_URL' $script:EnvFile 'OLLAMA_BASE_URL' 'http://ollama:11434'
  Check-EnvValue '1: OLLAMA_EMBEDDING_MODEL' $script:EnvFile 'OLLAMA_EMBEDDING_MODEL' 'qwen3-embedding:0.6b'
  $counts = '' + (Get-EnvActiveCount $script:EnvFile 'AI_MODE') + (Get-EnvActiveCount $script:EnvFile 'EMBEDDING_PROVIDER') + (Get-EnvActiveCount $script:EnvFile 'LLM_PROVIDER') + (Get-EnvActiveCount $script:EnvFile 'OLLAMA_BASE_URL') + (Get-EnvActiveCount $script:EnvFile 'OLLAMA_EMBEDDING_MODEL')
  Check-Eq '1: managed keys appear once' $counts '11111'
  $managedKeys = @('AI_MODE', 'EMBEDDING_PROVIDER', 'LLM_PROVIDER', 'OLLAMA_BASE_URL', 'OLLAMA_EMBEDDING_MODEL')
  $unmanagedOrig = Get-UnmanagedText $script:OriginalEnv $managedKeys
  $unmanagedNew = Get-UnmanagedText $script:EnvFile $managedKeys
  Check-True '1: unrelated lines/comments kept in order byte-for-byte' ([string]::Equals($unmanagedOrig, $unmanagedNew, [System.StringComparison]::Ordinal))
  Check-Contains '1: old cloud keys preserved (LLM)' $script:EnvFile 'LLM_API_KEY=sk-old-llm-secret-value'
  Check-Contains '1: old cloud keys preserved (embedding)' $script:EnvFile 'EMBEDDING_API_KEY=sk-old-embedding-secret'
  Check-Contains '1: old opencode key preserved' $script:EnvFile 'OPENCODE_GO_KEY=sk-old-opencode-secret'
  Check-Eq '1: two docker calls' ([string](Get-DockerCallCount)) '2'
  $line1 = Get-DockerCallLine 1
  $line2 = Get-DockerCallLine 2
  Check-True '1: pull call uses compose.ollama' (Line-Has $line1 '-f compose.ollama.yaml')
  Check-True '1: pull call uses --profile pull run --rm ollama-pull' (Line-Has $line1 '--profile pull run --rm ollama-pull')
  Check-True '1: pull call has --env-file' (Line-Has $line1 "--env-file $($script:EnvFile)")
  Check-True '1: pull call lacks up' (Line-Lacks $line1 'up -d')
  Check-True '1: up call uses compose.ollama' (Line-Has $line2 '-f compose.ollama.yaml')
  Check-True '1: up call uses up -d --wait' (Line-Has $line2 'up -d --wait')
  Check-True '1: up call lacks ollama-pull' (Line-Lacks $line2 'ollama-pull')
  Check-True '1: no dev overlay by default' (Line-Lacks $line1 'compose.dev.yaml')
  Check-NotContains '1: no volume deletion invoked' $script:DockerLog ' down'
  Check-Contains '1: embedding switch warning mentions incompatible' $script:OutFile 'incompatible'
  Check-Contains '1: warning mentions docker compose down -v' $script:OutFile 'docker compose down -v'
  Check-Contains '1: warning mentions re-ingest' $script:OutFile 're-ingest'
  Check-Contains '1: output prints active model' $script:OutFile 'qwen3-embedding:0.6b'
  Check-Contains '1: output prints UI URL with preserved port' $script:OutFile 'http://localhost:9090'
  $secretIndex = 0
  foreach ($secret in @('rag-existing-secret-key-0123456789abcdef', 'sk-old-llm-secret-value', 'sk-old-embedding-secret', 'sk-old-opencode-secret')) {
    $secretIndex++
    Check-NoSecretInOutput "1: output hides secret #$secretIndex" $secret
  }

  # -------------------------------------------------------------------------
  # 2. missing .env copies .env.example then applies managed keys
  # -------------------------------------------------------------------------
  New-Case
  $script:EnvFile = Join-Path $script:CaseDir 'new.env'
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local')
  Check-Eq '2: missing env file exits 0' ([string]$rc) '0'
  Check-True '2: env file created' (Test-Path -LiteralPath $script:EnvFile -PathType Leaf)
  Check-True '2: env file is UTF-8 without BOM' (Test-NoUtf8Bom $script:EnvFile)
  Check-NoBackups '2: no backup when env absent' $script:EnvFile
  Check-Contains '2: template starter header preserved' $script:EnvFile '# Hybrid RAG Engine v2 - Minimal Environment Starter'
  Check-Contains '2: template provider comments preserved' $script:EnvFile '# --- Option 2: Generic OpenAI-compatible provider'
  Check-EnvValue '2: AI_MODE=auto' $script:EnvFile 'AI_MODE' 'auto'
  Check-Eq '2: AI_MODE single active line' ([string](Get-EnvActiveCount $script:EnvFile 'AI_MODE')) '1'
  Check-EnvValue '2: EMBEDDING_PROVIDER=ollama' $script:EnvFile 'EMBEDDING_PROVIDER' 'ollama'
  Check-EnvValue '2: LLM_PROVIDER=demo default' $script:EnvFile 'LLM_PROVIDER' 'demo'
  Check-EnvValue '2: OLLAMA_BASE_URL' $script:EnvFile 'OLLAMA_BASE_URL' 'http://ollama:11434'
  Check-EnvValue '2: default model tier 0.6b' $script:EnvFile 'OLLAMA_EMBEDDING_MODEL' 'qwen3-embedding:0.6b'
  Check-NotContains '2: fresh env has no switch warning' $script:OutFile 'incompatible'
  Check-Eq '2: local runs pull then up' ([string](Get-DockerCallCount)) '2'
  Check-True '2: pull call present' (Line-Has (Get-DockerCallLine 1) '--profile pull run --rm ollama-pull')
  Check-True '2: up call present' (Line-Has (Get-DockerCallLine 2) 'up -d --wait')

  # -------------------------------------------------------------------------
  # 3. model tier switch warns, never deletes volumes, writes 4b tag
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'AI_MODE=auto',
    'EMBEDDING_PROVIDER=ollama',
    'LLM_PROVIDER=demo',
    'OLLAMA_BASE_URL=http://ollama:11434',
    'OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '4b', '-Generation', 'demo')
  Check-Eq '3: tier change exits 0' ([string]$rc) '0'
  Check-EnvValue '3: new 4b model tag written' $script:EnvFile 'OLLAMA_EMBEDDING_MODEL' 'qwen3-embedding:4b'
  Check-BackupMatches '3: backup preserves original' $script:OriginalEnv $script:EnvFile
  Check-Contains '3: warning mentions old model' $script:OutFile 'qwen3-embedding:0.6b'
  Check-Contains '3: warning mentions new model' $script:OutFile 'qwen3-embedding:4b'
  Check-Contains '3: warning mentions incompatible vectors' $script:OutFile 'incompatible'
  Check-Contains '3: warning mentions docker compose down -v' $script:OutFile 'docker compose down -v'
  Check-Contains '3: warning mentions re-ingest' $script:OutFile 're-ingest'
  $dockerLogText = Read-TextFile $script:DockerLog
  if ([regex]::IsMatch($dockerLogText, '(^| )(down|volume|rm)( |$)|(^| )-v( |$)')) {
    Add-Fail '3: docker never runs down/volume deletion'
  } else {
    Add-Pass '3: docker never runs down/volume deletion'
  }
  Check-Eq '3: only pull and up executed' ([string](Get-DockerCallCount)) '2'

  # -------------------------------------------------------------------------
  # 4. local embeddings + cloud generic generation (no embedding key required)
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'RAG_API_KEY=rag-keep-secret-local-cloud',
    'AI_MODE=auto'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -ExtraEnv @{ 'LLM_API_KEY' = 'sk-local-cloud-secret-123' } -SetupArgs @(
    '-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '0.6b',
    '-Generation', 'cloud', '-Provider', 'generic'
  )
  Check-Eq '4: local+cloud generic exits 0' ([string]$rc) '0'
  Check-EnvValue '4: AI_MODE=auto' $script:EnvFile 'AI_MODE' 'auto'
  Check-EnvValue '4: EMBEDDING_PROVIDER=ollama' $script:EnvFile 'EMBEDDING_PROVIDER' 'ollama'
  Check-EnvValue '4: LLM_PROVIDER=cloud' $script:EnvFile 'LLM_PROVIDER' 'cloud'
  Check-EnvValue '4: model tier' $script:EnvFile 'OLLAMA_EMBEDDING_MODEL' 'qwen3-embedding:0.6b'
  Check-EnvValue '4: LLM_API_KEY written' $script:EnvFile 'LLM_API_KEY' 'sk-local-cloud-secret-123'
  Check-EnvValue '4: generic LLM_CHAT_URL default' $script:EnvFile 'LLM_CHAT_URL' 'https://generativelanguage.googleapis.com/v1beta/openai/chat/completions'
  Check-EnvValue '4: generic LLM_MODEL default' $script:EnvFile 'LLM_MODEL' 'gemini-2.5-flash'
  Check-Eq '4: no embedding key written' ([string](Get-EnvActiveCount $script:EnvFile 'EMBEDDING_API_KEY')) '0'
  Check-Eq '4: no embedding URL written' ([string](Get-EnvActiveCount $script:EnvFile 'EMBEDDING_URL')) '0'
  Check-Eq '4: no embedding model written' ([string](Get-EnvActiveCount $script:EnvFile 'EMBEDDING_MODEL')) '0'
  Check-EnvValue '4: RAG_API_KEY preserved' $script:EnvFile 'RAG_API_KEY' 'rag-keep-secret-local-cloud'
  Check-Eq '4: local docker calls include pull' ([string](Get-DockerCallCount)) '2'
  Check-True '4: pull has compose.ollama' (Line-Has (Get-DockerCallLine 1) '-f compose.ollama.yaml')
  Check-True '4: pull uses profile' (Line-Has (Get-DockerCallLine 1) '--profile pull run --rm ollama-pull')
  Check-True '4: up waits' (Line-Has (Get-DockerCallLine 2) 'up -d --wait')
  Check-NoSecretInOutput '4: output hides LLM key' 'sk-local-cloud-secret-123'
  Check-NoSecretInOutput '4: output hides RAG key' 'rag-keep-secret-local-cloud'

  # -------------------------------------------------------------------------
  # 5. cloud OpenCode via OPENCODE_GO_KEY
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'RAG_API_KEY=rag-keep-secret-cloud-opencode',
    'GATEWAY_PORT=8088',
    'AI_MODE=auto',
    'EMBEDDING_PROVIDER=ollama',
    'LLM_PROVIDER=demo',
    'OLLAMA_BASE_URL=http://ollama:11434',
    'OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -ExtraEnv @{ 'OPENCODE_GO_KEY' = 'sk-opencode-secret-123' } -SetupArgs @(
    '-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'opencode'
  )
  Check-Eq '5: cloud opencode exits 0' ([string]$rc) '0'
  Check-EnvValue '5: AI_MODE=external' $script:EnvFile 'AI_MODE' 'external'
  Check-EnvValue '5: EMBEDDING_PROVIDER=cloud' $script:EnvFile 'EMBEDDING_PROVIDER' 'cloud'
  Check-EnvValue '5: LLM_PROVIDER=cloud' $script:EnvFile 'LLM_PROVIDER' 'cloud'
  Check-EnvValue '5: OLLAMA_BASE_URL managed' $script:EnvFile 'OLLAMA_BASE_URL' 'http://ollama:11434'
  Check-EnvValue '5: LLM_API_KEY written' $script:EnvFile 'LLM_API_KEY' 'sk-opencode-secret-123'
  Check-EnvValue '5: LLM_CHAT_URL OpenCode default' $script:EnvFile 'LLM_CHAT_URL' 'https://opencode.ai/inference/go/openai/v1/chat/completions'
  Check-EnvValue '5: LLM_MODEL OpenCode default' $script:EnvFile 'LLM_MODEL' 'deepseek-v4.1-flash'
  Check-EnvValue '5: EMBEDDING_API_KEY left empty for same-origin reuse' $script:EnvFile 'EMBEDDING_API_KEY' ''
  Check-EnvValue '5: EMBEDDING_URL OpenCode default' $script:EnvFile 'EMBEDDING_URL' 'https://opencode.ai/inference/go/openai/v1/embeddings'
  Check-EnvValue '5: EMBEDDING_MODEL OpenCode default' $script:EnvFile 'EMBEDDING_MODEL' 'gemini-embedding-2'
  Check-EnvValue '5: RAG_API_KEY preserved' $script:EnvFile 'RAG_API_KEY' 'rag-keep-secret-cloud-opencode'
  Check-EnvValue '5: GATEWAY_PORT preserved' $script:EnvFile 'GATEWAY_PORT' '8088'
  Check-BackupMatches '5: backup preserves original' $script:OriginalEnv $script:EnvFile
  Check-Eq '5: cloud runs single up' ([string](Get-DockerCallCount)) '1'
  $cloudLine = Get-DockerCallLine 1
  Check-True '5: cloud up has env-file' (Line-Has $cloudLine "--env-file $($script:EnvFile)")
  Check-True '5: cloud up uses compose.yaml' (Line-Has $cloudLine '-f compose.yaml')
  Check-True '5: cloud up waits' (Line-Has $cloudLine 'up -d --wait')
  Check-True '5: cloud up excludes ollama overlay' (Line-Lacks $cloudLine 'compose.ollama.yaml')
  Check-True '5: cloud up excludes pull' (Line-Lacks $cloudLine 'ollama-pull')
  Check-True '5: cloud up excludes pull profile' (Line-Lacks $cloudLine '--profile')
  Check-NoSecretInOutput '5: output hides OpenCode key' 'sk-opencode-secret-123'
  Check-NoSecretInOutput '5: output hides RAG key' 'rag-keep-secret-cloud-opencode'
  Check-Contains '5: switch warning mentions down -v' $script:OutFile 'docker compose down -v'
  Check-Contains '5: output prints gateway URL' $script:OutFile 'http://localhost:8088'

  # 5b: OpenCode cloud accepts LLM_API_KEY as the source key
  New-Case
  $rc = Invoke-SetupClean -ExtraEnv @{ 'LLM_API_KEY' = 'sk-opencode-fallback-secret' } -SetupArgs @(
    '-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'opencode'
  )
  Check-Eq '5b: cloud opencode with LLM_API_KEY exits 0' ([string]$rc) '0'
  Check-EnvValue '5b: LLM_API_KEY written' $script:EnvFile 'LLM_API_KEY' 'sk-opencode-fallback-secret'
  Check-EnvValue '5b: EMBEDDING_API_KEY left empty for same-origin reuse' $script:EnvFile 'EMBEDDING_API_KEY' ''
  Check-EnvValue '5b: LLM_CHAT_URL OpenCode default' $script:EnvFile 'LLM_CHAT_URL' 'https://opencode.ai/inference/go/openai/v1/chat/completions'
  Check-EnvValue '5b: LLM_MODEL OpenCode default' $script:EnvFile 'LLM_MODEL' 'deepseek-v4.1-flash'
  Check-EnvValue '5b: EMBEDDING_MODEL OpenCode default' $script:EnvFile 'EMBEDDING_MODEL' 'gemini-embedding-2'
  Check-Eq '5b: cloud runs single up' ([string](Get-DockerCallCount)) '1'
  Check-True '5b: no ollama overlay' (Line-Lacks (Get-DockerCallLine 1) 'compose.ollama.yaml')
  Check-NoSecretInOutput '5b: output hides key' 'sk-opencode-fallback-secret'

  # -------------------------------------------------------------------------
  # 6. invalid arguments and missing cloud key leave .env unchanged
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    '# keep me untouched',
    'AI_MODE=auto',
    'RAG_API_KEY=rag-secret-unchanged-0123456789',
    'RAG_AUTH_MODE=auto'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'banana')
  Check-True '6: invalid -Mode exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 invalid mode'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '9b')
  Check-True '6: invalid -EmbeddingTier exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 invalid tier'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-Generation', 'sometimes')
  Check-True '6: invalid -Generation exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 invalid generation'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Generation', 'demo')
  Check-True '6: cloud mode with demo generation exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 cloud demo generation'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'generic')
  Check-True '6: missing cloud key (generic) exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 missing generic key'
  Check-Contains '6: missing generic key explains requirement' $script:OutFile 'LLM_API_KEY'
  Check-NotContains '6: error does not leak RAG key' $script:OutFile 'rag-secret-unchanged-0123456789'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'opencode')
  Check-True '6: missing cloud key (opencode) exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 missing opencode key'
  Check-Contains '6: missing opencode key explains requirement' $script:OutFile 'OPENCODE_GO_KEY'
  Check-NotContains '6: missing opencode error hides RAG key' $script:OutFile 'rag-secret-unchanged-0123456789'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-UnknownFlag')
  Check-True '6: unknown flag exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 unknown flag'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', '')
  Check-True '6: empty -Mode exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 empty mode'

  $rc = Invoke-SetupClean @('-EnvFile', '', '-Mode', 'local')
  Check-True '6: empty -EnvFile exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 empty env file'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Yes')
  Check-True '6: -Yes without -Mode exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 yes without mode'
  Check-Contains '6: -Yes error mentions -Mode' $script:OutFile '-Mode'

  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile)
  Check-True '6: no -Mode noninteractive exits nonzero' ($rc -ne 0)
  Assert-UnchangedAfterFailure '6 no mode noninteractive'

  # -------------------------------------------------------------------------
  # 7. -DryRun updates env and prints commands without calling docker
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'RAG_API_KEY=rag-keep-secret-dry-run',
    'AI_MODE=auto'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '0.6b', '-Generation', 'demo', '-DryRun')
  Check-Eq '7: dry-run exits 0' ([string]$rc) '0'
  Check-EnvValue '7: dry-run still updates env' $script:EnvFile 'EMBEDDING_PROVIDER' 'ollama'
  Check-EnvValue '7: dry-run writes model' $script:EnvFile 'OLLAMA_EMBEDDING_MODEL' 'qwen3-embedding:0.6b'
  Check-EnvValue '7: dry-run preserves RAG key' $script:EnvFile 'RAG_API_KEY' 'rag-keep-secret-dry-run'
  Check-BackupMatches '7: dry-run still backs up' $script:OriginalEnv $script:EnvFile
  Check-Eq '7: dry-run executes no docker' ([string](Get-DockerCallCount)) '0'
  Check-Contains '7: dry-run prints pull command' $script:OutFile '--profile pull run --rm ollama-pull'
  Check-Contains '7: dry-run prints up command' $script:OutFile 'up -d --wait'
  Check-Contains '7: dry-run mentions docker compose' $script:OutFile 'docker compose'
  Check-Contains '7: dry-run prints env-file path' $script:OutFile "--env-file $($script:EnvFile)"
  Check-NoSecretInOutput '7: dry-run output hides secret' 'rag-keep-secret-dry-run'

  # -------------------------------------------------------------------------
  # 8. -Dev includes compose.dev.yaml in both local commands
  # -------------------------------------------------------------------------
  New-Case
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-Dev', '-EmbeddingTier', '0.6b', '-Generation', 'demo')
  Check-Eq '8: local -Dev exits 0' ([string]$rc) '0'
  Check-Eq '8: two docker calls' ([string](Get-DockerCallCount)) '2'
  $devPull = Get-DockerCallLine 1
  $devUp = Get-DockerCallLine 2
  Check-True '8: pull includes dev overlay' (Line-Has $devPull '-f compose.dev.yaml')
  Check-True '8: pull includes ollama overlay' (Line-Has $devPull '-f compose.ollama.yaml')
  Check-True '8: pull includes profile' (Line-Has $devPull '--profile pull run --rm ollama-pull')
  Check-True '8: up includes dev overlay' (Line-Has $devUp '-f compose.dev.yaml')
  Check-True '8: up includes ollama overlay' (Line-Has $devUp '-f compose.ollama.yaml')
  Check-True '8: up waits' (Line-Has $devUp 'up -d --wait')

  # 8b. -Yes with an explicit -Mode is non-interactive and succeeds
  New-Case
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-DryRun', '-Yes')
  Check-Eq '8b: -Yes with -Mode exits 0' ([string]$rc) '0'
  Check-EnvValue '8b: -Yes with -Mode updates env' $script:EnvFile 'EMBEDDING_PROVIDER' 'ollama'
  Check-Eq '8b: -Yes with -Mode executes no docker in dry-run' ([string](Get-DockerCallCount)) '0'

  # -------------------------------------------------------------------------
  # 9. existing CRLF line endings are preserved for existing/unmanaged lines
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    '# keep CRLF comment',
    'RAG_API_KEY=rag-crlf-secret',
    'AI_MODE=external',
    'EMBEDDING_PROVIDER=cloud'
  ) -join "`r`n"
  Write-TextFile $script:EnvFile ($content + "`r`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '0.6b', '-Generation', 'demo', '-DryRun')
  Check-Eq '9: CRLF env exits 0' ([string]$rc) '0'
  $newText = Read-TextFile $script:EnvFile
  Check-True '9: CRLF comment preserved' (($newText.IndexOf("# keep CRLF comment`r`n", [System.StringComparison]::Ordinal) -ge 0))
  Check-True '9: CRLF unmanaged key preserved' (($newText.IndexOf("RAG_API_KEY=rag-crlf-secret`r`n", [System.StringComparison]::Ordinal) -ge 0))
  Check-True '9: CRLF AI_MODE line updated in place' (($newText.IndexOf("AI_MODE=auto`r`n", [System.StringComparison]::Ordinal) -ge 0))
  Check-True '9: CRLF EMBEDDING_PROVIDER line updated in place' (($newText.IndexOf("EMBEDDING_PROVIDER=ollama`r`n", [System.StringComparison]::Ordinal) -ge 0))
  Check-BackupMatches '9: CRLF backup preserves original bytes' $script:OriginalEnv $script:EnvFile
  Check-NoSecretInOutput '9: CRLF output hides secret' 'rag-crlf-secret'

  # -------------------------------------------------------------------------
  # 10. Windows wrapper setup.cmd content
  # -------------------------------------------------------------------------
  $wrapper = Join-Path $script:RepoRoot 'setup.cmd'
  Check-True '10: setup.cmd exists' (Test-Path -LiteralPath $wrapper -PathType Leaf)
  if (Test-Path -LiteralPath $wrapper -PathType Leaf) {
    $wrapperText = Read-TextFile $wrapper
    Check-True '10: wrapper resolves own directory' (($wrapperText.IndexOf('%~dp0', [System.StringComparison]::Ordinal) -ge 0))
    Check-True '10: wrapper invokes setup.ps1' (($wrapperText.IndexOf('%~dp0scripts\setup.ps1', [System.StringComparison]::Ordinal) -ge 0))
    Check-True '10: wrapper uses NoProfile + Bypass' (($wrapperText.IndexOf('-NoProfile', [System.StringComparison]::Ordinal) -ge 0) -and ($wrapperText.IndexOf('-ExecutionPolicy Bypass', [System.StringComparison]::Ordinal) -ge 0))
    Check-True '10: wrapper forwards args' (($wrapperText.IndexOf('-File "%~dp0scripts\setup.ps1" %*', [System.StringComparison]::Ordinal) -ge 0))
    Check-True '10: wrapper pauses only without args' (($wrapperText.IndexOf('if "%~1"==""', [System.StringComparison]::Ordinal) -ge 0) -and ($wrapperText.IndexOf('pause', [System.StringComparison]::Ordinal) -ge 0))
  }

  # -------------------------------------------------------------------------
  # 11. empty/whitespace option values fail as missing values without touching env
  # -------------------------------------------------------------------------
  $invalidCases = @(
    @{ Label = 'empty -Mode'; Base = @(); Args = @('-Mode', ''); Needle = 'Option -Mode requires a value (demo, cloud, or local).' },
    @{ Label = 'whitespace -Mode'; Base = @(); Args = @('-Mode', '   '); Needle = 'Option -Mode requires a value (demo, cloud, or local).' },
    @{ Label = 'empty -EmbeddingTier'; Base = @('-Mode', 'local'); Args = @('-EmbeddingTier', ''); Needle = 'Option -EmbeddingTier requires a value (0.6b, 4b, or 8b).' },
    @{ Label = 'whitespace -EmbeddingTier'; Base = @('-Mode', 'local'); Args = @('-EmbeddingTier', '   '); Needle = 'Option -EmbeddingTier requires a value (0.6b, 4b, or 8b).' },
    @{ Label = 'empty -Generation'; Base = @('-Mode', 'local'); Args = @('-Generation', ''); Needle = 'Option -Generation requires a value (demo or cloud).' },
    @{ Label = 'whitespace -Generation'; Base = @('-Mode', 'local'); Args = @('-Generation', '   '); Needle = 'Option -Generation requires a value (demo or cloud).' },
    @{ Label = 'empty -Provider'; Base = @('-Mode', 'local'); Args = @('-Provider', ''); Needle = 'Option -Provider requires a value (opencode or generic).' },
    @{ Label = 'whitespace -Provider'; Base = @('-Mode', 'local'); Args = @('-Provider', '   '); Needle = 'Option -Provider requires a value (opencode or generic).' },
    @{ Label = 'empty -EnvFile'; Base = @('-Mode', 'local'); Args = @('-EnvFile', ''); Needle = 'Option -EnvFile requires a path.'; OmitEnvFile = $true },
    @{ Label = 'whitespace -EnvFile'; Base = @('-Mode', 'local'); Args = @('-EnvFile', '   '); Needle = 'Option -EnvFile requires a path.'; OmitEnvFile = $true }
  )
  foreach ($case in $invalidCases) {
    New-Case
    $setupArgs = @()
    if (-not $case.ContainsKey('OmitEnvFile')) {
      $setupArgs += @('-EnvFile', $script:EnvFile)
    }
    $setupArgs += $case.Base
    $setupArgs += $case.Args
    $rc = Invoke-SetupClean $setupArgs
    $label = [string]$case.Label
    Check-True "11: $label exits nonzero" ($rc -ne 0)
    Check-Contains "11: $label explains requirement" $script:OutFile ([string]$case.Needle)
    Check-True "11: $label creates no env file" (-not (Test-Path -LiteralPath $script:EnvFile -PathType Leaf))
    Check-NoBackups "11: $label creates no backup" $script:EnvFile
  }

  # -------------------------------------------------------------------------
  # 12. noninteractive cloud preserves env-file URLs/models with precedence
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'RAG_API_KEY=rag-ps-keep-custom-cloud',
    'LLM_API_KEY=sk-ps-existing-file-key',
    'LLM_CHAT_URL=https://custom.example/chat',
    'LLM_MODEL=custom-model',
    'EMBEDDING_API_KEY=sk-ps-existing-embed',
    'EMBEDDING_URL=https://custom.example/embed',
    'EMBEDDING_MODEL=custom-embed'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-Mode', 'cloud', '-Yes', '-EnvFile', $script:EnvFile, '-DryRun')
  Check-Eq '12: cloud preserve exits 0' ([string]$rc) '0'
  Check-EnvValue '12: existing LLM_CHAT_URL preserved' $script:EnvFile 'LLM_CHAT_URL' 'https://custom.example/chat'
  Check-EnvValue '12: existing LLM_MODEL preserved' $script:EnvFile 'LLM_MODEL' 'custom-model'
  Check-EnvValue '12: existing EMBEDDING_URL preserved' $script:EnvFile 'EMBEDDING_URL' 'https://custom.example/embed'
  Check-EnvValue '12: existing EMBEDDING_MODEL preserved' $script:EnvFile 'EMBEDDING_MODEL' 'custom-embed'
  Check-EnvValue '12: RAG_API_KEY preserved' $script:EnvFile 'RAG_API_KEY' 'rag-ps-keep-custom-cloud'
  Check-BackupMatches '12: backup preserves original' $script:OriginalEnv $script:EnvFile
  Check-NoSecretInOutput '12: output hides existing key' 'sk-ps-existing-file-key'
  Check-NoSecretInOutput '12: output hides RAG key' 'rag-ps-keep-custom-cloud'

  # 12b. process environment overrides existing env-file values
  New-Case
  $content = @(
    'LLM_API_KEY=sk-ps-existing-file-key',
    'LLM_CHAT_URL=https://custom.example/chat',
    'LLM_MODEL=custom-model',
    'EMBEDDING_URL=https://custom.example/embed',
    'EMBEDDING_MODEL=custom-embed'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -ExtraEnv @{
    'LLM_CHAT_URL' = 'https://env.example/chat'
    'LLM_MODEL' = 'env-model'
    'EMBEDDING_URL' = 'https://env.example/embed'
    'EMBEDDING_MODEL' = 'env-embed'
  } -SetupArgs @('-Mode', 'cloud', '-Yes', '-EnvFile', $script:EnvFile, '-DryRun')
  Check-Eq '12b: cloud env override exits 0' ([string]$rc) '0'
  Check-EnvValue '12b: process LLM_CHAT_URL wins' $script:EnvFile 'LLM_CHAT_URL' 'https://env.example/chat'
  Check-EnvValue '12b: process LLM_MODEL wins' $script:EnvFile 'LLM_MODEL' 'env-model'
  Check-EnvValue '12b: process EMBEDDING_URL wins' $script:EnvFile 'EMBEDDING_URL' 'https://env.example/embed'
  Check-EnvValue '12b: process EMBEDDING_MODEL wins' $script:EnvFile 'EMBEDDING_MODEL' 'env-embed'

  # 12c. defaults apply when process env and env file provide no values
  New-Case
  $script:EnvFile = Join-Path $script:CaseDir 'fresh.env'
  $rc = Invoke-SetupClean -ExtraEnv @{ 'LLM_API_KEY' = 'sk-ps-fresh-cloud-key' } -SetupArgs @(
    '-Mode', 'cloud', '-Yes', '-EnvFile', $script:EnvFile, '-DryRun'
  )
  Check-Eq '12c: cloud defaults exit 0' ([string]$rc) '0'
  Check-EnvValue '12c: OpenCode LLM_CHAT_URL default' $script:EnvFile 'LLM_CHAT_URL' 'https://opencode.ai/inference/go/openai/v1/chat/completions'
  Check-EnvValue '12c: OpenCode LLM_MODEL default' $script:EnvFile 'LLM_MODEL' 'deepseek-v4.1-flash'
  Check-EnvValue '12c: OpenCode EMBEDDING_URL default' $script:EnvFile 'EMBEDDING_URL' 'https://opencode.ai/inference/go/openai/v1/embeddings'
  Check-EnvValue '12c: OpenCode EMBEDDING_MODEL default' $script:EnvFile 'EMBEDDING_MODEL' 'gemini-embedding-2'

  # 12d. existing RAG_API_KEYS line is preserved untouched by setup updates
  New-Case
  $multiKeysLine = 'RAG_API_KEYS=[{"name":"alpha","key":"multi-key-0123456789abcdef0123456789","tenant":"tenant-a","roles":["admin"]}]'
  $content = @(
    'RAG_API_KEY=rag-ps-keep-multikey-case',
    $multiKeysLine,
    'AI_MODE=auto'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-Mode', 'local', '-Yes', '-EnvFile', $script:EnvFile, '-DryRun')
  Check-Eq '12d: multikey preserve exits 0' ([string]$rc) '0'
  Check-EnvValue '12d: RAG_API_KEYS preserved' $script:EnvFile 'RAG_API_KEYS' '[{"name":"alpha","key":"multi-key-0123456789abcdef0123456789","tenant":"tenant-a","roles":["admin"]}]'
  Check-EnvValue '12d: RAG_API_KEY preserved' $script:EnvFile 'RAG_API_KEY' 'rag-ps-keep-multikey-case'
  Check-BackupMatches '12d: backup preserves original' $script:OriginalEnv $script:EnvFile
  Check-NoSecretInOutput '12d: output hides multi-key material' 'multi-key-0123456789abcdef0123456789'

  # -------------------------------------------------------------------------
  # 13. Compose plugin preflight fails before touching an existing env file
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    '# keep me untouched',
    'RAG_API_KEY=rag-ps-preflight-secret',
    'AI_MODE=auto'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -ExtraEnv @{ 'DOCKER_STUB_FAIL_COMPOSE_VERSION' = '1' } -SetupArgs @(
    '-EnvFile', $script:EnvFile, '-Mode', 'local', '-Yes', '-EmbeddingTier', '0.6b', '-Generation', 'demo'
  )
  Check-True '13: missing Compose plugin exits nonzero' ($rc -ne 0)
  Check-True '13: env file unchanged' (Files-Equal $script:OriginalEnv $script:EnvFile)
  Check-NoBackups '13: no backup created' $script:EnvFile
  Check-Contains '13: error mentions Docker Compose plugin' $script:OutFile 'Docker Compose plugin is not available. Install Docker Compose v2 or use --dry-run.'
  Check-NoSecretInOutput '13: output hides RAG key' 'rag-ps-preflight-secret'
  Check-Eq '13: no compose runtime calls logged' ([string](Get-DockerCallCount)) '0'

  # -------------------------------------------------------------------------
  # 14. env file, backup, and updated target carry restricted permissions
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'AI_MODE=auto',
    'RAG_API_KEY=rag-ps-permissions-secret'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '0.6b', '-Generation', 'demo', '-DryRun')
  Check-Eq '14: update exits 0' ([string]$rc) '0'
  $backups = @(Get-BackupPaths $script:EnvFile)
  Check-Eq '14: one backup created' ([string]$backups.Count) '1'
  if ($backups.Count -eq 1) {
    if ($script:IsUnix) {
      Check-Eq '14: backup mode is 600' (Get-PosixMode $backups[0]) '600'
    } else {
      Check-True '14: backup ACL restricted' (Test-RestrictedAcl $backups[0])
    }
  }
  if ($script:IsUnix) {
    Check-Eq '14: updated env mode is 600' (Get-PosixMode $script:EnvFile) '600'
  } else {
    Check-True '14: updated env ACL restricted' (Test-RestrictedAcl $script:EnvFile)
  }
  $leftovers = @(Get-ChildItem -LiteralPath $script:CaseDir -Force | Where-Object { $_.Name -like '.env.setup.*' })
  Check-Eq '14: no temp update files remain' ([string]$leftovers.Count) '0'

  New-Case
  $newEnvPath = Join-Path $script:CaseDir 'new.env'
  $rc = Invoke-SetupClean @('-EnvFile', $newEnvPath, '-Mode', 'local', '-EmbeddingTier', '0.6b', '-Generation', 'demo', '-DryRun')
  Check-Eq '14: create exits 0' ([string]$rc) '0'
  if ($script:IsUnix) {
    Check-Eq '14: created env mode is 600' (Get-PosixMode $newEnvPath) '600'
  } else {
    Check-True '14: created env ACL restricted' (Test-RestrictedAcl $newEnvPath)
  }

  # -------------------------------------------------------------------------
  # 15. -Yes requires -Mode and -Help documents aligned wording
  # -------------------------------------------------------------------------
  New-Case
  $rc = Invoke-SetupClean @('-EnvFile', $script:EnvFile, '-Yes')
  Check-True '15: -Yes without -Mode exits nonzero' ($rc -ne 0)
  Check-Contains '15: -Yes without -Mode message' $script:OutFile 'No -Mode provided; pass -Mode demo, -Mode cloud, or -Mode local when using -Yes.'
  Check-True '15: -Yes without -Mode creates no env file' (-not (Test-Path -LiteralPath $script:EnvFile -PathType Leaf))
  Check-NoBackups '15: -Yes without -Mode creates no backup' $script:EnvFile

  New-Case
  $rc = Invoke-SetupClean @('-Help')
  Check-Eq '15: -Help exits 0' ([string]$rc) '0'
  Check-Contains '15: help states -Yes requires -Mode' $script:OutFile 'Do not prompt; requires -Mode'
  Check-NotContains '15: help drops accept-defaults wording' $script:OutFile 'Accept defaults'

  # -------------------------------------------------------------------------
  # 16. demo mode dry-run ignores existing .env and process-env port wins
  # -------------------------------------------------------------------------
  $demoSetup = New-DemoRepoCase
  $existingEnv = @(
    'AI_MODE=external',
    'EMBEDDING_PROVIDER=cloud',
    'LLM_PROVIDER=cloud',
    'GATEWAY_PORT=9090',
    'RAG_API_KEY=rag-demo-secret-key-0123456789abcdef'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($existingEnv + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -SetupScript $demoSetup -SetupArgs @('-Mode', 'demo', '-DryRun') -ExtraEnv @{ GATEWAY_PORT = '9191' }
  Check-Eq '16: demo dry-run exits 0' ([string]$rc) '0'
  Check-True '16: demo dry-run env unchanged' (Files-Equal $script:OriginalEnv $script:EnvFile)
  Check-NoBackups '16: demo dry-run creates no backup' $script:EnvFile
  Check-Eq '16: demo dry-run makes no docker calls' ([string](Get-DockerCallCount)) '0'
  Check-Contains '16: demo dry-run shows overrides' $script:OutFile 'AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo'
  Check-Contains '16: demo dry-run shows placeholder' $script:OutFile '--env-file <temporary-empty-env-file>'
  Check-Contains '16: demo dry-run uses process port' $script:OutFile 'http://localhost:9191'
  Check-NotContains '16: demo dry-run ignores env-file port' $script:OutFile 'http://localhost:9090'
  Check-Contains '16: demo dry-run message' $script:OutFile 'Dry run: no .env was modified and no Docker commands were executed.'

  $rc = Invoke-SetupClean -SetupScript $demoSetup -SetupArgs @('-Mode', 'demo', '-DryRun')
  Check-Eq '16: demo dry-run default port exits 0' ([string]$rc) '0'
  Check-Contains '16: demo dry-run default port 8080' $script:OutFile 'http://localhost:8080'
  Check-NotContains '16: demo dry-run default port ignores env-file' $script:OutFile 'http://localhost:9090'

  # -------------------------------------------------------------------------
  # 17. demo real run uses empty temp env-file, child overrides, cleanup
  # -------------------------------------------------------------------------
  $demoSetup = New-DemoRepoCase
  Write-TextFile $script:EnvFile ($existingEnv + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -SetupScript $demoSetup -SetupArgs @('-Mode', 'demo')
  Check-Eq '17: demo real run exits 0' ([string]$rc) '0'
  Check-True '17: demo real run env unchanged' (Files-Equal $script:OriginalEnv $script:EnvFile)
  Check-NoBackups '17: demo real run creates no backup' $script:EnvFile
  Check-Eq '17: demo real run calls docker once' ([string](Get-DockerCallCount)) '1'
  $line = Get-DockerCallLine 1
  Check-True '17: demo compose uses --env-file' (Line-Has $line 'compose --env-file')
  Check-True '17: demo compose uses release stack' (Line-Has $line '-f compose.yaml up -d --wait')
  $envText = Read-TextFile $script:DockerEnvLog
  Check-Contains '17: child AI_MODE demo' $script:DockerEnvLog 'AI_MODE=demo'
  Check-Contains '17: child EMBEDDING_PROVIDER demo' $script:DockerEnvLog 'EMBEDDING_PROVIDER=demo'
  Check-Contains '17: child LLM_PROVIDER demo' $script:DockerEnvLog 'LLM_PROVIDER=demo'
  $envFileText = Read-TextFile $script:DockerEnvFileLog
  Check-Contains '17: temp env file existed' $script:DockerEnvFileLog 'ENVFILE_EXISTS=1'
  Check-Contains '17: temp env file was empty' $script:DockerEnvFileLog 'SIZE=0'
  $tempPath = ''
  if ($envFileText -match 'PATH=([^\r\n]+)') { $tempPath = $Matches[1].Trim() }
  Check-True '17: temp env file removed after run' (-not ($tempPath -ne '' -and (Test-Path -LiteralPath $tempPath)))
  Check-Contains '17: summary modes demo' $script:OutFile 'Modes: EMBEDDING_PROVIDER=demo, LLM_PROVIDER=demo'

  # -------------------------------------------------------------------------
  # 18. demo -Dev includes dev overlay; demo rejects explicit options
  # -------------------------------------------------------------------------
  $demoSetup = New-DemoRepoCase
  $rc = Invoke-SetupClean -SetupScript $demoSetup -SetupArgs @('-Mode', 'demo', '-Dev', '-DryRun')
  Check-Eq '18: demo -Dev dry-run exits 0' ([string]$rc) '0'
  Check-Contains '18: demo -Dev includes compose.dev.yaml' $script:OutFile '-f compose.dev.yaml'
  Check-Eq '18: demo -Dev dry-run makes no docker calls' ([string](Get-DockerCallCount)) '0'

  $invalidDemoArgs = @(
    @('-Mode', 'demo', '-Provider', 'opencode'),
    @('-Mode', 'demo', '-EmbeddingTier', '0.6b'),
    @('-Mode', 'demo', '-Generation', 'cloud'),
    @('-Mode', 'demo', '-EnvFile', 'ignored.env')
  )
  $idx = 0
  foreach ($args in $invalidDemoArgs) {
    $idx++
    $demoSetup = New-DemoRepoCase
    $rc = Invoke-SetupClean -SetupScript $demoSetup -SetupArgs $args
    Check-True "18.${idx}: demo rejects explicit option" ($rc -ne 0)
    Check-Contains "18.${idx}: rejection message" $script:OutFile 'not allowed with -Mode demo'
    Check-Eq "18.${idx}: no docker call" ([string](Get-DockerCallCount)) '0'
    Check-True "18.${idx}: no env file created" (-not (Test-Path -LiteralPath $script:EnvFile -PathType Leaf))
    Check-NoBackups "18.${idx}: no backup created" $script:EnvFile
  }

  # -------------------------------------------------------------------------
  # 19. Docker daemon preflight is actionable and leaves env untouched
  # -------------------------------------------------------------------------
  New-Case
  $content = @(
    'AI_MODE=external',
    'EMBEDDING_PROVIDER=cloud',
    'LLM_PROVIDER=cloud'
  ) -join "`n"
  Write-TextFile $script:EnvFile ($content + "`n")
  Save-OriginalEnv
  $rc = Invoke-SetupClean -SetupArgs @('-EnvFile', $script:EnvFile, '-Mode', 'local', '-EmbeddingTier', '0.6b', '-Generation', 'demo', '-Yes') -ExtraEnv @{ DOCKER_STUB_FAIL_DAEMON = '1' }
  Check-True '19: daemon failure exits nonzero' ($rc -ne 0)
  Check-Contains '19: daemon failure message' $script:OutFile 'Docker daemon is not reachable'
  Check-True '19: daemon failure env unchanged' (Files-Equal $script:OriginalEnv $script:EnvFile)
  Check-NoBackups '19: daemon failure no backup' $script:EnvFile
  Check-Eq '19: daemon failure no compose call' ([string](Get-DockerCallCount)) '0'

  $demoSetup = New-DemoRepoCase
  $rc = Invoke-SetupClean -SetupScript $demoSetup -SetupArgs @('-Mode', 'demo', '-DryRun') -ExtraEnv @{ DOCKER_STUB_FAIL_DAEMON = '1' }
  Check-Eq '19: dry-run skips daemon check' ([string]$rc) '0'

  # -------------------------------------------------------------------------
  # 20. Credential/endpoint pairing validation
  # -------------------------------------------------------------------------
  New-Case
  $rc = Invoke-SetupClean -SetupArgs @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'generic', '-Yes') -ExtraEnv @{
    LLM_API_KEY = 'sk-generic-llm'
    LLM_CHAT_URL = 'https://openrouter.ai/api/v1/chat/completions'
    EMBEDDING_URL = 'https://generativelanguage.googleapis.com/v1beta/openai/embeddings'
  }
  Check-True '20: generic blank embed key different origins rejected' ($rc -ne 0)
  Check-Contains '20: generic different-origin message' $script:OutFile 'Embedding URL origin must match LLM_CHAT_URL'
  Check-True '20: generic different-origin no env file' (-not (Test-Path -LiteralPath $script:EnvFile -PathType Leaf))
  Check-NoBackups '20: generic different-origin no backup' $script:EnvFile
  Check-Eq '20: generic different-origin no docker call' ([string](Get-DockerCallCount)) '0'

  New-Case
  $rc = Invoke-SetupClean -SetupArgs @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'generic', '-Yes') -ExtraEnv @{
    LLM_API_KEY = 'sk-generic-llm'
    LLM_CHAT_URL = 'https://openrouter.ai/api/v1/chat/completions'
    EMBEDDING_URL = 'https://openrouter.ai/api/v1/embeddings'
  }
  Check-Eq '20: generic same-origin blank embed key exits 0' ([string]$rc) '0'
  Check-EnvValue '20: generic same-origin blank embed key' $script:EnvFile 'EMBEDDING_API_KEY' ''
  Check-EnvValue '20: generic same-origin LLM key written' $script:EnvFile 'LLM_API_KEY' 'sk-generic-llm'

  New-Case
  $rc = Invoke-SetupClean -SetupArgs @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'opencode', '-Yes') -ExtraEnv @{
    OPENCODE_GO_KEY = 'sk-opencode-key'
    LLM_CHAT_URL = 'https://openrouter.ai/api/v1/chat/completions'
  }
  Check-True '20: opencode key custom origin rejected' ($rc -ne 0)
  Check-Contains '20: opencode custom origin message' $script:OutFile 'OPENCODE_GO_KEY cannot be used with a custom URL'
  Check-True '20: opencode custom origin no env file' (-not (Test-Path -LiteralPath $script:EnvFile -PathType Leaf))
  Check-NoBackups '20: opencode custom origin no backup' $script:EnvFile
  Check-Eq '20: opencode custom origin no docker call' ([string](Get-DockerCallCount)) '0'

  New-Case
  $rc = Invoke-SetupClean -SetupArgs @('-EnvFile', $script:EnvFile, '-Mode', 'cloud', '-Provider', 'opencode', '-Yes') -ExtraEnv @{
    LLM_API_KEY = 'sk-explicit-generic'
    LLM_CHAT_URL = 'https://custom.example.test/v1/chat/completions'
    EMBEDDING_URL = 'https://custom.example.test/v1/embeddings'
  }
  Check-Eq '20: explicit LLM key custom same-origin URLs exits 0' ([string]$rc) '0'
  Check-EnvValue '20: explicit key written' $script:EnvFile 'LLM_API_KEY' 'sk-explicit-generic'
  Check-EnvValue '20: custom URLs embedding key blank' $script:EnvFile 'EMBEDDING_API_KEY' ''
}

$exitCode = 0
try {
  if (-not (Test-Path -LiteralPath $script:SetupPath -PathType Leaf)) {
    Add-Fail "setup script exists: $($script:SetupPath)"
  } else {
    $script:HostExecutable = Resolve-HostExecutable
    $script:TmpRoot = Join-Path ([System.IO.Path]::GetTempPath()) ('ragv2-setup-ps-' + [Guid]::NewGuid().ToString('N'))
    [void](New-Item -ItemType Directory -Path $script:TmpRoot -Force)
    $script:BinDir = Join-Path $script:TmpRoot 'bin'
    [void](New-Item -ItemType Directory -Path $script:BinDir -Force)

    if ($script:IsUnix) {
      $dockerStub = Join-Path $script:BinDir 'docker'
      $stub = @'
#!/bin/sh
if [ "$1" = "compose" ] && [ "$2" = "version" ]; then
  if [ "${DOCKER_STUB_FAIL_COMPOSE_VERSION:-0}" = "1" ]; then exit 1; fi
  exit 0
fi
if [ "$1" = "info" ]; then
  if [ "${DOCKER_STUB_FAIL_DAEMON:-0}" = "1" ]; then exit 1; fi
  exit 0
fi
if [ -n "${DOCKER_STUB_LOG:-}" ]; then printf '%s\n' "$*" >> "$DOCKER_STUB_LOG"; fi
if [ -n "${DOCKER_STUB_ENV_LOG:-}" ]; then
  printf 'AI_MODE=%s\nEMBEDDING_PROVIDER=%s\nLLM_PROVIDER=%s\n' "${AI_MODE-}" "${EMBEDDING_PROVIDER-}" "${LLM_PROVIDER-}" >> "$DOCKER_STUB_ENV_LOG"
fi
if [ -n "${DOCKER_STUB_ENVFILE_LOG:-}" ]; then
  envfile=""
  prev=""
  for arg in "$@"; do
    if [ "$prev" = "--env-file" ]; then envfile="$arg"; fi
    prev="$arg"
  done
  if [ -n "$envfile" ] && [ -f "$envfile" ]; then
    size="$(wc -c < "$envfile" | tr -d ' ')"
    printf 'ENVFILE_EXISTS=1 SIZE=%s PATH=%s\n' "$size" "$envfile" >> "$DOCKER_STUB_ENVFILE_LOG"
  else
    printf 'ENVFILE_EXISTS=0\n' >> "$DOCKER_STUB_ENVFILE_LOG"
  fi
fi
exit 0
'@
      Write-TextFile $dockerStub $stub
      & chmod +x $dockerStub
    } else {
      $dockerStub = Join-Path $script:BinDir 'docker.cmd'
      $stub = @'
@echo off
setlocal EnableDelayedExpansion
if "%1"=="info" goto info
if not "%1"=="compose" goto log
if not "%2"=="version" goto log
if "%DOCKER_STUB_FAIL_COMPOSE_VERSION%"=="1" exit /b 1
exit /b 0
:info
if "%DOCKER_STUB_FAIL_DAEMON%"=="1" exit /b 1
exit /b 0
:log
if defined DOCKER_STUB_LOG echo(%*>>"%DOCKER_STUB_LOG%"
if not defined DOCKER_STUB_ENV_LOG goto envfile
>>"%DOCKER_STUB_ENV_LOG%" echo AI_MODE=%AI_MODE%
>>"%DOCKER_STUB_ENV_LOG%" echo EMBEDDING_PROVIDER=%EMBEDDING_PROVIDER%
>>"%DOCKER_STUB_ENV_LOG%" echo LLM_PROVIDER=%LLM_PROVIDER%
:envfile
if not defined DOCKER_STUB_ENVFILE_LOG exit /b 0
set "ENVFILE="
set "PREV="
for %%A in (%*) do (
  if "!PREV!"=="--env-file" set "ENVFILE=%%~A"
  set "PREV=%%~A"
)
if not defined ENVFILE goto noenvfile
if not exist "!ENVFILE!" goto noenvfile
for %%F in ("!ENVFILE!") do >>"%DOCKER_STUB_ENVFILE_LOG%" echo ENVFILE_EXISTS=1 SIZE=%%~zF PATH=!ENVFILE!
exit /b 0
:noenvfile
>>"%DOCKER_STUB_ENVFILE_LOG%" echo ENVFILE_EXISTS=0
exit /b 0
'@
      $stub = $stub -replace "`r?`n", "`r`n"
      Write-TextFile $dockerStub $stub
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
