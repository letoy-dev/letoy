# letoy Architecture

letoy is an open-source Android application that turns an arm64 Android phone into a local AI agent workstation. It embeds a complete Linux userspace (`proot` + Ubuntu 24.04 rootfs + Node.js) inside the app's private sandbox and runs agent CLIs (**Claude Code**, **Codex**, **DeepSeek dsh**, **Antigravity CLI**) through a single persistent local supervisor (`workerd`). No Termux, PC, or cloud relay is required.

---

## 1. High-Level System Architecture

```
┌─────────────────────────────────────────────────────────────────────────┐
│                    Android App (Kotlin / Jetpack Compose)               │
│  · Feature UI: chat · terminal · floatchat · setup · worker · caps ·    │
│                quota · settings                                         │
│  · System Integration: edge (Edge Panel) · phone (Accessibility MCP)    │
│  · Persistent Service: runtime.RuntimeService (specialUse FGS)          │
│     └─ exec libproot.so ──► owns the guest process tree                 │
└──────────────────┬─────────────────────────────┬────────────────────────┘
                   │ Unix Domain Sockets         │ Abstract UDS (@<pkg>.phone,
                   │ (files/sockets -> /sockets) │ same-UID peerCredentials)
                   │ · workerd.sock (HTTP+NDJSON)│
                   │ · pty.sock (binary frames)  │
┌──────────────────┴─────────────────────────────┴────────────────────────┐
│               proot Ubuntu 24.04 Rootfs (arm64, user-space)             │
│  workerd (Node.js, zero npm dependencies — single persistent supervisor)│
│   · SQLite (/state) — single source of truth for sessions, messages,    │
│     providers, capabilities (MCP / skills / memory), and modules        │
│   · Unified API: /hello · /health · /sessions · /chat · /stop · /events │
│     /workers · /providers · /projects · /caps · /modules · /quota       │
│   · PTY Gateway (/sockets/pty.sock) for embedded terminal & ADB attach  │
│   · CLI / TUI client (`letoy`) sharing the exact same SQLite & socket   │
│   · Adapters: claude · codex · dsh · agy (spawned per turn, isolated)   │
└─────────────────────────────────────────────────────────────────────────┘
```

### Core Architectural Principles

| Decision | Rationale |
|---|---|
| **Single persistent `workerd` supervisor (Node.js, zero npm deps)** | Long-running agent turns survive UI destruction, screen-off, and Activity switches; CLI adapter quirks live in one testable Node layer (`node --test` with fake CLIs). |
| **Unix Domain Sockets (UDS) for App ↔ `workerd` IPC** | Same-UID process tree; filesystem/peer-credential permissions act as ACL with zero open network ports by default. |
| **SQLite in `workerd` as the single source of truth** | Native App UI, floating chat, embedded terminal `letoy` TUI, and PC ADB-attached CLI all read and write the same sessions, providers, and capabilities in real time. |
| **Four-layer configuration model (`Worker → Provider → Model → Effort`)** | Decouples agent CLI runtime (`claude`/`codex`/`dsh`/`agy`) from authentication/endpoint (`Provider` or native CLI login), model selection, and reasoning effort. |
| **Self-contained `proot` runtime without Termux** | `proot` (`libproot.so`, `libproot_loader.so`) and its runtime libraries (`libtalloc.so.2`, `libandroid-shmem.so`) are packaged directly in the APK with explicit `PROOT_LOADER` / `LD_LIBRARY_PATH` overrides. No Termux app or paths are needed. |
| **Decoupled Runtime Core + On-Demand Worker Packs** | First launch downloads the Linux base (`Ubuntu 24.04` + `Node.js` + `openssh` + `adb`/`git`) from `letoy-dev/letoy-runtime`. AI agent CLIs are downloaded on demand by the user directly from upstream registries/archives with checksum verification and terms prompts. |
| **Traceless PC ADB Attach + Opt-in Loopback SSH** | `runtime.attach.RemoteProvider` (protected by `android.permission.DUMP`) serves an on-device attach script and streams PTY pipes over `adb shell`, writing zero files on the host PC. Optional `sshd` binds strictly to `127.0.0.1:8023` with public-key auth only. |
| **Scoped Accessibility Phone Control & Edge Panel** | `phone.PhoneA11yService` powers both the edge panel and on-demand agent phone control. Control tools are injected only during turns explicitly sent in phone-control mode, with password-field redaction and confirmation gates for risky actions. |
| **On-Device Self-Hosting Toolchain** | Optional toolchain (`workerd/selfhost/`) + local wireless ADB (`runtime/adb/`) + bundled seed source (`assets/selfhost/letoy-src.tar`) enable building and installing APKs directly on the phone. |

