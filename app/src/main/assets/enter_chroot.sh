#!/system/bin/sh
# Linux KernelSU chroot entrypoint for Omalauncher.

RAW_ROOTFS=${1:-}
NS_HOLDER_MODE=0
HOLDER_READY_FILE=""
if [ "$RAW_ROOTFS" = "--ns-holder" ]; then
  NS_HOLDER_MODE=1
  HOLDER_READY_FILE=${2:-}
  shift 2 2>/dev/null || exit 1
  RAW_ROOTFS=${1:-}
fi
if [ "${OMALAUNCHER_IN_NS:-0}" = "1" ] && [ -n "${OMALAUNCHER_ROOTFS_REAL:-}" ]; then
  ROOTFS=$OMALAUNCHER_ROOTFS_REAL
else
  ROOTFS=$(realpath "$RAW_ROOTFS" 2>/dev/null || printf '%s' "$RAW_ROOTFS")
fi
TMP_DIR=${2:-}
RUNTIME_DIR=${3:-}
APP_GID=${4:-0}
STORAGE_DIR=${5:-}
CJK_FONT=${6:-}
DATA_BINDS=${7:-}
GUEST_SCRIPT=${8:-}

unset LD_PRELOAD LD_LIBRARY_PATH
if [ -d /system/bin ]; then
  PATH="/system/bin:/system/xbin:/vendor/bin"
  export PATH
fi

HOST_DEV_DIR=${OMALAUNCHER_HOST_DEV_DIR:-/dev}
HOST_SYS_DIR=${OMALAUNCHER_HOST_SYS_DIR:-/sys}
OVERRIDE_GUEST="/usr/local/share/omalauncher/vulkan-override/icd.json"
OVERRIDE_LIB=""
RESOLVED_GRAPHICS_ENV=""
APP_MCS_CTX=""
APP_MCS_CHECKED=0
NL='
'

STATE_DIR=${OMALAUNCHER_CHROOT_STATE_DIR:-}
if [ -z "$STATE_DIR" ]; then
  case "$ROOTFS" in
    */*) STATE_DIR="${ROOTFS%/*}/chroot-state" ;;
    *) STATE_DIR="$TMP_DIR" ;;
  esac
fi
HOLDER_INFO="$STATE_DIR/ns-holder.info"

detect_app_ctx() {
  [ "$APP_MCS_CHECKED" = "1" ] && return 0
  APP_MCS_CHECKED=1
  APP_MCS_CTX=""
  _ctx=$(stat -c %C "$RUNTIME_DIR" 2>/dev/null || stat -c %C "$TMP_DIR" 2>/dev/null || true)
  case "$_ctx" in
    u:object_r:app_data_file:s0:c*) APP_MCS_CTX=$_ctx ;;
  esac
}

ensure_state_dir() {
  [ -n "$STATE_DIR" ] || return 0
  mkdir -p "$STATE_DIR" 2>/dev/null || true
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$STATE_DIR" 2>/dev/null || true
  fi
  chmod 700 "$STATE_DIR" 2>/dev/null || true
  detect_app_ctx
  [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$STATE_DIR" 2>/dev/null || true
}

LOG_FILE="$STATE_DIR/chroot-err.log"

log_err() {
  printf '%s\n' "$*" >&2
  ensure_state_dir
  printf '%s\n' "$*" >>"$LOG_FILE" 2>/dev/null || true
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$LOG_FILE" 2>/dev/null || true
  fi
  chmod 600 "$LOG_FILE" 2>/dev/null || true
  detect_app_ctx
  [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$LOG_FILE" 2>/dev/null || true
}

is_mounted() {
  target=$1
  if [ -r /proc/self/mountinfo ]; then
    while IFS=' ' read -r _id _pid _dev _root mp _rest; do
      [ "$mp" = "$target" ] && return 0
    done </proc/self/mountinfo
    return 1
  fi
  grep -Fq " $target " /proc/mounts 2>/dev/null
}

is_private_dev_tmpfs() {
  target="$ROOTFS/dev"
  if [ -r /proc/self/mountinfo ]; then
    while IFS=' ' read -r _id _pid _dev _root mp _rest; do
      if [ "$mp" = "$target" ]; then
        case "$_rest" in
          *' - tmpfs '*) return 0 ;;
        esac
      fi
    done </proc/self/mountinfo
    return 1
  fi
  grep -Fq " $target tmpfs " /proc/mounts 2>/dev/null
}

is_mount_readonly() {
  target=$1
  [ -r /proc/self/mountinfo ] || return 1
  ro_found=1
  saw=0
  while IFS=' ' read -r _id _pid _dev _root mp opts _rest; do
    if [ "$mp" = "$target" ]; then
      saw=1
      case ",$opts," in
        *,ro,*) ro_found=0 ;;
        *) ro_found=1 ;;
      esac
    fi
  done </proc/self/mountinfo
  [ "$saw" = "1" ] && [ "$ro_found" = "0" ]
}

read_proc_starttime_var() {
  PROC_START=""
  stat_pid=$1
  [ -r "/proc/$stat_pid/stat" ] || return 1
  read -r stat_line <"/proc/$stat_pid/stat" 2>/dev/null || return 1
  stat_rest=${stat_line##*) }
  set -- $stat_rest
  st=${20:-}
  case "$st" in
    '' | *[!0-9]*) return 1 ;;
  esac
  PROC_START=$st
}

read_proc_starttime() {
  read_proc_starttime_var "$1" || return 1
  printf '%s\n' "$PROC_START"
}

arch_mount() {
  [ -x "$ROOTFS/usr/lib/ld-linux-aarch64.so.1" ] && [ -x "$ROOTFS/usr/bin/mount" ] || return 1
  (
    unset LD_PRELOAD LD_LIBRARY_PATH
    exec "$ROOTFS/usr/lib/ld-linux-aarch64.so.1" --library-path "$ROOTFS/usr/lib" "$ROOTFS/usr/bin/mount" "$@"
  )
}

make_rslave_root() {
  # Android toybox mount lacks --make-rslave and requires -o rslave none /.
  /system/bin/mount -o rslave none / 2>/dev/null && return 0
  arch_mount --make-rslave / 2>/dev/null && return 0
  mount -o rslave none / 2>/dev/null && return 0
  return 1
}

verify_private_mount_ns() {
  _mnts=$(readlink /proc/self/ns/mnt /proc/1/ns/mnt 2>/dev/null || true)
  case "$_mnts" in
    *"$NL"*)
      self_mnt=${_mnts%%"$NL"*}
      init_mnt=${_mnts#*"$NL"}
      init_mnt=${init_mnt%%"$NL"*}
      ;;
    *)
      self_mnt=""
      init_mnt=""
      ;;
  esac
  case "$self_mnt:$init_mnt" in
    mnt:\[*\]\:mnt:\[*\]) ;;
    *)
      log_err "mount guard: cannot verify mount namespace ($self_mnt vs $init_mnt)"
      return 1
      ;;
  esac
  if [ "$self_mnt" = "$init_mnt" ]; then
    log_err "mount guard: refusing mount in global PID 1 mount namespace ($self_mnt)"
    return 1
  fi
  [ -r /proc/self/mountinfo ] || {
    log_err "mount guard: /proc/self/mountinfo unreadable"
    return 1
  }
  saw_root=0
  raw_clean=${RAW_ROOTFS%/}
  root_clean=${ROOTFS%/}
  sd_clean="$root_clean/sdcard"
  while IFS=' ' read -r _id _pid _dev _root mp _opts rest; do
    [ "$mp" = "/" ] && saw_root=1
    check_mp=0
    if [ "$mp" = "/" ] || [ "$mp" = "$sd_clean" ]; then
      check_mp=1
    else
      case "$root_clean" in
        "$mp" | "$mp"/*) check_mp=1 ;;
      esac
      if [ "$check_mp" = "0" ] && [ -n "$raw_clean" ] && [ "$raw_clean" != "$root_clean" ]; then
        case "$raw_clean" in
          "$mp" | "$mp"/*) check_mp=1 ;;
        esac
      fi
    fi
    if [ "$check_mp" = "1" ]; then
      rest_sp=" $rest"
      opt_fields=${rest_sp%% - *}
      case " $opt_fields " in
        *" shared:"*)
          log_err "mount guard: mountpoint $mp still has shared propagation ($opt_fields)"
          return 1
          ;;
      esac
    fi
  done </proc/self/mountinfo
  if [ "$saw_root" != "1" ]; then
    log_err "mount guard: rootfs entry missing in /proc/self/mountinfo"
    return 1
  fi
  return 0
}

kill_ns_processes() {
  target_mnt=$1
  skip_pid=${2:-0}
  init_mnt=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
  case "$target_mnt" in
    mnt:\[*\]) ;;
    *) return 0 ;;
  esac
  [ "$target_mnt" = "$init_mnt" ] && return 0

  collect_ns_pids() {
    ls -ld /proc/[0-9]*/ns/mnt 2>/dev/null | awk -v t="$target_mnt" -v s="$skip_pid" -v self="$$" '
      $(NF-1) == "->" {
        v = $NF
        gsub(/^\047|\047$/, "", v)
        if (v == t) {
          split($(NF-2), a, "/")
          p = a[3]
          if (p != "1" && p != self && p != s) print p
        }
      }
    ' | tr '\n' ' '
  }

  pids=$(collect_ns_pids)
  if [ -n "$pids" ]; then
    kill -TERM $pids 2>/dev/null || true
    for _i in 1 2 3 4 5; do
      pids=$(collect_ns_pids)
      [ -n "$pids" ] || break
      sleep 0.2 2>/dev/null || sleep 1
    done
    [ -n "$pids" ] && kill -9 $pids 2>/dev/null || true
  fi
}

