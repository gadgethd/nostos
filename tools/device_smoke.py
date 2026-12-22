"""Black-box check of an already signed APK. Use a fresh English phone AVD.

Start the loopback fixture in a second terminal first. This script needs adb, aapt
and apksigner on PATH and an explicit ANDROID_SERIAL. It refuses a physical
device or existing installation. It never prints text from the accessibility tree.
"""
import argparse
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import shlex
import socket
import subprocess
import time
import xml.etree.ElementTree as ET

APP_ID = "dev.nostos"
PACKAGE = APP_ID
PORT = 8765
LOOPBACK = str(ipaddress.IPv4Address(socket.INADDR_LOOPBACK))


def adb(*args, timeout=30):
    return subprocess.check_output(["adb", "-s", os.environ["ANDROID_SERIAL"], *args],
                                   timeout=timeout, stderr=subprocess.DEVNULL)


def shell(*args):
    return adb("shell", shlex.join(map(str, args))).decode().strip()


def tap(point):
    shell("input", "tap", *point)
    time.sleep(.42)


def dump():
    raw = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    start, end = raw.find(b"<?xml"), raw.find(b"</hierarchy>")
    if start == -1 or end == -1:
        return []
    root = ET.fromstring(raw[start:end + len(b"</hierarchy>")])
    result = []
    for item in root.iter("node"):
        x, y, right, bottom = map(int, re.findall(r"-?\d+", item.get("bounds")))
        # Older Android versions can list off-screen Compose labels with empty bounds.
        # Keep looking or scroll instead of treating the corner of the screen as a tap.
        if right <= x or bottom <= y:
            continue
        result.append((item, ((x + right) // 2, (y + bottom) // 2)))
    return result


def scroll_form(items, *, to_start=False):
    # The root window extends behind Gboard. Swiping from there can type a
    # word into the focused address field. Use the current list viewport.
    views = []
    for item, _ in items:
        if (item.get("package") != PACKAGE or item.get("scrollable") != "true"
                or item.get("class") in {"android.widget.EditText", "android.widget.HorizontalScrollView"}):
            continue
        left, top, right, bottom = map(int, re.findall(r"-?\d+", item.get("bounds")))
        views.append((bottom - top, left, top, right))
    if not views:
        return
    height, left, top, right = max(views)
    x = (left + right) // 2
    a, b = (0.22, 0.80) if to_start else (0.80, 0.30)
    shell("input", "swipe", x, top + int(height * a), x, top + int(height * b), 370)
    time.sleep(.6)


def point(label, *, contains=False, scroll=False, timeout=30):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        items = dump()
        for item, center in items:
            if item.get("package") != PACKAGE:
                continue
            for name in ("text", "content-desc"):
                value = item.get(name, "")
                if value == label or (contains and label in value):
                    return center
        if scroll:
            scroll_form(items)
        if not items:
            time.sleep(.25)
    raise RuntimeError(f"Expected test control unavailable ({label})")


def hit(label, **kwargs):
    tap(point(label, **kwargs))


def check_editor(label, expected, timeout=20):
    # A tap can land on the field's label before the text input connection is
    # ready. Inspect the editable parent, never a placeholder or echoed message.
    until = time.monotonic() + timeout
    state = "editor not found"
    unfocused = None
    restored = False
    while time.monotonic() < until:
        items = dump()
        candidates = []
        for field, center in items:
            if (field.get("package") != PACKAGE or field.get("class") != "android.widget.EditText"
                    or field.get("enabled") != "true" or field.get("password") != "false"):
                continue
            if not any(label in (node.get("text"), node.get("content-desc")) for node in field.iter()):
                continue
            current = field.get("text", "")
            if current != expected:
                state = f"received {len(current)} of {len(expected)} expected characters"
                continue
            if field.get("focused") == "true":
                if restored and expected:
                    # A refocus tap may move the caret. Only move it after rechecking
                    # the package, label, enabled state and the entire current value.
                    shell("input", "keyevent", "KEYCODE_MOVE_END")
                return
            candidates.append(center)
            state = "editor not focused"
        # The input method can take focus during cold setup. Recover once only
        # after two fresh trees agree. Never repeat input or touch an unknown field.
        candidate = candidates[0] if len(candidates) == 1 else None
        if not restored and candidate is not None and candidate == unfocused:
            print(f"Restoring focus to {label} after verified entry", flush=True)
            tap(candidate)
            restored = True
        unfocused = candidate
        if not items:
            time.sleep(.25)
    raise RuntimeError(f"Could not verify {label} input ({state})")


def enter(label, value):
    if not re.fullmatch("[a-zA-Z0-9 ./:-]+", value):
        raise ValueError("Only fixed synthetic input is supported")
    hit(label, scroll=True)
    check_editor(label, "")
    # Android timestamps the whole input batch at once. On a busy emulator it
    # can discard the tail as stale. Wait for each edit before typing more.
    # On first launch the keyboard is still starting and the server address
    # requires shifted punctuation. Verify every character before continuing.
    stride = 1 if label == "Server address" else 6
    for offset in range(0, len(value), stride):
        chunk = value[offset:offset + stride]
        shell("input", "text", chunk.replace(" ", "%s"))
        check_editor(label, value[:offset + len(chunk)])
    # Keep focus. Even a visible IME can move between a window check and BACK.
    # A fresh accessibility dump supplies the usable bounds for the next action.


def launch():
    shell("am", "start", "-W", "-n", f"{PACKAGE}/{APP_ID}.MainActivity")
    time.sleep(.7)


def guard_device():
    if not re.fullmatch(r"emulator-[0-9]+", os.environ.get("ANDROID_SERIAL", "")) or shell("getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Select a dedicated AVD using ANDROID_SERIAL.")
    packages = shell("pm", "list", "packages", "-u").splitlines()
    if not packages or any(not entry.startswith("package:") for entry in packages):
        raise SystemExit("Could not verify installed packages. Use an unlocked, dedicated AVD.")
    if any(entry == f"package:{APP_ID}" or entry.startswith(f"package:{APP_ID}.") for entry in packages):
        raise SystemExit("Nostos or its tests already exist on this device. Use a clean disposable AVD.")


def guard_apk(apk, debug):
    manifest = subprocess.check_output(["aapt", "dump", "badging", str(apk)]).decode()
    package = APP_ID + (".debug" if debug else "")
    if not any(line.startswith(f"package: name='{package}'") for line in manifest.splitlines()) or \
            ("application-debuggable" in manifest.splitlines()) != debug:
        raise SystemExit("Expected the debug APK." if debug else "Expected a release APK.")
    subprocess.run(["apksigner", "verify", str(apk)], check=True)
    print("APK SHA-256", hashlib.sha256(apk.read_bytes()).hexdigest(), flush=True)
    return package


def fixture_counts(port):
    # Use a literal loopback address and no redirects, system proxies or external dependencies.
    if not 1 <= port <= 65535:
        raise SystemExit("Invalid fixture port.")
    client = http.client.HTTPConnection(LOOPBACK, port, timeout=4)
    try:
        client.request("GET", "/__nostos_fixture__")
        response = client.getresponse()
        if response.status == 200:
            data = json.loads(response.read(4096))
            if isinstance(data, dict) and data.get("fixture") == "nostos-local-v1":
                counts = data.get("counts")
                if isinstance(counts, dict) and all(type(v) is int and v >= 0 for v in counts.values()):
                    return counts
    except (OSError, ValueError, http.client.HTTPException):
        pass
    finally:
        client.close()
    raise SystemExit("Start tools/fixture.py on the selected loopback port.")


def main(apk, debug=False, port=PORT):
    global PACKAGE
    guard_device()
    PACKAGE = guard_apk(apk, debug)
    before = fixture_counts(port)
    if any(row.split()[1:2] == [f"tcp:{PORT}"] for row in adb("reverse", "--list").decode().splitlines()):
        raise SystemExit("Device reverse port is already in use. Select a clean AVD.")
    if b"Success" not in adb("install", str(apk), timeout=120):
        raise RuntimeError("Installation failed")
    shell("wm", "dismiss-keyguard")
    address = f"tcp:{PORT}"
    adb("reverse", "--no-rebind", address, f"tcp:{port}")
    try:
        launch()
        server = f"http://{LOOPBACK}:{PORT}/demo/v1/"
        enter("Server address", server)
        # Exercise both paths by touch. Clear the first warning before testing the second.
        for action in ("Enter models manually", "Find models"):
            hit(action, scroll=True)
            point("Trusted LAN is off", contains=True, scroll=True)
            if before != fixture_counts(port):
                raise RuntimeError("Unexpected traffic before granting LAN trust.")
            # Return to the top of the form before enabling the exact test address.
            for _ in range(2):
                scroll_form(dump(), to_start=True)
            point(server)
            hit("Trust unencrypted LAN", scroll=True)
            if action == "Enter models manually":
                point("Model list · GET", contains=True)
                hit("Trust unencrypted LAN", scroll=True)
        if before != fixture_counts(port):
            raise RuntimeError("Editing LAN trust must not start discovery.")
        hit("Find models", scroll=True)
        point("6 models found", contains=True)
        # Touch the editor and make the model details row disappear and reappear.
        # Check the value before leaving the scrollable form with the field focused.
        hit("Chat", scroll=True)
        hit("Orion", scroll=True)
        shell("input", "keyevent", "KEYCODE_MOVE_END", "KEYCODE_DEL")
        point("Orio")
        shell("input", "text", "n")
        point("Orion")
        point("Model details", scroll=True)
        hit("Done", scroll=True)
        point("6 models found", contains=True)
        for model in ("Orion", "Listen", "Sonata", "Call"):
            point(model, contains=True, scroll=True)
        hit("Speech")
        hit("Browse speech voices", scroll=True)
        hit("Cove")
        hit("Done", scroll=True)
        hit("Continue", scroll=True)
        hit("Skip")
        if fixture_counts(port) != dict(before, catalog=before.get("catalog", 0) + 1,
                                       requests=before.get("requests", 0) + 1):
            raise RuntimeError("Discovery must contact only the configured catalog once.")
        print("One server discovered chat, transcription, speech models and voice names.", flush=True)
        enter("Message", "Plan a morning walk")
        hit("Send message")
        point("just after sunrise", contains=True)
        point("Input tokens, 84. Output tokens, 26")
        hit("Reply actions")
        point("Input tokens · 84", contains=True)
        point("Output tokens · 26", contains=True)
        point("Cached input · 32 tokens", contains=True)
        shell("input", "keyevent", "BACK")
        print("Streamed answer and token counts received.", flush=True)
        enter("Message", "Calculate six times seven")
        hit("Send message")
        point("Use calculator?")
        hit("Allow once")
        point("Completed · 42")
        point("Six times seven is 42", contains=True)
        enter("Message", "Draft for later")
        print("Approved calculator completed and returned its result.", flush=True)

        shell("am", "start", "-W", "-a", "android.intent.action.ASSIST", "-n", f"{PACKAGE}/{APP_ID}.AssistantActivity")
        hit("Assistant options")
        hit("Type a message")
        enter("Message", "Compare routes")
        hit("Send message")
        point("Choose one to see the details", contains=True)
        point("Three ways to the harbour", scroll=True)
        hit("Collapse panel", scroll=True)
        hit("Show panel")
        hit("Assistant options")
        point("Open Nostos")
        shell("input", "keyevent", "BACK")
        hit("Close assistant")
        point("Draft for later")
        after = fixture_counts(port)
        for marker in ("panel-returned", "calculator-returned"):
            if after.get(marker, 0) != before.get(marker, 0) + 1:
                raise RuntimeError("Expected one panel and one approved action.")
        print("Assistant received a native panel and restored the original draft.", flush=True)
    finally:
        adb("reverse", "--remove", address)
    # No matching server is reachable on the device now.
    shell("am", "force-stop", PACKAGE)
    launch()
    point("Draft for later")
    point("Completed · 42")
    hit("Conversations")
    point("Plan a morning walk")
    hit("Plan a morning walk")
    point("Six times seven is 42", contains=True)
    print("Cold start, draft, history and offline reopen passed.", flush=True)
    hit("Conversations")
    hit("Settings")
    hit("Voice & dictation", scroll=True)
    hit("Realtime", scroll=True)
    hit("Call", contains=True, scroll=True)
    hit("Browse realtime voices", scroll=True)
    point("Wren")
    shell("input", "keyevent", "BACK")
    hit("Done", scroll=True)
    for _ in range(2):
        scroll_form(dump(), to_start=True)
    hit("Turn-based")
    point("Sonata", contains=True, scroll=True)
    point("Cove", contains=True, scroll=True)
    if fixture_counts(port) != after:
        raise RuntimeError("Unexpected traffic during offline navigation.")
    print("Offline service lists, Realtime and saved voice selections passed.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--debug", action="store_true", help="Require the separate debug package and debuggable flag")
    parser.add_argument("--port", type=int, default=PORT, help="Loopback fixture port on the host")
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    main(args.apk, args.debug, args.port)
