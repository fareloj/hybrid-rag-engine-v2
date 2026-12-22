# Guided setup for Hybrid RAG Engine v2.
# Configures cloud AI or local Ollama embeddings (plus demo/cloud answers),
# updates the env file safely, and drives Docker Compose.
[CmdletBinding(PositionalBinding = $false)]
param(
  [string]$Mode,
  [string]$EmbeddingTier,
  [string]$Generation,
  [string]$Provider,
  [switch]$Dev,
  [switch]$DryRun,
  [string]$EnvFile,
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
$script:ExampleFile = Join-Path $script:RepoRoot '.env.example'

$isWindowsVar = Get-Variable -Name IsWindows -ValueOnly -ErrorAction SilentlyContinue
$script:IsUnix = ($PSVersionTable.PSEdition -eq 'Core') -and (-not $isWindowsVar)

$script:WasBound = @{
  Mode = $PSBoundParameters.ContainsKey('Mode')
  EmbeddingTier = $PSBoundParameters.ContainsKey('EmbeddingTier')
  Generation = $PSBoundParameters.ContainsKey('Generation')
  Provider = $PSBoundParameters.ContainsKey('Provider')
  EnvFile = $PSBoundParameters.ContainsKey('EnvFile')
}

$script:Mode = $Mode
$script:EmbeddingTier = $EmbeddingTier
$script:Generation = $Generation
$script:Provider = $Provider
$script:Dev = [bool]$Dev
$script:DryRun = [bool]$DryRun
$script:EnvFile = $EnvFile
$script:Yes = [bool]$Yes
$script:Help = [bool]$Help
$script:Interactive = $false
$script:HadEnv = $false
$script:OldEmbeddingIdentity = ''
$script:TargetEmbeddingModel = ''

$script:ManagedKeys = New-Object System.Collections.ArrayList
$script:ManagedValues = @{}

function Die {
  param([string]$Message)
  throw (New-Object System.InvalidOperationException -ArgumentList $Message)
}

function Write-Usage {
  Write-Output @'
Usage: scripts/setup.ps1 [options]

Guided setup for Hybrid RAG Engine v2 demo, cloud, or local Ollama embeddings.
With no -Mode and an interactive terminal, a menu is shown.

Options:
  -Mode demo|cloud|local
  -EmbeddingTier 0.6b|4b|8b     Local Ollama embedding model tier (default 0.6b)
  -Generation demo|cloud        Local answer generation (default demo)
  -Provider opencode|generic    Cloud provider preset (default opencode)
  -Dev                          Include compose.dev.yaml (local build)
  -DryRun                       Update .env (cloud/local) and print commands without running Docker;
                                demo mode never reads or modifies .env
  -Yes                          Do not prompt; requires -Mode (non-interactive)
  -EnvFile PATH                 Env file to create or update (default: .env; not used with -Mode demo)
  -Help                         Show this help

Cloud API keys are read from the environment or the existing env file:
  OpenCode preset: OPENCODE_GO_KEY or LLM_API_KEY
  Generic preset:  LLM_API_KEY (EMBEDDING_API_KEY optional only for same-origin embedding URLs)
'@
}

function Get-ProcessEnv {
  param([string]$Name)
  $value = [System.Environment]::GetEnvironmentVariable($Name)
  if ($null -eq $value) { return '' }
  return $value
}

function Set-ManagedKey {
  param([string]$Key, [string]$Value)
  for ($i = 0; $i -lt $script:ManagedKeys.Count; $i++) {
    if ($script:ManagedKeys[$i] -ceq $Key) {
      $script:ManagedValues[$Key] = $Value
      return
    }
  }
  [void]$script:ManagedKeys.Add($Key)
  $script:ManagedValues[$Key] = $Value
}

function Find-ManagedIndex {
  param([string]$Key)
  for ($i = 0; $i -lt $script:ManagedKeys.Count; $i++) {
    if ($script:ManagedKeys[$i] -ceq $Key) { return $i }
  }
  return -1
}

function Get-ManagedValue {
  param([string]$Key)
  return $script:ManagedValues[$Key]
}

function Read-Utf8Text {
  param([string]$Path)
  return [System.IO.File]::ReadAllText($Path, $script:Utf8NoBom)
}

function Get-EnvValue {
  param([string]$Path, [string]$Key)
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return '' }
  $text = Read-Utf8Text $Path
  $value = ''
  foreach ($raw in ($text -split "`n")) {
    $line = $raw
    if ($line.EndsWith("`r")) { $line = $line.Substring(0, $line.Length - 1) }
    if ($line.Length -eq 0) { continue }
    if ($line.StartsWith('#')) { continue }
    $m = [regex]::Match($line, '^[ \t]*(?:export[ \t]+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$')
    if ($m.Success -and ($m.Groups[1].Value -ceq $Key)) {
      $v = $m.Groups[2].Value
      if ($v.Length -ge 2) {
        $first = $v.Substring(0, 1)
        $last = $v.Substring($v.Length - 1, 1)
        if ((($first -ceq '"') -and ($last -ceq '"')) -or (($first -ceq "'") -and ($last -ceq "'"))) {
          $v = $v.Substring(1, $v.Length - 2)
        }
      }
      $value = $v
    }
  }
  return $value
}

