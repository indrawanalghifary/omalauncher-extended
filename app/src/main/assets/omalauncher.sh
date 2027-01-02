#!/bin/bash
# omalauncher: the phone's location, calendar, AirPods and battery as JSON,
# notifications and Android's share sheet, and the phone folders the user let
# Linux reach, for agents and scripts (see PhoneBridge.kt). Only what the launcher was already allowed; nothing here
# asks. Drops a request into the launcher's inbox and waits.
# /usr/local/bin/phone, its name until 0.20, runs this too.
set -u
inbox=${OMALAUNCHER_INBOX:-/run/user/0/phone}

usage() {
  local out=2 code=2
  [ "${1-}" = help ] && out=1 code=0
  cat >&$out <<USAGE
usage: omalauncher location       {lat, lon, accuracy (metres), time}, approximate
       omalauncher calendar [days]
                                  the events still to come from today on, 14 days
                                  unless given: [{id, eventId, title, start, end,
                                  allDay, calendar, color, location}]
       omalauncher airpods        the connected AirPods: batteries, mode, settings
       omalauncher airpods <control> [value]
                                  off, anc, transparency, adaptive, next;
                                  conversation, oneBud, earDetection [on|off];
                                  adaptiveLevel <0-100>
       omalauncher battery        {level, charging, status, plugged, saver,
                                  temp, voltage, health, technology, cycles}
       omalauncher notify <title> [text]
                                  a notification on the phone (tapped, it opens
                                  the home screen); prints nothing
       omalauncher share <file>...
                                  Android's share sheet for the files, for the
                                  user to pick an app; prints nothing
       omalauncher folders        the phone folders you can reach: [{name}]; the
                                  user adds them in the launcher's settings
                                  (permissions)
       omalauncher ls [folder[/path]]
                                  what's in one: [{name, dir, size, modified}]
       omalauncher get <folder/path>... <dest>
                                  copies phone files or folders into Linux, as
                                  cp -r does; prints the paths written
       omalauncher put <file>... <folder[/path]>
                                  copies Linux files or folders into a phone
                                  folder, as cp -r does, leaving out links inside
                                  a folder; prints the paths written
       omalauncher pick [dir]     Android's file picker, for the user to choose
                                  files from anywhere on the phone (Download
                                  too); copies them into dir (~/Downloads) and
                                  prints their paths
       omalauncher devices        the connected devices (other phones, Omarchy
                                  computers), both ways: [{id, name, follows,
                                  theme, background, widgets}]; follows is "this
                                  phone" or "it". widgets: the synced ones
       omalauncher devices sync <device> theme|background on|off
       omalauncher devices sync <device> widget <name> on|off
                                  what syncs with one (by name or id); prints
                                  the list again
       omalauncher devices disconnect <device>
       omalauncher devices connect
                                  shows a code on the phone's screen for the
                                  user to scan with the other device, which asks
                                  them; the user confirms there, not you
       omalauncher-sync call <request>...
                                  a request to a device this phone follows, as
                                  JSON (omalauncher-sync --help lists them)
       omalauncher install [--grant] <apk>
                                  installs an Android APK via KernelSU root
       omalauncher uninstall <pkg>
                                  uninstalls an Android package via KernelSU root
       omalauncher forcestop <pkg>
                                  force-stops an Android app via KernelSU root
       omalauncher freeze <pkg>   disables (freezes) an Android app via KernelSU root
       omalauncher unfreeze <pkg> re-enables an Android app via KernelSU root
       omalauncher toggle <wifi|bluetooth|data|airplane|saver|nfc> [on|off]
                                  toggles a phone radio or mode via KernelSU root
       omalauncher root [diag]    {available, chroot} KernelSU root status (diag tests chroot)
       omalauncher desktop [start|stop|spotlight|status|scale <val>|max-tasks <n>|launch <pkg>]
                                  HDMI Omarchy desktop control and scaling
       omalauncher ui <open-uri|resume|tap|swipe|text|key|shot|ocr|dump|wait-focus|overlay|awake|return|stop|policy> [...]
                                  direct Android UI automation via KernelSU root
       omalauncher version        {version, versionCode, commands}

Words that start with - are kept for options; put -- before one meant as
a title, text or file (omalauncher notify -- "-5 degrees out").
/sdcard holds only files Linux put there itself (any in Download and
Documents); the rest of the phone's files are reached through the folders.
Times are Unix seconds. Prints JSON and exits 0, or says why not on stderr:
  1  nothing to say (no fix yet, no AirPods connected, no such file...)
  2  wrong arguments
  3  the launcher isn't allowed it: a widget showing it asks, or Android's
     settings for the app (notifications: the launcher's settings, permissions;
     a phone folder: the launcher's settings, permissions)
  4  the launcher isn't running or didn't answer
USAGE
  exit $code
}

# The launcher doesn't know where this runs: Linux paths go to it as absolute ones.
absolute() {
  case $1 in
    /*) printf '%s' "$1" ;;
    *) printf '%s' "$PWD/$1" ;;
  esac
}

[ $# -ge 1 ] || usage
case $1 in
  -h | --help | help) usage help ;;
  --version) set -- version ;;
esac
# No command has options yet: one given is refused, so adding some later breaks no script.
cmd=$1
shift
words=()
while [ $# -gt 0 ]; do
  case $1 in
    --)
      shift
      words+=("$@")
      break
      ;;
    -h | --help) usage help ;;
    --grant)
      if [ "$cmd" = install ]; then
        words+=("--grant")
      else
        echo "omalauncher: $cmd has no option $1 (put -- before a word that starts with -)" >&2
        exit 2
      fi
      ;;
    --width | --expect)
      if [ "$cmd" = ui ] && [ $# -ge 2 ]; then
        words+=("$1" "$2")
        shift
      else
        echo "omalauncher: $cmd has no option $1 (put -- before a word that starts with -)" >&2
        exit 2
      fi
      ;;
    -?*)
      echo "omalauncher: $cmd has no option $1 (put -- before a word that starts with -)" >&2
      exit 2
      ;;
    *) words+=("$1") ;;
  esac
  shift
done
set -- "$cmd" ${words[@]+"${words[@]}"}
case $1 in
  location | battery | version | folders) [ $# -eq 1 ] || usage ;;
  root) [ $# -le 2 ] || usage ;;
  desktop) [ $# -le 3 ] || usage ;;
  ui) [ $# -ge 2 ] || usage ;;
  install)
    grant=0
    apk=
    shift
    while [ $# -gt 0 ]; do
      if [ "$1" = "--grant" ] && [ "$grant" -eq 0 ]; then
        grant=1
      elif [ -z "$apk" ]; then
        apk=$1
      else
        usage
      fi
      shift
    done
    [ -n "$apk" ] || usage
    if [ ! -f "$apk" ]; then
      echo "omalauncher: install: $apk isn't a file" >&2
      exit 2
    fi
    if [ "$grant" -eq 1 ]; then
      set -- install --grant "$(absolute "$apk")"
    else
      set -- install "$(absolute "$apk")"
    fi
    ;;
  uninstall | forcestop | freeze | unfreeze) [ $# -eq 2 ] && [ -n "$2" ] || usage ;;
  toggle) [ $# -ge 2 ] && [ $# -le 3 ] && [ -n "$2" ] || usage ;;
  ls) [ $# -le 2 ] || usage ;;
  calendar) [ $# -le 2 ] || usage ;;
  airpods) [ $# -le 3 ] || usage ;;
  notify) [ $# -ge 2 ] && [ $# -le 3 ] && [ -n "$2" ] || usage ;;
  share)
    [ $# -ge 2 ] || usage
    args=(share)
    for f in "${@:2}"; do
      if [ ! -f "$f" ]; then
        echo "omalauncher: share: $f isn't a file" >&2
        exit 2
      fi
      args+=("$(absolute "$f")")
    done
    set -- "${args[@]}"
    ;;
  get)
    [ $# -ge 3 ] || usage
    set -- "${@:1:$#-1}" "$(absolute "${!#}")"
    ;;
  put)
    [ $# -ge 3 ] || usage
    args=(put)
    for f in "${@:2:$#-2}"; do
      if [ ! -e "$f" ]; then
        echo "omalauncher: put: no $f" >&2
        exit 2
      fi
      args+=("$(absolute "$f")")
    done
    set -- "${args[@]}" "${!#}"
    ;;
  pick)
    [ $# -le 2 ] || usage
    [ $# -eq 1 ] || set -- pick "$(absolute "$2")"
    ;;
  devices) [ $# -le 5 ] || usage ;;
  # A linked computer's request, from omalauncher-link (ComputerLink.kt); not for agents, so not in the usage.
  link) [ $# -ge 3 ] || usage ;;
  *) usage ;;
esac
if [ "$1" = ui ] && [ "${2-}" = ocr ]; then
  shift 2
  ui_img=${1:-}
  ui_mode=${2:-text}
  ui_arg=${3:-}
  [ -n "$ui_img" ] && [ $# -le 3 ] || usage
  ui_img=$(absolute "$ui_img")
  if [ ! -f "$ui_img" ]; then
    echo "omalauncher: ui ocr: no $ui_img" >&2
    exit 2
  fi
  if ! command -v tesseract >/dev/null 2>&1; then
    printf 'status=missing_tesseract install="pacman -S --needed tesseract tesseract-data-eng tesseract-data-ind"\n'
    exit 3
  fi
  ui_tsv=$(mktemp)
  trap 'rm -f "$ui_tsv"' EXIT
  tesseract "$ui_img" stdout -l "${OCR_LANG:-ind+eng}" --psm "${OCR_PSM:-11}" tsv 2>/dev/null >"$ui_tsv"
  case "$ui_mode" in
    text)
      awk -F'\t' 'NR>1 && $12!="" {
        key=$2"."$3"."$4"."$5
        if (key!=prev && prev!="") print line
        line=(key==prev ? line" "$12 : $12)
        prev=key
      } END { if (prev!="") print line }' "$ui_tsv"
      ;;
    find)
      [ -n "$ui_arg" ] || usage
      awk -F'\t' -v pat="$ui_arg" 'NR>1 && $12!="" && ($11+0)>=60 && tolower($12) ~ tolower(pat) {
        found=1
        printf "%d %d\tconf=%.0f\t%s\n", int($7+$9/2), int($8+$10/2), $11, $12
      } END {
        if (!found) {
          printf "status=not_found pattern=%s\n", pat
          exit 1
        }
      }' "$ui_tsv"
      exit $?
      ;;
    items)
      awk -F'\t' -v min="${ui_arg:-70}" 'NR>1 && $12!="" && ($11+0)>=min {
        printf "%d,%d\tconf=%.0f\t%s\n", int($7+$9/2), int($8+$10/2), $11, $12
      }' "$ui_tsv"
      ;;
    *) usage ;;
  esac
  exit 0
fi
if [ "$1" = ui ] && [ "${2-}" != overlay ] && [ "${2-}" != awake ] && [ "${2-}" != policy ] && [ "${2-}" != interact ] && [ "${2-}" != stop ] && [ "${2-}" != return ] && [ "${2-}" != done ]; then
  if ! command -v android-su >/dev/null 2>&1; then
    echo "omalauncher: ui requires KernelSU root (android-su)" >&2
    exit 3
  fi
  ui_sub=$2
  shift 2
  ui_expect=
  ui_args=()
  while [ $# -gt 0 ]; do
    if [ "$1" = "--expect" ] && [ $# -ge 2 ]; then
      ui_expect=$2
      shift 2
    else
      ui_args+=("$1")
      shift
    fi
  done
  set -- ${ui_args[@]+"${ui_args[@]}"}
  ui_self() {
    if [ -x "$0" ]; then "$0" "$@" 2>/dev/null; else bash "$0" "$@" 2>/dev/null; fi || true
  }
  ui_self_rc() {
    if [ -x "$0" ]; then "$0" "$@" 2>/dev/null; else bash "$0" "$@" 2>/dev/null; fi
  }
  ui_detect_agent() {
    if [ -n "${OMA_AGENT-}" ]; then
      printf '%s' "$OMA_AGENT"
      return
    fi
    local pid=${PPID:-} depth=0 comm cmdline base tok matched=
    while [ -n "$pid" ] && [ "$pid" -gt 1 ] && [ "$depth" -lt 6 ]; do
      comm=
      cmdline=
      [ -r "/proc/$pid/comm" ] && read -r comm <"/proc/$pid/comm" 2>/dev/null || true
      [ -r "/proc/$pid/cmdline" ] && cmdline=$(tr '\0' ' ' <"/proc/$pid/cmdline" 2>/dev/null | cut -c1-160) || true
      for tok in $comm $cmdline; do
        base=${tok##*/}
        case "$base" in
          agy | antigravity) matched=agy; break 2 ;;
          opencode) matched=opencode; break 2 ;;
          codex) matched=codex; break 2 ;;
          claude) matched=claude; break 2 ;;
          omp) matched=omp; break 2 ;;
          hermes) matched=hermes; break 2 ;;
          grok) matched=grok; break 2 ;;
          copilot) matched=copilot; break 2 ;;
          cursor | cursor-agent) matched=cursor; break 2 ;;
          crush) matched=crush; break 2 ;;
          kimi) matched=kimi; break 2 ;;
          qwen) matched=qwen; break 2 ;;
          kilo) matched=kilo; break 2 ;;
          kiro) matched=kiro; break 2 ;;
          devin) matched=devin; break 2 ;;
          mcode) matched=mcode; break 2 ;;
          amp) matched=amp; break 2 ;;
          commandcode) matched=commandcode; break 2 ;;
        esac
      done
      if [ -r "/proc/$pid/stat" ]; then
        pid=$(sed 's/.*) //' "/proc/$pid/stat" 2>/dev/null | awk '{print $2}' || true)
      else
        break
      fi
      depth=$((depth + 1))
    done
    printf '%s' "${matched:-terminal}"
  }
  ui_last_file="${XDG_RUNTIME_DIR:-/tmp}/.omalauncher-ui-last"
  ui_record_target() {
    local pkg=$1 comp=${2-}
    [ -n "$pkg" ] && [ "$pkg" != unknown ] && [ "$pkg" != dev.omalauncher ] && [ "$pkg" != com.android.systemui ] || return 0
    printf '%s\t%s\n' "$pkg" "$comp" >"$ui_last_file" 2>/dev/null || true
  }
  ui_window_info() {
    local dump focus focus_app pkg app_pkg comp secure=0
    dump=$(android-su -c "dumpsys window" | tr -d '\r')
    focus=$(printf '%s\n' "$dump" | awk '/mCurrentFocus=Window\{/{print; exit}')
    focus_app=$(printf '%s\n' "$dump" | awk '/mFocusedApp=ActivityRecord\{/{print; exit}')
    if [ -z "$focus" ]; then
      focus=$focus_app
    fi
    pkg=$(printf '%s\n' "$focus" | sed -n 's/.* \([^ /}]*\)\/.*/\1/p')
    app_pkg=$(printf '%s\n' "$focus_app" | sed -n 's/.* \([^ /}]*\)\/.*/\1/p')
    comp=$(printf '%s\n' "$focus_app" | sed -n 's/.* \([^ /}]*\/[^ }]*\).*/\1/p')
    if [ -n "$pkg" ]; then
      if printf '%s\n' "$dump" | awk -v pkg="$pkg" '
        /^[[:space:]]*Window #/ { cur=0 }
        $0 ~ ("u0 " pkg "/") { cur=1 }
        cur && /fl=.*SECURE/ { found=1 }
        END { exit(found ? 0 : 1) }
      '; then
        secure=1
      fi
    fi
    UI_FOCUS=$focus
    UI_PKG=${pkg:-unknown}
    UI_FOCUSED_APP=${app_pkg:-unknown}
    UI_COMPONENT=$comp
    UI_SECURE=$secure
    ui_record_target "$UI_PKG" "$UI_COMPONENT"
  }
  ui_interact_mode=action
  case "$ui_sub" in
    open-uri | resume) ui_interact_mode=open ;;
    wait-focus) ui_interact_mode=wait ;;
  esac
  ui_agent=$(ui_detect_agent)
  ui_target=${ui_expect-}
  if [ -z "$ui_target" ]; then
    if [ "$ui_sub" = open-uri ]; then
      ui_target=${2-}
    elif [ "$ui_sub" = resume ]; then
      ui_target=${1-}
      if [ -z "$ui_target" ] && [ -r "$ui_last_file" ]; then
        IFS=$'\t' read -r ui_target _ <"$ui_last_file" || true
      fi
    elif [ "$ui_interact_mode" = action ]; then
      ui_window_info
      ui_target=$UI_PKG
      [ "$ui_target" = unknown ] && ui_target=
    fi
  fi
  ui_summary="$ui_sub $*"
  ui_summary=$(printf '%s' "$ui_summary" | cut -c1-120)
  ui_policy=$(ui_self_rc ui interact "$ui_interact_mode" "$ui_agent" "$ui_target" "$ui_summary")
  ui_interact_rc=$?
  if [ "$ui_interact_rc" -eq 3 ]; then
    printf 'status=denied focus=%s reason=user_declined\n' "${ui_target:-unknown}"
    exit 3
  fi
  if [ -z "$ui_policy" ]; then
    ui_policy=$(ui_self ui policy)
    if printf '%s' "$ui_policy" | grep -qE '"keepScreenOn"[[:space:]]*:[[:space:]]*true'; then
      ui_self ui awake pulse >/dev/null
    fi
  fi
  ui_shell_quote() {
    printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
  }
  ui_matches_expect() {
    local want=$1
    [ "$UI_PKG" = "$want" ] && return 0
    if [ "$UI_PKG" = unknown ] || [ "$UI_PKG" = com.android.launcher3 ]; then
      [ "$UI_FOCUSED_APP" = "$want" ] && return 0
    fi
    return 1
  }
  ui_require_expect() {
    [ -n "$ui_expect" ] || return 0
    ui_window_info
    if ! ui_matches_expect "$ui_expect"; then
      printf 'status=wrong_focus focus=%s expected=%s fallback=wait_or_ask_user\n' "$UI_PKG" "$ui_expect"
      exit 1
    fi
  }
  case "$ui_sub" in
    wait-focus)
      [ $# -ge 1 ] && [ $# -le 2 ] && [ -n "$1" ] || usage
      target=$1
      max_wait=${2:-5}
      case "$max_wait" in
        '' | *[!0-9]*) usage ;;
      esac
      [ "$max_wait" -gt 30 ] && max_wait=30
      waited=0
      while :; do
        ui_window_info
        if ui_matches_expect "$target"; then
          printf 'status=ok focus=%s waited=%s\n' "$UI_PKG" "$waited"
          exit 0
        fi
        if [ "$waited" -ge "$max_wait" ]; then
          printf 'status=wrong_focus focus=%s expected=%s waited=%s fallback=wait_or_ask_user\n' "$UI_PKG" "$target" "$waited"
          exit 1
        fi
        sleep 1
        waited=$((waited + 1))
      done
      ;;
    resume)
      [ $# -le 1 ] || usage
      target_pkg=${1-}
      target_comp=
      if [ -r "$ui_last_file" ]; then
        IFS=$'\t' read -r saved_pkg saved_comp <"$ui_last_file" || true
        if [ -z "$target_pkg" ]; then
          target_pkg=$saved_pkg
          target_comp=$saved_comp
        elif [ "$target_pkg" = "$saved_pkg" ]; then
          target_comp=$saved_comp
        fi
      fi
      if [ -z "$target_pkg" ]; then
        printf 'status=no_last_target fallback=open-uri\n'
        exit 1
      fi
      if [ -z "$target_comp" ]; then
        pkg_q=$(ui_shell_quote "$target_pkg")
        target_comp=$(android-su -c "cmd package resolve-activity --brief $pkg_q 2>/dev/null | tail -n 1" | tr -d '\r')
      fi
      case "$target_comp" in
        */*)
          comp_q=$(ui_shell_quote "$target_comp")
          out=$(android-su -c "am start -f 0x10020000 -n $comp_q 2>&1")
          rc=$?
          ;;
        *)
          printf 'status=error pkg=%s reason=no_component\n' "$target_pkg"
          exit 1
          ;;
      esac
      if [ "$rc" -ne 0 ] || printf '%s\n' "$out" | grep -qiE '^Error:|Exception'; then
        printf 'status=error rc=%d pkg=%s reason=%s\n' "$rc" "$target_pkg" "$(printf '%s' "$out" | tr '\r\n' ' ' | cut -c1-160)"
        exit 1
      fi
      ui_record_target "$target_pkg" "$target_comp"
      printf 'status=ok resumed=%s component=%s\n' "$target_pkg" "$target_comp"
      exit 0
      ;;
    open-uri)
      [ $# -ge 1 ] && [ $# -le 2 ] && [ -n "$1" ] || usage
      uri_q=$(ui_shell_quote "$1")
      if [ $# -eq 2 ] && [ -n "$2" ]; then
        pkg_q=$(ui_shell_quote "$2")
        out=$(android-su -c "am start -a android.intent.action.VIEW -d $uri_q -p $pkg_q 2>&1")
      else
        out=$(android-su -c "am start -a android.intent.action.VIEW -d $uri_q 2>&1")
      fi
      rc=$?
      if [ "$rc" -ne 0 ] || printf '%s\n' "$out" | grep -qiE '^Error:|Exception'; then
        printf 'status=error rc=%d reason=%s\n' "$rc" "$(printf '%s' "$out" | tr '\r\n' ' ' | cut -c1-160)"
        exit 1
      fi
      printf 'status=ok opened=%s\n' "$1"
      exit 0
      ;;
    tap)
      [ $# -eq 2 ] || usage
      ui_require_expect
      android-su -c "input tap $(ui_shell_quote "$1") $(ui_shell_quote "$2")"
      rc=$?
      [ "$rc" -eq 0 ] && printf 'status=ok tap=%s,%s\n' "$1" "$2"
      exit $rc
      ;;
    swipe)
      [ $# -ge 4 ] && [ $# -le 5 ] || usage
      ui_require_expect
      dur=${5:-}
      if [ -n "$dur" ]; then
        android-su -c "input swipe $(ui_shell_quote "$1") $(ui_shell_quote "$2") $(ui_shell_quote "$3") $(ui_shell_quote "$4") $(ui_shell_quote "$dur")"
      else
        android-su -c "input swipe $(ui_shell_quote "$1") $(ui_shell_quote "$2") $(ui_shell_quote "$3") $(ui_shell_quote "$4")"
      fi
      rc=$?
      [ "$rc" -eq 0 ] && printf 'status=ok swipe=%s,%s->%s,%s\n' "$1" "$2" "$3" "$4"
      exit $rc
      ;;
    text)
      [ $# -ge 1 ] || usage
      ui_require_expect
      raw=$*
      esc=$(printf '%s' "$raw" | sed 's/ /%s/g')
      android-su -c "input text $(ui_shell_quote "$esc")"
      rc=$?
      [ "$rc" -eq 0 ] && printf 'status=ok\n'
      exit $rc
      ;;
    key)
      [ $# -eq 1 ] && [ -n "$1" ] || usage
      ui_require_expect
      k=$1
      case "$k" in
        ENTER | enter) k=KEYCODE_ENTER ;;
        BACK | back) k=KEYCODE_BACK ;;
        HOME | home) k=KEYCODE_HOME ;;
        DEL | del | BACKSPACE | backspace) k=KEYCODE_DEL ;;
        TAB | tab) k=KEYCODE_TAB ;;
        SPACE | space) k=KEYCODE_SPACE ;;
      esac
      android-su -c "input keyevent $(ui_shell_quote "$k")"
      rc=$?
      [ "$rc" -eq 0 ] && printf 'status=ok key=%s\n' "$k"
      exit $rc
      ;;
    shot)
      ui_out=
      ui_width=
      while [ $# -gt 0 ]; do
        if [ "$1" = "--width" ] && [ $# -ge 2 ]; then
          ui_width=$2
          shift 2
        elif [ -z "$ui_out" ]; then
          ui_out=$(absolute "$1")
          shift
        else
          usage
        fi
      done
      [ -n "$ui_out" ] || usage
      mkdir -p "$(dirname "$ui_out")"
      if [ -n "$ui_expect" ]; then
        ui_require_expect
      else
        ui_window_info
      fi
      if [ "$UI_SECURE" -eq 1 ]; then
        if ! printf '%s' "$ui_policy" | grep -qE '"allowSecureCapture"[[:space:]]*:[[:space:]]*true'; then
          printf 'status=secure_permission_required focus=%s fallback=ask_user\n' "$UI_PKG"
          exit 3
        fi
      fi
      overlay_was_shown=0
      if printf '%s' "$ui_policy" | grep -qE '"(overlay|uiOverlay)"[[:space:]]*:[[:space:]]*true'; then
        ui_self ui overlay hide >/dev/null
        overlay_was_shown=1
        sleep 0.15
      fi
      rm -f "$ui_out"
      android-su -c 'screencap -p' >"$ui_out"
      rc=$?
      if [ "$overlay_was_shown" -eq 1 ]; then
        ui_self ui overlay show >/dev/null
      fi
      bytes=0
      [ -f "$ui_out" ] && bytes=$(wc -c <"$ui_out" | tr -d ' ')
      if [ "$rc" -ne 0 ] || [ "$bytes" -eq 0 ]; then
        if [ "$UI_SECURE" -eq 1 ]; then
          printf 'status=secure_capture_failed focus=%s rc=%d bytes=%s fallback=ask_user\n' "$UI_PKG" "$rc" "$bytes"
        else
          printf 'status=capture_failed focus=%s rc=%d bytes=%s fallback=ask_user\n' "$UI_PKG" "$rc" "$bytes"
        fi
        exit 1
      fi
      if [ -n "$ui_width" ]; then
        if command -v magick >/dev/null 2>&1; then
          magick "$ui_out" -resize "${ui_width}x>" "$ui_out" 2>/dev/null || true
        elif command -v convert >/dev/null 2>&1; then
          convert "$ui_out" -resize "${ui_width}x>" "$ui_out" 2>/dev/null || true
        fi
        bytes=$(wc -c <"$ui_out" | tr -d ' ')
      fi
      printf 'status=ok focus=%s file=%s bytes=%s\n' "$UI_PKG" "$ui_out" "$bytes"
      exit 0
      ;;
    dump)
      [ $# -le 1 ] || usage
      ui_out=$(absolute "${1:-/tmp/ui.xml}")
      host_xml=/data/local/tmp/oma_ui_$$.xml
      mkdir -p "$(dirname "$ui_out")"
      rm -f "$ui_out"
      if [ -n "$ui_expect" ]; then
        ui_require_expect
      else
        ui_window_info
      fi
      overlay_was_shown=0
      if printf '%s' "$ui_policy" | grep -qE '"(overlay|uiOverlay)"[[:space:]]*:[[:space:]]*true'; then
        ui_self ui overlay hide >/dev/null
        overlay_was_shown=1
        sleep 0.12
      fi
      log=$(android-su -c "rm -f '$host_xml'; ss_pid=\$(pidof system_server | awk '{print \$1}'); if [ -n \"\$ss_pid\" ] && [ -r \"/proc/\$ss_pid/environ\" ]; then eval \"\$(tr '\\0' '\\n' < \"/proc/\$ss_pid/environ\" | grep -E '^(BOOTCLASSPATH|DEX2OATBOOTCLASSPATH|SYSTEMSERVERCLASSPATH|ANDROID_ART_ROOT|ANDROID_I18N_ROOT|ANDROID_TZDATA_ROOT)=' | sed 's/^/export /')\"; fi; if command -v timeout >/dev/null 2>&1; then timeout 8 uiautomator dump '$host_xml' 2>&1; else uiautomator dump '$host_xml' 2>&1; fi")
      rc=$?
      if [ "$overlay_was_shown" -eq 1 ]; then
        ui_self ui overlay show >/dev/null
      fi
      if ! android-su -c "[ -s '$host_xml' ]"; then
        android-su -c "rm -f '$host_xml'" >/dev/null 2>&1 || true
        reason=$(printf '%s' "$log" | tr '\r\n' ' ' | sed 's/  */ /g' | cut -c1-120)
        fb=screencap
        status=no_file
        case "$reason" in
          *"already registered"* | *"UiAutomation"*)
            status=a11y_conflict
            reason=service_busy
            fb=use_mcp_or_screencap
            ;;
          *"idle state"*)
            reason=not_idle
            ;;
          *"null root"*)
            reason=null_root
            ;;
          "")
            reason=empty_output
            ;;
        esac
        printf 'status=%s rc=%d focus=%s reason=%s fallback=%s\n' "$status" "$rc" "$UI_PKG" "$reason" "$fb"
        exit 0
      fi
      android-su -c "cat '$host_xml' && rm -f '$host_xml'" >"$ui_out"
      if [ "$UI_PKG" != unknown ] && ! grep -q "package=\"$UI_PKG\"" "$ui_out"; then
        seen=$(grep -o 'package="[^"]*"' "$ui_out" | sort -u | sed 's/package="//;s/"//' | paste -sd, -)
        printf 'status=empty_app_tree focus=%s seen=%s fallback=screencap\n' "$UI_PKG" "${seen:-none}"
        exit 0
      fi
      nodes=$(grep -o '<node ' "$ui_out" | wc -l | tr -d ' ')
      printf 'status=ok focus=%s nodes=%s file=%s\n' "$UI_PKG" "$nodes" "$ui_out"
      exit 0
      ;;
    *) usage ;;
  esac
