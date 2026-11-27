# Android preview verification — 27 November 2026

Artifact: `Pocket-Workbench-0.1-arm64.apk` (125,739,584 bytes).

SHA-256: `64988fb0074b434a3318a1d0c0df1ae8c741abae0511442d8ec95278df780adb`.

## Passed

- Optimized ARM64 and x86-64 APK builds.
- Android APK v2 signature verification. Development/debug signing key; not a production release key.
- Seven JVM unit tests covering conversation persistence, Unicode/code round trips, invalid saved state, and code blocks during streaming.
- Four Android 15 emulator tests: runtime start/stop/restart and harmless command execution inside the application sandbox; Light/Dark appearance switching and persistence across Activity recreation; local file creation/reading; retaining a draft when sending cannot proceed.
- Android lint: zero errors, twelve warnings (including dependency updates and API/style suggestions).
- Optimized x86-64 APK installation and cold launch in the emulator.
- Visual inspection of Light and Dark screens, including fixing the dark status-bar background after Activity recreation.
- All ARM64 native ELF load segments have 16 KB alignment; the Codex executable targets Android's linker64.

## Not yet verified

- Installation and performance on the user's Samsung F70e 5G.
- ChatGPT device-code authentication with a real account, token refresh, and model-backed coding tasks.
- Full command/file approval flows during real AI work.
- Long-running background work, battery impact, memory pressure, and recovery from Android killing the process.
- Desktop conversation sync (not implemented).
- Full desktop toolchains, Code Mode, plugins, or desktop-equivalent sandbox behavior.

The native command test uses the app's private workspace and requests `workspaceWrite`; it does not prove that every desktop sandbox restriction is enforced identically on Android. No user credentials were used or copied during testing.

## Try on the phone

1. Transfer the ARM64 APK to the phone and open it to install the development preview.
2. Open **Settings → Appearance** and select **Light**, **Dark**, or **System**.
3. Under **On-device engine**, choose **Start runtime**.
4. Choose **Continue with ChatGPT**, copy the displayed device code, and complete the official browser sign-in.
5. Return to Chat and try a small task in the app's workspace.

Internet is required for OpenAI model responses. A Windows host or Termux installation is not required. This preview uses Android's system shell; Git, Node, Python, and other desktop toolchains are not bundled.
