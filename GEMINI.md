# Omalauncher Extended — Antigravity Repo Guide

Complements `AGENTS.md` for `TRESPSSR/omalauncher-extended` (branch `ksu`). Inside this KernelSU chroot, `run_command` requires `BypassSandbox: true`; Android SDK/JDK runs on GitHub Actions, not locally.

## Core File-Path Index

| Area | Key Paths |
|---|---|
| **Chroot & KSU** | `app/src/main/assets/enter_chroot.sh`, `app/src/main/kotlin/dev/omalauncher/linux/{Proot.kt,KernelSu.kt,LinuxApps.kt,DesktopManager.kt,PhoneBridge.kt}`, `app/src/ksu/kotlin/dev/omalauncher/LauncherUpdates.kt` |
| **GPU & Browsers** | `app/src/main/kotlin/dev/omalauncher/linux/{Gpu.kt,GpuDrivers.kt}`, `app/src/main/assets/user/{oma-chromium,oma-launch,oma-term,90-oma-chrome-sandbox.hook}`, `app/src/test/kotlin/dev/omalauncher/linux/{ChrootGpuEnvTest.kt,OmaChromiumTest.kt}` |
| **Home & Input** | `app/src/main/kotlin/dev/omalauncher/{MainActivity.kt,LinuxWindowActivity.kt,DesktopActivity.kt,SpotlightActivity.kt,Runtime.kt}`, `.../ui/{HardwareShortcutGuard.kt,Keyboard.kt}`, `.../ui/home/{Launcher.kt,LauncherState.kt,PromptBar.kt,Gestures.kt,Panels.kt}` |
| **Terminal & Owl** | `app/src/main/kotlin/dev/omalauncher/terminal/TerminalSession.kt`, `.../ui/terminal/{LaunchSplash.kt,AsciiArt.kt,NativeTerminalView.kt}`, `app/src/main/cpp/pty.c`, `.../widgets/{WidgetEngine.kt,WidgetServices.kt}`, `app/src/main/assets/widgets/{drawer.owl,strip.owl}` |
| **Config & Build** | `app/src/main/kotlin/dev/omalauncher/theme/Style.kt`, `app/build.gradle.kts`, `CHANGELOG.md`, `app/src/*/AndroidManifest.xml`, `app/src/test/resources/comment-baseline.txt`, `.github/workflows/ksu.yml` |
| **Docs & Meta** | `README.md`, `docs/{kernelsu.md,devices-and-gpu.md,configuration.md}`, `AGENTS.md` |

## Hard Quota & Verification Rules

1. **Bounded Reads Only:** Locate targets via `rg -n` / `grep -n` first, then read 60–120 lines (`StartLine`/`EndLine` or `sed -n`). Never dump full large files or run broad un-scoped `grep`/`find` scans.
2. **Capped Command Output:** Pipe verbose logs/searches through `rg`, `head -n`, or `tail -n`.
3. **Single-Command Gate:** Validate changes in one run via `python3 ~/.gemini/config/skills/omalauncher-ksu-release/scripts/preflight.py` (do not run Gradle or heavy builds locally). Clean up any `/tmp` artifacts; leave `git status` free of `__pycache__`.
4. **No CI Polling Loops:** Never poll `gh run list`/`view` in a loop. Start one background `gh run watch <id> --repo TRESPSSR/omalauncher-extended --exit-status --compact` (or inspect once with `gh run view --log-failed`).
5. **`comment-baseline.txt` & Policy Compliance:** Never alter baselined comment counts in `app/src/test/resources/comment-baseline.txt`. Add zero disallowed comments in `.kt`/`.kts`/`.sh`/`.py`/`.c`/`.h`, zero hardcoded English UI strings (`strings_*.xml`), exact 17-lang `.owl` parity, and keep SMS/call-log permissions stripped from all manifests.
6. **Chroot Path Discipline:** Host paths (`/data/data/dev.omalauncher/files/...`, `/data/user/0/...`) are invisible inside Arch chroot without `android-su`; after editing `enter_chroot.sh` or `user/*`, remember `Proot.installChrootScript()` overwrites live `enter_chroot.sh` from the APK on launcher restart.
7. **Repo Guardrails:** Respect scoped rules in `.agents/rules/{kotlin-omalauncher.md,cpp-ndk.md}` and automated syntax/preflight hooks in `.agents/hooks.json` (`omalauncher-repo-checks`).

## Repo Skills (`~/.gemini/config/skills/`)

Activate on demand rather than re-deriving rules:
- `omalauncher-gpu-wayland`: Mali PanVK, Mesa Zink, Vulkan overrides, `oma-chromium`, sandbox/shm, `dma_heap`, `/dev/video6`.
- `omalauncher-upstream-merge`: `userMode` routing, `HardwareShortcutGuard`, `PromptBar`, gestures, stripped permissions.
- `omalauncher-ksu-release`: `preflight.py`, CI policy tests, tagging, OTA release, safe self-updates.
- `lean-reasoning-gate`: Recon -> Hypothesis -> Minimal Diff -> Single-Command Gate workflow.