fi
sock=${OMALAUNCHER_PHONE_SOCK:-}
if [ -z "$sock" ]; then
  if [ -n "${OMALAUNCHER_INBOX:-}" ]; then
    sock="${inbox%/phone}/phone.sock"
  elif [ -S "${XDG_RUNTIME_DIR:-/run/user/0}/phone.sock" ]; then
    sock="${XDG_RUNTIME_DIR:-/run/user/0}/phone.sock"
  else
    sock=/run/user/0/phone.sock
  fi
fi

if [ ! -S "$sock" ] && [ ! -d "$inbox" ]; then
  echo "omalauncher: the launcher isn't listening; is it running?" >&2
  exit 4
fi

if [ -S "$sock" ] && command -v python3 >/dev/null 2>&1; then
  rc=0
  reply=$(OMALAUNCHER_SOCK="$sock" python3 -B - "$@" <<'PY'
import os, socket, struct, sys
sock_path = os.environ["OMALAUNCHER_SOCK"]
payload = "".join(a + "\0" for a in sys.argv[1:]).encode("utf-8")
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.settimeout(125.0)
try:
    try:
        s.connect(sock_path)
    except OSError:
        sys.exit(5)
    s.sendall(struct.pack("<I", len(payload)) + payload)
    s.shutdown(socket.SHUT_WR)
    chunks = []
    while True:
        c = s.recv(65536)
        if not c:
            break
        chunks.append(c)
    data = b"".join(chunks).decode("utf-8", "replace")
    if not data:
        sys.exit(4)
    sys.stdout.write(data)
except OSError:
    sys.exit(4)
finally:
    s.close()
PY
  ) || rc=$?
  if [ "$rc" -eq 0 ]; then
    reply=${reply%$'\n'}
    case ${reply%%$'\n'*} in
      ok)
        [ "$reply" = ok ] || printf '%s\n' "${reply#*$'\n'}"
        exit 0
        ;;
      usage:*) code=2 ;;
      denied:*) code=3 ;;
      *) code=1 ;;
    esac
    echo "omalauncher: ${reply#*: }" >&2
    exit $code
  elif [ "$rc" -ne 5 ] || [ ! -d "$inbox" ]; then
    echo "omalauncher: the launcher didn't answer; is it running?" >&2
    exit 4
  fi
