#!/usr/bin/env bash
# Runs CleanTube on an Android TV emulator, so testing doesn't need a real TV.
#
#   ./emu.sh setup          download the emulator and an Android TV 14 image, about 10 GB
#   ./emu.sh start          open the virtual TV window
#   ./emu.sh run            build, install and open CleanTube, starting the TV if needed
#   ./emu.sh key up ok      press remote buttons: up down left right ok back home play
#   ./emu.sh shot out.png   save a screenshot
#   ./emu.sh stop           close the virtual TV
#
# In the window, the arrow keys are the D-pad, Enter is OK and Esc is Back.
# The phone remote is at http://127.0.0.1:8080 while the virtual TV runs.
# Everything lives in .tools. Delete .tools/emulator, .tools/system-images and
# .tools/avd to remove it. setup is only tested on Apple Silicon Macs.
set -euo pipefail
cd "$(dirname "$0")"

SDK="$PWD/.tools"
# setup needs Java 17+. Use the one in .tools when no other is set.
if [ -d "$SDK/jdk" ]; then export JAVA_HOME="${JAVA_HOME:-$SDK/jdk}"; fi
AVD=cleantube-tv
IMAGE="system-images;android-34;android-tv;arm64-v8a"
CLT_URL=https://dl.google.com/android/repository/commandlinetools-mac_arm64-16111833_latest.zip
export ANDROID_SDK_ROOT="$SDK" ANDROID_HOME="$SDK" ANDROID_AVD_HOME="$SDK/avd"

# -e means the emulator, so a real TV connected over adb is never touched.
adb() { "$SDK/platform-tools/adb" -e "$@"; }
running() { [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; }

setup() {
  if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
    tmp=$(mktemp -d)
    curl -fL -o "$tmp/clt.zip" "$CLT_URL"
    unzip -q "$tmp/clt.zip" -d "$tmp"
    mkdir -p "$SDK/cmdline-tools"
    mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
  fi
  # Accepts the Android SDK license.
  yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" --licenses >/dev/null
  "$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" emulator "$IMAGE"
  mkdir -p "$ANDROID_AVD_HOME"
  echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd -n "$AVD" -k "$IMAGE" -d tv_1080p --force
  # Mac keyboard as the remote, the Mac's GPU, and enough memory for 1080p video.
  python3 - "$ANDROID_AVD_HOME/$AVD.avd/config.ini" <<'PY'
import re, sys
path = sys.argv[1]
text = open(path).read()
for key, value in {"hw.keyboard": "yes", "hw.gpu.enabled": "yes", "hw.gpu.mode": "host", "hw.ramSize": "3072"}.items():
    text = re.sub(rf"(?m)^{re.escape(key)}=.*$", f"{key}={value}", text)
open(path, "w").write(text)
PY
  echo "Done. Next: ./emu.sh run"
}

start() {
  if running; then return; fi
  [ -d "$ANDROID_AVD_HOME/$AVD.avd" ] || { echo "Run ./emu.sh setup first."; exit 1; }
  nohup "$SDK/emulator/emulator" -avd "$AVD" -no-snapshot-save -no-boot-anim -no-metrics \
    >"$SDK/avd/emulator.log" 2>&1 &
  echo "Starting the virtual TV..."
  for _ in $(seq 60); do running && break; sleep 2; done
  running || { echo "It didn't boot. See $SDK/avd/emulator.log"; exit 1; }
  # Play Protect blocks sideloaded test builds.
  adb shell settings put global verifier_verify_adb_installs 0
  adb shell settings put global package_verifier_enable 0
  adb shell settings put global package_verifier_user_consent -1
  adb forward tcp:8080 tcp:8080 >/dev/null
}

keycode() {
  case "$1" in
    up|down|left|right) echo "DPAD_$(echo "$1" | tr a-z A-Z)" ;;
    ok) echo DPAD_CENTER ;;
    back) echo BACK ;;
    home) echo HOME ;;
    play) echo MEDIA_PLAY_PAUSE ;;
    *) echo "Unknown button: $1" >&2; exit 1 ;;
  esac
}

case "${1:-run}" in
  setup) setup ;;
  start) start ;;
  run)
    start
    ./build.sh
    adb install -r CleanTube.apk
    adb shell am force-stop com.cleantube.tv
    adb shell am start -n com.cleantube.tv/.MainActivity >/dev/null
    echo "CleanTube is open on the virtual TV."
    ;;
  key)
    shift
    for button in "$@"; do adb shell input keyevent "KEYCODE_$(keycode "$button")"; done
    ;;
  shot) adb exec-out screencap -p > "${2:-screenshot.png}" ;;
  stop) adb emu kill >/dev/null 2>&1 || true ;;
  *) sed -n '2,15p' "$0"; exit 1 ;;
esac
