# Omalauncher Extended

A fork of [SimonSchubert/omalauncher](https://github.com/SimonSchubert/omalauncher) — an Android home launcher with a built-in Arch Linux environment.

Extended adds native Android widgets, a Sway desktop mode for HDMI and on-phone use, global Spotlight search, expanded home customization, backups, hardware-keyboard Gboard integration, a Files manager, and an optional root chroot (KernelSU, Magisk, or APatch) with Mali GPU acceleration, storage access controls, and Linux snapshots.

**[Releases](https://github.com/TRESPSSR/omalauncher-extended/releases)** · **[Root Chroot (KernelSU / Magisk / APatch)](docs/kernelsu.md)** · **[Devices & GPU](docs/devices-and-gpu.md)** · **[Configuration](docs/configuration.md)** · **[Changelog](CHANGELOG.md)**

---

## What It Does

Everything under **Launcher & Desktop** works on stock, unrooted ARM64 Android using PRoot. The **Root Mode** section activates automatically if you grant root in KernelSU, Magisk, or APatch.

### Launcher & Desktop (No Root Required)

* **Native Android widgets & `.owl` widgets:** Place standard Android app widgets directly on the home grid alongside custom `.owl` widgets (with GIF/WebP playback and photo picking).
* **Global Spotlight & universal search:** Search Android apps, Linux desktop apps, open Linux windows, Android Settings, contacts, calendar, files, calculator, URLs, and the web from the drawer or from any app with `Alt+Space`.
* **HDMI & on-phone Sway desktop:** Run a full Sway + Waybar tiling desktop (synced with Omarchy themes) or individual resizable Linux GUI windows on an external monitor or the phone screen, with automatic refresh-rate selection, fractional scaling, and optional auto-start on HDMI plug-in.
* **Home & gesture customization:** Configure multi-finger gestures, icon shapes/scaling/tinting/labels, movable search bar and recents strip, pinned/hidden apps, scrollable folders, and optional 3D page-turn transitions.
* **Hardware keyboard & Gboard integration:** Attach Gboard in the background (`Ctrl+Alt+K`) so shortcuts and voice dictation work inside Linux apps without raising the on-screen keyboard, plus direct Android photo-picker image import (`Ctrl+Alt+I`).
* **Terminal & clipboard:** Built-in terminal with bidirectional Android ↔ Sway clipboard sync, mouse selection, zoom, and configurable launch animations.
* **Files manager:** Browse, copy, and move files between Android storage and Linux directories.
* **Backups & Quick Settings:** Export and restore full `.zip` launcher backups from Settings, and launch **Linux**, **Terminal**, or **Spotlight** from Android Quick Settings tiles.
* **Coding agents & MCP:** Includes the `omalauncher-mcp` server pre-registered for Claude Code, Codex, OpenCode, and Antigravity (14 tools for widgets, layout, themes, styles, apps, and notifications) with interactive Allow/Deny notifications.

### Optional Root Mode (KernelSU, Magisk & APatch)

Requires KernelSU (`Default` profile), Magisk (**Global Namespace**), or APatch with `su --mount-master`. See [docs/kernelsu.md](docs/kernelsu.md) for architecture and security details.

* **Isolated Arch Linux chroot:** Replaces PRoot with a real root chroot (`OMALAUNCHER_ROOT=ksu`) inside a private Linux mount namespace (keeping Android's global mount table clean for safe app updates and uninstalls), exposing `/dev/kvm`, `/dev/vhost-vsock`, `/dev/fuse`, `/dev/tun`, loop devices, USB OTG, `android-su`, and in-place Linux restarts.
* **Storage access control (`linux.storage-mode`):** Choose how Android internal storage appears at `/sdcard` in Linux — dedicated shared folder (`"shared"`, default), full storage read-only (`"ro"`), full storage read-write (`"rw"`), or disabled (`"off"`).
* **Unprivileged `alarm` user mode (`linux.user-mode`):** Run terminals (`"terminals"`) or both terminals and Linux GUI apps/browsers (`"all"`) as a standard non-root user instead of `root`, with working Chromium/Vivaldi sandboxing and controlled privilege escalation via `oma-elevated`.
* **Hardware GPU acceleration:** Enables Mali PanVK Vulkan rendering on supported Pixel devices, falling back automatically to software rendering on unsupported GPUs. See [docs/devices-and-gpu.md](docs/devices-and-gpu.md).
* **Linux snapshots:** Back up and restore your Arch Linux rootfs directly from Settings.
* **Android host CLI (`omalauncher`):** Control Android actions and install APKs from Linux with configurable caller access policies (`linux.host-bridge-policy`: `confirm`, `root-only`, or `open`).
* **Root gestures & system actions:** Screen-off sleep (keeping fingerprint unlock working), screenshots, power menu, multi-window limit overrides (`desktop.max-tasks`), silent widget binding, and in-app updates.

---

## Compatibility

| Setup | Target Devices | Requirements | Notes |
|---|---|---|---|
| **Unrooted (PRoot)** | Any ARM64 Android device | Stock Android | All launcher, widget, Spotlight, Files, backup, and desktop mode features work. |
| **Rooted (KernelSU / Magisk / APatch)** | Any ARM64 Android device | KernelSU (`Default`), Magisk (Global Namespace), or APatch | Enables isolated chroot, storage modes, snapshots, `alarm` user mode, host CLI, and root gestures. |
| **Hardware Linux GPU** | Pixel Tensor G1–G4 (Mali) | Root + PanVK ICD | Verified on Pixel 8 Pro (Mali-G715); other Mali Pixels auto-detect with software fallback. |
| **Other GPUs** | Snapdragon (Adreno), Pixel 10+ (PowerVR), etc. | Root or PRoot | Uses software rendering by default; supports custom Vulkan ICD overrides. |

---

## Installation & Upgrading

Download `omalauncher-extended.apk` from [GitHub Releases](https://github.com/TRESPSSR/omalauncher-extended/releases).

* **Versioning:** Releases use `<upstream>-ext.<n>` (for example, `1.20.0-ext.1` tracks upstream Omalauncher `1.20.0`, Extended build `1`).
* **Upgrading:** Uses the `dev.omalauncher` package ID so in-place updates keep your layout, widgets, themes, and Arch Linux rootfs. Switching between differently signed forks requires a clean install.
* **Permissions:** `READ_SMS`, `SEND_SMS`, `READ_CALL_LOG`, and `WRITE_CALL_LOG` are removed from all builds (`ksu` and `foss`). The optional Accessibility service is used only for global `Alt+Space` and double-tap screen lock and does not read screen content.

---

## Keyboard Shortcuts

| Shortcut | Action |
|---|---|
| `Alt+Space` | Toggle Spotlight / Sway app launcher |
| `Ctrl+Alt+K` | Attach or hide Gboard in the background (`Alt+V`, `Alt+T`, `Alt+.`, `Alt+W`, dictation) |
| `Ctrl+Alt+I` | Import image via Android photo picker |
| `Super+Return` / `Alt+Return` | Open terminal (`alarm` when `linux.user-mode` is active) |
| `Super+Shift+Return` / `Alt+Shift+Return` | Open root terminal |
| `Ctrl+Shift+C` / `Ctrl+Shift+V` | Copy / paste in terminal |
| `Ctrl++` / `Ctrl+-` / `Ctrl+0` | Terminal zoom in / out / reset |
| `Super+/` | Open Android Keyboard Shortcuts sheet |

---

## Documentation

| Document | Covers |
|---|---|
| [docs/kernelsu.md](docs/kernelsu.md) | Private mount namespace isolation, `linux.storage-mode`, `alarm` user mode, browser sandboxing, `oma-elevated`, snapshots, and host-bridge policies |
| [docs/devices-and-gpu.md](docs/devices-and-gpu.md) | Mali PanVK setup, browser GPU toggles, software fallback, and adding custom Vulkan ICDs for other GPUs |
| [docs/configuration.md](docs/configuration.md) | Full `style.toml` reference (gestures, icons, desktop scaling, `linux.*`, `snapshots.*`, `agents.*`) |
| [CHANGELOG.md](CHANGELOG.md) | Release history and changes per build |
| [THIRD_PARTY.md](THIRD_PARTY.md) | Bundled third-party components and licenses |

---

## Building & Forking

Requires the Android SDK and Gradle toolchain:

```bash
./gradlew :owl:test :app:testKsuDebugUnitTest :app:assembleKsuRelease
```

### Repository Layout

| Path | Purpose |
|---|---|
| `app/` | Android launcher app (Kotlin/Compose), KernelSU/PRoot lifecycle, and Linux guest assets (`app/src/main/assets/`) |
| `owl/` | `.owl` widget runtime and unit tests |
| `patches/proot/` | Upstream and local PRoot patches |
| `scripts/` | Developer helper scripts |
| `docs/` | Architecture, configuration, and device bring-up documentation |

### Forking & Device Bring-Up

* **Parallel installs:** Change `applicationId` in `app/build.gradle.kts` and configure your own release signing key to install side-by-side with upstream or Omalauncher Extended.
* **Custom GPU support:** Graphics detection and device setup live in `app/src/main/assets/enter_chroot.sh` and `app/src/main/assets/user/`. See [docs/devices-and-gpu.md](docs/devices-and-gpu.md) to hook in a custom Vulkan ICD.

---

## License & Credits

Forked from [SimonSchubert/omalauncher](https://github.com/SimonSchubert/omalauncher). See [LICENSE](LICENSE) for licensing terms.
