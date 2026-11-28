# Pocket Workbench for Android

A native Kotlin / Jetpack Compose Android app designed for an on-phone coding agent. No remote desktop, Windows host, WebView, or Termux app is required by the UI.

## Current status

**Development preview.** The native UI, local workspace, and Android Codex runtime are packaged together. No Termux app or separate computer is needed at runtime. Account sign-in and real model-backed tasks still require validation with the user's account and Samsung device. There are no simulated AI replies or fake connected states.

Implemented:

- Native neutral interface inspired by ChatGPT, with Light, Dark, and System appearance options that persist between launches. Uses Android's native sans-serif typography, not a copied proprietary font.
- Chat, searchable and renamable local conversation history, workspace, and settings screens.
- A private app data root with a project catalog, global settings, and isolated project folders for chats, workspace files, assets, and Codex authentication/runtime state.
- Runtime-advertised model and reasoning-effort selectors; each project's choice is saved locally and applied to new turns only.
- First-launch migration of existing local conversations, workspace files, and Codex home into a default project; original files are retained as a safety copy.
- Prompt suggestions, draft retention when sending is unavailable, selectable messages, fenced code rendering, and copy controls.
- Local conversation persistence using atomic writes on an IO dispatcher.
- Local file creation and text preview, with filename validation and preview size limits.
- Local stdio JSON-RPC client for the Codex app-server protocol, request timeouts, error handling, streamed messages, and explicit command/file approval UI.
- Bundled Codex 0.172.0 for ARM64 phones and x86-64 emulators, sourced from the official Termux package repository with pinned SHA-256 checksums. The app does not depend on a Termux installation.
- Device-code sign-in through the local engine. The app does not collect a password or import desktop credentials.
- Foreground service scaffolding with an explicit stop notification. Android background survival has not been validated.

Not yet implemented or verified:

- End-to-end account login, model-backed command execution, and recovery from process death.
- Full development toolchains such as Git, Node, Python, and compilers. Android's system shell is available; this is not a desktop Linux environment.
- Code Mode helper integration. This initial runtime uses the supported configuration to disable Code Mode and its separate helper; classic agent tools remain the integration target.
- Sync of desktop or ChatGPT account history. Conversations in this app are local.
- Full IDE functionality, arbitrary folder import, recursive file browser, and diff review.
- Measured performance on the user's Samsung phone. No claim of zero lag is made.

## Build

Open this directory in Android Studio with JDK 17 and Android SDK 35, then build the `app` module. The pinned toolchain uses Gradle 8.13, AGP 8.9.1, Kotlin 2.1.20, and Compose BOM 2025.04.01.

Native payloads are intentionally excluded from Git. To restore them from the pinned official package URLs:

```powershell
./tools/fetch-runtime-probe.ps1 -Architecture aarch64
./tools/stage-runtime.ps1 -Architecture aarch64
./tools/fetch-runtime-probe.ps1 -Architecture x86_64
./tools/stage-runtime.ps1 -Architecture x86_64
```

The fetch script checks every archive against `runtime/runtime-lock-*.json`, extracts selected payloads, and never runs package installation scripts. Native executables stay in the APK's install directory. Private symlinks resolve versioned library names; the certificate bundle is stored in app-private storage. License notices are included in the APK and accessible in Settings.

For the workspace-local toolchain provisioned during development:

```powershell
./tools/build.ps1
```

This runs `assembleDebug`, `testDebugUnitTest`, and `lintDebug`. All downloaded development tools and dependency caches live in `.tools/` and are ignored by Git. They are not packaged into the APK.

```powershell
./tools/build.ps1 -Tasks @('connectedDebugAndroidTest')
```

Runs the UI smoke tests when an emulator or a USB-debugging device is connected. Android 9 / API 28 is the minimum; Android 15 / API 35 is the target.

Build the optimized phone APK with `./tools/build.ps1 -Tasks @('assembleRelease')`. The ARM64 output is `app/build/outputs/apk/release/app-arm64-v8a-release.apk`. This development build uses a debug signing key even when optimized; use a privately managed production key before publishing. The x86-64 build is for emulator testing.

## Runtime integration boundary

`runtime/RpcClient.kt` starts `libcodex.so` from Android's installed native library directory and communicates over stdio. It never connects to a remote task host. The ABI-specific native executable and dependencies are packaged under `app/src/main/jniLibs/<abi>/` with license notices and provenance records. The ARM64 ELF load segments use 16 KB alignment.

The launcher supplies a private Codex home, Android's system shell, TLS certificates, and the dependency search path. Code Mode is disabled because its helper discovery expects a different install layout. The app requests the upstream workspace sandbox and does not silently replace it with `danger-full-access`. Android's app sandbox is the outer boundary; desktop-equivalent command isolation has not been established.

## Private project storage

App data is kept under `filesDir/pocket-workbench/`. The project catalog and appearance settings live at the root; each project has a stable folder under `projects/<project-id>/` containing `conversations.json`, `workspace/`, `assets/`, and `codex-home/`. The Codex executable remains packaged in the APK's native library directory, while project-specific authentication and runtime state stay inside that project's folder. Shared runtime support files are stored under the app root.

The model picker queries the local app-server's `model/list` response after the runtime starts. It shows only non-hidden models and reasoning efforts advertised for the signed-in account; selections are sent as the app-server `turn/start` `model` and `effort` parameters. Per-project settings are saved in that project's `settings.json`. A selection affects new turns, not turns already in progress.

On upgrade, the first initialization copies the prior app-wide conversations, workspace, and Codex home into a default `My Project`. The source files are not deleted; the project catalog is committed only after the copy completes, so an interrupted migration can be retried without losing the originals. Project switching is disabled while the runtime or a task is active to prevent writes from crossing project boundaries.

The next release gate is a real-device test that completes supported device-code authentication, runs a model-backed task, reads/writes a test workspace, exercises approvals, and recovers gracefully from background termination. Emulator-only checks do not establish that these workflows are reliable on every phone.

## Performance choices

Agent I/O and filesystem work use `Dispatchers.IO`; Compose observes immutable `StateFlow` snapshots. Messages have stable lazy-list keys, conversation saves are debounced, responses over 12,000 visible characters collapse until expanded, and long code lines scroll horizontally. The UI never forces scrolling on each token. These are design measures, not device benchmark results.

## References

- [Codex app-server protocol](https://learn.chatgpt.com/docs/app-server)
- [Official Codex source](https://github.com/openai/codex)
- [Termux's Android build recipe](https://github.com/termux/termux-packages/blob/master/packages/codex/build.sh)
- [Android foreground service constraints](https://developer.android.com/develop/background-work/services/fgs)

Pocket Workbench is an independent development project, not an official OpenAI application.
