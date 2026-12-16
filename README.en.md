<h1 align="center">
  <img src="docs/assets/letoy-social.png" width="760" alt="letoy · Turn your phone into a real workstation.">
</h1>

<p align="center"><strong>English</strong> · <a href="README.md">中文</a></p>

**letoy** is an open-source Android app that runs **Claude Code**, **Codex CLI**, **DeepSeek dsh**, and **Antigravity CLI (`agy`)** as resident workers on your phone. It provides a full Linux userspace (`proot` + Ubuntu 24.04 + Node.js) inside the app’s private sandbox. No Termux, computer, or cloud relay is required.

## Features

- **Self-contained Linux environment on Android**: bundles a standalone `proot` engine (zero dependency on the Termux app or paths) and downloads an Ubuntu 24.04 + Node.js + OpenSSH + Git/ADB runtime base on first launch.
- **Multi-Worker & on-demand Worker Packs**: supports **Claude Code** (`claude`), **Codex CLI** (`codex`), **DeepSeek dsh** (`dsh`), and **Antigravity CLI** (`agy`). Third-party AI CLIs are **not** redistributed in the APK or default runtime; npm checks package integrity for Claude, Codex and dsh using the registry or a configured mirror. The app checks SHA-512 for the agy archive.
- **Native chat UI**: streaming replies, thinking & tool-call step timelines, multi-image and file attachments, project workspaces, multi-session drawer, and a 4-layer configuration model (`Worker → Provider → Model → Effort`). Replies continue in the background or with the screen locked and send a notification on completion.
- **Flexible AI authentication**: sign in with your account directly inside the app (Claude, ChatGPT, Google, etc.), or configure any Anthropic-compatible or OpenAI-compatible Provider with an API key and automatic model catalog fetching.
- **Built-in terminal & `letoy` CLI / TUI**: custom single-Canvas terminal emulator with selection/copy/paste and extra keys (`apt`, `git`, `npm`, …), plus an interactive `letoy` CLI/TUI sharing the same SQLite database and socket in real time.
- **Traceless PC ADB attach & optional loopback SSH**: with ADB connected, a single `adb shell` command drops you into the phone's Ubuntu shell or `letoy` CLI using scripts served on the fly by the app — **writing zero files on the host computer** (see [tools/attach/README.md](tools/attach/README.md)). Optional `sshd` listens strictly on `127.0.0.1:8023` with public-key authentication only.
- **Phone Control (opt-in)**: when explicitly enabled via Android Accessibility Service, exposes local MCP tools allowing agents to inspect the screen and perform UI actions, with a live status bar, automatic password-field redaction & manual handoff, and confirmation dialogs for risky actions (see [docs/phone-ctrl.md](docs/phone-ctrl.md)).
- **Edge Panel & Floating Chat (opt-in)**: quick screen-edge handle for a floating chat overlay, plus Android share-sheet actions ("Ask letoy" and "Save to letoy"); see [docs/edge-float.md](docs/edge-float.md).
- **Capabilities, Quota & Self-Hosting**: manage MCP servers, Skills, Shared Memory, and custom Modules ([docs/capabilities-memory.md](docs/capabilities-memory.md), [docs/modules.md](docs/modules.md)); track Provider quotas ([docs/provider-quota.md](docs/provider-quota.md)); local backup/restore; optional wireless ADB self-heal; and experimental on-device builds requiring a debug install and a compatible ARM64 aapt2 ([docs/selfhost-design.md](docs/selfhost-design.md)).
- **Always-on runtime, OTA updates & bilingual UI**: `specialUse` foreground service for long-running tasks, online runtime updates that preserve user data, one-tap redacted diagnostics, offline open-source licenses viewer, and instant English / Chinese UI switching.

## Requirements

| Item | Requirement |
|---|---|
| Android | Android 8.0 (API 26) or later |
| CPU | **arm64-v8a** only (no 32-bit ARM or x86) |
| Storage | At least **3 GB** free for initial setup (extraction + A/B runtime update headroom); **10 GB+** recommended for ongoing use |
| Memory | **8 GB RAM** recommended; smaller devices work, though the OS may reclaim long background tasks more aggressively |
| Network | Required for initial runtime download, on-demand Worker installs, and talking to AI services (GitHub, upstream registries and configured mirrors) |

## Install & First Launch

