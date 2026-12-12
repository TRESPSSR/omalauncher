# Omalauncher Extended

A fork of [SimonSchubert/omalauncher](https://github.com/SimonSchubert/omalauncher) — an Android home launcher with an integrated Arch Linux environment — adding native Android widgets, HDMI and on-phone Sway desktop mode, global Spotlight, expanded customization and backups, hardware-keyboard Gboard integration, and optional KernelSU root chroot support.

Most features work on any modern ARM64 Android device without root. Pixel devices with Mali GPUs receive out-of-the-box hardware-accelerated Linux graphics under KernelSU, and the graphics/chroot layers are structured so other devices can be added cleanly.

## Compatibility

| Tier | Target Devices | Requirements | Status |
|---|---|---|---|
| **Unrooted (PRoot)** | Any ARM64 Android device | Stock Android | Supported — all launcher, widget, Spotlight, backup, Files, and desktop mode features work. |
| **Rooted Chroot (KernelSU)** | Any ARM64 Android device | KernelSU (`Default` profile, `su --mount-master`) | Supported — native Arch Linux chroot, snapshots, user-mode terminals, root gestures, and host CLI. |
| **Hardware Linux GPU** | Pixel Tensor G1–G4 (Mali) | KernelSU + PanVK ICD | Verified on Pixel 8 Pro (Mali-G715); other Mali Pixels auto-detect with safe software fallback. |
| **Other GPUs (Adreno / PowerVR)** | Snapdragon, Pixel 10+, etc. | KernelSU or PRoot | Runs on software rendering by default; supports custom Vulkan ICD overrides for device bring-up. |

## Installation & Upgrading

Prebuilt APKs (`omalauncher-extended.apk`) are available on [GitHub Releases](https://github.com/TRESPSSR/omalauncher-extended/releases).

* **Versioning:** Releases follow `<upstream>-ext.<n>` (for example, `1.17.0-ext.3` tracks Omalauncher `1.17.0`, extended build `3`).
* **Upgrading:** Uses upstream's `dev.omalauncher` package ID so in-place updates preserve your layout, widgets, themes, and Arch Linux rootfs. Moving between forks requires either a matching signing key or a clean install.
* **Permissions:** `READ_SMS`, `SEND_SMS`, `READ_CALL_LOG`, and `WRITE_CALL_LOG` are stripped from both `ksu` and `foss` builds. The optional Accessibility service is used only for global `Alt+Space` and double-tap screen lock and does not read screen content.

## Features

All features below work on unrooted Android in PRoot mode unless marked as KernelSU-only.

### Launcher, Widgets & Customization
* **Native Android widgets:** Place standard Android app widgets directly on the home grid from the built-in picker, with backup and rebind support.
* **Home transitions & visual polish (`1.20.0`):** Opt-in 3D paper page-curl home transitions (`home.page-turn`), full-screen wrapped settings/store frames (`screens.wrap`), smoother home swipe & first-open drawer scheduling, and 17 launcher languages (including Korean and Polish).
* **Universal search & global Spotlight:** Search Android apps, Linux desktop apps, open Linux windows, Android Settings, contacts, calendar, files, calculator, URLs, and web search from the drawer or from any app via `Alt+Space`.
* **Owl 31 widgets:** Animated GIF/WebP playback in `Image` and `Canvas`, widget-scoped photo picker (`photo = pickImage()` / `pickImages()`), rounded screen-corner radii (`radius: screen`, `screenRadius`), plus `1.5 MB` store/link upload limit.
* **Home & gesture customization:** Multi-finger and expanded gestures (`gestures.*`), icon shapes/scaling/monochrome/tinting/labels (`icons.*`), movable/resizable search bar and recents strip (`bar.*`, `recents.*`), pinned/hidden apps, and scrollable home folders.
* **Backups & Quick Settings:** Export/import full `.zip` backups (excluding snapshot/staging artifacts) from Settings, plus Android Quick Settings tiles for **Linux**, **Terminal**, and **Spotlight**.

### Desktop Mode, Input & Files
* **HDMI & on-phone Sway desktop:** Run a full Sway + Waybar tiling session with live Omarchy theme sync or individual resizable Linux GUI windows on an external monitor or the phone screen, with automatic refresh-rate selection, fractional scaling (`desktop.scale`), display-aware routing, and optional auto-start on HDMI plug-in (`desktop.auto-start`).
* **Hardware keyboard & Gboard integration:** Quietly attach Gboard (`Ctrl+Alt+K`) without raising the on-screen keyboard so shortcuts (`Alt+V`, `Alt+T`, `Alt+.`, `Alt+W`) and voice dictation work inside Linux apps, plus direct photo-picker image import (`Ctrl+Alt+I`) and Android `Super+/` shortcut discovery.
* **Terminal, PRoot & clipboard:** Configurable built-in terminal launch animations (`torus`, `ripples`, warp-speed `warp` via `terminal.splash`), bidirectional Android ↔ Sway clipboard sync, mouse wheel and drag selection, keyboard copy/paste, terminal zoom, and updated PRoot `5.1.107.105` (`~1.7x` faster `tar`).
* **Safer Files manager:** Copy, cut, and paste between Android Phone Storage (SAF) and Linux directories with atomic writes, automatic rollback on cut failure, duplicate-tap guards, and clipboard retention on error.
* **Coding agents & MCP:** Built-in `omalauncher-mcp` server pre-registered for Claude Code, Codex, OpenCode, and Antigravity (14 tools covering widgets, layout, themes, styles, apps, and notifications) plus interactive Allow/Deny agent notifications (`agents.status-notifications`).

### Optional KernelSU Root Mode
Enabled automatically when root is granted in KernelSU Manager (`Default` profile, `su --mount-master`):

* **Native Arch Linux chroot:** Replaces PRoot with a real root chroot (`OMALAUNCHER_ROOT=ksu`), exposing `/dev/kvm`, `/dev/vhost-vsock`, `/dev/fuse`, `/dev/tun`, loop devices, USB OTG, and `0700`-isolated `chroot-state/` lock/log paths alongside `android-su` and in-place Linux restarts.
* **Unified `alarm` user mode & browser sandboxing (`linux.user-mode`):** Set `"off"`, `"terminals"`, or `"all"` (with `terminal.user-mode` legacy fallback) to isolate interactive terminals (`oma-term`) and Linux GUI apps/browsers (`oma-launch`, `oma-chromium`) as unprivileged `alarm` (`uid=961`, `/home/alarm`), sharing `/var/lib/omalauncher/config` cleanly via ACLs, running `chrome-sandbox`/`vivaldi-sandbox` (`4755`, `512m /dev/shm`) under SUID + Seccomp-BPF without `--no-sandbox`, and routing privilege escalation through `oma-elevated` with a strict exact-match `pacman` allowlist (`yay`/`makepkg -si`).
* **Hardware GPU acceleration:** Provisions private GPU/DMA-heap device nodes without altering Android host permissions, applies a minimal Wayland `tmpfs`/`fifo_file` SELinux policy, auto-detects Mali PanVK where available, and falls back cleanly to software rendering on unsupported hardware.
* **Host bridge policy & hardened CLI (`linux.host-bridge-policy`):** Verifies `phone.sock` callers via kernel `SO_PEERCRED` (`confirm`, `root-only`, or `open`), isolates agent permission replies under read-only `agent-status-replies/`, and omits auto-granting runtime permissions (`-g`) during `omalauncher install` unless `--grant` is explicitly passed.
* **Hardened snapshots & root gestures:** Uses rootfs `ld-linux-aarch64.so.1` + Arch `tar`/`zstd`, enforces `mountMaster` teardown and zero-mount verification before restore (`snapshots.*`), plus screen-off sleep (preserving fingerprint unlock), screenshot, power menu, window-limit overrides (`desktop.max-tasks`), silent widget binding, and in-app OTA updates.

See [docs/kernelsu.md](docs/kernelsu.md), [docs/devices-and-gpu.md](docs/devices-and-gpu.md), and [docs/configuration.md](docs/configuration.md) for architecture details, browser GPU toggles, and the full `style.toml` reference.

## Keyboard Shortcuts

| Shortcut | Action |
|---|---|
| `Alt+Space` | Toggle Spotlight / Sway app launcher |
| `Ctrl+Alt+K` | Quietly attach or hide Gboard (`Alt+V`, `Alt+T`, `Alt+.`, `Alt+W`, dictation) |
| `Ctrl+Alt+I` | Import image via Android photo picker |
| `Super+Return` / `Alt+Return` | Open terminal (`alarm` when `linux.user-mode` or `terminal.user-mode` is active) |
| `Super+Shift+Return` / `Alt+Shift+Return` | Open root terminal |
| `Ctrl+Shift+C` / `Ctrl+Shift+V` | Copy / paste in terminal |
| `Ctrl++` / `Ctrl+-` / `Ctrl+0` | Terminal zoom in / out / reset |
| `Super+/` | Open Android Keyboard Shortcuts sheet (under **App shortcuts**) |

## Building, Developing & Forking

### Repository Layout

| Path | Purpose |
|---|---|
| `app/` | Android launcher app (Kotlin/Compose), KernelSU/PRoot lifecycle, and Linux guest assets (`app/src/main/assets/`) |
| `owl/` | `.owl` widget runtime and unit tests |
| `patches/proot/` | Upstream and local PRoot patches |
| `scripts/` | Developer helper scripts (`scripts/dev.sh`) |
| `docs/` | Architecture, configuration, and device bring-up documentation |

### Build & Test

Requires the Android SDK and Gradle toolchain:

```bash
./gradlew :owl:test :app:testKsuDebugUnitTest :app:assembleKsuRelease
```

### Adapting or Forking for Other Devices

* **Parallel installs:** To install your fork side-by-side with upstream or Omalauncher Extended, change `applicationId` in `app/build.gradle.kts` and configure your own release signing key.
* **Adding GPU or device support:** Chroot device node setup and graphics detection live in `app/src/main/assets/enter_chroot.sh` and the guest launcher scripts under `app/src/main/assets/user/`. Non-Mali devices (such as Snapdragon/Adreno) can hook in a custom Vulkan ICD without changing the Kotlin app.
* **Tracking upstream:** Extended tracks `SimonSchubert/omalauncher:main` and keeps fork-specific behavior modular to simplify rebases and merges.

## License & Credits

Forked from [SimonSchubert/omalauncher](https://github.com/SimonSchubert/omalauncher). See [LICENSE](LICENSE), [THIRD_PARTY.md](THIRD_PARTY.md), and [CHANGELOG.md](CHANGELOG.md) for licensing, bundled third-party components, and full release history.