function Set-RestrictedPermissions {
  param([string]$Path)
  if ($script:IsUnix) {
    $chmod = Get-Command chmod -ErrorAction SilentlyContinue
    if ($chmod) {
      try {
        & $chmod.Source 600 $Path 2>$null | Out-Null
      } catch { }
    }
    return
  }
  $fileInfo = New-Object System.IO.FileInfo($Path)
  if ($PSVersionTable.PSEdition -eq 'Core') {
    $acl = [System.IO.FileSystemAclExtensions]::GetAccessControl($fileInfo)
  } else {
    $acl = $fileInfo.GetAccessControl()
  }
  $acl.SetAccessRuleProtection($true, $false)
  foreach ($rule in @($acl.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))) {
    [void]$acl.RemoveAccessRule($rule)
  }
  $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
  $newRule = New-Object System.Security.AccessControl.FileSystemAccessRule(
    $sid,
    [System.Security.AccessControl.FileSystemRights]::FullControl,
    [System.Security.AccessControl.AccessControlType]::Allow
  )
  $acl.AddAccessRule($newRule)
  if ($PSVersionTable.PSEdition -eq 'Core') {
    [System.IO.FileSystemAclExtensions]::SetAccessControl($fileInfo, $acl)
  } else {
    $fileInfo.SetAccessControl($acl)
  }
}

function New-RestrictedEmptyFile {
  param([string]$Path)
  if ($script:IsUnix) {
    $sh = Get-Command sh -ErrorAction SilentlyContinue
    if (-not $sh) { Die 'Required shell (sh) not found for restricted file creation.' }
    & $sh.Source -c 'umask 077; : > "$1"' sh $Path
    if ($LASTEXITCODE -ne 0) { Die "Failed to create restricted file: $Path" }
    Set-RestrictedPermissions $Path
    return
  }
  [System.IO.File]::WriteAllBytes($Path, [byte[]]@())
  Set-RestrictedPermissions $Path
}

function Copy-RestrictedFile {
  param([string]$Source, [string]$Destination)
  if ($script:IsUnix) {
    $sh = Get-Command sh -ErrorAction SilentlyContinue
    if (-not $sh) { Die 'Required shell (sh) not found for restricted file creation.' }
    & $sh.Source -c 'umask 077; cp -- "$1" "$2"' sh $Source $Destination
    if ($LASTEXITCODE -ne 0) { Die "Failed to copy to restricted file: $Destination" }
    Set-RestrictedPermissions $Destination
    return
  }
  [System.IO.File]::WriteAllBytes($Destination, [byte[]]@())
  Set-RestrictedPermissions $Destination
  $bytes = [System.IO.File]::ReadAllBytes($Source)
  [System.IO.File]::WriteAllBytes($Destination, $bytes)
  Set-RestrictedPermissions $Destination
}

function Test-InteractiveConsole {
  try {
    if ([Console]::IsInputRedirected) { return $false }
  } catch {
    return $false
  }
  if (-not [Environment]::UserInteractive) { return $false }
  return $true
}

function Prompt-Line {
  param([string]$Prompt, [string]$DefaultValue = '')
  if ($DefaultValue -ne '') {
    [Console]::Error.Write(("{0} [{1}]: " -f $Prompt, $DefaultValue))
  } else {
    [Console]::Error.Write(("{0}: " -f $Prompt))
  }
  $answer = Read-Host
  if ($null -eq $answer) { $answer = '' }
  if ($answer -eq '') { $answer = $DefaultValue }
  return $answer
}