1. **Download the APK** from [Releases](https://github.com/letoy-dev/letoy/releases) (`letoy-<version>.apk`) and install it (enable "Install unknown apps" when prompted).
2. **Complete the setup wizard**:
   - **Welcome**: reviews runtime size and storage requirements.
   - **Battery optimization**: allowing "Unrestricted" battery usage is recommended so vendor ROMs (Samsung, Xiaomi, OPPO, vivo, etc.) do not throttle background downloads or interrupt long agent turns.
   - **Download & install runtime**: downloads the runtime base from [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime/releases), verifies SHA-256, and extracts it (supports HTTP Range resume and custom self-hosted sources).
   - **Install Workers on demand**: choose which AI CLIs to install (`claude`, `codex`, `dsh`, `agy`); downloads use the registry, an enabled mirror or an upstream archive, or skip to use the Linux terminal standalone.
   - **Connect AI**: sign in via account OAuth inside the app or add a custom Provider (Base URL + API key).
3. **Notifications**: granting notification permission is recommended for the resident foreground service and background completion alerts.

## Privacy, Permissions & Security

letoy is designed to be local-first with a minimal trust surface:

- **Zero telemetry**: collects no usage data and includes no analytics, ad, or crash-reporting SDKs.
- **Credentials stay on device**: API keys, login tokens, and chat history live strictly in private app storage. Android cloud backup is disabled (`allowBackup=false`).
- **Network access** includes runtime downloads, Worker registries, mirror probes, sign-in endpoints, AI providers and quota services. Rendering remote images contacts the image host. CLI tools and MCP servers can make their own requests.
- **Agent permissions** default to `full`. Workers can execute commands, install software and modify files. Some directories are shared between Workers. Use trusted projects and providers, consider read-only mode and keep backups.
- **Local IPC isolation**: App ↔ `workerd` traffic uses private-directory Unix Domain Sockets; the Phone Control abstract socket (`@<package>.phone`) enforces same-UID peer credentials; SSH is disabled by default and binds strictly to `127.0.0.1:8023` with public-key auth only.

### Sensitive Permissions Disclosure

All elevated capabilities are opt-in or off by default and can be revoked in Android Settings at any time:

| Permission / Component | Purpose | Default State & Safeguards |
|---|---|---|
| `BIND_ACCESSIBILITY_SERVICE` | Powers opt-in Phone Control and the Edge Panel overlay | Disabled by default; requires explicit user enablement in Android Accessibility Settings. Password fields are redacted and handed back to the user; risky actions require explicit confirmation |
| `WRITE_SECURE_SETTINGS` | Optional local wireless ADB self-heal toggle | Signature/privileged permission not granted on install; only active if the user manually runs `adb shell pm grant` |
| `FOREGROUND_SERVICE_SPECIAL_USE` | Keeps `proot` / `workerd` alive during long-running agent turns | Displays a persistent notification while active and can be stopped anytime in Settings |
| `RECEIVE_BOOT_COMPLETED` | Optional "Start runtime on boot" toggle | Controlled in Settings; inactive when disabled |
| `<queries>` (Launcher / HTTP(S) intents) | Allows Phone Control's app-open tool to resolve launchable apps or URLs | Used only when the user enables Phone Control and invokes it; installed app lists are never uploaded |
| `RemoteProvider` (exported `ContentProvider`) | Serves the traceless PC attach script and PTY channel over `adb shell` | Protected by `android.permission.DUMP`; inaccessible to third-party apps and callable only via `adb shell` |

To report a security vulnerability, please **do not** open a public issue. Follow [SECURITY.md](SECURITY.md) to submit a private report via GitHub Private Vulnerability Reporting.

## Building from Source

Prerequisites: **JDK 21+**, **Android SDK** (`compileSdk 37.2`, `buildToolsVersion 36.0.0`), and **Node.js 24** (for `workerd` unit tests).

```bash
git clone https://github.com/letoy-dev/letoy.git && cd letoy

# Point Gradle at your Android SDK (either option; local.properties is git-ignored)
export ANDROID_HOME="$HOME/Android/Sdk"
# Or: echo "sdk.dir=$HOME/Android/Sdk" > local.properties

# Build debug APK & run unit tests
./gradlew :app:assembleDebug :app:testDebugUnitTest
# Output: app/build/outputs/apk/debug/app-debug.apk

# Run workerd unit tests (no phone required, zero npm dependencies)
cd workerd && node --test tests/*.test.cjs
```

The APK includes the Android client, `workerd`, native components, license texts and a source snapshot; the Linux runtime base is distributed separately via [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime).

- Architecture overview: [docs/architecture.md](docs/architecture.md)
- Building & verifying runtime bundles (Chinese): [docs/release-runtime.md](docs/release-runtime.md)
- Contributing guide (Chinese): [CONTRIBUTING.md](CONTRIBUTING.md)

## Repository Layout

| Directory | Contents |
|---|---|
| `app/` | Android app (Kotlin / Jetpack Compose): feature UI packages, foreground runtime service, Accessibility/Edge integration, runtime installer & Worker Packs |
| `workerd/` | Resident supervisor inside the Linux rootfs (Node.js, zero npm deps): SQLite sessions/providers, multi-Worker adapters, PTY gateway, `letoy` CLI/TUI |
| `runtime/` | Scripts for building the runtime base (Ubuntu rootfs, Node.js, offline `.deb` closure, `workers.example.json` manifest template) |
| `tools/` | PC ADB attach test harness, self-hosting seed scripts, icon generator |
| `docs/` | Architecture overview, feature design docs, and third-party license notices |

## License & Third-Party Notices

This project is licensed under the **Apache License 2.0** — see [LICENSE](LICENSE) and [NOTICE](NOTICE) (`Copyright 2026 letoy-dev`).

letoy bundles and distributes several third-party open-source components under their own licenses, including `proot` (GPL-2.0-or-later), `talloc` (LGPL-3.0-or-later), `libandroid-shmem` (BSD-3-Clause), JetBrains Mono (SIL OFL 1.1), Lucide Icons (ISC), as well as Ubuntu 24.04 packages and Node.js (MIT) inside the runtime bundle. See [docs/licenses/THIRD-PARTY-NOTICES.md](docs/licenses/THIRD-PARTY-NOTICES.md) for the complete inventory, exact upstream revisions, and GPL/LGPL corresponding source instructions. The same license texts are also bundled offline in the app at **Settings → About → Open-source licenses**.

**Trademark & Non-Affiliation Notice**: letoy is an independent open-source project and is not affiliated with, endorsed by, or sponsored by Anthropic, OpenAI, DeepSeek, Google, Canonical, or Termux. Use of third-party AI CLIs and services is subject to their respective terms.
