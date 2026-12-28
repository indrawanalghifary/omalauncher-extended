# Root Chroot Architecture (KernelSU, Magisk & APatch)

Omalauncher Extended runs on unrooted Android under PRoot by default. When root is granted via **KernelSU**, **Magisk**, or **APatch** (using `su --mount-master`; in KernelSU use the **Default** profile, in Magisk set Mount Namespace Mode to **Global Namespace**), Linux runs inside a real chroot (`OMALAUNCHER_ROOT=ksu`, kept for backward compatibility across all supported `su` managers) managed by [enter_chroot.sh](../app/src/main/assets/enter_chroot.sh) and [Proot.kt](../app/src/main/kotlin/dev/omalauncher/linux/Proot.kt).

## Supported Root Managers

| Manager | `su` binary | Policy patcher | Required manager setting |
|---|---|---|---|
| **KernelSU / Next / SukiSU** | `/system/bin/su` or `/data/adb/ksu/bin/su` | `ksud sepolicy patch` | **Default** profile (`su --mount-master`) |
| **Magisk** | `/system/bin/su`, `/debug_ramdisk/su`, or `/sbin/su` | `magiskpolicy --live` | Mount Namespace Mode: **Global Namespace** |
| **APatch** | `/system/bin/su` or `/data/adb/ap/bin/su` | `apd sepolicy --live` | Root grant with `--mount-master` |

`KernelSu.ROOT_PATH` and `android-su` include `/data/adb/ksu/bin`, `/data/adb/magisk`, and `/data/adb/ap/bin` so manager tools (`ksud`, `magisk`, `magiskpolicy`, `resetprop`, `apd`) are available directly. Root detection checks only `id -u == 0` and effective capabilities (`CapEff` bits `1`, `18`, and `21`), not a KernelSU-specific daemon.

## Activation & Private Mount Namespace Lifecycle

* **Private mount namespace isolation (zero PID 1 mounts):** `su --mount-master` is used solely to bootstrap and supervise a dedicated private Linux mount namespace via `/system/bin/unshare -m` and `/system/bin/mount -o rslave none /`, anchored by a lightweight `--ns-holder` sleep/watchdog process whose PID, `/proc/<pid>/stat` start time, mount namespace ID (`/proc/<pid>/ns/mnt`), and `$ROOTFS` / `$FILES_DIR` device+inode pair are recorded in `0700`-isolated `$FILES_DIR/chroot-state/ns-holder.info`. All chroot entries join the holder with `/system/bin/nsenter -t <pid> -m --`. PID 1's global mount table (`/proc/1/mountinfo`) stays completely free of chroot mounts so uninstalling `dev.omalauncher` or tapping **Clear data** sees only empty mountpoint stub directories and cannot traverse bind mounts into `/data/media/0`.
* **Fail-closed mount guards:** Before any host bind mount (`setup_mounts`, `bind_dir`, `copy_dev_node`, `mount_storage`), `enter_chroot.sh` runs `verify_private_mount_ns` to confirm `/proc/self/ns/mnt != /proc/1/ns/mnt` and zero `shared:` propagation peer groups on `/`, `$ROOTFS`, or `$ROOTFS/sdcard` in `/proc/self/mountinfo`. If either check fails, it logs to `chroot-state/chroot-err.log` and exits non-zero.
* **Uninstall & Clear Data watchdog:** Normal Android app restarts or in-place APK upgrades leave the holder and running Linux sessions untouched (`Proot.prepare()` only runs a one-time legacy PID 1 unmount if upgrading from a pre-isolation release without `ns-holder.info`). If `dev.omalauncher` is uninstalled or wiped, the holder detects that `$ROOTFS` or `$FILES_DIR` was unlinked/replaced, terminates all processes in `$HOLDER_MNT`, and exits so the kernel reclaims the private namespace and deleted inodes immediately.
* **Rootfs self-bind & SUID/dev:** Inside the private namespace, `enter_chroot.sh` ensures `$ROOTFS` is self-bind-mounted idempotently and remounted `bind,suid,dev` without mutating host `/proc`.
* **Core pseudofilesystems & `chroot-state/`:** Mounts private `procfs` at `$ROOTFS/proc`, `sysfs` at `$ROOTFS/sys`, a private `mode=755,nosuid` `tmpfs` at `$ROOTFS/dev` (isolating guest `/dev` from Android host device permissions), `/dev/pts`, and a writable `1777` `512m` `tmpfs` at `$ROOTFS/dev/shm`. Chroot lockfiles (`.chroot-ns.lock`, `.chroot-mount.lock`, `.chroot-storage.lock`, `.chroot-mcs.lock`), `ns-holder.info`, and startup logs (`chroot-err.log`) live inside app-private `0700` `$FILES_DIR/chroot-state/`.
* **Storage exposure (`linux.storage-mode`):** Controls what is bind-mounted at `/sdcard` inside the private namespace: `"shared"` (default, bind-mounts only `/data/media/0/Omalauncher` / `/sdcard/Omalauncher`), `"ro"` (full Android internal storage remounted `remount,ro,bind` via Arch `mount` and verified read-only in `/proc/self/mountinfo` or unmounted fail-closed), `"rw"` (full Android internal storage read-write), or `"off"` (nothing mounted; `/sdcard` stays an empty stub). Existing installs upgrading to `"shared"` that expect full `/sdcard` access can set `linux.storage-mode = "ro"` or `"rw"` in `style.toml` or **Settings › Linux › KernelSU**.
* **Teardown order (`unmountAllUnder` / `ksuUnmountAll`):** Stopping Linux discovers all processes in the holder's private mount namespace (plus any `/proc/<pid>/{root,cwd}` under `$ROOTFS`), sends `SIGTERM`/`SIGKILL` (including the holder so the kernel destroys the private namespace automatically), cleans `ns-holder.info`, runs a legacy deepest-first PID 1 unmount pass only for pre-upgrade leftovers, and verifies zero PID 1 mounts and zero lingering namespace processes.
* **SELinux MCS & Wayland policy:** On Android versions enforcing `app_data_file` MCS categories, `enter_chroot.sh` aligns root-owned chroot files to the app's SELinux context once per boot and installs Wayland SELinux rules individually (stamped `/dev/.omalauncher-wl-sepolicy-v5`: `tmpfs file { read write getattr map }` plus `fd use` and `fifo_file { read write getattr }` for `ksu`, `magisk`, `apatch`, and the active `/proc/self/attr/current` domain) via every available patcher using its exact syntax (`apd sepolicy --live`, `magiskpolicy --live`, `ksud sepolicy patch`) so `untrusted_app` and root/alarm chroot processes share Wayland SHM and sockets cleanly even when leftover manager binaries exist. The stamp is written only when `tmpfs` patching succeeds without syntax/error output.

