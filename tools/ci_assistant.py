"""System shortcut checks for CI's disposable, audio-disabled Android emulator."""
import os
import re
import time

import device_smoke as ui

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


def main():
    api = os.environ["ANDROID_TEST_API"]
    expected = "nostos-ci-" + api
    if (api not in {"31", "34", "37"} or ui.shell("getprop", "ro.kernel.qemu") != "1"
            or ui.adb("emu", "avd", "name").splitlines()[0] != expected.encode()
            or ui.shell("getprop", "ro.build.version.sdk") != api):
        raise SystemExit("Assistant checks require the isolated CI emulator.")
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
