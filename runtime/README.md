# Bundled Android runtime

The lockfiles pin the official Termux repository archives used by this development build. These are Android binaries distributed by Termux, not an installation of the Termux application. The app loads no npm packages and runs no package installation scripts.

Included: Codex 0.172.0, libc++, OpenSSL, zlib, and the CA certificate bundle. Native executables and libraries are placed in the APK's ABI-specific native-code directory; versioned shared-library aliases and runtime state are kept in app-private storage.

The initial runtime uses Android's `/system/bin/sh`, disables the separate Code Mode host, and retains the requested Codex workspace sandbox policy. Android app sandbox isolation is present; equivalent enforcement of every desktop Codex sandbox rule has not been established. An optional Git, Node.js, Python, npm and pip bundle can be prepared separately as described in [Development toolchains](TOOLCHAINS.md). Compilers and native-extension builds are not bundled.

Reproduce payload preparation from the repository root:

```powershell
./tools/fetch-runtime-probe.ps1 -Architecture aarch64
./tools/stage-runtime.ps1 -Architecture aarch64
./tools/fetch-runtime-probe.ps1 -Architecture x86_64
./tools/stage-runtime.ps1 -Architecture x86_64
```

All checksums are validated before extraction. The scripts refuse alternate package hosts and never read desktop account credentials. The version-only and JSON-RPC probe scripts use an isolated Android emulator directory and do not make model calls.

License texts are in `app/src/main/assets/licenses`. Common license texts were obtained from the official `termux-licenses_2.2_all.deb` archive with SHA-256 `a3265cd1cf7d04754f2fb683eaf5b21918263792fd714457127900c1d6d9bcd9`. Source and build recipes are available at:

- https://github.com/openai/codex/tree/rust-v0.172.0
- https://github.com/termux/termux-packages/tree/master/packages/codex
- https://github.com/llvm/llvm-project
- https://github.com/openssl/openssl
- https://github.com/madler/zlib
- https://curl.se/docs/caextract.html

This is a preview integration. Real account authentication, model-backed coding tasks, phone performance, and background recovery remain real-device release gates.
