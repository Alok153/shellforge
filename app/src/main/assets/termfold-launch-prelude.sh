# AKN Foundry graphical launch helpers.
# Prepended to termfold-display.sh at launch time by LinuxLaunchScript; not standalone.

shellforge_now_ms() {
  date +%s%3N 2>/dev/null || echo $(( $(date +%s) * 1000 ))
}

shellforge_log_line() {
  printf '%s\n' "$*" >>"$APP_LOG" 2>/dev/null || true
}

shellforge_enable_software_gl() {
  export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe MESA_LOADER_DRIVER_OVERRIDE=llvmpipe
  export GDK_BACKEND=x11 QT_X11_NO_MITSHM=1 NO_AT_BRIDGE=1 LIBGL_DRI3_DISABLE=1
  export XLIB_SKIP_ARGB_VISUALS=1
}

shellforge_enable_software_toolkit() {
  # GTK/GDK compositor workarounds are opt-in software rendering only; VirGL fallback still
  # uses llvmpipe without disabling the toolkit's GL integration.
  export GDK_DISABLE=gl,vulkan GDK_GL=disable GSK_RENDERER=cairo
}

shellforge_prepare_java() {
  export _JAVA_AWT_WM_NONREPARENTING=1
  local existing="${JAVA_TOOL_OPTIONS:-}" option
  for option in -Dsun.java2d.xrender=false -Djava.awt.headless=false -Djava.net.preferIPv4Stack=true; do
    case " $existing " in
      *" $option "*) ;;
      *)
        if [ -n "$existing" ]; then existing="$existing $option"; else existing="$option"; fi
        ;;
    esac
  done
  export JAVA_TOOL_OPTIONS="$existing"
}

shellforge_prepare_env() {
  export GDK_BACKEND=x11 QT_QPA_PLATFORM=xcb
  export QT_X11_NO_MITSHM=1 NO_AT_BRIDGE=1 LIBGL_DRI3_DISABLE=1
  export XLIB_SKIP_ARGB_VISUALS=1
  shellforge_prepare_java
  if [ "${software:-0}" = 1 ]; then
    shellforge_enable_software_gl
    shellforge_enable_software_toolkit
  fi
}

shellforge_prepare_audio() {
  local home="${HOME:-/root}"
  local conf="$home/.shellforge/alsa-null.conf"
  export AUDACITY_MODULES_PATH=""
  if [ -S "${XDG_RUNTIME_DIR:-/tmp/runtime-root}/pulse/native" ]; then
    export PULSE_SERVER="unix:${XDG_RUNTIME_DIR:-/tmp/runtime-root}/pulse/native"
    export PIPEWIRE_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-root}"
    export SDL_AUDIODRIVER=pulseaudio
    unset ALSA_CONFIG_PATH || true
  else
    mkdir -p "$home/.shellforge" 2>/dev/null || true
    cat > "$conf" <<'SHELLFORGE_ALSA'
pcm.!default { type null }
ctl.!default { type null }
SHELLFORGE_ALSA
    export ALSA_CONFIG_PATH="$conf" SDL_AUDIODRIVER=dummy PULSE_SERVER=none
  fi
}

shellforge_live_audacity() {
  if command -v pidof >/dev/null 2>&1 && pidof audacity >/dev/null 2>&1; then
    return 0
  fi
  if command -v pgrep >/dev/null 2>&1 && pgrep -x audacity >/dev/null 2>&1; then
    return 0
  fi
  local comm
  for comm in /proc/[0-9]*/comm; do
    [ -r "$comm" ] || continue
    if [ "$(cat "$comm" 2>/dev/null || true)" = audacity ]; then
      return 0
    fi
  done
  return 1
}

shellforge_clean_stale_locks() {
  case "${bin##*/}" in
    audacity|audacity*)
      if shellforge_live_audacity; then
        shellforge_log_line "--- audacity already running; keeping existing locks ---"
      else
        local lock
        for lock in /tmp/audacity-*; do
          [ -e "$lock" ] || continue
          rm -rf -- "$lock" 2>/dev/null || true
          shellforge_log_line "--- cleaned stale lock $lock ---"
        done
      fi
      ;;
  esac
}

shellforge_start_vnc() {
  local -a cmd=(Xtigervnc "$DISPLAY" "${comparison[@]}")
  # Xtigervnc accepts the standard X server -extension option; disable MIT-SHM when it does.
  if Xtigervnc -help 2>&1 | grep -Eq -- '(-extension|MIT-SHM)'; then
    cmd+=(-extension MIT-SHM)
  fi
  cmd+=(-dpi "$dpi" -FrameRate "$fps" -geometry "$geometry" -depth 24 -nolisten tcp
        -auth "$XAUTHORITY" -rfbport -1 -rfbunixpath "$dir/view" -rfbunixmode 0600
        -SecurityTypes None -localhost -AlwaysShared -noreset)
  if command -v stdbuf >/dev/null 2>&1; then
    stdbuf -o0 -e0 "${cmd[@]}" >>"$APP_LOG" 2>&1 &
  else
    "${cmd[@]}" >>"$APP_LOG" 2>&1 &
  fi
  server=$!
  printf '%s\n' "$server" >"$dir/xvnc.pid" 2>/dev/null || true
}

