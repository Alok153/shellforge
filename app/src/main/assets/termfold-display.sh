#!/bin/bash
set -eu
# Private viewer socket and a separate authenticated X display per running app.
display=$1
dir=$2
geometry=$3
bin=$4
dpi=${5:-96}
launch_mode=${6:-standard}
fps=${7:-60}
mobile_major=${8:-}
software=${9:-0}
log=${10:-}
java_mode=${11:-0}

export XDG_RUNTIME_DIR=/tmp/runtime-root
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

export QT_FONT_DPI=$dpi
export GDK_DPI_SCALE="$(awk -v dpi="$dpi" 'BEGIN {printf "%.2f", dpi/96}')"
export WINIT_X11_SCALE_FACTOR="$GDK_DPI_SCALE"
args=()
if [ "$launch_mode" = electron ]; then
  args=(--no-sandbox --disable-dev-shm-usage --ozone-platform=x11
        --disable-breakpad --disable-crash-reporter --force-device-scale-factor="$GDK_DPI_SCALE")
  if [ "$bin" = /usr/share/code/code ] || [ "$bin" = /usr/bin/code ]; then
    args+=(--user-data-dir="$HOME/.config/Code")
  fi
fi
export DISPLAY=:$display XAUTHORITY=$dir/auth
export XDG_SESSION_TYPE=x11
umask 077

if [ -z "$log" ]; then
  safe=$(basename "$bin" | tr -c 'A-Za-z0-9._+-' '_')
  log="$HOME/.shellforge/logs/apps/${safe:-app}.log"
fi
APP_LOG="$log"
mkdir -p "$(dirname "$APP_LOG")" 2>/dev/null || true

started_ms=$(shellforge_now_ms)
server=""
monitor=""
capture_pid=""
openbox_pid=""
cleanup() {
  local code=$?
  trap - EXIT INT TERM HUP
  shellforge_log_exit "$code" "$(( $(shellforge_now_ms) - started_ms ))"
  [ -z "${monitor:-}" ] || kill "$monitor" 2>/dev/null || true
  [ -z "${capture_pid:-}" ] || kill "$capture_pid" 2>/dev/null || true
  [ -z "${openbox_pid:-}" ] || kill "$openbox_pid" 2>/dev/null || true
  [ -z "${server:-}" ] || kill "$server" 2>/dev/null || true
  # Keep the final status file until the host has read it; the host removes $dir on cleanup.
  rm -f "$dir/auth" "$dir/window.xml" "$dir/view"
  rmdir "$dir" 2>/dev/null || true
  exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# X11/GTK/wxWidgets defaults: skip ARGB visuals and the a11y bridge even outside software
# mode; software mode additionally disables GL/Vulkan compositors and forces Cairo/llvmpipe.
shellforge_prepare_env
if [ "$java_mode" = 1 ]; then
  shellforge_prepare_java
  export SHELLFORGE_JAVA_SWING=1
else
  export SHELLFORGE_JAVA_SWING=0
fi

# Reuse one per-session D-Bus daemon across app launches instead of starting a fresh bus.
export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
buspid=$(cat "$XDG_RUNTIME_DIR/bus.pid" 2>/dev/null || true)
if [ -z "$buspid" ] || ! kill -0 "$buspid" 2>/dev/null || [ ! -S "$XDG_RUNTIME_DIR/bus" ]; then
  rm -f "$XDG_RUNTIME_DIR/bus" "$XDG_RUNTIME_DIR/bus.pid"
  dbus-daemon --session --fork --nopidfile --address="$DBUS_SESSION_BUS_ADDRESS" --print-pid=1 \
    > "$XDG_RUNTIME_DIR/bus.pid" 2>/dev/null || true
  if [ ! -s "$XDG_RUNTIME_DIR/bus.pid" ] || [ ! -S "$XDG_RUNTIME_DIR/bus" ]; then
    unset DBUS_SESSION_BUS_ADDRESS
  fi
fi

# Prefer a real PulseAudio socket when the guest provides one; otherwise generate the silent
# ALSA null device at ~/.shellforge/alsa-null.conf and force SDL/dummy with no Pulse autospawn.
shellforge_prepare_audio

touch "$XAUTHORITY"
xauth -f "$XAUTHORITY" add "$DISPLAY" . "$(od -An -N16 -tx1 /dev/urandom | tr -d '[:space:]')"
# XDamage already identifies changed rows for the shared viewer.
comparison=()
if [ -x "$dir/capture" ]; then comparison=(-CompareFB 0); fi

shellforge_start_vnc
if ! shellforge_wait_vnc; then
  echo "Display unavailable" >&2
  tail -n 10 "$APP_LOG" 2>/dev/null || true
  exit 1
fi
cat > "$dir/window.xml" <<'EOF'
<openbox_config xmlns="http://openbox.org/3.4/rc">
  <applications>
    <application class="*" type="normal"><decor>no</decor><maximized>yes</maximized></application>
  </applications>
</openbox_config>
EOF
if [ -x "$dir/capture" ]; then
  (cd "$dir" && exec ./capture "${geometry%x*}" "${geometry#*x}" "$fps") >>"$dir/capture.log" 2>&1 &
  capture_pid=$!
fi
accel=software
virgl_fallback=0
virgl_fallback_reason=""
if [ "$software" = 1 ]; then
  accel=software
  virgl_fallback_reason="forced_software"
  echo "TermFoldGL: software (forced)"
  shellforge_enable_software_gl
elif [ -S "$dir/gpu" ] && [ -x "$dir/probe" ]; then
  if LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=virpipe VTEST_SOCKET_NAME="$dir/gpu" timeout 5 "$dir/probe" >"$dir/result" 2>&1; then
    # VirGL works: the app itself still needs LIBGL_ALWAYS_SOFTWARE=1 so Mesa selects the
    # virpipe Gallium driver instead of trying Android's absent host GL driver.
    export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=virpipe VTEST_SOCKET_NAME="$dir/gpu"
    accel=$(head -n 1 "$dir/result")
    [ -n "$accel" ] || accel=virgl
  else
    probe_status=$?
    echo "TermFoldGL: probe failed $probe_status"
    tail -n 10 "$dir/result" | sed 's/^/TermFoldGL: /'
    accel=software
    virgl_fallback=1
    virgl_fallback_reason="probe_failed_$probe_status"
    shellforge_enable_software_gl
  fi
else
  accel=software
  virgl_fallback=1
  virgl_fallback_reason="no_virgl_bridge"
  shellforge_enable_software_gl
fi
if [ "$virgl_fallback" = 1 ]; then
  export SHELLFORGE_VIRGL_FALLBACK=1
  export SHELLFORGE_VIRGL_FALLBACK_REASON="$virgl_fallback_reason"
  echo "TermFoldGL: virgl_fallback=1 reason=$virgl_fallback_reason"
  shellforge_log_line "--- gl: virgl_fallback=1 reason=$virgl_fallback_reason ---"
else
  export SHELLFORGE_VIRGL_FALLBACK=0
  if [ -n "$virgl_fallback_reason" ]; then
    export SHELLFORGE_VIRGL_FALLBACK_REASON="$virgl_fallback_reason"
  else
    unset SHELLFORGE_VIRGL_FALLBACK_REASON || true
  fi
fi
echo "TermFoldGL: $accel"
if [ "$launch_mode" = electron ]; then
  if [ "$accel" = software ]; then args+=(--disable-gpu)
  else args+=(--use-gl=angle --use-angle=gles --ignore-gpu-blocklist --enable-gpu-rasterization)
  fi
fi
shellforge_start_openbox
# EOF on the pipe means the Android activity closed or its process died.
exec 3<&0
cat <&3 >/dev/null &
watcher=$!
# Scope the explicit, one-launch Firefox workaround to the browser process.
client_env=()
case "${bin##*/}" in
  firefox|firefox-esr)
    # Use a single CSS scale instead of multiplying GTK and Firefox DPI.
    # Default preferences apply to this process only. Keep the user's profile intact.
    prefs="pref(\"layout.css.devPixelsPerPx\",\"$GDK_DPI_SCALE\");"
    if [[ $mobile_major =~ ^[0-9]+$ ]]; then
      major=$(awk -F'[=.]' '/^Version=/{print $2; exit}' "/usr/lib/${bin##*/}/application.ini" 2>/dev/null || true)
      if ! [[ $major =~ ^[0-9]+$ ]]; then
        major=$(dpkg-query -W -f='${Version}' "${bin##*/}" 2>/dev/null | sed -E 's/^([0-9]+:)?([0-9]+).*/\2/')
      fi
      if [[ $major =~ ^[0-9]+$ ]]; then
        ua="Mozilla/5.0 (Android $mobile_major; Mobile; rv:$major.0) Gecko/$major.0 Firefox/$major.0"
        prefs+="pref(\"general.useragent.override\",\"$ua\");"
      fi
    fi
    client_env=(GDK_SCALE=1 GDK_DPI_SCALE=1 "MOZ_DEFAULT_PREFS=$prefs")
    if [ "$launch_mode" = firefox ]; then client_env+=(MOZ_DISABLE_CONTENT_SANDBOX=1); fi
    ;;