fi

# bash's own sleep and rm, where it has them, rather than starting them as
# programs: each start is slow under proot.
fast=
enable -f /usr/lib/bash/sleep sleep 2>/dev/null && fast=1
enable -f /usr/lib/bash/rm rm 2>/dev/null

id="${EPOCHREALTIME/./}-$$"
# Each ended by a NUL: a notification's text can span lines. Written in place, not
# moved there: the launcher reads it once it's closed.
printf '%s\0' "$@" >"$inbox/$id.req"

# The launcher says it has the request (.ack) at once; then it is only slow (AirPods
# can take a while to link up).
acked=
ms=0
while :; do
  if [ -f "$inbox/$id.done" ]; then
    reply=
    IFS= read -r -d '' reply <"$inbox/$id.done"
    reply=${reply%$'\n'}
    rm -f "$inbox/$id.done" "$inbox/$id.ack"
    case ${reply%%$'\n'*} in
      ok)
        [ "$reply" = ok ] || printf '%s\n' "${reply#*$'\n'}"
        exit 0
        ;;
      usage:*) code=2 ;;
      denied:*) code=3 ;;
      *) code=1 ;;
    esac
    echo "omalauncher: ${reply#*: }" >&2
    exit $code
  fi
  [ -n "$acked" ] || [ ! -f "$inbox/$id.ack" ] || acked=$ms
  if [ -z "$acked" ] && ((ms >= 5000)); then
    rm -f "$inbox/$id.req"
    echo "omalauncher: the launcher didn't take the request; is it running?" >&2
    exit 4
  fi
  if [ -n "$acked" ] && ((ms - acked >= 120000)); then
    rm -f "$inbox/$id.ack"
    echo "omalauncher: the launcher took the request but didn't answer in 2 minutes" >&2
    exit 4
  fi
  if [ -n "$fast" ] && ((ms < 500)); then
    sleep 0.01
    ((ms += 10))
  else
    sleep 0.1
    ((ms += 100))
  fi
done
