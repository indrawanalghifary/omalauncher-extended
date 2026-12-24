#!/bin/sh
# Android host root shell from inside the KernelSU chroot via /proc/1/root.

HOST_ROOT=${ANDROID_SU_ROOT:-/proc/1/root}
HOST_PATH="/data/adb/ksu/bin:/data/adb/magisk:/data/adb/ap/bin:/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"
FIX_NULL_FDS='for _fd in 0 1 2; do if [ ! -t "$_fd" ] && [ -c "/proc/self/fd/$_fd" ]; then case "$(readlink "/proc/self/fd/$_fd" 2>/dev/null || true)" in */dev/null|*/dev/null\ *) case "$_fd" in 0) exec 0</dev/null ;; 1) exec 1>/dev/null ;; 2) exec 2>/dev/null ;; esac ;; esac; fi; done'

usage() {
  cat <<'USAGE'
usage: android-su                   interactive Android host root shell
       android-su -c <command>      run a shell command in Android host root
       android-su [--] <cmd> [args] execute a host command directly
USAGE
}

case "${1-}" in
  -h | --help)
    usage
    exit 0
    ;;
esac

if [ "$(id -u)" != "0" ] && [ -S /run/oma-elevate/sock ] && [ -x /usr/local/lib/oma-user/oma-sudo ]; then
  exec /usr/local/lib/oma-user/oma-sudo --oma-android-su "$@"
fi

if [ ! -x "$HOST_ROOT/system/bin/sh" ] || [ ! -x "$HOST_ROOT/system/bin/env" ]; then
  echo "android-su: requires root chroot (KernelSU, Magisk, or APatch; enable in Settings -> Linux)" >&2
  exit 1
fi

run_host() {
  if [ "$HOST_ROOT" = "/proc/1/root" ]; then
    nsenter_bin=$(command -v nsenter 2>/dev/null || true)
    self_mnt=$(readlink /proc/self/ns/mnt 2>/dev/null || true)
    init_mnt=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
    if [ -n "$nsenter_bin" ] && [ -x "$nsenter_bin" ] && [ -n "$self_mnt" ] && [ -n "$init_mnt" ] && [ "$self_mnt" != "$init_mnt" ]; then
      exec "$nsenter_bin" -t 1 -m -- /system/bin/env -i \
        PATH="$HOST_PATH" \
        ANDROID_ROOT=/system \
        ANDROID_DATA=/data \
        ANDROID_STORAGE=/storage \
        EXTERNAL_STORAGE=/sdcard \
        HOME=/data/local/tmp \
        USER=root \
        LOGNAME=root \
        SHELL=/system/bin/sh \
        TERM="${TERM:-xterm-256color}" \
        /system/bin/sh "$@"
    fi
  fi
  exec chroot "$HOST_ROOT" /system/bin/env -i \
    PATH="$HOST_PATH" \
    ANDROID_ROOT=/system \
    ANDROID_DATA=/data \
    ANDROID_STORAGE=/storage \
    EXTERNAL_STORAGE=/sdcard \
    HOME=/data/local/tmp \
    USER=root \
    LOGNAME=root \
    SHELL=/system/bin/sh \
    TERM="${TERM:-xterm-256color}" \
    /system/bin/sh "$@"
}

if [ $# -eq 0 ]; then
  run_host -c "$FIX_NULL_FDS; cd / && exec /system/bin/sh"
elif [ "$1" = "-c" ]; then
  shift
  if [ $# -eq 0 ]; then
    usage >&2
    exit 2
  fi
  if [ $# -eq 1 ]; then
    cmd=$1
  else
    cmd="$*"
  fi
  run_host -c "$FIX_NULL_FDS; cd / && exec /system/bin/sh -c \"\$1\"" _ "$cmd"
else
  [ "$1" = "--" ] && shift
  if [ $# -eq 0 ]; then
    run_host -c "$FIX_NULL_FDS; cd / && exec /system/bin/sh"
  fi
  run_host -c "$FIX_NULL_FDS; cd / && exec \"\$@\"" _ "$@"
fi
