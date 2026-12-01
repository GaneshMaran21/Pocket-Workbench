#!/usr/bin/env python3
"""Restore the pinned ARM64 Android runtime for Apple Silicon emulators and phones."""
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / 'runtime/runtime-lock-aarch64.json'
NATIVE = ROOT / 'app/src/main/jniLibs/arm64-v8a'
ASSETS = ROOT / 'app/src/main/assets/runtime'
PREFIX = 'data/data/com.termux/files/usr/'
PAYLOADS = {
    'codex': {'bin/codex': 'libcodex.so', 'bin/codex-code-mode-host': 'libcode-mode-host.so'},
    'libc++': {'lib/libc++_shared.so': 'libc++_shared.so'},
    'openssl': {'lib/libssl.so.3': 'libssl.so', 'lib/libcrypto.so.3': 'libcrypto.so'},
    'zlib': {'lib/libz.so.1.4': 'libz.so'},
    'ca-certificates': {'etc/tls/cert.pem': 'cert.pem'},
}


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def main():
    entries = json.loads(LOCK.read_text())
    with tempfile.TemporaryDirectory(prefix='pocket-runtime-') as temporary:
        staging = Path(temporary)
        for entry in entries:
            package = entry['package']
            url = entry['url']
            if not url.startswith('https://packages.termux.dev/apt/termux-main/'):
                raise ValueError(f'Unexpected package URL: {url}')
            archive = staging / 'package.deb'
            run('curl', '--fail', '--location', '--silent', '--show-error', url, '-o', str(archive))
            with archive.open('rb') as source:
                digest = hashlib.file_digest(source, 'sha256').hexdigest()
            if digest != entry['sha256']:
                raise ValueError(f'Checksum mismatch: {package}')
            # macOS ar prints trailing slashes for Debian archive members and
            # may then fail to extract them. BSD tar handles the ar format.
            members = run('tar', '-tf', str(archive), capture_output=True, text=True).stdout.splitlines()
            data_member = next(name for name in members if name.startswith('data.tar.'))
            payload = staging / data_member
            with payload.open('wb') as output:
                run('tar', '-xOf', str(archive), data_member, stdout=output)
            paths = run('tar', '-tf', str(payload), capture_output=True, text=True).stdout.splitlines()
            for source, destination in PAYLOADS[package].items():
                member = next(path for path in paths if path.removeprefix('./') == PREFIX + source)
                with (staging / destination).open('wb') as output:
                    run('tar', '-xOf', str(payload), member, stdout=output)
            print(f'Verified {package} {entry["version"]}', flush=True)
        run('node', str(ROOT / 'tools/relocate-helper.mjs'), str(staging / 'libcodex.so'))
        NATIVE.mkdir(parents=True, exist_ok=True)
        for mapping in PAYLOADS.values():
            for destination in mapping.values():
                target = (ASSETS if destination == 'cert.pem' else NATIVE) / destination
                target.write_bytes((staging / destination).read_bytes())
        print(f'ARM64 runtime staged in {NATIVE}')


if __name__ == '__main__':
    main()