parse_holder_info() {
  HOLDER_PID=""
  HOLDER_START=""
  HOLDER_MNT=""
  HOLDER_ROOTFS_INO=""
  HOLDER_FILES_INO=""
  [ -r "$HOLDER_INFO" ] || return 1
  while IFS='=' read -r k v; do
    case "$k" in
      PID) HOLDER_PID=$v ;;
      START) HOLDER_START=$v ;;
      MNT) HOLDER_MNT=$v ;;
      ROOTFS_INO) HOLDER_ROOTFS_INO=$v ;;
      FILES_INO) HOLDER_FILES_INO=$v ;;
    esac
  done <"$HOLDER_INFO"
  [ -n "$HOLDER_PID" ] && [ -n "$HOLDER_START" ] && [ -n "$HOLDER_MNT" ]
}

holder_is_valid() {
  parse_holder_info || return 1
  case "$HOLDER_PID" in
    '' | *[!0-9]*) return 1 ;;
  esac
  [ "$HOLDER_PID" -gt 1 ] 2>/dev/null || return 1
  kill -0 "$HOLDER_PID" 2>/dev/null || return 1
  read_proc_starttime_var "$HOLDER_PID" 2>/dev/null || return 1
  [ -n "$PROC_START" ] && [ "$PROC_START" = "$HOLDER_START" ] || return 1
  _mnts=$(readlink "/proc/$HOLDER_PID/ns/mnt" /proc/1/ns/mnt 2>/dev/null || true)
  case "$_mnts" in
    *"$NL"*)
      cur_mnt=${_mnts%%"$NL"*}
      init_mnt=${_mnts#*"$NL"}
      init_mnt=${init_mnt%%"$NL"*}
      ;;
    *) return 1 ;;
  esac
  case "$cur_mnt" in
    mnt:\[*\]) ;;
    *) return 1 ;;
  esac
  [ "$cur_mnt" = "$HOLDER_MNT" ] && [ "$cur_mnt" != "$init_mnt" ] || return 1
  _inos=$(stat -c '%d:%i' "$ROOTFS" "${ROOTFS%/*}" 2>/dev/null || true)
  case "$_inos" in
    *"$NL"*)
      cur_r=${_inos%%"$NL"*}
      cur_f=${_inos#*"$NL"}
      cur_f=${cur_f%%"$NL"*}
      ;;
    *) return 1 ;;
  esac
  [ -n "$cur_r" ] && [ "$cur_r" = "$HOLDER_ROOTFS_INO" ] && [ "$cur_f" = "$HOLDER_FILES_INO" ]
}

write_holder_info() {
  ensure_state_dir
  tmp_info="$STATE_DIR/.ns-holder.info.$$"
  {
    printf 'PID=%s\n' "$1"
    printf 'START=%s\n' "$2"
    printf 'MNT=%s\n' "$3"
    printf 'ROOTFS_INO=%s\n' "$4"
    printf 'FILES_INO=%s\n' "$5"
  } >"$tmp_info" 2>/dev/null || return 1
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$tmp_info" 2>/dev/null || true
  fi
  chmod 600 "$tmp_info" 2>/dev/null || true
  detect_app_ctx
  [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$tmp_info" 2>/dev/null || true
  mv -f "$tmp_info" "$HOLDER_INFO" 2>/dev/null || {
    rm -f "$tmp_info" 2>/dev/null || true
    return 1
  }
}

cleanup_orphan_global_mounts() {
  [ -r /proc/self/mountinfo ] || return 0
  r1=${ROOTFS%/}
  r2=${RAW_ROOTFS%/}
  has_global=0
  while IFS=' ' read -r _i _p _d _rt m _rs; do
    case "$m" in
      "$r1" | "$r1"/*) has_global=1; break ;;
    esac
    if [ -n "$r2" ] && [ "$r2" != "$r1" ]; then
      case "$m" in
        "$r2" | "$r2"/*) has_global=1; break ;;
      esac
    fi
  done </proc/self/mountinfo
  [ "$has_global" = "1" ] || return 0

  busy_pid=$(ls -ld /proc/[0-9]*/root /proc/[0-9]*/cwd 2>/dev/null | awk -v r1="$r1" -v r2="$r2" -v self="$$" '
    $(NF-1) == "->" {
      split($(NF-2), a, "/")
      p = a[3]
      if (p == "1" || p == self) next
      v = $NF
      gsub(/^\047|\047$/, "", v)
      if (v == r1 || index(v, r1 "/") == 1 || (r2 != "" && (v == r2 || index(v, r2 "/") == 1))) {
        print p
        exit
      }
    }
  ' || true)
  [ -n "$busy_pid" ] && return 0

  while IFS=' ' read -r _i _p _d _rt m _rs; do
    matched=0
    case "$m" in
      "$r1" | "$r1"/*) matched=1 ;;
    esac
    if [ "$matched" = "0" ] && [ -n "$r2" ] && [ "$r2" != "$r1" ]; then
      case "$m" in
        "$r2" | "$r2"/*) matched=1 ;;
      esac
    fi
    [ "$matched" = "1" ] && printf '%06d %s\n' "${#m}" "$m"
  done </proc/self/mountinfo | sort -r | while IFS=' ' read -r _len mp; do
    umount "$mp" 2>/dev/null || true
  done
}

normalize_storage_mode_var() {
  raw=${OMALAUNCHER_STORAGE_MODE:-shared}
  case "$raw" in
    shared | SHARED) STORAGE_MODE_NORM="shared" ;;
    rw | RW) STORAGE_MODE_NORM="rw" ;;
    ro | RO) STORAGE_MODE_NORM="ro" ;;
    off | OFF) STORAGE_MODE_NORM="off" ;;
    *)
      raw_lc=$(printf '%s' "$raw" | tr 'ABCDEFGHIJKLMNOPQRSTUVWXYZ' 'abcdefghijklmnopqrstuvwxyz')
      case "$raw_lc" in
        shared | rw | ro | off) STORAGE_MODE_NORM=$raw_lc ;;
        *)
          log_err "storage guard: unknown storage mode '$raw_lc'; defaulting to off"
          STORAGE_MODE_NORM="off"
          ;;
      esac
      ;;
  esac
}

normalize_storage_mode() {
  normalize_storage_mode_var
  printf '%s\n' "$STORAGE_MODE_NORM"
}

mount_storage() {
  verify_private_mount_ns || return 1
  mode=$(normalize_storage_mode)
  stamp_file="$ROOTFS/dev/.omalauncher-storage-mode"
  cur_mode=$(cat "$stamp_file" 2>/dev/null || true)
  sd_dst="$ROOTFS/sdcard"

  if [ "$cur_mode" = "$mode" ]; then
    case "$mode" in
      off)
        if ! is_mounted "$sd_dst"; then
          mkdir -p "$sd_dst" 2>/dev/null || true
          return 0
        fi
        ;;
      shared | rw)
        if is_mounted "$sd_dst"; then
          return 0
        fi
        ;;
      ro)
        if is_mounted "$sd_dst" && is_mount_readonly "$sd_dst"; then
          return 0
        fi
        ;;
    esac
  fi

  if is_mounted "$sd_dst"; then
    umount "$sd_dst" 2>/dev/null || umount -l "$sd_dst" 2>/dev/null || {
      log_err "storage guard: failed to unmount previous $sd_dst"
      return 1
    }
  fi

  mkdir -p "$sd_dst" 2>/dev/null || true
  if [ "$mode" = "off" ]; then
    printf 'off\n' >"$stamp_file" 2>/dev/null || true
    return 0
  fi

  cand_dir=""
  for cand in "$STORAGE_DIR" /mnt/user/0/emulated/0 /data/media/0; do
    [ -n "$cand" ] && [ -d "$cand" ] || continue
    cand_dir=$cand
    break
  done
  if [ -z "$cand_dir" ]; then
    printf 'off\n' >"$stamp_file" 2>/dev/null || true
    return 0
  fi

  case "$mode" in
    shared)
      src="$cand_dir/Omalauncher"
      mkdir -p "$src" 2>>"$LOG_FILE" || {
        log_err "storage guard: failed to create $src"
        return 1
      }
      if [ "$cand_dir" = "/data/media/0" ]; then
        chown 1023:1023 "$src" 2>/dev/null || true
        chmod 2770 "$src" 2>/dev/null || true
        cand_ctx=$(stat -c %C "$cand_dir" 2>/dev/null || true)
        [ -n "$cand_ctx" ] && chcon "$cand_ctx" "$src" 2>/dev/null || true
      fi
      mount -o bind "$src" "$sd_dst" 2>>"$LOG_FILE" || {
        log_err "storage guard: bind mount failed for shared ($src -> $sd_dst)"
        return 1
      }
      printf 'shared\n' >"$stamp_file" 2>/dev/null || true
      ;;
    rw)
      mount -o bind "$cand_dir" "$sd_dst" 2>>"$LOG_FILE" || {
        log_err "storage guard: bind mount failed for rw ($cand_dir -> $sd_dst)"
        return 1
      }
      printf 'rw\n' >"$stamp_file" 2>/dev/null || true
      ;;
    ro)
      mount -o bind "$cand_dir" "$sd_dst" 2>>"$LOG_FILE" || {
        log_err "storage guard: bind mount failed for ro ($cand_dir -> $sd_dst)"
        return 1
      }
      arch_mount -o remount,ro,bind "$sd_dst" 2>>"$LOG_FILE" \
        || /system/bin/mount -o remount,ro,bind "$sd_dst" 2>>"$LOG_FILE" \
        || true
      if ! is_mount_readonly "$sd_dst"; then
        umount "$sd_dst" 2>/dev/null || umount -l "$sd_dst" 2>/dev/null || true
        log_err "storage guard: failed to remount $sd_dst read-only; leaving unmounted"
        printf 'off\n' >"$stamp_file" 2>/dev/null || true
        return 1
      fi
      printf 'ro\n' >"$stamp_file" 2>/dev/null || true
      ;;
  esac
  return 0
}

bind_dir() {
  verify_private_mount_ns || return 1
  src=$1
  dst=$2
  fix_perms=$3
  [ -d "$src" ] || mkdir -p "$src" 2>>"$LOG_FILE" || true
  [ -d "$dst" ] || mkdir -p "$dst" 2>>"$LOG_FILE" || true
  if [ "$fix_perms" = "1" ] && [ -n "$APP_GID" ] && [ "$APP_GID" != "0" ]; then
    chgrp "$APP_GID" "$src" 2>/dev/null || true
    chmod g+rwxs "$src" 2>/dev/null || true
  elif [ "$fix_perms" = "2" ]; then
    chmod 1777 "$src" 2>/dev/null || true
  fi
  if ! is_mounted "$dst"; then
    mount -o bind "$src" "$dst" 2>>"$LOG_FILE" || {
      log_err "bind_dir failed: $src -> $dst"
      return 1
    }
  fi
  return 0
}

copy_dev_node() {
  node=$1
  [ -e "/dev/$node" ] || return 0
  target="$ROOTFS/dev/$node"
  if [ -d "/dev/$node" ]; then
    verify_private_mount_ns || return 1
    mkdir -p "$target" 2>/dev/null || return 0
    is_mounted "$target" || mount -o bind "/dev/$node" "$target" 2>>"$LOG_FILE" || true
  else
    [ -c "$target" ] || [ -b "$target" ] && return 0
    rm -f "$target" 2>/dev/null || true
    cp -a "/dev/$node" "$target" 2>>"$LOG_FILE" || true
  fi
}

sync_char_node() {
  src=$1
  dst=$2
  mode=$3
  [ -c "$src" ] || return 0
  src_dev=$(stat -c '%t:%T' "$src" 2>/dev/null || true)
  dst_dev=$(stat -c '%t:%T' "$dst" 2>/dev/null || true)
  if [ ! -c "$dst" ] || [ -z "$src_dev" ] || [ "$src_dev" != "$dst_dev" ]; then
    rm -f "$dst" 2>/dev/null || true
    cp -a "$src" "$dst" 2>>"$LOG_FILE" || true
  fi
  if [ -n "$mode" ] && [ -c "$dst" ]; then
    chmod "$mode" "$dst" 2>/dev/null || true
  fi
}

has_dev_node() {
  [ -c "$1" ] && return 0
  [ "${OMALAUNCHER_PROBE_GPU_ENV:-0}" = "1" ] && [ -e "$1" ]
}

ensure_gpu_dev_nodes() {
  if [ -e "$ROOTFS/dev/.omalauncher-gpu-ready" ]; then
    if [ -c "$ROOTFS/dev/mali0" ] || [ -c "$ROOTFS/dev/kgsl-3d0" ] || { [ ! -c "$HOST_DEV_DIR/mali0" ] && [ ! -c "$HOST_DEV_DIR/kgsl-3d0" ]; }; then
      return 0
    fi
  fi
  is_private_dev_tmpfs || return 0
  has_gpu=0
  for n in mali0 kgsl-3d0; do
    if [ -c "$HOST_DEV_DIR/$n" ]; then
      sync_char_node "$HOST_DEV_DIR/$n" "$ROOTFS/dev/$n" 666
      has_gpu=1
    fi
  done
  if [ "$has_gpu" = "1" ] && [ -d "$HOST_DEV_DIR/dma_heap" ] && ! is_mounted "$ROOTFS/dev/dma_heap"; then
    mkdir -p "$ROOTFS/dev/dma_heap" 2>/dev/null || true
    chmod 755 "$ROOTFS/dev/dma_heap" 2>/dev/null || true
    for dh in "$HOST_DEV_DIR/dma_heap"/*; do
      [ -c "$dh" ] || continue
      dh_name=${dh##*/}
      case "$dh_name" in
        system | system-uncached) sync_char_node "$dh" "$ROOTFS/dev/dma_heap/$dh_name" 666 ;;
        *) sync_char_node "$dh" "$ROOTFS/dev/dma_heap/$dh_name" "" ;;
      esac
    done
  fi
  : >"$ROOTFS/dev/.omalauncher-gpu-ready" 2>/dev/null || true
}

