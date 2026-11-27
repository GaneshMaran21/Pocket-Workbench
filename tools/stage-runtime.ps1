param([ValidateSet('x86_64','aarch64')][string]$Architecture)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$probe = Join-Path $projectRoot ".tools/runtime-probe/$Architecture"
$abi = if ($Architecture -eq 'aarch64') { 'arm64-v8a' } else { 'x86_64' }
$native = Join-Path $projectRoot "app/src/main/jniLibs/$abi"
$assets = Join-Path $projectRoot 'app/src/main/assets/runtime'
New-Item -ItemType Directory -Force $native,$assets | Out-Null
$mapping = @{
    'codex/data/data/com.termux/files/usr/bin/codex' = 'libcodex.so'
    'codex/data/data/com.termux/files/usr/bin/codex-code-mode-host' = 'libcode-mode-host.so'
    'libc++/data/data/com.termux/files/usr/lib/libc++_shared.so' = 'libc++_shared.so'
    'openssl/data/data/com.termux/files/usr/lib/libssl.so.3' = 'libssl.so'
    'openssl/data/data/com.termux/files/usr/lib/libcrypto.so.3' = 'libcrypto.so'
    'zlib/data/data/com.termux/files/usr/lib/libz.so.1.4' = 'libz.so'
}
foreach ($relative in $mapping.Keys) {
    $source = Join-Path $probe $relative
    if (-not (Test-Path -LiteralPath $source)) { throw "Missing verified payload: $source" }
    Copy-Item -LiteralPath $source -Destination (Join-Path $native $mapping[$relative])
}
& node (Join-Path $PSScriptRoot 'relocate-helper.mjs') (Join-Path $native 'libcodex.so')
if ($LASTEXITCODE -ne 0) { throw 'Android helper relocation failed' }
Copy-Item -LiteralPath (Join-Path $probe 'ca-certificates/data/data/com.termux/files/usr/etc/tls/cert.pem') -Destination (Join-Path $assets 'cert.pem')
Copy-Item -LiteralPath (Join-Path $probe 'provenance.json') -Destination (Join-Path $assets "provenance-$abi.json")
$licenses = Join-Path $projectRoot 'app/src/main/assets/licenses'
New-Item -ItemType Directory -Force $licenses | Out-Null
foreach ($package in @('codex','libc++','openssl','zlib','ca-certificates')) {
    # Common-license symlinks are supplied as checked-in text under assets/licenses.
    if ($package -in @('libc++','openssl','ca-certificates')) { continue }
    $packageDir = Join-Path $probe $package
    $payload = Get-ChildItem $packageDir -Filter 'data.tar.*' | Select-Object -First 1
    $entries = & tar.exe -tf $payload.FullName
    $notices = $entries | Where-Object { $_ -match '/share/doc/[^/]+/(LICENSE|NOTICE|copyright|license.md)$' }
    foreach ($entry in $notices) {
        $licenseText = & tar.exe -xOf $payload.FullName $entry
        if ($LASTEXITCODE -ne 0) { throw "Could not read license for $package" }
        if ($licenseText) {
            $licenseText | Set-Content -Encoding utf8 (Join-Path $licenses "$package-$([IO.Path]::GetFileName($entry)).txt")
        }
    }
}
Write-Output "Staged Android native runtime for $abi"
