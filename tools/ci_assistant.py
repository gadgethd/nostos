"""System shortcut checks for CI's disposable, audio-disabled Android emulator."""
import re
import time

import device_smoke as ui
from ci_device import verify_emulator

PACKAGE = "dev.nostos.debug"
ROLE = "android.app.role.ASSISTANT"


def current_holder(api):
    # Android 12 supports changing the assistant with cmd role, but does not
    # expose get-role-holders. Inspect the single user's role before any change.
    if api == "31":
        state = ui.shell("dumpsys", "role")
        blocks = re.findall(r"(?m)^\s*name=" + re.escape(ROLE) + r"\s*([^{}]*)\}", state)
        if len(blocks) != 1:
            raise RuntimeError("Expected a single Android assistant role.")
        value = blocks[0].strip()
        if value and not value.startswith("holders="):
            raise RuntimeError("Unexpected Android assistant role format.")
        value = value.removeprefix("holders=")
    else:
        value = ui.shell("cmd", "role", "get-role-holders", ROLE)
    if value and not re.fullmatch(r"[a-zA-Z0-9_.]+", value):
        raise RuntimeError("Ambiguous Android assistant role holder.")
    return value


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
    return "(running)" in ui.shell("cmd", "appops", "get", PACKAGE, "RECORD_AUDIO")


def microphone_blocked():
    """Only accept API 34's empty state or a single software mic switch on user 0."""
    state = ui.shell("dumpsys", "sensor_privacy")
    if "SENSOR PRIVACY MANAGER STATE" in state and "storage_implementation=" in state:
        fields = re.findall(r"\b(?:user_id|sensor|toggle_type|state_type)=\d+\b", state)
        if not fields and "users=" not in state:
            return False
        if (fields[:-1] == ["user_id=0", "sensor=1", "toggle_type=1"]
                and fields[-1] in {"state_type=1", "state_type=2"}):
            return fields[-1] == "state_type=1"
    raise SystemExit("Unrecognized Android sensor privacy state.")


def check_microphone_switch():
    if verify_emulator() != "34" or ui.adb("reverse", "--list").strip() or microphone_blocked():
        raise SystemExit("Expected the offline Android 14 test emulator with microphone access enabled.")
    ui.shell("input", "keyevent", "KEYCODE_ASSIST")
    ui.point("Listening")
    wait_for("active recording before blocking", capturing)
    try:
        ui.shell("cmd", "sensor_privacy", "enable", "0", "microphone")
        wait_for("system microphone block", microphone_blocked)
        ui.point("Microphone unavailable")
        wait_for("capture stopped", lambda: not capturing())
    finally:
        if verify_emulator() != "34":
            raise SystemExit("Test device changed.")
        ui.shell("cmd", "sensor_privacy", "disable", "0", "microphone")
        wait_for("original microphone access", lambda: not microphone_blocked())
    # AppOps can look idle even with a silenced recorder. Test again after
    # restoring access, when a stale recorder would have started listening.
    ui.point("Microphone unavailable")
    retry = ui.point("Retry", scroll=True)
    if capturing():
        raise SystemExit("Restoring microphone access resumed capture without consent.")
    ui.tap(retry)
    ui.point("Listening")
    wait_for("recording after explicit retry", capturing)
    ui.hit("End call and dismiss")
    wait_for("dismissal after retry", lambda: home() and not capturing())
    print("Blocking the device microphone ended capture. Only an explicit retry restarted it.")


def main():
    api = verify_emulator()
    ui.PACKAGE = PACKAGE
    permission = "android.permission.RECORD_AUDIO"
    holder = current_holder(api)

    try:
        ui.shell("cmd", "role", "add-role-holder", ROLE, PACKAGE)
        wait_for("role selected", lambda: current_holder(api) == PACKAGE)
        ui.shell("pm", "grant", PACKAGE, permission)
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
        if api == "34":
            check_microphone_switch()
    finally:
        try:
            ui.shell("pm", "revoke", PACKAGE, permission)
        finally:
            if holder:
                ui.shell("cmd", "role", "add-role-holder", ROLE, holder)
            else:
                ui.shell("cmd", "role", "remove-role-holder", ROLE, PACKAGE)
            wait_for("original role restored", lambda: current_holder(api) == holder)


if __name__ == "__main__":
    main()