is_mali_csf() {
  has_dev_node "$HOST_DEV_DIR/mali0" || return 1
  mali_dev="$HOST_SYS_DIR/class/misc/mali0/device"
  if [ -e "$mali_dev/csg_scheduling_period" ] || [ -e "$mali_dev/firmware_config" ] || [ -e "$mali_dev/mcu_shader_pwroff_timeout" ]; then
    return 0
  fi
  if [ -r "$mali_dev/gpuinfo" ] && grep -Eq 'Mali-G(710|715|610|615|720|725)|Immortalis-G7' "$mali_dev/gpuinfo" 2>/dev/null; then
    return 0
  fi
  return 1
}

# Vulkan ICD override validation requires readable JSON pointing to an AArch64 ELF shared library.
validate_vulkan_override() {
  OVERRIDE_LIB=""
  [ "${OMA_VK_OVERRIDE:-1}" = "0" ] && return 1
  override_host="$ROOTFS$OVERRIDE_GUEST"
  [ -f "$override_host" ] && [ -r "$override_host" ] || return 1
  flat=$(tr '\r\n' '  ' <"$override_host" 2>/dev/null | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' || true)
  case "$flat" in
    \{*\} ) ;;
    *) return 1 ;;
  esac
  open_b=$(printf '%s' "$flat" | tr -cd '{' | wc -c)
  close_b=$(printf '%s' "$flat" | tr -cd '}' | wc -c)
  [ "$open_b" -gt 0 ] 2>/dev/null && [ "$open_b" -eq "$close_b" ] 2>/dev/null || return 1
  printf '%s' "$flat" | grep -Eq '"ICD"[[:space:]]*:[[:space:]]*\{.*"library_path"[[:space:]]*:' || return 1
  lib_path=$(printf '%s' "$flat" | sed -n 's/.*"library_path"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  [ -n "$lib_path" ] || return 1
  case "$lib_path" in
    *[[:space:]]* | *..*) return 1 ;;
    /*) ;;
    ./*) lib_path="/usr/local/share/omalauncher/vulkan-override/${lib_path#./}" ;;
    *) lib_path="/usr/local/share/omalauncher/vulkan-override/$lib_path" ;;
  esac
  lib_host="$ROOTFS$lib_path"
  [ -f "$lib_host" ] && [ -r "$lib_host" ] || return 1
  elf_hex=$(od -An -tx1 -N20 "$lib_host" 2>/dev/null | tr -s ' \t\r\n' ' ' | sed 's/^ //;s/ $//')
  case "$elf_hex" in
    "7f 45 4c 46 02 01 "*" 03 00 b7 00")
      OVERRIDE_LIB="$lib_path"
      return 0
      ;;
    *) return 1 ;;
  esac
}

append_zink_if_present() {
  if [ -r "$ROOTFS/usr/local/omalauncher-mesa/lib/libEGL_mesa.so" ] && [ -r "$ROOTFS/usr/local/share/glvnd/egl_vendor.d/50_mesa.json" ]; then
    RESOLVED_GRAPHICS_ENV="${RESOLVED_GRAPHICS_ENV}
MESA_LOADER_DRIVER_OVERRIDE=zink
GALLIUM_DRIVER=zink
LIBGL_DRIVERS_PATH=/usr/local/omalauncher-mesa/lib/dri
__EGL_VENDOR_LIBRARY_FILENAMES=/usr/local/share/glvnd/egl_vendor.d/50_mesa.json"
  fi
}

set_software_env() {
  RESOLVED_GRAPHICS_ENV="LIBGL_ALWAYS_SOFTWARE=1
VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.json
VK_DRIVER_FILES=/usr/share/vulkan/icd.d/lvp_icd.json"
}

resolve_graphics_env() {
  if validate_vulkan_override; then
    RESOLVED_GRAPHICS_ENV="VK_ICD_FILENAMES=$OVERRIDE_GUEST
VK_DRIVER_FILES=$OVERRIDE_GUEST
MESA_VK_WSI_DEBUG=sw"
    if is_mali_csf; then
      case "$OVERRIDE_LIB" in
        *panfrost* | *panvk*)
          RESOLVED_GRAPHICS_ENV="${RESOLVED_GRAPHICS_ENV}
PANVK_KBASE_TILER_IR=0
PANVK_KBASE_HEAP_CHUNKS=10,400"
          ;;
      esac
    fi
    append_zink_if_present
    return 0
  fi

  case "${OMALAUNCHER_GRAPHICS_ENV:-}" in
    *LIBGL_ALWAYS_SOFTWARE=1*)
      set_software_env
      return 0
      ;;
  esac

  panvk_icd="/usr/local/share/vulkan/icd.d/panfrost_icd.aarch64.json"
  if has_dev_node "$HOST_DEV_DIR/mali0" && [ -r "$ROOTFS$panvk_icd" ]; then
    RESOLVED_GRAPHICS_ENV="VK_ICD_FILENAMES=$panvk_icd
VK_DRIVER_FILES=$panvk_icd
MESA_VK_WSI_DEBUG=sw"
    if is_mali_csf; then
      RESOLVED_GRAPHICS_ENV="${RESOLVED_GRAPHICS_ENV}
PANVK_KBASE_TILER_IR=0
PANVK_KBASE_HEAP_CHUNKS=10,400"
    fi
    append_zink_if_present
    return 0
  fi

  turnip_icd="/usr/local/share/vulkan/icd.d/freedreno_icd.aarch64.json"
  if has_dev_node "$HOST_DEV_DIR/kgsl-3d0" && [ -r "$ROOTFS$turnip_icd" ]; then
    case "${OMALAUNCHER_GRAPHICS_ENV:-}" in
      *freedreno_icd.aarch64.json*)
        RESOLVED_GRAPHICS_ENV="VK_ICD_FILENAMES=$turnip_icd
VK_DRIVER_FILES=$turnip_icd
MESA_VK_WSI_DEBUG=sw"
        append_zink_if_present
        return 0
        ;;
    esac
  fi

  set_software_env
}

ensure_chrome_sandbox() {
  for sb in \
    "$ROOTFS/usr/lib/chromium/chrome-sandbox" \
    "$ROOTFS/usr/lib/ungoogled-chromium/chrome-sandbox" \
    "$ROOTFS"/opt/brave.com/*/chrome-sandbox \
    "$ROOTFS"/usr/lib/brave*/chrome-sandbox \
    "$ROOTFS"/opt/vivaldi*/vivaldi-sandbox \
    "$ROOTFS"/usr/lib/vivaldi*/vivaldi-sandbox \
    "$ROOTFS"/opt/google/chrome*/chrome-sandbox; do
    if [ -f "$sb" ]; then
      chown 0:0 "$sb" 2>/dev/null || true
      chmod 4755 "$sb" 2>/dev/null || true
    fi
  done
}

