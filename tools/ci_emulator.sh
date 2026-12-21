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
python3 -u tools/ci_device.py --check-image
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
cores=$(nproc)
if (( cores > 4 )); then cores=4; fi
emulator -avd "$device" -port 5554 -no-window -no-boot-anim -no-snapshot -no-audio -no-metrics \
  -gpu swangle -cores "$cores" -camera-front none -camera-back emulated > "$RUNNER_TEMP/avd.log" 2>&1 &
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
python3 -u tools/ci_device.py
kill -0 "$avd_pid"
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
python3 -u tools/ci_assistant.py
adb shell settings put secure show_ime_with_hard_keyboard 1
# Host tooling is resolved in the build step. Avoid a second trip to Maven
# Central after the clean install and shortcut checks have already passed.
./gradlew --offline --no-daemon --console=plain --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process \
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