---

## 2. Android App Package Architecture (`app/src/main/java/com/letoy/agent/android/`)

The Android app is organized into four clear layers: **Root Entry**, **Top-Level Feature Packages**, **System Integration Packages**, and **Core / Runtime / Shared UI Infrastructure**.

```
com.letoy.agent.android/
│
├── App Entry & Navigation (Root)
│   ├── LetoyApp.kt                 # Application lifecycle & global visibility flag
│   ├── LetoyActivity.kt            # Base Activity (in-app locale application)
│   ├── AppNav.kt                   # Central task-stack navigation helper
│   └── MainActivity.kt             # Launcher Activity (hosts primary ChatPage)
│
├── Feature Domains (Top-Level Packages)
│   ├── chat/                       # Main chat experience
│   │   ├── ChatPage.kt             # Primary screen layout, top bar & message list
│   │   ├── ChatEmptyAndTray.kt     # Empty states, auth gate banner, session module tray
│   │   ├── ChatState.kt            # Core reactive state, worker/provider/project config
│   │   ├── ChatModels.kt           # SessionRow, Step, ProjectRow, ChatMessage, TextThrottle
│   │   ├── ChatStreaming.kt        # Send, retry, NDJSON stream reader, offline recovery
│   │   ├── ChatSessions.kt         # Session CRUD, history loading, /events subscription
│   │   ├── ChatMedia.kt            # Image attach, camera capture, per-session drafts
│   │   ├── MessageViews.kt         # User/assistant bubbles, actions, time dividers
│   │   ├── MessageSteps.kt         # Thinking block & collapsible tool step timeline
│   │   ├── MessageMedia.kt         # Async image thumbnails & full-screen zoom viewer
│   │   ├── MarkdownView.kt         # Lightweight Markdown, code blocks & table grid
│   │   ├── InputBar.kt             # Composer, attachments, slash hints, quick selectors
│   │   ├── ImageAttach.kt          # Image downscaling & bitmap LRU cache
│   │   ├── SessionDrawer.kt        # Navigation drawer, session search & worker switch
│   │   ├── ModelSheet.kt           # Provider / Model / Effort bottom sheet
│   │   ├── ProjectSheet.kt         # Working directory (cwd) picker & creator
│   │   ├── ChatScrollPinning.kt    # Bottom-follow scroll behavior
│   │   └── ReverseBottomAnchor.kt  # Height-growth compensation while reading history
│   │
│   ├── terminal/                   # Embedded Linux terminal
│   │   ├── TerminalActivity.kt     # Terminal Activity & PTY session lifecycle
│   │   ├── TerminalPage.kt         # Terminal screen & extra-key toolbar
│   │   ├── TermCanvasView.kt       # Single-Canvas cell renderer, scroll & gestures
│   │   ├── TermCanvasSelection.kt  # Teardrop handles, magnifier, URL highlight & hit-test
│   │   ├── TermEditText.kt         # IME soft-keyboard input bridge
│   │   └── engine/                 # Terminal emulation & protocol engine
│   │       ├── AnsiTerm.kt         # Stateful ANSI/VT100 escape sequence parser
│   │       ├── TermText.kt         # Unicode display width, selection text & URL extractor
│   │       └── PtyClient.kt        # Binary-framed UDS client for /sockets/pty.sock
│   │
│   ├── floatchat/                  # Floating chat & system share receivers
│   │   ├── FloatChatActivity.kt    # Independent floating overlay chat window
│   │   ├── FloatChat.kt            # Floating chat UI (backed by ChatState.floating)
│   │   └── FileReceiverActivity.kt # System Share ("Save to letoy") -> /root/inbox
│   │
│   ├── setup/                      # First-launch onboarding & native CLI login
│   │   ├── SetupActivity.kt        # Onboarding wizard host
│   │   ├── SetupPage.kt            # Welcome, battery optimization, runtime download steps
│   │   ├── WorkerSetup.kt          # On-demand Worker Pack selector & installer UI
│   │   ├── LoginActivity.kt        # Native OAuth login flow host
│   │   └── LoginPage.kt            # Interactive login status & auth code paste UI
│   │
│   ├── worker/                     # Worker & Provider management
│   │   ├── WorkerDetailActivity.kt # Per-worker configuration Activity
│   │   ├── WorkerPage.kt           # Provider list, editor, permission mode & CLI login
│   │   └── WorkerRepo.kt           # Worker & Provider data models and UDS repository
│   │
│   ├── caps/                       # Agent capabilities & modules
│   │   ├── CapsActivity.kt         # MCP servers, Skills & shared Memory Activity
│   │   ├── CapsPage.kt             # Capabilities management UI
│   │   ├── ModuleActivity.kt       # Task Modules Activity
│   │   ├── ModulePage.kt           # Module list & editor UI
│   │   └── ModulesRepo.kt          # Module state repository
│   │
│   ├── quota/                      # Provider & subscription quota monitoring
│   │   ├── QuotaActivity.kt        # Quota overview Activity
│   │   ├── QuotaPage.kt            # Quota list UI
│   │   ├── QuotaUi.kt              # Quota cards, progress bars & alert banners
│   │   └── Quota.kt                # QuotaHub polling state & models
│   │
│   └── settings/                   # Settings, backup, licenses & developer options
│       ├── SettingsActivity.kt     # Settings Activity, actions & diagnostics redaction
│       ├── SettingsScreen.kt       # Categorized settings layout
│       ├── SettingsDialogs.kt      # Pairing, attach detail, diagnostics, update & export dialogs
│       ├── BackupActivity.kt       # .letoychat ZIP backup/import Activity & bounded I/O
│       ├── BackupScreen.kt         # Backup & restore UI
│       ├── LicensesActivity.kt     # Offline open-source licenses viewer (assets/licenses/)
│       ├── DevOptionsActivity.kt   # Custom runtime URL override & runtime inspection
│       └── PhoneSettings.kt        # Edge panel & phone control settings sections
│
├── System Integration
│   ├── edge/                       # Screen edge handle & quick-action panel
│   │   ├── EdgePanel.kt · EdgePanelContent.kt · EdgePanelController.kt
│   │   └── OverlayLifecycleOwner.kt · PanelItems.kt
│   └── phone/                      # Accessibility-based phone control & local MCP bridge
│       ├── PhoneA11yService.kt     # AccessibilityService (anchored at .phone.PhoneA11yService)
│       ├── PhoneControl.kt · PhoneDriver.kt · PhoneMcp.kt
│       └── PhoneOverlay.kt · PhoneSocket.kt
│
└── Underlying Infrastructure
    ├── runtime/                    # Linux container runtime & persistent daemons
    │   ├── RuntimeService.kt       # Foreground service (specialUse) owning proot lifecycle
    │   ├── RuntimeState.kt         # Process-wide runtime status & hello snapshot
    │   ├── ProotRuntime.kt         # proot process builder, bind mounts & env overrides
    │   ├── BootReceiver.kt         # Optional boot / package-replace auto-start receiver
    │   ├── daemon/                 # Persistent daemons & IPC
    │   │   ├── WorkerDaemon.kt     # workerd process lifecycle & crash-loop watchdog
    │   │   ├── WorkerdDeploy.kt    # Incremental workerd asset extraction by VERSION
    │   │   ├── SshDaemon.kt        # Optional loopback-only sshd (127.0.0.1:8023)
    │   │   └── UdsClient.kt        # HTTP/1.1 & NDJSON streaming client over LocalSocket
    │   ├── install/                # Runtime & Worker installation / OTA
    │   │   ├── RuntimeBootstrap.kt # Runtime bundle download, Range resume, SHA-256 & extract
    │   │   ├── RuntimeUpdate.kt    # Atomic rootfs OTA update with rollback
    │   │   └── WorkerPacks.kt      # On-demand Worker CLI installer (npm/official archive)
    │   ├── attach/                 # Traceless PC ADB attach bridge
    │   │   ├── RemoteProvider.kt   # DUMP-protected ContentProvider (/attach, /pty/*, ops)
    │   │   └── AdbPtyBridge.kt     # Bridges ContentProvider pipes to workerd pty.sock
    │   └── adb/                    # On-device wireless ADB pairing & self-healing
    │       ├── AdbCli.kt · AdbNotify.kt · AdbPairing.kt · AdbPrefs.kt
    │       └── AdbSelfHeal.kt · AdbServerDaemon.kt · AdbSetup.kt · WirelessDebug.kt
    │
    ├── core/                       # App-wide platform utilities & preferences
    │   ├── prefs/                  # AppLocale · ConnPrefs · OnboardPrefs · WorkerPrefs
    │   ├── notify/                 # ChatNotify · NotifPermission
    │   └── util/                   # InboxTransfer (SAF/Downloads) · SpeedMeter
    │
    └── ui/                         # Shared Compose design system (reused by all features)
        ├── theme/LetoyTheme.kt     # Material 3 palette, typography & surface roles
        ├── CommonUi.kt             # SettingsHeader, SettingsCard, FloatingIconButton, fadingEdges
        ├── SettingsParts.kt        # SettingsSection, SettingsRow, SwitchRow, ActionRow, InfoRow
        ├── UiKit.kt                # LetoyDialog, buttons, chips
        ├── LetoyField.kt           # Unified hairline input field
        ├── Icons.kt                # Inlined Lucide (ISC) & Material (Apache-2.0) vectors
        ├── Insets.kt               # Edge-to-edge IME & system bar insets helpers
        └── MarkdownUtil.kt         # Fenced code & GFM table cell splitting helpers
```

