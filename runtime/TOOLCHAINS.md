# On-device development tools

The optional tool bundle makes Android-native Git, Python, Node.js LTS, npm and pip available to the same local Codex app-server that operates on the selected project. The bundle is prepared at APK build time. No package installation scripts are run, and no remote development server or Termux application is required.

## Build preparation on macOS

Install the Android NDK (Side by side) from Android Studio's SDK Manager, under SDK Tools. Install GnuPG if it is not already available:

```bash
brew install gnupg
ls "$HOME/Library/Android/sdk/ndk"
```

Run the staging script from the repository root with the installed NDK directory:

```bash
python3 tools/stage-toolchains.py --ndk "$HOME/Library/Android/sdk/ndk/NDK_VERSION"
```

Replace `NDK_VERSION` with the installed directory name. The default architecture is ARM64, which matches Apple Silicon Android emulators and common Android phones. For a separate x86-64 build, add `--architecture x86_64`.

To add optional tools to a subsequent build, specify package names from the signed index:

```bash
python3 tools/stage-toolchains.py --list-packages
python3 tools/stage-toolchains.py --ndk "$HOME/Library/Android/sdk/ndk/NDK_VERSION" --refresh-lock --packages ripgrep jq sqlite make
```

Previously requested package roots are retained on a lock refresh. The packager exposes compatible native bin entries from the resolved packages and records package ownership. Some packages require additional relocation work and can fail verification; catalog membership or a saved request is not a claim of compatibility.

The first run imports the official Termux repository signing keys from its upstream source repository, verifies the signed package index, resolves version constraints, and writes `runtime/toolchain-lock-aarch64.json` (or the corresponding x86-64 lock). Subsequent runs use the locked package versions and SHA-256 hashes. Use `--refresh-lock` to deliberately resolve a new signed snapshot. A locally trusted repository keyring can be supplied with `--keyring`.

The script validates the package checksums, ELF architecture, executable interpreter and shared-library dependency names. It builds an Android PIE launcher with the NDK and stages native files in the ABI-specific APK native-library directory. Support files and license notices are bundled as assets. The generated bundle is intentionally excluded from Git.

Build the APK normally after staging the core Codex runtime and optional toolchain:

```bash
bash gradlew assembleDebug
```

## Runtime

The app extracts verified support data to an app-private, versioned folder and creates aliases to the installed APK native files. The launcher dispatches the commands below. The Codex process keeps its existing native-library environment, while development commands receive their own library search path.

- `git`
- `python`, `python3`
- `node`
- `npm`, `npx`
- `pip`, `pip3`

Project package caches and Python user packages live under the project workspace’s `.pocket-tools/` directory so the workspace-write sandbox can allow installation. JavaScript project dependencies normally live in its workspace. The runtime uses the bundled CA certificates and does not import desktop credentials.

Settings → Development tools → **Manage project tools** shows a searchable package catalog, recommendations from the project's top-level manifests, independent project selections, package requests, and real version results. Supported npm and pip packages can be installed from the manager, including dependencies from `package.json` or `requirements.txt`. npm lifecycle scripts are disabled and pip requests binary wheels. Enable or disable a packaged native tool for the selected project; the app reconnects an idle engine so its PATH reflects the selection. A native package request is saved until a compatible APK is built with it. Native APK code cannot be downloaded into writable app storage and executed as a general package manager. Start the engine and select **Check tools** to run the probes through the real local app-server. The full device suite includes a Git initialization, Python file write, Node file read, Git staging and version probes.

## Compatibility to validate

This is an experimental build-time integration. Repository packages can embed paths specific to the Termux installation even after the interpreter and libraries are relocated. The loader, interpreter startup, Git local and HTTPS workflows, npm and pip behavior, and Android sandbox behavior must be verified on the target device. The staging process reports the minimum native ELF load alignment in its manifest; 16 KB page-size compatibility still needs device verification.

Android restricts native execution from writable app storage. Packages that provide native executables, native Python extensions, Node native addons, platform-specific post-install scripts or desktop binaries may require an Android-compatible packaged implementation. JavaScript CLI scripts may need to be invoked explicitly with `node path/to/cli.js`. Git hooks, external Git helpers, SSH authentication and a dedicated GitHub UI are separate validation or implementation tasks.

Open-source notices and package source-recipe references are included in Settings. Review the corresponding-source obligations for any redistributed GPL binaries before publishing an APK.
