# Third-Party Notices & Open-Source Licenses

This project (**letoy**) is licensed under the **Apache License 2.0** (see [LICENSE](../../LICENSE) and [NOTICE](../../NOTICE)).

letoy distributes two separate artifacts: the **Android APK** (`letoy-<version>.apk`) and the **runtime bundle** (`letoy-runtime.tar.gz`, downloaded on first launch from [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime)). Each bundled third-party component remains under its own license as listed below.

---

## 1. Bundled in the APK

| Component | License | Upstream Source | Location in APK | License Text |
|---|---|---|---|---|
| **proot** (Termux Android fork, `5.1.107.102`) | **GPL-2.0-or-later** | Binary: Termux apt `proot` (`5.1.107.102`, aarch64)<br>Source: <https://github.com/termux/proot/tree/v5.1.107.102><br>Upstream: <https://github.com/proot-me/proot><br>Recipe: <https://github.com/termux/termux-packages/tree/b734bc49dc0eedb2c454e1c5d3c48d35d81d4bc9/packages/proot> | `lib/arm64-v8a/libproot.so`, `lib/arm64-v8a/libproot_loader.so` (extracted to `nativeLibraryDir` and executed as a standalone process) | [GPL-2.0.txt](GPL-2.0.txt) |
| **talloc** (`2.5.0`) | **LGPL-3.0-or-later** | Binary: Termux apt `libtalloc` (`2.5.0`, aarch64)<br>Source: <https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz><br>Recipe: <https://github.com/termux/termux-packages/tree/b734bc49dc0eedb2c454e1c5d3c48d35d81d4bc9/packages/libtalloc> | `assets/runtime/libtalloc.so.2` (extracted to `files/lib` and dynamically linked by `proot` via `LD_LIBRARY_PATH`) | [LGPL-3.0.txt](LGPL-3.0.txt) + [GPL-3.0.txt](GPL-3.0.txt) |
| **libandroid-shmem** (`0.7`) | **BSD-3-Clause** | Binary: Termux apt `libandroid-shmem` (`0.7`, aarch64)<br>Source: <https://github.com/termux/libandroid-shmem/tree/v0.7><br>Recipe: <https://github.com/termux/termux-packages/tree/b734bc49dc0eedb2c454e1c5d3c48d35d81d4bc9/packages/libandroid-shmem> | `assets/runtime/libandroid-shmem.so` | [libandroid-shmem-BSD-3-Clause.txt](libandroid-shmem-BSD-3-Clause.txt) |
| **JetBrains Mono** | **SIL OFL 1.1** | <https://github.com/JetBrains/JetBrainsMono> | `res/font/jetbrains_mono.ttf` | [JetBrainsMono-OFL.txt](JetBrainsMono-OFL.txt) |
| **AndroidX** (`core-ktx`, `activity-compose`) & **Jetpack Compose** (`ui`, `foundation`, `material3`) | **Apache-2.0** | Google Maven (versions in `app/build.gradle.kts`) | Compiled into `classes.dex` | [Apache-2.0.txt](Apache-2.0.txt) |
| **Kotlin Standard Library** | **Apache-2.0** | <https://github.com/JetBrains/kotlin> | Compiled into `classes.dex` | [Apache-2.0.txt](Apache-2.0.txt) |
| **Lucide Icons** (SVG path data) & **Material Icons** | **ISC** / **Apache-2.0** | <https://lucide.dev> / <https://fonts.google.com/icons> | Inlined in `ui/Icons.kt` | [Lucide-ISC.txt](Lucide-ISC.txt) / [Apache-2.0.txt](Apache-2.0.txt) |

`workerd` (`workerd/`, zero npm dependencies) is part of the letoy codebase itself and is licensed under Apache-2.0.

### Exact Native Binary Source Mapping

| File in APK | Termux Package & Version | Exact Source Commit / Archive |
|---|---|---|
| `lib/arm64-v8a/libproot.so`, `libproot_loader.so` | `proot` `5.1.107.102` | `termux/proot` @ `52d65a4dc140ca554d241a1438ddd4f6b00c9813` (`v5.1.107.102`) |
| `assets/runtime/libtalloc.so.2` | `libtalloc` `2.5.0` | `talloc-2.5.0.tar.gz` (SHA-256: `912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007`) |
| `assets/runtime/libandroid-shmem.so` | `libandroid-shmem` `0.7` | `termux/libandroid-shmem` @ `7f0bd7e25dbdd146265aff7c6a890029e374622d` (`v0.7`) |
| Build recipes & patches for the above | `termux/termux-packages` | `b734bc49dc0eedb2c454e1c5d3c48d35d81d4bc9` |