function Read-SecretPrompt {
  param([string]$Prompt)
  [Console]::Error.Write($Prompt)
  $secure = Read-Host -AsSecureString
  [Console]::Error.WriteLine()
  if ($null -eq $secure) { return '' }
  if ($PSVersionTable.PSVersion.Major -ge 7) {
    try {
      $plain = ConvertFrom-SecureString -SecureString $secure -AsPlainText
      if ($null -eq $plain) { return '' }
      return $plain
    } catch {
      return ''
    }
  }
  $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
  try {
    $plain = [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    if ($null -eq $plain) { return '' }
    return $plain
  } finally {
    [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
  }
}

function Select-InteractiveMode {
  $existingEmbedding = Get-EnvValue $script:EnvFile 'EMBEDDING_PROVIDER'
  $defaultChoice = '1'
  if ($existingEmbedding -ceq 'ollama') { $defaultChoice = '3' }
  [Console]::Error.WriteLine('Select setup mode:')
  [Console]::Error.WriteLine('  1) Quick start demo (no keys, no .env changes)')
  [Console]::Error.WriteLine('  2) Cloud (cloud embeddings + cloud generation)')
  [Console]::Error.WriteLine('  3) Local embeddings (Ollama; demo or cloud generation)')
  $choice = Prompt-Line 'Choice' $defaultChoice
  if (($choice -eq '1') -or ($choice -ceq 'demo') -or ($choice -ceq 'Demo')) {
    $script:Mode = 'demo'
  } elseif (($choice -eq '2') -or ($choice -ceq 'cloud') -or ($choice -ceq 'Cloud')) {
    $script:Mode = 'cloud'
  } elseif (($choice -eq '3') -or ($choice -ceq 'local') -or ($choice -ceq 'Local')) {
    $script:Mode = 'local'
  } else {
    Die "Invalid mode choice: $choice"
  }
}

function Select-InteractiveTier {
  $existingModel = Get-EnvValue $script:EnvFile 'OLLAMA_EMBEDDING_MODEL'
  $defaultChoice = '1'
  if ($existingModel -ceq 'qwen3-embedding:4b') { $defaultChoice = '2' }
  if ($existingModel -ceq 'qwen3-embedding:8b') { $defaultChoice = '3' }
  [Console]::Error.WriteLine('Select local embedding model tier:')
  [Console]::Error.WriteLine('  1) qwen3-embedding:0.6b (~639 MB, default)')
  [Console]::Error.WriteLine('  2) qwen3-embedding:4b (~2.5 GB)')
  [Console]::Error.WriteLine('  3) qwen3-embedding:8b (~4.7 GB)')
  $choice = Prompt-Line 'Tier' $defaultChoice
  if (($choice -eq '1') -or ($choice -eq '0.6b') -or ($choice -eq 'qwen3-embedding:0.6b')) {
    $script:EmbeddingTier = '0.6b'
  } elseif (($choice -eq '2') -or ($choice -eq '4b') -or ($choice -eq 'qwen3-embedding:4b')) {
    $script:EmbeddingTier = '4b'
  } elseif (($choice -eq '3') -or ($choice -eq '8b') -or ($choice -eq 'qwen3-embedding:8b')) {
    $script:EmbeddingTier = '8b'
  } else {
    Die "Invalid embedding tier choice: $choice"
  }
}

function Select-InteractiveGeneration {
  $existingLlm = Get-EnvValue $script:EnvFile 'LLM_PROVIDER'
  $defaultChoice = '1'
  if ($existingLlm -ceq 'cloud') { $defaultChoice = '2' }
  [Console]::Error.WriteLine('Select local answer generation:')
  [Console]::Error.WriteLine('  1) demo extractive (no cloud key, default)')
  [Console]::Error.WriteLine('  2) cloud (OpenCode Go or generic OpenAI-compatible)')
  $choice = Prompt-Line 'Generation' $defaultChoice
  if (($choice -eq '1') -or ($choice -eq 'demo')) {
    $script:Generation = 'demo'
  } elseif (($choice -eq '2') -or ($choice -eq 'cloud')) {
    $script:Generation = 'cloud'
  } else {
    Die "Invalid generation choice: $choice"
  }
}

function Select-InteractiveProvider {
  $existingChat = Get-EnvValue $script:EnvFile 'LLM_CHAT_URL'
  $defaultChoice = '1'
  if ($existingChat -ne '') {
    if ($existingChat.IndexOf('opencode.ai', [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
      $defaultChoice = '1'
    } else {
      $defaultChoice = '2'
    }
  }
  [Console]::Error.WriteLine('Select cloud provider:')
  [Console]::Error.WriteLine('  1) OpenCode Go (default)')
  [Console]::Error.WriteLine('  2) Generic OpenAI-compatible (OpenAI / Gemini / OpenRouter / Groq)')
  $choice = Prompt-Line 'Provider' $defaultChoice
  if (($choice -eq '1') -or ($choice -eq 'opencode')) {
    $script:Provider = 'opencode'
  } elseif (($choice -eq '2') -or ($choice -eq 'generic')) {
    $script:Provider = 'generic'
  } else {
    Die "Invalid provider choice: $choice"
  }
}

function Resolve-Choices {
  if (($script:Mode -cne 'cloud') -and ($script:Mode -cne 'local')) {
    Die "Invalid -Mode '$($script:Mode)'; expected cloud or local."
  }

  if ($script:EmbeddingTier -ne '') {
    if (($script:EmbeddingTier -cne '0.6b') -and ($script:EmbeddingTier -cne '4b') -and ($script:EmbeddingTier -cne '8b')) {
      Die "Invalid -EmbeddingTier '$($script:EmbeddingTier)'; expected 0.6b, 4b, or 8b."
    }
  } elseif ($script:Mode -ceq 'local') {
    $script:EmbeddingTier = '0.6b'
  }

  if ($script:Generation -eq '') {
    if ($script:Mode -ceq 'cloud') {
      $script:Generation = 'cloud'
    } else {
      $script:Generation = 'demo'
    }
  }
  if (($script:Generation -cne 'demo') -and ($script:Generation -cne 'cloud')) {
    Die "Invalid -Generation '$($script:Generation)'; expected demo or cloud."
  }
  if (($script:Mode -ceq 'cloud') -and ($script:Generation -cne 'cloud')) {
    Die 'Mode cloud requires cloud generation (remove -Generation demo).'
  }

  if ($script:Provider -ne '') {
    if (($script:Provider -cne 'opencode') -and ($script:Provider -cne 'generic')) {
      Die "Invalid -Provider '$($script:Provider)'; expected opencode or generic."
    }
  }
  if (($script:Mode -ceq 'cloud') -or ($script:Generation -ceq 'cloud')) {
    if ($script:Provider -eq '') { $script:Provider = 'opencode' }
  }
}

function Get-EffectiveEmbeddingIdentity {
  param([string]$Path)
  $provider = Get-EnvValue $Path 'EMBEDDING_PROVIDER'
  $aiMode = Get-EnvValue $Path 'AI_MODE'
  if (($provider -cne 'demo') -and ($provider -cne 'cloud') -and ($provider -cne 'ollama')) {
    if ($aiMode -ceq 'demo') {
      $provider = 'demo'
    } elseif ($aiMode -ceq 'external') {
      $provider = 'cloud'
    } else {
      $hasKey = ((Get-EnvValue $Path 'LLM_API_KEY') -ne '') -or
                ((Get-EnvValue $Path 'EMBEDDING_API_KEY') -ne '') -or
                ((Get-EnvValue $Path 'OPENCODE_GO_KEY') -ne '')
      if ($hasKey) { $provider = 'cloud' } else { $provider = 'demo' }
    }
  }
  if ($provider -ceq 'ollama') {
    $model = Get-EnvValue $Path 'OLLAMA_EMBEDDING_MODEL'
    if ($model -eq '') { $model = 'qwen3-embedding:0.6b' }
    return "ollama:$model"
  }
  if ($provider -ceq 'cloud') {
    $model = Get-EnvValue $Path 'EMBEDDING_MODEL'
    if ($model -eq '') { $model = Get-EnvValue $Path 'EMBEDDING' }
    if ($model -eq '') { $model = 'gemini-embedding-2' }
    return "cloud:$model"
  }
  return $provider
}

function Get-NormalizedOrigin {
  param([string]$Url)
  if ([string]::IsNullOrWhiteSpace($Url)) { return $null }
  try {
    $uri = [System.Uri]::new($Url.Trim())
    $scheme = $uri.Scheme.ToLowerInvariant()
    if (($scheme -ne 'http') -and ($scheme -ne 'https')) { return $null }
    if ([string]::IsNullOrWhiteSpace($uri.Host)) { return $null }
    return ("{0}://{1}:{2}" -f $scheme, $uri.Host.ToLowerInvariant(), $uri.Port)
  } catch {
    return $null
  }
}

function Test-SameOriginUrl {
  param([string]$A, [string]$B)
  $originA = Get-NormalizedOrigin $A
  $originB = Get-NormalizedOrigin $B
  return (($null -ne $originA) -and ($null -ne $originB) -and ($originA -ceq $originB))
}

function Configure-Cloud {
  $cloudProvider = $script:Provider
  $existingOpencode = Get-EnvValue $script:EnvFile 'OPENCODE_GO_KEY'
  $existingLlm = Get-EnvValue $script:EnvFile 'LLM_API_KEY'
  $existingEmbedKey = Get-EnvValue $script:EnvFile 'EMBEDDING_API_KEY'
  $llmKey = ''
  $llmKeySource = ''

  if ($cloudProvider -ceq 'opencode') {
    $llmKey = Get-ProcessEnv 'OPENCODE_GO_KEY'
    if ($llmKey -ne '') { $llmKeySource = 'OPENCODE_GO_KEY' }
    if ($llmKey -eq '') {
      $llmKey = Get-ProcessEnv 'LLM_API_KEY'
      if ($llmKey -ne '') { $llmKeySource = 'LLM_API_KEY' }
    }
    if ($llmKey -eq '') {
      $llmKey = $existingOpencode
      if ($llmKey -ne '') { $llmKeySource = 'OPENCODE_GO_KEY' }
    }
    if ($llmKey -eq '') {
      $llmKey = $existingLlm
      if ($llmKey -ne '') { $llmKeySource = 'LLM_API_KEY' }
    }
  } else {
    $llmKey = Get-ProcessEnv 'LLM_API_KEY'
    if ($llmKey -eq '') { $llmKey = $existingLlm }
    if ($llmKey -ne '') { $llmKeySource = 'LLM_API_KEY' }
  }

  if ($script:Interactive) {
    if ($cloudProvider -ceq 'opencode') {
      $entered = Read-SecretPrompt 'OpenCode Go API key (leave blank to reuse existing): '
    } else {
      $entered = Read-SecretPrompt 'LLM API key (leave blank to reuse existing): '
    }
    if ($entered -ne '') {
      $llmKey = $entered
      $llmKeySource = 'EXPLICIT'
    }
  }

  if ($llmKey -eq '') {
    if ($cloudProvider -ceq 'opencode') {
      Die 'Missing required cloud API key: set OPENCODE_GO_KEY or LLM_API_KEY.'
    } else {
      Die 'Missing required cloud API key: set LLM_API_KEY.'
    }
  }

  if ($cloudProvider -ceq 'opencode') {
    $defaultLlmChat = 'https://opencode.ai/inference/go/openai/v1/chat/completions'
    $defaultLlmModel = 'deepseek-v4.1-flash'
    $defaultEmbedUrl = 'https://opencode.ai/inference/go/openai/v1/embeddings'
    $defaultEmbedModel = 'gemini-embedding-2'
  } else {
    $defaultLlmChat = 'https://generativelanguage.googleapis.com/v1beta/openai/chat/completions'
    $defaultLlmModel = 'gemini-2.5-flash'
    $defaultEmbedUrl = 'https://generativelanguage.googleapis.com/v1beta/openai/embeddings'
    $defaultEmbedModel = 'gemini-embedding-001'
  }

  if ($script:Interactive) {
    $existingValue = Get-EnvValue $script:EnvFile 'LLM_CHAT_URL'
    $envValue = Get-ProcessEnv 'LLM_CHAT_URL'
    if ($envValue -ne '') { $shown = $envValue }
    elseif ($existingValue -ne '') { $shown = $existingValue }
    else { $shown = $defaultLlmChat }
    $llmChat = Prompt-Line 'LLM chat completions URL' $shown

    $existingValue = Get-EnvValue $script:EnvFile 'LLM_MODEL'
    $envValue = Get-ProcessEnv 'LLM_MODEL'
    if ($envValue -ne '') { $shown = $envValue }
    elseif ($existingValue -ne '') { $shown = $existingValue }
    else { $shown = $defaultLlmModel }
    $llmModel = Prompt-Line 'LLM model' $shown
  } else {
    $llmChat = Get-ProcessEnv 'LLM_CHAT_URL'
    if ($llmChat -eq '') { $llmChat = Get-EnvValue $script:EnvFile 'LLM_CHAT_URL' }
    if ($llmChat -eq '') { $llmChat = $defaultLlmChat }
    $llmModel = Get-ProcessEnv 'LLM_MODEL'
    if ($llmModel -eq '') { $llmModel = Get-EnvValue $script:EnvFile 'LLM_MODEL' }
    if ($llmModel -eq '') { $llmModel = $defaultLlmModel }
  }

  $embedKey = ''
  $embedUrl = ''
  $embedModel = ''

  if ($script:Mode -ceq 'cloud') {
    if ($script:Interactive) {
      $existingValue = Get-EnvValue $script:EnvFile 'EMBEDDING_URL'
      $envValue = Get-ProcessEnv 'EMBEDDING_URL'
      if ($envValue -ne '') { $shown = $envValue }
      elseif ($existingValue -ne '') { $shown = $existingValue }
      else { $shown = $defaultEmbedUrl }
      $embedUrl = Prompt-Line 'Embedding endpoint URL' $shown

      $existingValue = Get-EnvValue $script:EnvFile 'EMBEDDING_MODEL'
      $envValue = Get-ProcessEnv 'EMBEDDING_MODEL'
      if ($envValue -ne '') { $shown = $envValue }
      elseif ($existingValue -ne '') { $shown = $existingValue }
      else { $shown = $defaultEmbedModel }
      $embedModel = Prompt-Line 'Embedding model' $shown
    } else {
      $embedUrl = Get-ProcessEnv 'EMBEDDING_URL'
      if ($embedUrl -eq '') { $embedUrl = Get-EnvValue $script:EnvFile 'EMBEDDING_URL' }
      if ($embedUrl -eq '') { $embedUrl = $defaultEmbedUrl }
      $embedModel = Get-ProcessEnv 'EMBEDDING_MODEL'
      if ($embedModel -eq '') { $embedModel = Get-EnvValue $script:EnvFile 'EMBEDDING_MODEL' }
      if ($embedModel -eq '') { $embedModel = $defaultEmbedModel }
    }

    if (($cloudProvider -ceq 'opencode') -and ($llmKeySource -ceq 'OPENCODE_GO_KEY')) {
      if (-not (Test-SameOriginUrl $llmChat 'https://opencode.ai/inference/go/openai/v1/chat/completions')) {
        Die 'OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly.'
      }
      if (-not (Test-SameOriginUrl $embedUrl 'https://opencode.ai/inference/go/openai/v1/embeddings')) {
        Die 'OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly.'
      }
    }

    $embedKey = Get-ProcessEnv 'EMBEDDING_API_KEY'
    if ($embedKey -eq '') { $embedKey = $existingEmbedKey }
    if ($script:Interactive) {
      $entered = Read-SecretPrompt 'Embedding API key (leave blank to reuse existing or LLM key only when embedding URL shares LLM chat origin): '
      if ($entered -ne '') { $embedKey = $entered }
    }
    if ($embedKey -eq '') {
      if (-not (Test-SameOriginUrl $llmChat $embedUrl)) {
        Die 'Embedding URL origin must match LLM_CHAT_URL to reuse LLM_API_KEY; set EMBEDDING_API_KEY or align the URLs.'
      }
    }
  }

  if (($cloudProvider -ceq 'opencode') -and ($llmKeySource -ceq 'OPENCODE_GO_KEY')) {
    if (-not (Test-SameOriginUrl $llmChat 'https://opencode.ai/inference/go/openai/v1/chat/completions')) {
      Die 'OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly.'
    }
    if (($script:Mode -ceq 'cloud') -and (-not (Test-SameOriginUrl $embedUrl 'https://opencode.ai/inference/go/openai/v1/embeddings'))) {
      Die 'OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly.'
    }
  }

  Set-ManagedKey 'LLM_API_KEY' $llmKey
  Set-ManagedKey 'LLM_CHAT_URL' $llmChat
  Set-ManagedKey 'LLM_MODEL' $llmModel
  if ($script:Mode -ceq 'cloud') {
    Set-ManagedKey 'EMBEDDING_API_KEY' $embedKey
    Set-ManagedKey 'EMBEDDING_URL' $embedUrl
    Set-ManagedKey 'EMBEDDING_MODEL' $embedModel
    $script:TargetEmbeddingModel = $embedModel
  }
}

function Test-Prerequisites {
  if (-not $script:DryRun) {
    $dockerCommand = Get-Command docker -ErrorAction SilentlyContinue
    if (-not $dockerCommand) {
      Die 'Docker CLI not found in PATH; install Docker or use -DryRun.'
    }
    & docker compose version *> $null
    if ($LASTEXITCODE -ne 0) {
      Die 'Docker Compose plugin is not available. Install Docker Compose v2 or use --dry-run.'
    }
    & docker info *> $null
    if ($LASTEXITCODE -ne 0) {
      Die 'Docker daemon is not reachable. Start Docker Desktop/Engine and try again (Linux: verify your user can access the Docker socket).'
    }
  }
  $composeBase = Join-Path $script:RepoRoot 'compose.yaml'
  if (-not (Test-Path -LiteralPath $composeBase -PathType Leaf)) {
    Die "Missing Compose file: $composeBase"
  }
  if ($script:Dev) {
    $composeDev = Join-Path $script:RepoRoot 'compose.dev.yaml'
    if (-not (Test-Path -LiteralPath $composeDev -PathType Leaf)) {
      Die "Missing Compose dev override: $composeDev"
    }
  }
  if ($script:Mode -ceq 'local') {
    $composeOllama = Join-Path $script:RepoRoot 'compose.ollama.yaml'
    if (-not (Test-Path -LiteralPath $composeOllama -PathType Leaf)) {
      Die "Missing Ollama overlay: $composeOllama"
    }
  }
}

function New-EnvBackup {
  param([string]$Path)
  $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss', [System.Globalization.CultureInfo]::InvariantCulture)
  $backup = "$Path.bak.$stamp"
  $n = 1
  while (Test-Path -LiteralPath $backup) {
    $backup = "$Path.bak.$stamp.$n"
    $n++
  }
  Copy-RestrictedFile $Path $backup
  return $backup
}

function Update-EnvFile {
  param([string]$Path)
  $text = Read-Utf8Text $Path
  $seen = @{}
  $chunks = @([regex]::Split($text, '(?<=\n)'))
  if (($chunks.Length -gt 0) -and ($chunks[$chunks.Length - 1] -eq '')) {
    if ($chunks.Length -eq 1) {
      $chunks = @()
    } else {
      $chunks = @($chunks[0..($chunks.Length - 2)])
    }
  }

  $builder = New-Object System.Text.StringBuilder
  $lastNoNewline = $false

  for ($idx = 0; $idx -lt $chunks.Length; $idx++) {
    $chunk = $chunks[$idx]
    if ($chunk.Length -eq 0) { continue }
    $line = $chunk
    $eol = ''
    if ($line.EndsWith("`r`n")) {
      $eol = "`r`n"
      $line = $line.Substring(0, $line.Length - 2)
    } elseif ($line.EndsWith("`n")) {
      $eol = "`n"
      $line = $line.Substring(0, $line.Length - 1)
    } elseif ($line.EndsWith("`r")) {
      $eol = "`r"
      $line = $line.Substring(0, $line.Length - 1)
    }

    $m = [regex]::Match($line, '^([ \t]*(?:export[ \t]+)?)([A-Za-z_][A-Za-z0-9_]*)=(.*)$')
    if ($m.Success) {
      $key = $m.Groups[2].Value
      $managedIndex = Find-ManagedIndex $key
      if ($managedIndex -ge 0) {
        $prefix = $m.Groups[1].Value
        [void]$builder.Append($prefix)
        [void]$builder.Append($key)
        [void]$builder.Append('=')
        [void]$builder.Append((Get-ManagedValue $key))
        [void]$builder.Append($eol)
        $seen[$key] = $true
        if ($eol -eq '') { $lastNoNewline = $true } else { $lastNoNewline = $false }
        continue
      }
    }

    [void]$builder.Append($line)
    [void]$builder.Append($eol)
    if ($eol -eq '') { $lastNoNewline = $true } else { $lastNoNewline = $false }
  }

  foreach ($key in $script:ManagedKeys) {
    if (-not $seen.ContainsKey($key)) {
      if ($lastNoNewline) {
        [void]$builder.Append("`n")
        $lastNoNewline = $false
      }
      [void]$builder.Append($key)
      [void]$builder.Append('=')
      [void]$builder.Append((Get-ManagedValue $key))
      [void]$builder.Append("`n")
    }
  }

  $dir = [System.IO.Path]::GetDirectoryName($Path)
  $tmp = Join-Path $dir ('.env.setup.' + [System.IO.Path]::GetRandomFileName())
  try {
    New-RestrictedEmptyFile $tmp
    [System.IO.File]::WriteAllText($tmp, $builder.ToString(), $script:Utf8NoBom)
    Set-RestrictedPermissions $tmp
    try {
      [System.IO.File]::Replace($tmp, $Path, $null)
    } catch {
      [System.IO.File]::Copy($tmp, $Path, $true)
      [System.IO.File]::Delete($tmp)
    }
    Set-RestrictedPermissions $Path
  } finally {
    if (Test-Path -LiteralPath $tmp) {
      Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
    }
  }
}

function Write-EmbeddingChangeWarning {
  param([string]$OldIdentity, [string]$NewIdentity)
  if ($OldIdentity -ceq $NewIdentity) { return }
  Write-Output ''
  Write-Output ("WARNING: Embedding provider/model changed from {0} to {1}." -f $OldIdentity, $NewIdentity)
  Write-Output 'WARNING: Existing indexed vectors are incompatible with the new model; incompatible existing vectors require reset or re-ingest.'
  Write-Output 'WARNING: Reset with `docker compose down -v` (deletes data volumes) or re-ingest all documents.'
  Write-Output ''
}

function Run-Compose {
  param([string[]]$ComposeArgs)
  $joined = ($ComposeArgs -join ' ')
  if ($script:DryRun) {
    Write-Output "[dry-run] docker compose $joined"
    return
  }
  Write-Output "Running: docker compose $joined"
  & docker compose @ComposeArgs
  if ($LASTEXITCODE -ne 0) {
    Die 'docker compose command failed.'
  }
}

function Invoke-DemoSetup {
  Test-Prerequisites
  $previewArgs = @('--env-file', '<temporary-empty-env-file>', '-f', 'compose.yaml')
  if ($script:Dev) {
    $previewArgs += @('-f', 'compose.dev.yaml')
  }
  if ($script:DryRun) {
    Write-Output ("[dry-run] env AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo docker compose {0} up -d --wait" -f ($previewArgs -join ' '))
    return
  }
  $demoEnvFile = [System.IO.Path]::GetTempFileName()
  try {
    [System.IO.File]::WriteAllBytes($demoEnvFile, [byte[]]@())
    Set-RestrictedPermissions $demoEnvFile
    $composeArgs = @('--env-file', $demoEnvFile, '-f', 'compose.yaml')
    if ($script:Dev) {
      $composeArgs += @('-f', 'compose.dev.yaml')
    }
    $previous = @{}
    foreach ($name in @('AI_MODE', 'EMBEDDING_PROVIDER', 'LLM_PROVIDER')) {
      $previous[$name] = [System.Environment]::GetEnvironmentVariable($name)
      [System.Environment]::SetEnvironmentVariable($name, 'demo', 'Process')
    }
    try {
      Run-Compose ($composeArgs + @('up', '-d', '--wait'))
    } finally {
      foreach ($name in $previous.Keys) {
        [System.Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
      }
    }
  } finally {
    if (Test-Path -LiteralPath $demoEnvFile) {
      Remove-Item -LiteralPath $demoEnvFile -Force -ErrorAction SilentlyContinue
    }
  }
}

function Write-SetupSummary {
  if ($script:Mode -ceq 'demo') {
    $port = [System.Environment]::GetEnvironmentVariable('GATEWAY_PORT')
    if ([string]::IsNullOrWhiteSpace($port)) { $port = '8080' }
    Write-Output ''
    Write-Output 'Setup complete.'
    Write-Output '  Embedding: demo'
    Write-Output '  Generation: demo'
    Write-Output '  Modes: EMBEDDING_PROVIDER=demo, LLM_PROVIDER=demo'
    Write-Output ("  Web UI: http://localhost:{0}" -f $port)
    Write-Output ("  OpenAPI: http://localhost:{0}/v1/openapi.yaml" -f $port)
    Write-Output ("  Health: http://localhost:{0}/healthz and http://localhost:{0}/api/health" -f $port)
    if ($script:DryRun) {
      Write-Output '  Dry run: no .env was modified and no Docker commands were executed.'
    }
    Write-Output '  Note: existing data volumes are reused; a 409 conflict after switching embedding modes requires the documented reset (docker compose down -v, destructive) or re-ingest.'
    return
  }
  $port = Get-EnvValue $script:EnvFile 'GATEWAY_PORT'
  if ($port -eq '') { $port = '8080' }

  if ($script:Mode -ceq 'cloud') {
    $embeddingProvider = 'cloud'
    $llmProvider = 'cloud'
    $generationLabel = 'cloud'
  } else {
    $embeddingProvider = 'ollama'
    $llmProvider = $script:Generation
    $generationLabel = $script:Generation
  }

  Write-Output ''
  Write-Output 'Setup complete.'
  if ($script:Mode -ceq 'local') {
    Write-Output ("  Embedding: local Ollama (qwen3-embedding:{0})" -f $script:EmbeddingTier)
  } else {
    Write-Output ("  Embedding: cloud ({0})" -f $script:TargetEmbeddingModel)
  }
  Write-Output ("  Generation: {0}" -f $generationLabel)
  Write-Output ("  Modes: EMBEDDING_PROVIDER={0}, LLM_PROVIDER={1}" -f $embeddingProvider, $llmProvider)
  Write-Output ("  Web UI: http://localhost:{0}" -f $port)
  Write-Output ("  OpenAPI: http://localhost:{0}/v1/openapi.yaml" -f $port)
  Write-Output ("  Health: http://localhost:{0}/healthz and http://localhost:{0}/api/health" -f $port)
  if ($script:DryRun) {
    Write-Output '  Dry run: .env was updated, but no Docker commands were executed.'
  }
}

function Invoke-Main {
  if ($script:Help) {
    Write-Usage
    return
  }
  if ($script:WasBound.Mode -and [string]::IsNullOrWhiteSpace($script:Mode)) {
    Die 'Option -Mode requires a value (demo, cloud, or local).'
  }
  if ($script:WasBound.EmbeddingTier -and [string]::IsNullOrWhiteSpace($script:EmbeddingTier)) {
    Die 'Option -EmbeddingTier requires a value (0.6b, 4b, or 8b).'
  }
  if ($script:WasBound.Generation -and [string]::IsNullOrWhiteSpace($script:Generation)) {
    Die 'Option -Generation requires a value (demo or cloud).'
  }
  if ($script:WasBound.Provider -and [string]::IsNullOrWhiteSpace($script:Provider)) {
    Die 'Option -Provider requires a value (opencode or generic).'
  }
  if ($script:WasBound.EnvFile -and [string]::IsNullOrWhiteSpace($script:EnvFile)) {
    Die 'Option -EnvFile requires a path.'
  }

  $originalPwd = (Get-Location).ProviderPath
  if ($script:EnvFile -eq '') {
    $script:EnvFile = Join-Path $script:RepoRoot '.env'
  } else {
    if ([System.IO.Path]::IsPathRooted($script:EnvFile)) {
      $fullPath = $script:EnvFile
    } else {
      $fullPath = Join-Path $originalPwd $script:EnvFile
    }
    $script:EnvFile = [System.IO.Path]::GetFullPath($fullPath)
  }

  Set-Location -LiteralPath $script:RepoRoot -ErrorAction Stop

  if ($script:Mode -ne '') {
    if (($script:Mode -cne 'demo') -and ($script:Mode -cne 'cloud') -and ($script:Mode -cne 'local')) {
      Die "Invalid -Mode '$($script:Mode)'; expected demo, cloud, or local."
    }
    $script:Interactive = $false
  } else {
    if ($script:Yes) {
      Die 'No -Mode provided; pass -Mode demo, -Mode cloud, or -Mode local when using -Yes.'
    }
    if (-not (Test-InteractiveConsole)) {
      Die 'No -Mode provided and no interactive terminal; pass -Mode demo, -Mode cloud, or -Mode local.'
    }
    $script:Interactive = $true
    Select-InteractiveMode
    if ($script:Mode -ceq 'local') {
      if ($script:EmbeddingTier -eq '') { Select-InteractiveTier }
      if ($script:Generation -eq '') { Select-InteractiveGeneration }
      if (($script:Generation -ceq 'cloud') -and ($script:Provider -eq '')) { Select-InteractiveProvider }
    } elseif ($script:Mode -ceq 'cloud') {
      if ($script:Provider -eq '') { Select-InteractiveProvider }
    }
  }

  if ($script:Mode -ceq 'demo') {
    if ($script:WasBound.EmbeddingTier -or $script:WasBound.Generation -or $script:WasBound.Provider -or $script:WasBound.EnvFile) {
      Die 'Options -EmbeddingTier, -Generation, -Provider, and -EnvFile are not allowed with -Mode demo.'
    }
    Invoke-DemoSetup
    Write-SetupSummary
    return
  }

  Resolve-Choices

  $envExists = Test-Path -LiteralPath $script:EnvFile
  $envIsLeaf = Test-Path -LiteralPath $script:EnvFile -PathType Leaf
  if ($envExists -and (-not $envIsLeaf)) {
    Die "Env file path is not a regular file: $($script:EnvFile)"
  }
  if ($envIsLeaf) {
    $script:HadEnv = $true
    $script:OldEmbeddingIdentity = Get-EffectiveEmbeddingIdentity $script:EnvFile
  } else {
    $script:HadEnv = $false
    $script:OldEmbeddingIdentity = ''
    if (-not (Test-Path -LiteralPath $script:ExampleFile -PathType Leaf)) {
      Die "Env template not found: $($script:ExampleFile)"
    }
    $envParent = [System.IO.Path]::GetDirectoryName($script:EnvFile)
    if (-not (Test-Path -LiteralPath $envParent -PathType Container)) {
      Die "Directory for env file does not exist: $envParent"
    }
  }

  if ($script:Mode -ceq 'cloud') {
    Set-ManagedKey 'AI_MODE' 'external'
    Set-ManagedKey 'EMBEDDING_PROVIDER' 'cloud'
  } else {
    Set-ManagedKey 'AI_MODE' 'auto'
    Set-ManagedKey 'EMBEDDING_PROVIDER' 'ollama'
  }
  if (($script:Mode -ceq 'cloud') -or ($script:Generation -ceq 'cloud')) {
    Set-ManagedKey 'LLM_PROVIDER' 'cloud'
  } else {
    Set-ManagedKey 'LLM_PROVIDER' 'demo'
  }
  Set-ManagedKey 'OLLAMA_BASE_URL' 'http://ollama:11434'
  if ($script:Mode -ceq 'local') {
    Set-ManagedKey 'OLLAMA_EMBEDDING_MODEL' "qwen3-embedding:$($script:EmbeddingTier)"
  }

  if (($script:Mode -ceq 'cloud') -or ($script:Generation -ceq 'cloud')) {
    Configure-Cloud
  }

  Test-Prerequisites

  if (-not $script:HadEnv) {
    try {
      Copy-RestrictedFile $script:ExampleFile $script:EnvFile
    } catch {
      Die ("Failed to create env file from template: " + $_.Exception.Message)
    }
    Write-Output "Created env file from .env.example: $($script:EnvFile)"
  } else {
    try {
      $backupFile = New-EnvBackup $script:EnvFile
    } catch {
      Die ("Failed to back up env file: " + $_.Exception.Message)
    }
    Write-Output "Backed up existing env file to $backupFile"
  }

  try {
    Update-EnvFile $script:EnvFile
  } catch {
    Die ("Failed to update env file: " + $_.Exception.Message)
  }
  Write-Output "Updated env file: $($script:EnvFile)"

  if ($script:HadEnv) {
    if ($script:Mode -ceq 'local') {
      $newIdentity = "ollama:qwen3-embedding:$($script:EmbeddingTier)"
    } else {
      $newIdentity = "cloud:$($script:TargetEmbeddingModel)"
    }
    Write-EmbeddingChangeWarning $script:OldEmbeddingIdentity $newIdentity
  }

  $composeArgs = @('--env-file', $script:EnvFile, '-f', 'compose.yaml')
  if ($script:Dev) {
    $composeArgs += @('-f', 'compose.dev.yaml')
  }
  if ($script:Mode -ceq 'local') {
    $composeArgs += @('-f', 'compose.ollama.yaml')
  }

  if ($script:Mode -ceq 'local') {
    Run-Compose ($composeArgs + @('--profile', 'pull', 'run', '--rm', 'ollama-pull'))
    Run-Compose ($composeArgs + @('up', '-d', '--wait'))
  } else {
    Run-Compose ($composeArgs + @('up', '-d', '--wait'))
  }

  Write-SetupSummary
}

try {
  Invoke-Main
} catch {
  [Console]::Error.WriteLine("Error: " + $_.Exception.Message)
  exit 1
}