shellforge_wait_vnc() {
  local i
  for i in {1..200}; do
    if [ -S "/tmp/.X11-unix/X$display" ] && [ -S "$dir/view" ]; then
      return 0
    fi
    if ! kill -0 "$server" 2>/dev/null; then
      return 1
    fi
    sleep .05
  done
  return 1
}

shellforge_start_openbox() {
  local -a cmd=(openbox --sm-disable --config-file "$dir/window.xml")
  if command -v stdbuf >/dev/null 2>&1; then
    stdbuf -o0 -e0 "${cmd[@]}" >>"$APP_LOG" 2>&1 &
  else
    "${cmd[@]}" >>"$APP_LOG" 2>&1 &
  fi
  openbox_pid=$!
}

shellforge_log_header() {
  {
    printf '\n--- %s %s ---\n' "$(date -Is 2>/dev/null || date)" "$bin"
    printf -- '--- launch: mode=%s software=%s java=%s display=%s ---\n' "$launch_mode" "$software" "${java_mode:-0}" "$DISPLAY"
    printf -- '--- env: DISPLAY=%s LIBGL_ALWAYS_SOFTWARE=%s ALSA_CONFIG_PATH=%s DBUS_SESSION_BUS_ADDRESS=%s PULSE_SERVER=%s SDL_AUDIODRIVER=%s AUDACITY_MODULES_PATH=%s ---\n' \
      "${DISPLAY-}" "${LIBGL_ALWAYS_SOFTWARE-}" "${ALSA_CONFIG_PATH-}" "${DBUS_SESSION_BUS_ADDRESS-}" "${PULSE_SERVER-}" "${SDL_AUDIODRIVER-}" "${AUDACITY_MODULES_PATH-}"
    printf -- '--- env: XLIB_SKIP_ARGB_VISUALS=%s GDK_DISABLE=%s GDK_GL=%s GSK_RENDERER=%s GDK_BACKEND=%s QT_QPA_PLATFORM=%s QT_X11_NO_MITSHM=%s NO_AT_BRIDGE=%s LIBGL_DRI3_DISABLE=%s ---\n' \
      "${XLIB_SKIP_ARGB_VISUALS-}" "${GDK_DISABLE-}" "${GDK_GL-}" "${GSK_RENDERER-}" "${GDK_BACKEND-}" "${QT_QPA_PLATFORM-}" "${QT_X11_NO_MITSHM-}" "${NO_AT_BRIDGE-}" "${LIBGL_DRI3_DISABLE-}"
    printf -- '--- env: _JAVA_AWT_WM_NONREPARENTING=%s JAVA_TOOL_OPTIONS=%s SHELLFORGE_JAVA_SWING=%s GALLIUM_DRIVER=%s VTEST_SOCKET_NAME=%s ---\n' \
      "${_JAVA_AWT_WM_NONREPARENTING-}" "${JAVA_TOOL_OPTIONS-}" "${SHELLFORGE_JAVA_SWING-}" "${GALLIUM_DRIVER-}" "${VTEST_SOCKET_NAME-}"
    printf -- '--- gl: virgl_fallback=%s reason=%s ---\n' "${SHELLFORGE_VIRGL_FALLBACK:-0}" "${SHELLFORGE_VIRGL_FALLBACK_REASON-}"
    printf -- '--- command: %s %s ---\n' "$bin" "${args[*]-}"
  } >>"$APP_LOG" 2>/dev/null || true
}

shellforge_launch_app() {
  local -a unbuffered=()
  if command -v stdbuf >/dev/null 2>&1; then
    unbuffered=(stdbuf -o0 -e0)
  fi
  local -a bus=()
  if [ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ]; then
    bus=(DBUS_SESSION_BUS_ADDRESS="$DBUS_SESSION_BUS_ADDRESS")
  fi
  env "${bus[@]}" "${client_env[@]}" "${unbuffered[@]}" "$bin" "${args[@]}" >>"$APP_LOG" 2>&1 </dev/null &
  client=$!
}

shellforge_log_exit() {
  local code="${1:-1}" elapsed="${2:-0}" name=""
  if [ "$code" -gt 128 ] 2>/dev/null; then
    local sig=$((code - 128))
    name=$(kill -l "$sig" 2>/dev/null || true)
    printf -- '--- exit_code=%s signal=%s%s after %sms ---\n' "$code" "$sig" "${name:+ ($name)}" "$elapsed" >>"$APP_LOG" 2>/dev/null || true
  else
    printf -- '--- exit_code=%s after %sms ---\n' "$code" "$elapsed" >>"$APP_LOG" 2>/dev/null || true
  fi
}