### Dependency Direction Rules

* **Features** (`chat`, `terminal`, `floatchat`, `setup`, `worker`, `caps`, `quota`, `settings`) depend downward on `ui`, `core`, and `runtime`.
* **`ui`**, **`core`**, and **`runtime`** are foundational layers and do not depend upward on feature UI packages (except manifest/notification intents via `AppNav` / Activity classes where required).
* **Manifest Stability Anchors**: `.LetoyApp`, `.MainActivity`, `.AskLetoy`, `.phone.PhoneA11yService`, `.runtime.RuntimeService`, and `.runtime.BootReceiver` keep stable component names so launcher shortcuts, accessibility permissions, and external `adb` attach commands remain unaffected across upgrades.

---

## 3. Repository Layout

```
letoy/
├── app/                # Android App (Kotlin / Jetpack Compose + unit self-tests)
├── workerd/            # Persistent Node.js supervisor, adapters, CLI/TUI, selfhost scripts & tests
│   ├── server.cjs      # Main daemon entry (UDS API + PTY gateway)
│   ├── lib/            # HTTP router, SQLite store, worker adapters (claude/codex/dsh/agy), quota, caps, phone MCP
│   ├── cli/            # `letoy` CLI, TUI & phone-mcp stdio bridge
│   ├── dsh/            # DeepSeek dsh install/login helpers
│   ├── selfhost/       # On-device JDK/Gradle/SDK toolchain manager & build scripts
│   └── tests/          # Zero-dependency `node --test` test suite with fake CLIs
├── runtime/            # Scripts to assemble the arm64 Ubuntu + Node.js runtime bundle
├── tools/              # PC ADB attach docs/smoke tests, icon generator & selfhost seed script
├── docs/               # Architecture, subsystem design docs, runtime release guide & licenses
└── .github/            # CI & Release workflows, issue templates
```