ensure_root_home_perms() {
  [ -d "$ROOTFS/root" ] && [ ! -L "$ROOTFS/root" ] || return 0
  owner_uid=0
  case "${APP_GID:-}" in
    '' | *[!0-9]*) ;;
    *) [ "$APP_GID" -gt 0 ] && owner_uid="$APP_GID" ;;
  esac
  detect_app_ctx
  app_ctx=$APP_MCS_CTX
  if [ "$owner_uid" -gt 0 ]; then
    chown "$owner_uid:$owner_uid" "$ROOTFS/root" 2>/dev/null || true
    for rdir in "$ROOTFS/root/.config" "$ROOTFS/root/.config/mise"; do
      if [ -d "$rdir" ] && [ ! -L "$rdir" ]; then
        chown "$owner_uid:$owner_uid" "$rdir" 2>/dev/null || true
        [ -n "$app_ctx" ] && chcon -h "$app_ctx" "$rdir" 2>/dev/null || true
      fi
    done
    if [ -f "$ROOTFS/root/.config/mise/config.toml" ] && [ ! -L "$ROOTFS/root/.config/mise/config.toml" ]; then
      chown "$owner_uid:$owner_uid" "$ROOTFS/root/.config/mise/config.toml" 2>/dev/null || true
      [ -n "$app_ctx" ] && chcon -h "$app_ctx" "$ROOTFS/root/.config/mise/config.toml" 2>/dev/null || true
    fi
    mkdir -p "$ROOTFS/root/.cache/omalauncher/voice-images" 2>/dev/null || true
    if [ -d "$ROOTFS/root/.cache" ] && [ ! -L "$ROOTFS/root/.cache" ]; then
      if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
        "$CHROOT_BIN" "$ROOTFS" /usr/bin/setfacl -m "u:${owner_uid}:rx" /root/.cache 2>/dev/null || true
      fi
      for vdir in "$ROOTFS/root/.cache/omalauncher" "$ROOTFS/root/.cache/omalauncher/voice-images"; do
        if [ -d "$vdir" ] && [ ! -L "$vdir" ]; then
          chown "$owner_uid:$owner_uid" "$vdir" 2>/dev/null || true
          chmod 770 "$vdir" 2>/dev/null || true
          [ -n "$app_ctx" ] && chcon -h "$app_ctx" "$vdir" 2>/dev/null || true
        fi
      done
    fi
  fi
  chmod 700 "$ROOTFS/root" 2>/dev/null || true
  [ -n "$app_ctx" ] && chcon -h "$app_ctx" "$ROOTFS/root" 2>/dev/null || true
}

