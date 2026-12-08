# Drafts synthetic test data or documentation from a topic you type, using NVIDIA's trial API.
# Local use only: NVIDIA logs prompts and outputs and may train on them, so type nothing real or private.
# Reads no files. Writes to llm-output/, which Git and Docker ignore; do not commit the generated text.
# Needs NVIDIA_API_KEY and LLM_MODEL in the environment.
#
#   powershell -ExecutionPolicy Bypass -File scripts\nemotron-helper.ps1 -Kind TestData -Topic "booking requests"
param(
    [string]$Topic,
    [ValidateSet('TestData', 'Doc')]
    [string]$Kind = 'TestData'
)
$ErrorActionPreference = 'Stop'

function Stop-Helper([string]$Reason) {
    [Console]::Error.WriteLine($Reason)
    exit 1
}

if ($env:CI -or $env:GITHUB_ACTIONS) { Stop-Helper 'This helper does not run in CI.' }
if (-not $Topic -or $Topic.Length -gt 500) { Stop-Helper 'Give -Topic, at most 500 characters.' }
if (-not $env:NVIDIA_API_KEY -or -not $env:LLM_MODEL) { Stop-Helper 'Set NVIDIA_API_KEY and LLM_MODEL.' }

$task = @{
    TestData = 'Write synthetic test data about the topic.'
    Doc      = 'Draft short documentation about the topic.'
}[$Kind]
$body = @{
    model                = $env:LLM_MODEL
    messages             = @(
        @{ role = 'system'; content = "$task Invent everything: never include real people or personal data." }
        @{ role = 'user'; content = $Topic }
    )
    max_tokens           = 800
    stream               = $false
    chat_template_kwargs = @{ enable_thinking = $false }
} | ConvertTo-Json -Depth 5

try {
    # Windows PowerShell may not offer TLS 1.2 on its own.
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor
        [Net.SecurityProtocolType]::Tls12
    $response = Invoke-WebRequest -Uri 'https://integrate.api.nvidia.com/v1/chat/completions' -Method Post `
        -Headers @{ Authorization = "Bearer $env:NVIDIA_API_KEY" } -ContentType 'application/json' `
        -Body ([Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 60 -MaximumRedirection 0 -UseBasicParsing
    # Decoded here: Windows PowerShell would not read the answer as UTF-8.
    $json = [Text.Encoding]::UTF8.GetString($response.RawContentStream.ToArray())
    $content = (ConvertFrom-Json $json).choices[0].message.content
} catch {
    # The error text can quote the response or the key, so it is not shown.
    Stop-Helper 'The request failed.'
}
if (-not $content) { Stop-Helper 'The model returned no text.' }

$folder = Join-Path (Split-Path $PSScriptRoot -Parent) 'llm-output'
New-Item -ItemType Directory -Force $folder | Out-Null
$file = Join-Path $folder ('{0}-{1:yyyyMMdd-HHmmss}.md' -f $Kind.ToLowerInvariant(), (Get-Date))
[IO.File]::WriteAllText($file, $content)
Write-Host "Wrote $file"
