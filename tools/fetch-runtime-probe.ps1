param([ValidateSet('x86_64','aarch64')][string]$Architecture = 'x86_64')
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$probeRoot = Join-Path $projectRoot ".tools/runtime-probe/$Architecture"
New-Item -ItemType Directory -Force $probeRoot | Out-Null
$lockFile = Join-Path $projectRoot "runtime/runtime-lock-$Architecture.json"
if (-not (Test-Path -LiteralPath $lockFile)) { throw 'Pinned runtime lockfile is missing' }
$locked = Get-Content $lockFile -Raw | ConvertFrom-Json
$manifest = @()
foreach ($packageName in @('codex','libc++','openssl','zlib','ca-certificates')) {
    $entry = $locked | Where-Object package -eq $packageName | Select-Object -First 1
    if (-not $entry) { throw "Package missing: $packageName" }
    $expected = $entry.sha256
    $version = $entry.version
    $url = $entry.url
    if (-not $url.StartsWith('https://packages.termux.dev/apt/termux-main/')) { throw 'Unexpected package host' }
    $directory = Join-Path $probeRoot $packageName
    New-Item -ItemType Directory -Force $directory | Out-Null
    $archive = Join-Path $directory 'package.deb'
    & curl.exe -L --fail --silent --show-error $url -o $archive
    if ($LASTEXITCODE -ne 0) { throw "Download failed: $packageName" }
    if ((Get-FileHash $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected) { throw "Checksum mismatch: $packageName" }
    & tar.exe -xf $archive -C $directory
    if ($LASTEXITCODE -ne 0) { throw "Archive extraction failed: $packageName" }
    $payload = Get-ChildItem $directory -Filter 'data.tar.*' | Select-Object -First 1
    $entries = & tar.exe -tf $payload.FullName
    # Extract only regular binary/library/certificate payloads. Package scripts are never run.
    $wanted = $entries | Where-Object { $_ -match '/(bin/codex[^/]*|lib/[^/]+\.so[^/]*|etc/tls/cert.pem)$' }
    foreach ($path in $wanted) {
        & tar.exe -xf $payload.FullName -C $directory $path 2>$null
    }
    $manifest += [pscustomobject]@{package=$packageName;version=$version;url=$url;sha256=$expected}
    Write-Output "Verified $packageName $version ($Architecture)"
}
$manifest | ConvertTo-Json | Set-Content (Join-Path $probeRoot 'provenance.json')