ensure_shared_config() {
  SHARED_DIR="$ROOTFS/var/lib/omalauncher/config"
  mkdir -p "$SHARED_DIR" "$ROOTFS/root/.config" "$ROOTFS/home/alarm/.config" 2>/dev/null || true
  owner_uid=0
  case "${APP_GID:-}" in
    '' | *[!0-9]*) ;;
    *) [ "$APP_GID" -gt 0 ] && owner_uid="$APP_GID" ;;
  esac
  chown "${owner_uid}:961" "$SHARED_DIR" 2>/dev/null || true
  chmod 2775 "$SHARED_DIR" 2>/dev/null || true
  detect_app_ctx
  [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$SHARED_DIR" 2>/dev/null || true
  if [ -e "$SHARED_DIR/agent" ] || [ -L "$SHARED_DIR/agent" ]; then
    [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$SHARED_DIR/agent" 2>/dev/null || true
  fi
  ROOT_CFG="$ROOTFS/root/.config/omalauncher"
  if [ -d "$ROOT_CFG" ] && [ ! -L "$ROOT_CFG" ]; then
    for item in "$ROOT_CFG"/* "$ROOT_CFG"/.[!.]*; do
      [ -e "$item" ] || continue
      is_mounted "$item" && continue
      base=${item##*/}
      if [ ! -e "$SHARED_DIR/$base" ]; then
        cp -a "$item" "$SHARED_DIR/$base" 2>/dev/null || true
      fi
    done
    has_cfg_mount=0
    if [ -r /proc/self/mountinfo ]; then
      while IFS=' ' read -r _i _p _d _rt mp _rs; do
        case "$mp" in
          "$ROOT_CFG" | "$ROOT_CFG"/*)
            has_cfg_mount=1
            break
            ;;
        esac
      done </proc/self/mountinfo
    fi
    if [ "$has_cfg_mount" = "0" ]; then
      rm -rf "$ROOT_CFG" 2>/dev/null || true
      ln -sfn ../../var/lib/omalauncher/config "$ROOT_CFG" 2>/dev/null || true
    fi
  elif [ ! -L "$ROOT_CFG" ]; then
    ln -sfn ../../var/lib/omalauncher/config "$ROOT_CFG" 2>/dev/null || true
  fi
  [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$ROOT_CFG" 2>/dev/null || true
  if [ ! -L "$ROOTFS/home/alarm/.config/omalauncher" ]; then
    rm -rf "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
    ln -sfn ../../../var/lib/omalauncher/config "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
    chown -h 961:961 "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
  fi
  [ -n "$APP_MCS_CTX" ] && chcon -h "$APP_MCS_CTX" "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
  ensure_root_home_perms
  chown 961:961 "$ROOTFS/home/alarm" "$ROOTFS/home/alarm/.config" 2>/dev/null || true
}

setup_mounts() {
  ROOTFS=$(realpath "$RAW_ROOTFS" 2>/dev/null || printf '%s' "$RAW_ROOTFS")
  TMP_DIR=$(realpath "$TMP_DIR" 2>/dev/null || printf '%s' "$TMP_DIR")
  RUNTIME_DIR=$(realpath "$RUNTIME_DIR" 2>/dev/null || printf '%s' "$RUNTIME_DIR")
  mkdir -p "$TMP_DIR" 2>/dev/null || true
  if [ -z "${OMALAUNCHER_CHROOT_STATE_DIR:-}" ]; then
    case "$ROOTFS" in
      */*) STATE_DIR="${ROOTFS%/*}/chroot-state" ;;
      *) STATE_DIR="$TMP_DIR" ;;
    esac
  fi
  ensure_state_dir
  LOG_FILE="$STATE_DIR/chroot-err.log"
  verify_private_mount_ns || return 1

  LOCK_DIR="$STATE_DIR/.chroot-mount.lock"
  i=0
  while ! mkdir "$LOCK_DIR" 2>/dev/null; do
    lock_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null || true)
    if [ -n "$lock_pid" ] && ! kill -0 "$lock_pid" 2>/dev/null; then
      rm -rf "$LOCK_DIR" 2>/dev/null || true
      continue
    fi
    i=$((i + 1))
    if [ "$i" -ge 100 ]; then
      rm -rf "$LOCK_DIR" 2>/dev/null || true
      mkdir "$LOCK_DIR" 2>/dev/null || true
      break
    fi
    sleep 0.1 2>/dev/null || sleep 1
  done
  printf '%s\n' "$$" >"$LOCK_DIR/pid" 2>/dev/null || true
  trap 'rm -rf "$LOCK_DIR" 2>/dev/null || true' EXIT INT TERM

  if [ -e "$ROOTFS/dev/.omalauncher-ready" ] && [ -e "$ROOTFS/proc/self" ]; then
    rm -rf "$LOCK_DIR" 2>/dev/null || true
    trap - EXIT INT TERM
    return 0
  fi

  : >"$LOG_FILE" 2>/dev/null || true
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$LOG_FILE" 2>/dev/null || true
  fi
  chmod 600 "$LOG_FILE" 2>/dev/null || true

  mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev" "$ROOTFS/tmp" "$ROOTFS/run/user/0" 2>>"$LOG_FILE" || true

  if ! is_mounted "$ROOTFS" && ! is_mounted "$RAW_ROOTFS"; then
    mount -o bind "$ROOTFS" "$ROOTFS" 2>>"$LOG_FILE" || true
  fi
  if is_mounted "$ROOTFS"; then
    mount -o remount,bind,suid,dev "$ROOTFS" 2>>"$LOG_FILE" || true
  elif is_mounted "$RAW_ROOTFS"; then
    mount -o remount,bind,suid,dev "$RAW_ROOTFS" 2>>"$LOG_FILE" || true
  fi

  if ! is_mounted "$ROOTFS/proc"; then
    mount -t proc proc "$ROOTFS/proc" 2>>"$LOG_FILE" || mount -o bind /proc "$ROOTFS/proc" 2>>"$LOG_FILE" || {
      log_err "failed to mount $ROOTFS/proc"
      return 1
    }
  fi

  if ! is_mounted "$ROOTFS/sys"; then
    mount -t sysfs sysfs "$ROOTFS/sys" 2>>"$LOG_FILE" || mount -o bind /sys "$ROOTFS/sys" 2>>"$LOG_FILE" || true
  fi

  # Android /dev is a shared mount; a private tmpfs with copied/mknod device nodes avoids toybox losetup and host propagation.
  fresh_dev=0
  if ! is_mounted "$ROOTFS/dev"; then
    if mount -t tmpfs -o mode=755,nosuid tmpfs "$ROOTFS/dev" 2>>"$LOG_FILE"; then
      fresh_dev=1
      ln -sfn /proc/self/fd "$ROOTFS/dev/fd" 2>/dev/null || true
      ln -sfn /proc/self/fd/0 "$ROOTFS/dev/stdin" 2>/dev/null || true
      ln -sfn /proc/self/fd/1 "$ROOTFS/dev/stdout" 2>/dev/null || true
      ln -sfn /proc/self/fd/2 "$ROOTFS/dev/stderr" 2>/dev/null || true
      for n in null zero full random urandom tty ptmx ashmem mali0 kgsl-3d0 ion tun dri kvm vhost-vsock fuse loop-control; do
        copy_dev_node "$n"
      done
      mkdir -p "$ROOTFS/dev/net" 2>/dev/null || true
      [ -e "$ROOTFS/dev/tun" ] && ln -sfn ../tun "$ROOTFS/dev/net/tun" 2>/dev/null || true
      for lp in /dev/block/loop[0-9]*; do
        [ -b "$lp" ] && [ ! -e "$ROOTFS/dev/${lp#/dev/block/}" ] && cp -a "$lp" "$ROOTFS/dev/${lp#/dev/block/}" 2>/dev/null || true
      done
      mkdir -p /dev/bus "$ROOTFS/dev/bus" 2>/dev/null || true
      mount -o bind /dev/bus "$ROOTFS/dev/bus" 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/null" ] || mknod -m 666 "$ROOTFS/dev/null" c 1 3 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/zero" ] || mknod -m 666 "$ROOTFS/dev/zero" c 1 5 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/full" ] || mknod -m 666 "$ROOTFS/dev/full" c 1 7 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/random" ] || mknod -m 666 "$ROOTFS/dev/random" c 1 8 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/urandom" ] || mknod -m 666 "$ROOTFS/dev/urandom" c 1 9 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/tty" ] || mknod -m 666 "$ROOTFS/dev/tty" c 5 0 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/ptmx" ] || mknod -m 666 "$ROOTFS/dev/ptmx" c 5 2 2>>"$LOG_FILE" || true
    else
      mount -o bind /dev "$ROOTFS/dev" 2>>"$LOG_FILE" || {
        log_err "failed to mount $ROOTFS/dev"
        return 1
      }
      mount -o rslave "$ROOTFS/dev" 2>/dev/null || mount -o private "$ROOTFS/dev" 2>/dev/null || true
    fi
  fi

  ensure_gpu_dev_nodes

  mkdir -p "$ROOTFS/dev/pts" "$ROOTFS/dev/shm" 2>/dev/null || true
  if [ "$fresh_dev" = "1" ] || [ ! -e "$ROOTFS/dev/pts/ptmx" ] || ! is_mounted "$ROOTFS/dev/pts"; then
    mount -o bind /dev/pts "$ROOTFS/dev/pts" 2>>"$LOG_FILE" || {
      log_err "failed to bind /dev/pts -> $ROOTFS/dev/pts"
      return 1
    }
  fi

  bind_dir "$TMP_DIR" "$ROOTFS/tmp" 2 || return 1
  if [ "$fresh_dev" = "1" ] || ! is_mounted "$ROOTFS/dev/shm"; then
    mount -t tmpfs -o mode=1777,nosuid,nodev,size=512m tmpfs "$ROOTFS/dev/shm" 2>>"$LOG_FILE" \
      || bind_dir "$TMP_DIR" "$ROOTFS/dev/shm" 2 || true
  fi
  # Wayland and XDG clients expect XDG_RUNTIME_DIR to stay 0700 rather than group-writable.
  bind_dir "$RUNTIME_DIR" "$ROOTFS/run/user/0" 0 || return 1

  mount_storage || return 1

  if [ -n "$CJK_FONT" ] && [ -f "$CJK_FONT" ]; then
    dst_font="$ROOTFS/usr/share/fonts/android/NotoSansCJK-Regular.ttc"
    mkdir -p "$(dirname "$dst_font")" 2>/dev/null || true
    [ -f "$dst_font" ] || touch "$dst_font" 2>/dev/null || true
    is_mounted "$dst_font" || mount -o bind "$CJK_FONT" "$dst_font" 2>>"$LOG_FILE" || true
  fi

  ensure_shared_config

  data_binds_ok=1
  if [ -n "$DATA_BINDS" ]; then
    while IFS= read -r pair; do
      [ -n "$pair" ] || continue
      host_path=${pair%%:*}
      guest_path=${pair#*:}
      [ -n "$host_path" ] && [ -n "$guest_path" ] || continue
      case "$guest_path" in
        /root/.config/omalauncher/*)
          guest_path="/var/lib/omalauncher/config/${guest_path#/root/.config/omalauncher/}"
          ;;
      esac
      bind_dir "$host_path" "$ROOTFS$guest_path" 1 || data_binds_ok=0
    done <<EOF
$DATA_BINDS
EOF
  fi
  if [ "$data_binds_ok" = "1" ]; then
    : >"$ROOTFS/dev/.omalauncher-data-binds-v1" 2>/dev/null || true
  fi

  # proot --link2symlink stores targets under $ROOTFS/var/lib/proot/l2s; mirror that path inside chroot.
  if [ -d "$ROOTFS/var/lib/proot/l2s" ]; then
    for base in "$ROOTFS" "$RAW_ROOTFS"; do
      [ -n "$base" ] || continue
      l2s_parent="$ROOTFS$base/var/lib/proot"
      if [ ! -e "$l2s_parent/l2s" ]; then
        mkdir -p "$l2s_parent" 2>/dev/null || true
        ln -sfn /var/lib/proot/l2s "$l2s_parent/l2s" 2>/dev/null || true
      fi
    done
  fi

  ensure_chrome_sandbox
  : >"$ROOTFS/dev/.omalauncher-ready" 2>/dev/null || true

  rm -rf "$LOCK_DIR" 2>/dev/null || true
  trap - EXIT INT TERM
  return 0
}

# Android SELinux MCS blocks untrusted_app (proot/Wayland/MCP/agent-status) from accessing app_data_file:s0 files created by KSU chroot without the app's categories.
ensure_selinux_mcs() {
  ensure_state_dir
  LOCK_MCS="$STATE_DIR/.chroot-mcs.lock"
  i=0
  while ! mkdir "$LOCK_MCS" 2>/dev/null; do
    [ -e "$ROOTFS/dev/.omalauncher-ctx-ready" ] && return 0
    lock_pid=$(cat "$LOCK_MCS/pid" 2>/dev/null || true)
    if [ -n "$lock_pid" ] && ! kill -0 "$lock_pid" 2>/dev/null; then
      rm -rf "$LOCK_MCS" 2>/dev/null || true
      continue
    fi
    i=$((i + 1))
    if [ "$i" -ge 150 ]; then
      rm -rf "$LOCK_MCS" 2>/dev/null || true
      mkdir "$LOCK_MCS" 2>/dev/null || true
      break
    fi
    sleep 0.1 2>/dev/null || sleep 1
  done
  printf '%s\n' "$$" >"$LOCK_MCS/pid" 2>/dev/null || true
  trap 'rm -rf "$LOCK_MCS" 2>/dev/null || true' EXIT INT TERM
  if [ -e "$ROOTFS/dev/.omalauncher-ctx-ready" ]; then
    rm -rf "$LOCK_MCS" 2>/dev/null || true
    trap - EXIT INT TERM
    return 0
  fi

  APP_CTX=$(stat -c %C "$RUNTIME_DIR" 2>/dev/null || stat -c %C "$TMP_DIR" 2>/dev/null || true)
  case "$APP_CTX" in
    u:object_r:app_data_file:s0:c*)
      if [ "$(cat "$ROOTFS/var/lib/omalauncher-mcs" 2>/dev/null || true)" != "$APP_CTX" ]; then
        find "$ROOTFS" -xdev -user root -exec chcon -h "$APP_CTX" {} + 2>/dev/null || true
        chcon -Rh "$APP_CTX" "$TMP_DIR" "$RUNTIME_DIR" 2>/dev/null || true
        if [ -n "$DATA_BINDS" ]; then
          while IFS= read -r pair; do
            [ -n "$pair" ] || continue
            host_path=${pair%%:*}
            [ -d "$host_path" ] && chcon -Rh "$APP_CTX" "$host_path" 2>/dev/null || true
          done <<EOF
$DATA_BINDS
EOF
        fi
        mkdir -p "$ROOTFS/var/lib" 2>/dev/null || true
        printf '%s\n' "$APP_CTX" >"$ROOTFS/var/lib/omalauncher-mcs" 2>/dev/null || true
        chcon -h "$APP_CTX" "$ROOTFS/var/lib/omalauncher-mcs" 2>/dev/null || true
      fi
      chcon -h "$APP_CTX" "$LOG_FILE" 2>/dev/null || true
      CUR_CTX=$(tr -d '\0' </proc/self/attr/current 2>/dev/null || true)
      case "$CUR_CTX" in
        u:r:*:s0)
          CAND_CTX="${CUR_CTX%:s0}:${APP_CTX#u:object_r:*:}"
          if [ -x /system/bin/runcon ] && /system/bin/runcon "$CAND_CTX" /system/bin/true 2>/dev/null; then
            printf '%s\n' "$CAND_CTX" >"$ROOTFS/dev/.omalauncher-ctx" 2>/dev/null || true
          else
            rm -f "$ROOTFS/dev/.omalauncher-ctx" 2>/dev/null || true
          fi
          ;;
      esac
      ;;
  esac
  : >"$ROOTFS/dev/.omalauncher-ctx-ready" 2>/dev/null || true
  rm -rf "$LOCK_MCS" 2>/dev/null || true
  trap - EXIT INT TERM
}

ensure_wayland_sepolicy() {
  [ -e "$ROOTFS/dev/.omalauncher-wl-sepolicy-v5" ] && return 0
  TMPFS_RULE="allow untrusted_app tmpfs file { read write getattr map }"
  SELF_DOMAIN=$(sed -n 's/^u:r:\([a-zA-Z0-9_]*\):.*/\1/p' /proc/self/attr/current 2>/dev/null || true)
  ROOT_DOMAINS="ksu magisk apatch"
  case " $ROOT_DOMAINS " in
    *" $SELF_DOMAIN "*) ;;
    *)
      if [ -n "$SELF_DOMAIN" ]; then
        ROOT_DOMAINS="$ROOT_DOMAINS $SELF_DOMAIN"
      fi
      ;;
  esac
  SE_TOOLS=""
  add_se_tool() {
    case " $SE_TOOLS " in
      *" $1:$2 "*) return 0 ;;
    esac
    if [ -n "$SE_TOOLS" ]; then
      SE_TOOLS="$SE_TOOLS $1:$2"
    else
      SE_TOOLS="$1:$2"
    fi
  }
  for c in /data/adb/ap/bin/apd /data/adb/apd; do
    if [ -x "$c" ]; then
      add_se_tool apd "$c"
      break
    fi
  done
  for c in /data/adb/magisk/magiskpolicy; do
    if [ -x "$c" ]; then
      add_se_tool magisk "$c"
      break
    fi
  done
  for c in /data/adb/ksu/bin/ksud /data/adb/ksud; do
    if [ -x "$c" ]; then
      add_se_tool ksud "$c"
      break
    fi
  done
  [ -n "$SE_TOOLS" ] || return 0
  apply_se_rule() {
    _mode=$1
    _tool=$2
    _rule=$3
    case "$_mode" in
      apd) _out=$("$_tool" sepolicy --live "$_rule" 2>&1) ;;
      ksud) _out=$("$_tool" sepolicy patch "$_rule" 2>&1) ;;
      magisk) _out=$("$_tool" --live "$_rule" 2>&1) ;;
      *) return 1 ;;
    esac
    _rc=$?
    [ "$_rc" -eq 0 ] || return 1
    case "$_out" in
      *"Syntax error"* | *"Unknown action"* | *"Failed to"* | *"not supported"* | *"Permission denied"*) return 1 ;;
    esac
    return 0
  }
  TMPFS_OK=0
  for entry in $SE_TOOLS; do
    _mode=${entry%%:*}
    _tool=${entry#*:}
    _entry_ok=0
    if apply_se_rule "$_mode" "$_tool" "$TMPFS_RULE"; then
      TMPFS_OK=1
      _entry_ok=1
    fi
    if [ "$_entry_ok" -eq 1 ]; then
      for dom in $ROOT_DOMAINS; do
        apply_se_rule "$_mode" "$_tool" "allow untrusted_app $dom fd use" || true
        apply_se_rule "$_mode" "$_tool" "allow untrusted_app $dom fifo_file { read write getattr }" || true
      done
    fi
  done
  if [ "$TMPFS_OK" -eq 1 ]; then
    : >"$ROOTFS/dev/.omalauncher-wl-sepolicy-v5" 2>/dev/null || true
  fi
}