## Exposed Hardware Nodes

Inside the private chroot `/dev` `tmpfs`, `enter_chroot.sh` exposes:
* Virtualization and networking: `/dev/kvm`, `/dev/vhost-vsock`, `/dev/fuse`, `/dev/tun` (`/dev/net/tun` symlinked to `../tun`), loop devices (`/dev/loop[0-9]*`, `/dev/loop-control`).
* USB OTG: `/dev/bus` bind-mounted from the host so live hotplug USB devices appear inside the chroot.
* GPU & DMA-BUF nodes: private `/dev/mali0`, `/dev/kgsl-3d0`, and `/dev/dma_heap/*` character nodes (see [devices-and-gpu.md](devices-and-gpu.md)).
* Host telemetry & commands: `/usr/local/bin/android-su` enters PID 1's Android host mount namespace and root via `nsenter -t 1 -m` (falling back to `chroot /proc/1/root`) for diagnostics (`pm`, `cmd`, `dumpsys`, `logcat`, `dmesg`) and physical signal/thermal telemetry.

## Privilege Separation (`root`, `oma`, and Unified `alarm`)

Controlled by `linux.user-mode` (`"off"`, `"terminals"`, or `"all"`, with `terminal.user-mode = true` mapping to `"terminals"`):

1. **`root` (`uid=0`):** Runs Linux initialization, `pacman` updates, snapshots, TUI apps (`Terminal=true`), coding agents (`agy`, `claude`, `codex`, `opencode`), and root terminals (`Super+Shift+Return` / `Alt+Shift+Return`).
2. **`alarm` (`uid=961`, `/home/alarm`, `linux.user-mode = "terminals"` or `"all"`):** Unprivileged Arch user that avoids colliding with Android `AID_SYSTEM` (`uid=1000`).
   * Under `"terminals"`, interactive phone and Sway terminals (`Super+Return` / `Alt+Return`) launch as `alarm` via `/usr/local/bin/oma-term`, while GUI apps continue using the app UID (`oma`).
   * Under `"all"`, `oma-term`, `oma-launch`, and `oma-chromium` all run as `alarm` with `XDG_RUNTIME_DIR=/run/user/961`, granting minimal non-recursive `x` ACLs on `/run/user/0{,/pulse}`, `rw` ACLs on compositor/audio sockets and `phone.sock`, and `rx` ACLs on `/run/user/0/agent-status-replies`.
   * Because Android `/data` is mounted `nosuid`, `/usr/local/bin/sudo` (`oma-sudo`) connects to `/usr/local/lib/oma-user/oma-elevated` on `/run/oma-elevate/sock` (`0660 root:wheel`, single-threaded `selectors` loop, `SO_PEERCRED`-verified for `root`, `alarm`, and `builder`). `oma-elevated` blocks `builder` from `android-su` and enforces an exact-match `pacman` allowlist rejecting `getopt_long` abbreviations and confining `-U` packages to `/home/builder/`.
