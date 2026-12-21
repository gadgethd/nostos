#!/usr/bin/env bash
# Run only on a fresh Linux Actions runner. Local instructions are in docs/testing.md.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_OS:-}" == Linux && -n "${RUNNER_TEMP:-}" ]]
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/build-tools/$TOOLS:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
export ANDROID_AVD_HOME
ANDROID_AVD_HOME="$(mktemp -d "$RUNNER_TEMP/nostos-avd.XXXXXXXX")"
export ANDROID_SERIAL=emulator-5554
[[ "$ANDROID_TEST_API" =~ ^(31|34|37)$ ]]
device="nostos-ci-$ANDROID_TEST_API"
port=51847
if [[ -n "$(adb devices | awk 'NR>1 && NF {print $1}')" ]]; then
  echo "Expected an empty runner without connected devices." >&2
  exit 1
fi
echo no | avdmanager create avd --name "$device" --package "$ANDROID_TEST_IMAGE" --device pixel_6
cat >> "$ANDROID_AVD_HOME/$device.avd/config.ini" <<'END'
hw.keyboard=yes
hw.lcd.width=864
hw.lcd.height=1872
hw.lcd.density=352
hw.ramSize=2560
disk.dataPartition.size=3G
END

finish() {
  if [[ -n "${fixture_pid:-}" ]]; then
    kill "$fixture_pid" 2>/dev/null || true
    wait "$fixture_pid" || true
  fi
  if [[ "$(adb emu avd name 2>/dev/null | tr -d '\r' | head -n 1)" == "$device" ]]; then
    adb emu kill || true
  fi
}
trap finish EXIT
emulator -avd "$device" -port 5554 -no-window -no-boot-anim -no-snapshot -no-audio -no-metrics \
  -gpu swangle -cores 2 -camera-front none -camera-back emulated > "$RUNNER_TEMP/avd.log" 2>&1 &
avd_pid=$!
timeout 150 adb wait-for-device || { tail -50 "$RUNNER_TEMP/avd.log"; exit 1; }
for attempt in {1..240}; do
  kill -0 "$avd_pid" || { tail -50 "$RUNNER_TEMP/avd.log"; exit 1; }
  [[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]] && break
  sleep 1
done
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
[[ "$(adb emu avd name | tr -d '\r' | head -n 1)" == "$device" ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == "$ANDROID_TEST_API" ]]
adb shell input keyevent 82
for key in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$key" 0
done
adb shell settings put system screen_off_timeout 1800000
adb shell settings put secure show_ime_with_hard_keyboard 0
# sys.boot_completed can be set while FallbackHome is still replacing the lock
# screen. Don't start entering the server address until the real launcher owns focus.
adb shell wm dismiss-keyguard
ready=0
for attempt in {1..90}; do
  kill -0 "$avd_pid"
  if adb shell dumpsys window displays | grep -i 'mCurrentFocus=.*launcher' >/dev/null; then
    ready=$((ready + 1))
    if (( ready >= 4 )); then break; fi
  else
    ready=0
  fi
  sleep 2
done
(( ready >= 4 )) || { echo "The emulator launcher never became ready." >&2; exit 1; }
python3 -u tools/fixture.py --port "$port" &
fixture_pid=$!
for attempt in {1..30}; do
  kill -0 "$fixture_pid"
  if python3 -c "from tools.device_smoke import fixture_counts; fixture_counts($port)" 2>/dev/null; then break; fi
  sleep 1
done
kill -0 "$fixture_pid"
# Smoke refuses an existing installation. Run this before Gradle installs instrumentation.
python3 -u tools/device_smoke.py --debug --port "$port" app/build/outputs/apk/debug/app-debug.apk
[[ "$(adb devices | awk 'NR>1 && NF {print $1}')" == "$ANDROID_SERIAL" ]]
# Exercise the system shortcut on this job's disposable, audio-disabled emulator.
# The reverse mapping has been removed. No microphone samples leave the AVD.
python3 -u - <<'PY'
from tools import device_smoke as ui
import os
import time

expected = "nostos-ci-" + os.environ["ANDROID_TEST_API"]
if ui.shell("getprop", "ro.kernel.qemu") != "1" or ui.adb("emu", "avd", "name").splitlines()[0] != expected.encode():
    raise SystemExit("Assistant checks require the isolated CI emulator.")
ui.PACKAGE = package = "dev.nostos.debug"
role = "android.app.role.ASSISTANT"
permission = "android.permission.RECORD_AUDIO"
holder = ui.shell("cmd", "role", "get-role-holders", role)

def wait_for(label, satisfied):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        if satisfied():
            return
        time.sleep(.35)
    raise SystemExit("Assistant shortcut did not reach " + label)

def home():
    return any("launcher" in row.lower() for row in ui.shell("dumpsys", "window", "displays").splitlines()
               if "mCurrentFocus=" in row)

def capturing():
    return "(running)" in ui.shell("cmd", "appops", "get", package, "RECORD_AUDIO")

try:
    ui.shell("cmd", "role", "add-role-holder", role, package)
    wait_for("role selected", lambda: ui.shell("cmd", "role", "get-role-holders", role) == package)
    ui.shell("pm", "grant", package, permission)
    ui.shell("input", "keyevent", "HOME")
    wait_for("launcher", home)
    if capturing():
        raise SystemExit("The permission grant must not start recording.")
    for switch_to_text in (False, True):
        ui.shell("input", "keyevent", "KEYCODE_ASSIST")
        ui.point("Listening", timeout=30)
        wait_for("audio capture", capturing)
        if switch_to_text:
            ui.hit("Assistant options")
            ui.hit("Type a message")
            wait_for("microphone off while typing", lambda: not capturing())
        ui.hit("Close assistant" if switch_to_text else "End call and dismiss")
        wait_for("original launcher with microphone off", lambda: home() and not capturing())
    print("Android shortcut, hands-free, switch to typing and dismissal passed.")
finally:
    ui.shell("pm", "revoke", package, permission)
    if holder:
        ui.shell("cmd", "role", "add-role-holder", role, holder)
    else:
        ui.shell("cmd", "role", "remove-role-holder", role, package)
    wait_for("original role restored", lambda: ui.shell("cmd", "role", "get-role-holders", role) == holder)
PY
adb shell settings put secure show_ime_with_hard_keyboard 1
./gradlew --no-daemon --console=plain --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process \
  :app:connectedDebugAndroidTest
python3 - <<'PY'
from pathlib import Path
from xml.etree import ElementTree
tests = []
for report in Path("app/build/outputs/androidTest-results/connected").rglob("TEST-*.xml"):
    tests.extend(ElementTree.parse(report).iter("testcase"))
skipped = sum(case.find("skipped") is not None for case in tests)
print(f"Instrumented tests: {len(tests)}, skipped: {skipped}")
if not tests or skipped:
    raise SystemExit("Expected a complete device test run.")
PY