---

## 4. Security & Privacy Boundaries

* **Zero telemetry**: No analytics or crash reporting SDKs.
* **No cloud backup**: `android:allowBackup="false"` keeps API keys, OAuth tokens, and SQLite sessions inside the device sandbox.
* **Cleartext traffic restricted**: `network_security_config.xml` permits plaintext HTTP only to `127.0.0.1` / `localhost` for local development mirrors.
* **Least-privilege local bridges**:
  * `workerd.sock` and `pty.sock` live in app-private storage (`files/sockets`).
  * `PhoneSocket` validates `peerCredentials.uid == Process.myUid()` on every connection.
  * `RemoteProvider` requires `android.permission.DUMP` (granted to `adb shell`, unavailable to third-party apps).
  * Optional `sshd` listens strictly on `127.0.0.1:8023` with password auth disabled (`PermitRootLogin prohibit-password`).
* **Build-time packaging**:
  * `syncWorkerd` bundles `workerd/` (excluding `tests/` and `README.md`) into `assets/workerd/`.
  * `syncLicenses` bundles `LICENSE`, `NOTICE`, and `docs/licenses/*` into `assets/licenses/` for offline viewing in **Settings → About → Open-source licenses**.
  * `selfhostSource` archives `HEAD` into `assets/selfhost/letoy-src.tar` for offline on-device self-hosting.