esac
started_ms=$(shellforge_now_ms)
shellforge_clean_stale_locks
shellforge_log_header
shellforge_launch_app
client_started_ms=$started_ms
mapped() {
  local list
  if command -v xprop >/dev/null 2>&1; then
    list=$(xprop -root _NET_CLIENT_LIST 2>/dev/null || true)
  elif command -v xwininfo >/dev/null 2>&1; then
    list=$(xwininfo -root -children 2>/dev/null | grep -E '^[[:space:]]+0x[0-9a-f]+' || true)
  else
    return 1
  fi
  [[ "$list" =~ 0x[0-9a-f]+ ]]
}
if command -v xprop >/dev/null 2>&1 || command -v xwininfo >/dev/null 2>&1; then
  (
    seen=0
    while kill -0 "$client" 2>/dev/null; do
      elapsed=$(( $(shellforge_now_ms) - client_started_ms ))
      if mapped; then
        if [ "$seen" = 0 ]; then
          printf 'window-mapped %s\n' "$elapsed" > "$dir/status"
          seen=1
        fi
        exit 0
      elif [ "$seen" = 0 ] && [ "$elapsed" -ge 10000 ]; then
        printf 'no-window %s\n' "$elapsed" > "$dir/status"
        seen=1
        # Keep polling briefly so a slow first window can still clear the failure sheet.
        while kill -0 "$client" 2>/dev/null; do
          if mapped; then
            printf 'window-mapped %s\n' "$(( $(shellforge_now_ms) - client_started_ms ))" > "$dir/status"
            exit 0
          fi
          sleep 0.2
        done
        exit 0
      fi
      sleep 0.1
    done
  ) &
  monitor=$!
fi
result=0
wait -n -p finished "$client" "$server" "$watcher" || result=$?
if [ "${finished:-}" = "$client" ]; then
  if [ -n "$monitor" ]; then
    kill "$monitor" 2>/dev/null || true
    wait "$monitor" 2>/dev/null || true
  fi
  elapsed=$(( $(shellforge_now_ms) - client_started_ms ))
  printf 'client-exit %s %s\n' "$result" "$elapsed" > "$dir/status"
  if [ "$result" = 0 ]; then
    : > "$dir/client-closed"
  fi
fi
exit "$result"