reopen_chroot_pty() {
  for fd in 0 1 2; do
    [ -t "$fd" ] || continue
    tty_link=$(readlink "/proc/self/fd/$fd" 2>/dev/null || true)
    case "$tty_link" in
      /dev/pts/[0-9]* | "$ROOTFS"/dev/pts/[0-9]* | "$RAW_ROOTFS"/dev/pts/[0-9]*)
        tty_num=${tty_link##*/}
        case "$tty_num" in
          *[!0-9]* | '') continue ;;
        esac
        real_tty="$HOST_DEV_DIR/pts/$tty_num"
        [ -c "$real_tty" ] || continue
        fd_rdev=$(stat -L -c '%t:%T' "/proc/self/fd/$fd" 2>/dev/null || true)
        [ "$fd_rdev" = "0:0" ] || continue
        ( : <>"$real_tty" ) 2>/dev/null || continue
        case "$fd" in
          0) exec 0<>"$real_tty" ;;
          1) exec 1<>"$real_tty" ;;
          2) exec 2<>"$real_tty" ;;
        esac
        ;;
    esac
  done
}

if [ "${OMALAUNCHER_PROBE_GPU_ENV:-0}" = "1" ]; then
  resolve_graphics_env
  printf '%s\n' "$RESOLVED_GRAPHICS_ENV"
  exit 0
fi

if [ "$NS_HOLDER_MODE" = "1" ]; then
  write_holder_ready() {
    [ -n "$HOLDER_READY_FILE" ] || return 0
    rtmp="${HOLDER_READY_FILE}.tmp.$$"
    printf '%s\n' "$1" >"$rtmp" 2>/dev/null || return 0
    mv -f "$rtmp" "$HOLDER_READY_FILE" 2>/dev/null || rm -f "$rtmp" 2>/dev/null || true
  }

  make_rslave_root || true
  if ! verify_private_mount_ns || ! setup_mounts; then
    write_holder_ready "FAIL"
    exit 1
  fi

  HOLDER_MNT=$(readlink /proc/self/ns/mnt 2>/dev/null || true)
  HOLDER_START=$(read_proc_starttime "$$" 2>/dev/null || true)
  ROOTFS_INO=$(stat -c '%d:%i' "$ROOTFS" 2>/dev/null || true)
  FILES_INO=$(stat -c '%d:%i' "${ROOTFS%/*}" 2>/dev/null || true)
  if [ -z "$HOLDER_MNT" ] || [ -z "$HOLDER_START" ] || [ -z "$ROOTFS_INO" ] || [ -z "$FILES_INO" ] || ! write_holder_info "$$" "$HOLDER_START" "$HOLDER_MNT" "$ROOTFS_INO" "$FILES_INO"; then
    log_err "mount guard: failed to record namespace holder metadata"
    write_holder_ready "FAIL"
    exit 1
  fi
  write_holder_ready "OK $$"

  interval=${OMALAUNCHER_WATCHDOG_INTERVAL:-15}
  idle_ticks=${OMALAUNCHER_IDLE_TICKS:-40}
  idle=0
  sp=""
  trap '[ -n "$sp" ] && kill "$sp" 2>/dev/null || true; exit 0' TERM INT HUP
  while :; do
    sleep "$interval" &
    sp=$!
    wait "$sp" 2>/dev/null || true
    sp=""
    cur_r=$(stat -c '%d:%i' "$ROOTFS" 2>/dev/null || true)
    cur_f=$(stat -c '%d:%i' "${ROOTFS%/*}" 2>/dev/null || true)
    if [ ! -d "$ROOTFS" ] || [ -z "$cur_r" ] || [ "$cur_r" != "$ROOTFS_INO" ] || [ "$cur_f" != "$FILES_INO" ]; then
      kill_ns_processes "$HOLDER_MNT" "$$"
      rm -f "$HOLDER_INFO" 2>/dev/null || true
      exit 0
    fi
    ns_users=$(ls -ld /proc/[0-9]*/ns/mnt 2>/dev/null | awk -v t="$HOLDER_MNT" '
      $(NF-1) == "->" {
        v = $NF
        gsub(/^\047|\047$/, "", v)
        if (v == t) c++
      }
      END { print c + 0 }
    ')
    if [ "${ns_users:-0}" -le 1 ]; then
      idle=$((idle + 1))
      if [ "$idle" -ge "$idle_ticks" ]; then
        rm -f "$HOLDER_INFO" 2>/dev/null || true
        exit 0
      fi
    else
      idle=0
    fi
  done
fi

if [ "${OMALAUNCHER_IN_NS:-0}" != "1" ]; then
  UNSHARE_BIN=/system/bin/unshare
  [ -x "$UNSHARE_BIN" ] || UNSHARE_BIN=$(command -v unshare 2>/dev/null || true)
  NSENTER_BIN=/system/bin/nsenter
  [ -x "$NSENTER_BIN" ] || NSENTER_BIN=$(command -v nsenter 2>/dev/null || true)
  if [ -z "$UNSHARE_BIN" ] || [ ! -x "$UNSHARE_BIN" ] || [ -z "$NSENTER_BIN" ] || [ ! -x "$NSENTER_BIN" ]; then
    log_err "mount guard: unshare/nsenter missing in PATH=$PATH"
    exit 1
  fi
  SETSID_BIN=/system/bin/setsid
  [ -x "$SETSID_BIN" ] || SETSID_BIN=$(command -v setsid 2>/dev/null || true)

  if ! holder_is_valid; then
    ensure_state_dir
    bootstrap_holder() {
      if holder_is_valid; then
        return 0
      fi
      rm -f "$HOLDER_INFO" 2>/dev/null || true
      cleanup_orphan_global_mounts
      READY_FILE="$STATE_DIR/.ns-holder-ready.$$"
      rm -f "$READY_FILE" 2>/dev/null || true
      if [ -n "$SETSID_BIN" ] && [ -x "$SETSID_BIN" ]; then
        "$SETSID_BIN" "$UNSHARE_BIN" -m /system/bin/sh "$0" --ns-holder "$READY_FILE" "$@" </dev/null >/dev/null 2>&1 9>&- &
      else
        "$UNSHARE_BIN" -m /system/bin/sh "$0" --ns-holder "$READY_FILE" "$@" </dev/null >/dev/null 2>&1 9>&- &
      fi
      h_spawn=$!
      wi=0
      ready_val=""
      while [ "$wi" -lt 150 ]; do
        if [ -r "$READY_FILE" ]; then
          read -r ready_val <"$READY_FILE" 2>/dev/null || true
          [ -n "$ready_val" ] && break
        fi
        if ! kill -0 "$h_spawn" 2>/dev/null; then
          [ -r "$READY_FILE" ] && read -r ready_val <"$READY_FILE" 2>/dev/null || true
          break
        fi
        wi=$((wi + 1))
        sleep 0.1 2>/dev/null || sleep 1
      done
      rm -f "$READY_FILE" 2>/dev/null || true
      case "$ready_val" in
        OK\ *) return 0 ;;
        *)
          log_err "mount guard: private mount namespace holder failed ($ready_val)"
          return 1
          ;;
      esac
    }

    if command -v flock >/dev/null 2>&1; then
      (
        flock -x 9
        bootstrap_holder "$@"
      ) 9>"$STATE_DIR/.chroot-ns.lock" || exit 1
    else
      ns_lock="$STATE_DIR/.chroot-ns-dir.lock"
      li=0
      while ! mkdir "$ns_lock" 2>/dev/null; do
        lpid=$(cat "$ns_lock/pid" 2>/dev/null || true)
        if [ -n "$lpid" ] && ! kill -0 "$lpid" 2>/dev/null; then
          rm -rf "$ns_lock" 2>/dev/null || true
          continue
        fi
        li=$((li + 1))
        [ "$li" -ge 150 ] && break
        sleep 0.1 2>/dev/null || sleep 1
      done
      printf '%s\n' "$$" >"$ns_lock/pid" 2>/dev/null || true
      trap 'rm -rf "$ns_lock" 2>/dev/null || true' EXIT INT TERM
      bootstrap_holder "$@" || exit 1
      rm -rf "$ns_lock" 2>/dev/null || true
      trap - EXIT INT TERM
    fi

    if ! holder_is_valid; then
      log_err "mount guard: namespace holder invalid after bootstrap"
      exit 1
    fi
  fi

  export OMALAUNCHER_IN_NS=1
  export OMALAUNCHER_ROOTFS_REAL="$ROOTFS"
  exec "$NSENTER_BIN" -t "$HOLDER_PID" -m -- /system/bin/sh "$0" "$@"
