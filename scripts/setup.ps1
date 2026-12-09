# Completes .env (adds missing keys, replaces change-me placeholders with random values, leaves every
# other value alone), starts the stack and adds demo users. Safe to run again on an existing install:
# the stack's one-shot migrate step upgrades the database before the app starts.
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')

function New-Secret {
    $bytes = New-Object byte[] 24
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    $random.GetBytes($bytes)
    $random.Dispose()
    [Convert]::ToBase64String($bytes).Replace('+', '-').Replace('/', '_')
}

function New-ClinicalKeyring {
    $bytes = New-Object byte[] 32
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    $random.GetBytes($bytes)
    $random.Dispose()
    '{"1":"' + [Convert]::ToBase64String($bytes) + '"}'
}

function Invoke-Compose {
    docker compose @args
    if ($LASTEXITCODE -ne 0) { throw "docker compose $($args[0]) failed" }
}

$envFile = Join-Path (Get-Location) '.env'
$exampleFile = Join-Path (Get-Location) '.env.example'
if (-not (Test-Path .env)) { Copy-Item .env.example .env }

$current = [IO.File]::ReadAllLines($envFile)
$missing = [IO.File]::ReadAllLines($exampleFile) | Where-Object {
    $_ -match '^(\w+)=' -and -not ($current -cmatch "^$($Matches[1])=")
}
$changed = $false
$lines = @($current) + @($missing) | Where-Object { $null -ne $_ } | ForEach-Object {
    if ($_ -match '^CLINICAL_KEK_KEYS_JSON=change-me\s*$') {
        $changed = $true
        "CLINICAL_KEK_KEYS_JSON=$(New-ClinicalKeyring)"
    } elseif ($_ -match '^(\w+)=change-me\s*$') {
        $changed = $true
        "$($Matches[1])=$(New-Secret)"
    } else { $_ }
}
if ($changed -or $missing) {
    # WriteAllLines writes UTF-8 without a byte order mark.
    [IO.File]::WriteAllLines($envFile, [string[]]$lines)
    Write-Host 'Completed .env: added missing keys and random secrets.'
}

try {
    Invoke-Compose up -d --build --wait
} catch {
    Write-Host 'The stack did not start. If the migrate step failed, see: docker compose logs migrate'
    throw
}
Invoke-Compose cp scripts/demo-users.sh keycloak:/tmp/demo-users.sh
Invoke-Compose exec -T keycloak bash /tmp/demo-users.sh
Write-Host 'Ready. Demo users: demo-patient, demo-doctor, demo-admin. Their passwords are in .env.'
Write-Host 'Dashboard: Grafana on this machine (GRAFANA_PORT, default 3000), user admin, GRAFANA_ADMIN_PASSWORD in .env.'
