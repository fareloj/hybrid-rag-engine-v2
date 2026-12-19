# Hybrid RAG Engine v2 end-to-end smoke test against a running gateway.
# Env:
#   RAG_BASE_URL  gateway base URL (default http://localhost:8080)
#   RAG_API_KEY   optional API key, sent as Authorization: Bearer (never printed)
[CmdletBinding()]
param(
    [string]$BaseUrl = $(if ($env:RAG_BASE_URL) { $env:RAG_BASE_URL } else { 'http://localhost:8080' })
)

$BaseUrl = $BaseUrl.TrimEnd('/')

function Write-Ok([string]$Message) {
    Write-Host "[ok] $Message"
}

function Fail([string]$Message) {
    [Console]::Error.WriteLine("FAIL: $Message")
    exit 1
}

function Invoke-SmokeRequest {
    param(
        [string]$Method,
        [string]$Path,
        [string]$JsonBody,
        [switch]$NoAuth
    )

    $headers = @{}
    if (-not $NoAuth -and $env:RAG_API_KEY) {
        $headers['Authorization'] = "Bearer $($env:RAG_API_KEY)"
    }

    $params = @{
        Uri        = "$BaseUrl$Path"
        Method     = $Method
        Headers    = $headers
        TimeoutSec = 60
    }
    if ($PSVersionTable.PSVersion.Major -lt 6) {
        $params['UseBasicParsing'] = $true
    }
    if ($PSBoundParameters.ContainsKey('JsonBody') -and $null -ne $JsonBody) {
        $params['Body'] = [System.Text.Encoding]::UTF8.GetBytes($JsonBody)
        $params['ContentType'] = 'application/json; charset=utf-8'
    }

    $status = 0
    $body = ''
    try {
        $resp = Invoke-WebRequest @params
        $status = [int]$resp.StatusCode
        if ($null -ne $resp.Content) {
            $body = [string]$resp.Content
        }
    } catch {
        $ex = $_.Exception
        if ($null -ne $ex.Response) {
            $status = [int]$ex.Response.StatusCode
            if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
                $body = [string]$_.ErrorDetails.Message
            } elseif ($ex.Response -is [System.Net.HttpWebResponse]) {
                $stream = $ex.Response.GetResponseStream()
                if ($null -ne $stream) {
                    $reader = New-Object System.IO.StreamReader($stream)
                    try {
                        $body = $reader.ReadToEnd()
                    } finally {
                        $reader.Close()
                    }
                }
            }
        } else {
            $status = 0
            $body = ''
        }
    }

    [pscustomobject]@{ Status = $status; Body = $body }
}

function Assert-Json {
    param(
        [string]$Body,
        [scriptblock]$Check,
        [string]$Message,
        [string]$Expected = ''
    )
    try {
        $data = if ([string]::IsNullOrWhiteSpace($Body)) { $null } else { $Body | ConvertFrom-Json }
    } catch {
        Fail "$Message (invalid JSON response)"
    }
    $ok = $false
    try {
        $ok = [bool](& $Check $data $Expected)
    } catch {
        $ok = $false
    }
    if (-not $ok) {
        Fail $Message
    }
}

Write-Host "Smoke test against $BaseUrl"

$health = $null
for ($attempt = 1; $attempt -le 30; $attempt++) {
    $r = Invoke-SmokeRequest -Method GET -Path '/healthz' -NoAuth
    if ($r.Status -eq 200) {
        $health = $r
        break
    }
    Start-Sleep -Seconds 2
}
if ($null -eq $health) {
    $lastStatus = if ($r) { $r.Status } else { 0 }
    Fail "gateway not ready at $BaseUrl/healthz (last status: $lastStatus)"
}
Assert-Json -Body $health.Body -Message '/healthz did not return status ok' -Check {
    param($d, $e)
    $d.status -eq 'ok'
}
Write-Ok '/healthz'

$v1Health = Invoke-SmokeRequest -Method GET -Path '/v1/health' -NoAuth
if ($v1Health.Status -ne 200) {
    Fail "GET /v1/health expected 200, got $($v1Health.Status)"
}
Assert-Json -Body $v1Health.Body -Message 'GET /v1/health response invalid' -Check {
    param($d, $e)
    $d.status -eq 'ok' -and $null -ne $d.documents -and $null -ne $d.chunks
}
Write-Ok '/v1/health'

$docId = 'smoke-{0}-{1}' -f [DateTimeOffset]::UtcNow.ToUnixTimeSeconds(), $PID
$ingestBody = (@{
        text     = 'Warranty policy: the warranty period is 12 months for all products.'
        filename = 'smoke.md'
        doc_id   = $docId
    } | ConvertTo-Json -Compress)
$ingest = Invoke-SmokeRequest -Method POST -Path '/v1/ingest' -JsonBody $ingestBody
if ($ingest.Status -ne 201 -and $ingest.Status -ne 200) {
    Fail "POST /v1/ingest expected 200/201, got $($ingest.Status)"
}
Assert-Json -Body $ingest.Body -Message 'POST /v1/ingest response invalid' -Expected $docId -Check {
    param($d, $e)
    $d.doc_id -eq $e -and $d.status -eq 'ready' -and [int]$d.chunks -ge 1
}
Write-Ok "POST /v1/ingest ($($ingest.Status), doc_id=$docId)"

$queryBody = (@{
        question = 'What is the warranty period?'
        top_k    = 5
        mode     = 'hybrid'
    } | ConvertTo-Json -Compress)
$query = Invoke-SmokeRequest -Method POST -Path '/v1/query' -JsonBody $queryBody
if ($query.Status -ne 200) {
    Fail "POST /v1/query expected 200, got $($query.Status)"
}
Assert-Json -Body $query.Body -Message 'POST /v1/query response missing answer/sources for ingested document' -Expected $docId -Check {
    param($d, $e)
    if (-not ($d.answer -is [string]) -or [string]::IsNullOrWhiteSpace($d.answer)) { return $false }
    $sources = @($d.sources)
    if ($sources.Count -lt 1) { return $false }
    return [bool]($sources | Where-Object { $_.doc_id -eq $e })
}
Write-Ok 'POST /v1/query'

$doc = Invoke-SmokeRequest -Method GET -Path "/v1/documents/$docId"
if ($doc.Status -ne 200) {
    Fail "GET /v1/documents/$docId expected 200, got $($doc.Status)"
}
Assert-Json -Body $doc.Body -Message 'GET /v1/documents/{doc_id} response invalid' -Expected $docId -Check {
    param($d, $e)
    $d.doc_id -eq $e -and $d.status -eq 'ready'
}
Write-Ok 'GET /v1/documents/{doc_id}'

$deleted = Invoke-SmokeRequest -Method DELETE -Path "/v1/documents/$docId"
if ($deleted.Status -ne 204) {
    Fail "DELETE /v1/documents/$docId expected 204, got $($deleted.Status)"
}
Write-Ok 'DELETE /v1/documents/{doc_id}'

$afterDelete = Invoke-SmokeRequest -Method GET -Path "/v1/documents/$docId"
if ($afterDelete.Status -ne 404) {
    Fail "GET deleted document expected 404, got $($afterDelete.Status)"
}
Write-Ok 'deleted document returns 404'

Write-Host 'Smoke test passed.'
exit 0