---

## 2. Bundled in the Runtime Archive (`letoy-runtime.tar.gz`)

Built by `runtime/make-runtime-bundle.sh` and distributed via [letoy-dev/letoy-runtime](https://github.com/letoy-dev/letoy-runtime):

| Component | License | Upstream Source | Location in Runtime | License Distribution |
|---|---|---|---|---|
| **Ubuntu 24.04 Base** (arm64) & installed `.deb` packages (`openssh-server`, `adb`, `git`, `unzip`, `ca-certificates`, `xz-utils`, `perl-base`, and dependencies) | Individual package licenses (GPL / LGPL / BSD / MIT / Apache-2.0, etc.) | Ubuntu Ports (`noble` arm64) & <https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/> | Root filesystem | Preserved in `/usr/share/doc/<package>/copyright` per Debian policy; package manifest attached to each runtime release |
| **Node.js 24.24.0** (official `linux-arm64`) | MIT (includes V8 BSD-3-Clause, OpenSSL Apache-2.0, libuv MIT, ICU Unicode) | <https://nodejs.org/dist/> | `/opt/node` | Preserved in `/opt/node/LICENSE` |

---

## 3. Optional AI Agent CLIs (Not Redistributed)

letoy does **not** bundle or redistribute third-party AI agent CLIs in the APK or default runtime bundle. When a user explicitly chooses to install a Worker inside the app, the device downloads the package directly from its official upstream registry or distribution endpoint and verifies its checksum:

| Worker | Upstream Package / Distribution | License / Terms |
|---|---|---|
| **Claude Code** | `@anthropic-ai/claude-code` (npm) | Proprietary — Anthropic PBC. Subject to Anthropic's legal terms. |
| **Codex CLI** | `@openai/codex` (npm) | Apache-2.0 — OpenAI (<https://github.com/openai/codex>) |
| **DeepSeek dsh** | `@deepseek-ai/dsh` (npm) | Subject to DeepSeek's package license and terms |
| **Antigravity CLI (`agy`)** | Google official release archive (`storage.googleapis.com/antigravity-public/antigravity-cli/`) | Proprietary — Google. Terms shown prior to installation. |

**Trademark & Non-Affiliation Notice:** letoy is an independent open-source project and is not affiliated with, endorsed by, or sponsored by Anthropic, OpenAI, DeepSeek, Google, Canonical, or Termux. All product names, logos, and brands are property of their respective owners.

---

## 4. Corresponding Source Code Offer (GPL / LGPL Compliance)

1. **APK native binaries (`proot`, `talloc`, `libandroid-shmem`)**:
   Every GitHub Release of `letoy-dev/letoy` attaches `letoy-<version>-third-party-sources.tar.gz` alongside the APK, containing the exact upstream source archives for `proot` (`5.1.107.102`), `talloc` (`2.5.0`), and `libandroid-shmem` (`0.7`), together with the corresponding Termux build recipes and patches (`termux-packages` @ `b734bc49dc0eedb2c454e1c5d3c48d35d81d4bc9`).
2. **Process & Library Separation**:
   - `proot` is executed strictly as a separate child process via `ProcessBuilder` / `exec`; letoy's Kotlin/Node.js code does not link against `proot` and constitutes an aggregate rather than a derivative work.
   - `libtalloc.so.2` is dynamically loaded by `proot` from `files/lib` via `LD_LIBRARY_PATH` and can be replaced independently.
3. **Runtime `.deb` packages**:
   Each runtime release in `letoy-dev/letoy-runtime` includes `letoy-runtime.packages.txt` listing exact package names and versions. Corresponding Debian/Ubuntu source packages are available via `apt-get source <package>=<version>` or <https://launchpad.net/ubuntu/+source/>.

---

## 5. Viewing Licenses Inside the App

The full project `LICENSE`, `NOTICE`, this summary, and bundled third-party license texts are packaged into the APK and can be viewed offline at **Settings → About → Open-source licenses** (设置 → 关于 → 开源许可).