3. **Shared launcher config (`/var/lib/omalauncher/config`):** `Proot.prepare()` and `enter_chroot.sh` migrate `~/.config/omalauncher` and `/home/alarm/.config/omalauncher` (`widgets`, `style`, `home`, `AGENTS.md`, `agent`) into `/var/lib/omalauncher/config` (`$APP_GID:961`, `2775` plus recursive and default ACLs for both `alarm` and the app UID) with relative symlinks back to both home directories so root, `alarm`, and the Android app share themes/widgets without opening `0700 /root` traversal.
4. **`oma` (app UID `Process.myUid()`, legacy GUI user under `"off"`/`"terminals"`):** Unprivileged user for Linux GUI apps when `linux.user-mode` is not `"all"`, using `0700 /run/user/<uid>` and per-boot ACLs (stamped `/dev/.omalauncher-uid-fixed-v6`) on `/root/.cache`, `/root/Downloads`, and `/var/lib/omalauncher/config`, while keeping `/root/.ssh`, `/root/.gemini`, and root-only control paths isolated.

## Browser Sandboxing & Pacman Hook

* Because `$ROOTFS` is remounted `suid,dev` and `/dev/shm` is a `512m` `tmpfs` (at least 256 MiB), Chromium-family browsers running as non-root `alarm`/`oma` can use their SUID sandbox (`chrome-sandbox` / `vivaldi-sandbox`, `root:root 4755`) and Seccomp-BPF without passing `--no-sandbox` or `--disable-dev-shm-usage`.
* `enter_chroot.sh` ensures `4755 root:root` permissions across `/usr/lib/chromium/chrome-sandbox`, `/usr/lib/ungoogled-chromium/chrome-sandbox`, `/opt/brave.com/*/chrome-sandbox`, `/usr/lib/brave*/chrome-sandbox`, `/opt/vivaldi*/vivaldi-sandbox`, `/usr/lib/vivaldi*/vivaldi-sandbox`, and `/opt/google/chrome*/chrome-sandbox`.
* `/etc/pacman.d/hooks/90-oma-chrome-sandbox.hook` (`Type = Path`) automatically restores `root:root 4755` permissions whenever a Chromium-family package is installed or upgraded.

## Snapshots, Host Bridge Security & CLI

* **Hardened Snapshots (`snapshots.*`) & Backups:** Root snapshots quiesce the running chroot, verify zero PID 1 mounts and zero live private-namespace processes via `verifyCleanMountStateScript`, execute Arch GNU `tar` (`--numeric-owner --one-file-system`, no Toybox fallback) + `zstd` via `$ROOTFS/usr/lib/ld-linux-aarch64.so.1`, capture `tar` exit status separately, re-verify clean mount/process state before swapping `$ROOTFS` (`snapshots.before-update`, `snapshots.keep`, `snapshots.include-home`), exclude `home/*/.cache/*` and `/var/lib/omalauncher/config/{widgets,style,home}/*`, and exclude snapshot/restore staging trees from Android backups.
* **Host Bridge Policy (`linux.host-bridge-policy`) & Reply Isolation:** `PhoneBridge` authenticates `phone.sock` callers using kernel `SO_PEERCRED` (`confirm`: auto-allows `uid 0` under KernelSU and prompts Android user via `HostBridgeConfirmActivity` otherwise; `root-only`: `uid 0` only; `open`: unrestricted), confines `install` APKs within the guest rootfs via `GuestFs`, and writes coding-agent answers to app-owned `0755/0700`-isolated `agent-status-replies/$id.ans` so guests cannot forge `allow` decisions.
* **Root Gestures & Window Limit:** KernelSU enables `sleep` (screen off while preserving fingerprint unlock), `screenshot`, `power-menu`, silent Android widget binding (`ACTION_APPWIDGET_BIND` without system confirmation prompts), drawer/recents long-press `force stop` and `freeze`, and `desktop.max-tasks` (`persist.wm.debug.desktop_max_task_limit`).
* **Host CLI (`omalauncher`):** Available in both modes for launcher state, notifications, files, and connected devices, plus KernelSU-only subcommands:
  * `omalauncher root [diag]` — report KernelSU root/chroot status and run chroot mount diagnostics.
  * `omalauncher install [--grant] <apk>` / `omalauncher uninstall <pkg>` — install an APK (omitting `-g` auto-grants unless `--grant` is passed) or uninstall an Android package.
  * `omalauncher forcestop <pkg>` / `freeze <pkg>` / `unfreeze <pkg>` — stop, disable, or re-enable an Android package.
  * `omalauncher toggle <wifi|bluetooth|data|airplane|saver|nfc> [on|off]` — toggle device radios or battery saver.
  * `omalauncher desktop [start|stop|spotlight|status|scale <val>|max-tasks <n>|launch <pkg>]` — control desktop mode.

> **Safe self-update rule:** Never run `pm install -r` or `omalauncher forcestop` directly on `dev.omalauncher` from inside an active launcher terminal, and never pass `-g` to `pm install -r`. Use in-app **Settings › System updates** or a detached `nohup` host shell via `android-su`.