fi

verify_private_mount_ns || exit 1

if [ ! -e "$ROOTFS/dev/.omalauncher-ready" ] || [ ! -e "$ROOTFS/proc/self" ]; then
  setup_mounts || exit 1
else
  ensure_gpu_dev_nodes
  normalize_storage_mode_var
  desired_storage=$STORAGE_MODE_NORM
  cur_storage=""
  [ -r "$ROOTFS/dev/.omalauncher-storage-mode" ] && IFS= read -r cur_storage <"$ROOTFS/dev/.omalauncher-storage-mode" 2>/dev/null || true
  if [ "$cur_storage" != "$desired_storage" ]; then
    ensure_state_dir
    if command -v flock >/dev/null 2>&1; then
      (
        flock -x 9
        mount_storage
      ) 9>"$STATE_DIR/.chroot-storage.lock" || exit 1
    else
      mount_storage || exit 1
    fi
  fi
  if [ -n "$DATA_BINDS" ] && [ ! -e "$ROOTFS/dev/.omalauncher-data-binds-v1" ]; then
    ensure_shared_config
    data_binds_ok=1
    while IFS= read -r pair; do
      [ -n "$pair" ] || continue
      host_path=${pair%%:*}
      guest_path=${pair#*:}
      [ -n "$host_path" ] && [ -n "$guest_path" ] || continue
      case "$guest_path" in
        /root/.config/omalauncher/*)
          guest_path="/var/lib/omalauncher/config/${guest_path#/root/.config/omalauncher/}"
          ;;
      esac
      bind_dir "$host_path" "$ROOTFS$guest_path" 1 || data_binds_ok=0
    done <<EOF
$DATA_BINDS
EOF
    if [ "$data_binds_ok" = "1" ]; then
      : >"$ROOTFS/dev/.omalauncher-data-binds-v1" 2>/dev/null || true
    fi
  fi
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-ctx-ready" ]; then
  ensure_selinux_mcs
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-wl-sepolicy-v5" ]; then
  ensure_wayland_sepolicy
fi

CHROOT_BIN=/system/bin/chroot
if [ ! -x "$CHROOT_BIN" ]; then
  CHROOT_BIN=$(command -v chroot 2>/dev/null || true)
  if [ -z "$CHROOT_BIN" ]; then
    for c in /sbin/chroot /debug_ramdisk/chroot; do
      if [ -x "$c" ]; then
        CHROOT_BIN=$c
        break
      fi
    done
  fi
fi
if [ -z "$CHROOT_BIN" ] || [ ! -x "$CHROOT_BIN" ]; then
  log_err "chroot binary not found in PATH=$PATH"
  exit 127
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-cfg-acl-v1" ] && [ -d "$ROOTFS/var/lib/omalauncher/config" ]; then
  if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
    "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
      appgid=$1
      d="/var/lib/omalauncher/config"
      [ -d "$d" ] || exit 0
      /usr/bin/setfacl -R -m "u:961:rwX,g:961:rwX" "$d" 2>/dev/null || true
      find "$d" -type d -exec /usr/bin/setfacl -m "d:u:961:rwX,d:g:961:rwX" {} + 2>/dev/null || true
      if [ "${appgid:-0}" -gt 0 ] 2>/dev/null; then
        /usr/bin/setfacl -R -m "u:${appgid}:rwX,g:${appgid}:rwX" "$d" 2>/dev/null || true
        find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${appgid}:rwX,d:g:${appgid}:rwX" {} + 2>/dev/null || true
      fi
    ' _ "$APP_GID" 2>/dev/null || true
  fi
  : >"$ROOTFS/dev/.omalauncher-cfg-acl-v1" 2>/dev/null || true
fi

ALARM_UID=961
ALARM_GID=961

ensure_guest_ids() {
  [ -d "$ROOTFS/etc" ] || return 0
  need_ids=0
  grep -q "^alarm:" "$ROOTFS/etc/passwd" 2>/dev/null || need_ids=1
  grep -q "^alarm:" "$ROOTFS/etc/group" 2>/dev/null || need_ids=1
  grep -q ":3003:" "$ROOTFS/etc/group" 2>/dev/null || need_ids=1
  grep -q ":1023:" "$ROOTFS/etc/group" 2>/dev/null || need_ids=1
  [ "$need_ids" -eq 0 ] && return 0

  write_guest_ids() {
    if ! grep -q "^alarm:" "$ROOTFS/etc/passwd" 2>/dev/null; then
      printf 'alarm:x:%s:%s::/home/alarm:/bin/bash\n' "$ALARM_UID" "$ALARM_GID" >>"$ROOTFS/etc/passwd" 2>/dev/null || true
    fi
    if ! grep -q "^alarm:" "$ROOTFS/etc/group" 2>/dev/null; then
      printf 'alarm:x:%s:\n' "$ALARM_GID" >>"$ROOTFS/etc/group" 2>/dev/null || true
    fi
    if ! grep -q ":3003:" "$ROOTFS/etc/group" 2>/dev/null; then
      printf 'aid_inet:x:3003:\n' >>"$ROOTFS/etc/group" 2>/dev/null || true
    fi
    if ! grep -q ":1023:" "$ROOTFS/etc/group" 2>/dev/null; then
      printf 'aid_media_rw:x:1023:\n' >>"$ROOTFS/etc/group" 2>/dev/null || true
    fi
  }

  if command -v flock >/dev/null 2>&1; then
    (
      flock -x 9
      write_guest_ids
    ) 9>>"$ROOTFS/etc/.oma-passwd.lock" 2>/dev/null || true
  else
    ensure_state_dir
    passwd_lock="$STATE_DIR/.passwd.lock"
    li=0
    while ! mkdir "$passwd_lock" 2>/dev/null; do
      lpid=$(cat "$passwd_lock/pid" 2>/dev/null || true)
      if [ -n "$lpid" ] && ! kill -0 "$lpid" 2>/dev/null; then
        rm -rf "$passwd_lock" 2>/dev/null || true
        continue
      fi
      li=$((li + 1))
      if [ "$li" -ge 100 ]; then
        rm -rf "$passwd_lock" 2>/dev/null || true
        mkdir "$passwd_lock" 2>/dev/null || true
        break
      fi
      sleep 0.1 2>/dev/null || sleep 1
    done
    printf '%s\n' "$$" >"$passwd_lock/pid" 2>/dev/null || true
    write_guest_ids
    rm -rf "$passwd_lock" 2>/dev/null || true
  fi
}

GUEST_HOME="/root"
GUEST_XDG_RUNTIME_DIR="/run/user/0"
USER_NAME="root"
ALARM_GROUPS="961,3003,1023"
if [ "${OMALAUNCHER_RUN_AS_ALARM:-0}" = "1" ]; then
  if [ ! -x "$ROOTFS/usr/bin/setpriv" ]; then
    log_err "cannot drop uid for guest app"
    exit 1
  fi
  USER_NAME="alarm"
  GUEST_HOME="/home/alarm"
  GUEST_XDG_RUNTIME_DIR="/run/user/$ALARM_UID"
  ALARM_RUN="$ROOTFS$GUEST_XDG_RUNTIME_DIR"
  ALARM_STAMP="$ROOTFS/dev/.omalauncher-alarm-ready"
  if [ -r "$ALARM_STAMP" ] && [ -d "$ALARM_RUN" ] && [ -e "$ROOTFS/dev/.omalauncher-uid-fixed-v8" ]; then
    IFS= read -r _saved_groups <"$ALARM_STAMP" 2>/dev/null || _saved_groups=""
    [ -n "$_saved_groups" ] && ALARM_GROUPS=$_saved_groups
    need_sock_acl=0
    for s in "$ROOTFS"/run/user/0/wayland-* "$ROOTFS"/run/user/0/pipewire-* "$ROOTFS"/run/user/0/bus "$ROOTFS"/run/user/0/sway-ipc.*.sock "$ROOTFS"/run/user/0/phone.sock; do
      case "$s" in
        *.lock) continue ;;
      esac
      if [ -S "$s" ]; then
        s_base=${s##*/}
        if [ ! -L "$ALARM_RUN/$s_base" ] || [ "$s" -nt "$ALARM_STAMP" ]; then
          ln -sfn "/run/user/0/$s_base" "$ALARM_RUN/$s_base" 2>/dev/null || true
          chown -h "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/$s_base" 2>/dev/null || true
          need_sock_acl=1
        fi
      fi
    done
    if [ -S "$ROOTFS/run/user/0/pulse/native" ]; then
      if [ ! -L "$ALARM_RUN/pulse/native" ] || [ "$ROOTFS/run/user/0/pulse/native" -nt "$ALARM_STAMP" ]; then
        mkdir -p "$ALARM_RUN/pulse" 2>/dev/null || true
        chown "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/pulse" 2>/dev/null || true
        chmod 700 "$ALARM_RUN/pulse" 2>/dev/null || true
        ln -sfn /run/user/0/pulse/native "$ALARM_RUN/pulse/native" 2>/dev/null || true
        chown -h "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/pulse/native" 2>/dev/null || true
        need_sock_acl=1
      fi
    fi
    if [ "$need_sock_acl" = "1" ]; then
      if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
        "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
          auid=$1
          for d in /run/user /run/user/0 /run/user/0/pulse; do
            [ -e "$d" ] && /usr/bin/setfacl -m "u:${auid}:x" "$d" 2>/dev/null || true
          done
          [ -d /run/user/0/agent-status-replies ] && /usr/bin/setfacl -m "u:${auid}:rx" /run/user/0/agent-status-replies 2>/dev/null || true
          for s in /run/user/0/wayland-* /run/user/0/pipewire-* /run/user/0/bus /run/user/0/sway-ipc.*.sock /run/user/0/phone.sock /run/user/0/pulse/native; do
            case "$s" in *.lock) continue ;; esac
            [ -S "$s" ] && /usr/bin/setfacl -m "u:${auid}:rw" "$s" 2>/dev/null || true
          done
        ' _ "$ALARM_UID" 2>/dev/null || true
      fi
      printf '%s\n' "$ALARM_GROUPS" >"$ALARM_STAMP" 2>/dev/null || true
    fi
  else
    ensure_guest_ids
    ensure_shared_config
    if [ -r "$ROOTFS/etc/group" ]; then
      wheel_gid=$(awk -F: '$1 == "wheel" { print $3; exit }' "$ROOTFS/etc/group" 2>/dev/null || true)
      case "$wheel_gid" in
        '' | *[!0-9]*) ;;
        *) ALARM_GROUPS="$ALARM_GROUPS,$wheel_gid" ;;
      esac
    fi
    mkdir -p "$ALARM_RUN" "$ROOTFS/home/alarm/.config" "$ROOTFS/home/alarm/.local/share/pki" "$ROOTFS/home/alarm/.cache" "$ROOTFS/home/alarm/Downloads" 2>/dev/null || true
    chown "$ALARM_UID:$ALARM_GID" "$ALARM_RUN" "$ROOTFS/home/alarm" "$ROOTFS/home/alarm/.config" "$ROOTFS/home/alarm/.local" "$ROOTFS/home/alarm/.local/share" "$ROOTFS/home/alarm/.local/share/pki" "$ROOTFS/home/alarm/.cache" "$ROOTFS/home/alarm/Downloads" 2>/dev/null || true
    chmod 700 "$ALARM_RUN" 2>/dev/null || true
    for s in "$ROOTFS"/run/user/0/wayland-* "$ROOTFS"/run/user/0/pipewire-* "$ROOTFS"/run/user/0/bus "$ROOTFS"/run/user/0/sway-ipc.*.sock "$ROOTFS"/run/user/0/phone.sock; do
      case "$s" in
        *.lock) continue ;;
      esac
      if [ -S "$s" ]; then
        s_base=${s##*/}
        ln -sfn "/run/user/0/$s_base" "$ALARM_RUN/$s_base" 2>/dev/null || true
        chown -h "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/$s_base" 2>/dev/null || true
      fi
    done
    if [ -S "$ROOTFS/run/user/0/pulse/native" ]; then
      mkdir -p "$ALARM_RUN/pulse" 2>/dev/null || true
      chown "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/pulse" 2>/dev/null || true
      chmod 700 "$ALARM_RUN/pulse" 2>/dev/null || true
      ln -sfn /run/user/0/pulse/native "$ALARM_RUN/pulse/native" 2>/dev/null || true
      chown -h "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/pulse/native" 2>/dev/null || true
    fi
    if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
      "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
        auid=$1
        for d in /run/user /run/user/0 /run/user/0/pulse; do
          [ -e "$d" ] && /usr/bin/setfacl -m "u:${auid}:x" "$d" 2>/dev/null || true
        done
        [ -d /run/user/0/agent-status-replies ] && /usr/bin/setfacl -m "u:${auid}:rx" /run/user/0/agent-status-replies 2>/dev/null || true
        for s in /run/user/0/wayland-* /run/user/0/pipewire-* /run/user/0/bus /run/user/0/sway-ipc.*.sock /run/user/0/phone.sock /run/user/0/pulse/native; do
          case "$s" in *.lock) continue ;; esac
          [ -S "$s" ] && /usr/bin/setfacl -m "u:${auid}:rw" "$s" 2>/dev/null || true
        done
      ' _ "$ALARM_UID" 2>/dev/null || true
    fi
    if [ ! -e "$ROOTFS/dev/.omalauncher-uid-fixed-v8" ]; then
      ensure_chrome_sandbox
      ensure_root_home_perms
      for d in "$ROOTFS/home/alarm" "$ROOTFS/home/alarm/.config" "$ROOTFS/home/alarm/.local" "$ROOTFS/home/alarm/.local/share" "$ROOTFS/home/alarm/.local/share/pki" "$ROOTFS/home/alarm/.cache" "$ROOTFS/home/alarm/Downloads"; do
        [ -e "$d" ] && find "$d" -user 0 -exec chown -h "$ALARM_UID:$ALARM_GID" {} + 2>/dev/null || true
      done
      if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
        "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
          auid=$1; agid=$2; appgid=$3
          d="/var/lib/omalauncher/config"
          if [ -d "$d" ]; then
            /usr/bin/setfacl -R -m "u:${auid}:rwX,g:${agid}:rwX" "$d" 2>/dev/null || true
            find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${auid}:rwX,d:g:${agid}:rwX" {} + 2>/dev/null || true
            if [ "${appgid:-0}" -gt 0 ] 2>/dev/null; then
              /usr/bin/setfacl -R -m "u:${appgid}:rwX,g:${appgid}:rwX" "$d" 2>/dev/null || true
              find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${appgid}:rwX,d:g:${appgid}:rwX" {} + 2>/dev/null || true
            fi
          fi
          for d in /home/alarm/Downloads /home/alarm/.cache /home/alarm/.local/share/pki; do
            if [ -d "$d" ]; then
              /usr/bin/setfacl -R -m "u:${auid}:rwX,g:${agid}:rwX" "$d" 2>/dev/null || true
              find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${auid}:rwX,d:g:${agid}:rwX" {} + 2>/dev/null || true
            fi
          done
        ' _ "$ALARM_UID" "$ALARM_GID" "$APP_GID" 2>/dev/null || true
      fi
      : >"$ROOTFS/dev/.omalauncher-uid-fixed-v8" 2>/dev/null || true
    fi
    printf '%s\n' "$ALARM_GROUPS" >"$ALARM_STAMP" 2>/dev/null || true
  fi
