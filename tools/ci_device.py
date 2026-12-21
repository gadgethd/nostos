"""Make sure Android has finished first boot before installing the test APK."""
import os
import re
import subprocess
import time

import device_smoke as ui


def verify_emulator():
    api = os.environ["ANDROID_TEST_API"]
    expected = "nostos-ci-" + api
    if (api not in {"31", "34", "37"} or ui.shell("getprop", "ro.kernel.qemu") != "1"
            or ui.adb("emu", "avd", "name").splitlines()[:1] != [expected.encode()]
            or ui.shell("getprop", "ro.build.version.sdk") != api):
        raise SystemExit("Device checks require the isolated CI emulator.")
    return api


def prepare_display():
    ui.shell("input", "keyevent", "KEYCODE_WAKEUP")
    ui.shell("wm", "dismiss-keyguard")
    for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        ui.shell("settings", "put", "global", key, "0")
    for namespace, key, value in [("system", "screen_off_timeout", "1800000"),
                                  ("secure", "show_ime_with_hard_keyboard", "0")]:
        ui.shell("settings", "put", namespace, key, value)
        if ui.shell("settings", "get", namespace, key) != value:
            return False
    return True


def boot_state():
    focus = next((line for line in ui.shell("dumpsys", "window", "displays").splitlines()
                  if "mCurrentFocus=" in line), "")
    # Some cold API 37 images show an ANR while System UI starts. Only wait for
    # that system component. Never dismiss app errors or press a close button.
    if re.search(r"Application Not Responding: com\.android\.systemui(?:[ }\s]|$)", focus):
        for node, centre in ui.dump():
            if (node.get("package") == "android" and node.get("resource-id") == "android:id/aerr_wait"
                    and node.get("text") == "Wait"):
                ui.tap(centre)
                return "waiting for System UI"
        return "System UI dialog"
    if "launcher" in focus.lower() and "not responding" not in focus.lower():
        return "launcher"
    if "FallbackHome" in focus:
        return "initializing home"
    if "StatusBar" in focus or "Keyguard" in focus:
        return "lock screen"
    return "no launcher focus"


def main():
    api = verify_emulator()
    # sys.boot_completed can precede a settings service restart and the end of
    # FallbackHome. Only retry idempotent device preparation, never app actions.
    prepared = False
    consecutive = 0
    previous = ""
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        try:
            if not prepared:
                prepared = prepare_display()
            state = boot_state() if prepared else "settings pending"
            if state == "lock screen":
                prepared = False
        except (subprocess.SubprocessError, OSError):
            prepared = False
            state = "Android services pending"
        if state != previous:
            print(f"Android API {api} first boot · {state}", flush=True)
            previous = state
        consecutive = consecutive + 1 if state == "launcher" else 0
        if consecutive >= 8:
            verify_emulator()
            return
        time.sleep(2)
    raise SystemExit("The emulator did not become ready before installation.")


if __name__ == "__main__":
    main()