fi

umask 0002
set -- \
  HOME="$GUEST_HOME" \
  USER="$USER_NAME" \
  LANG="C.UTF-8" \
  TZ="${OMALAUNCHER_TZ:-UTC}" \
  TERM="xterm-256color" \
  PATH="/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:${GUEST_HOME}/.local/bin:${GUEST_HOME}/.local/share/mise/shims" \
  MISE_NPM_PACKAGE_MANAGER="npm" \
  DISABLE_AUTOUPDATER="1" \
  OPENCODE_DISABLE_AUTOUPDATE="1" \
  GROK_DISABLE_AUTOUPDATER="1" \
  BROWSER="xdg-open" \
  EDITOR="${OMALAUNCHER_EDITOR:-omarchy-edit}" \
  VISUAL="${OMALAUNCHER_EDITOR:-omarchy-edit}" \
  XDG_RUNTIME_DIR="$GUEST_XDG_RUNTIME_DIR" \
  DBUS_SESSION_BUS_ADDRESS="${OMALAUNCHER_DBUS:-unix:path=/run/user/0/bus}" \
  PULSE_SERVER="unix:/run/user/0/pulse/native" \
  GIT_CONFIG_COUNT="1" \
  GIT_CONFIG_KEY_0="safe.directory" \
  GIT_CONFIG_VALUE_0="*" \
  WAYLAND_DISPLAY="${OMALAUNCHER_WAYLAND:-wayland-0}" \
  XDG_SESSION_TYPE="wayland" \
  GDK_BACKEND="wayland" \
  QT_QPA_PLATFORM="wayland" \
  MOZ_ENABLE_WAYLAND="1" \
  SDL_VIDEODRIVER="wayland" \
  OMALAUNCHER_ROOT="ksu" \
  OMALAUNCHER_ROOT_PROVIDER="${OMALAUNCHER_ROOT_PROVIDER:-ksu}"

resolve_graphics_env
if [ -n "$RESOLVED_GRAPHICS_ENV" ]; then
  old_ifs=$IFS
  IFS='
'
  for kv in $RESOLVED_GRAPHICS_ENV; do
    if [ -n "$kv" ]; then
      set -- "$@" "$kv"
    fi
  done
  IFS=$old_ifs
fi

reopen_chroot_pty

TARGET_CTX=""
if [ -r "$ROOTFS/dev/.omalauncher-ctx" ]; then
  read -r TARGET_CTX <"$ROOTFS/dev/.omalauncher-ctx" 2>/dev/null || true
fi
if [ "$USER_NAME" = "alarm" ]; then
  if [ -n "$TARGET_CTX" ] && [ -x /system/bin/runcon ]; then
    exec /system/bin/runcon "$TARGET_CTX" "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /usr/bin/setpriv --reuid="$ALARM_UID" --regid="$ALARM_GID" --groups="$ALARM_GROUPS" /bin/sh -c 'cd "$HOME" 2>/dev/null || cd /; exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
  fi
  exec "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /usr/bin/setpriv --reuid="$ALARM_UID" --regid="$ALARM_GID" --groups="$ALARM_GROUPS" /bin/sh -c 'cd "$HOME" 2>/dev/null || cd /; exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
fi
if [ -n "$TARGET_CTX" ] && [ -x /system/bin/runcon ]; then
  exec /system/bin/runcon "$TARGET_CTX" "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /bin/sh -c 'cd /root && exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
fi
exec "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /bin/sh -c 'cd /root && exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
