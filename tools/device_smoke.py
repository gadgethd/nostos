"""Black-box check of an already signed release. Use a fresh English phone AVD.

Start the loopback fixture in a second terminal first. This script needs adb, aapt
and apksigner on PATH and an explicit ANDROID_SERIAL. It refuses a physical
device or existing installation. It never prints text from the accessibility tree.
"""
import argparse
import hashlib
import ipaddress
import os
from pathlib import Path
import re
import shlex
import socket
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.nostos"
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


def point(label, *, contains=False, scroll=False, timeout=15):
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
        if scroll and items:
            width, height = items[0][1]
            shell("input", "swipe", width, int(height * 1.6), width, int(height * .66), 450)
            time.sleep(.6)
    raise RuntimeError(f"Expected test control unavailable ({label})")


def hit(label, **kwargs):
    tap(point(label, **kwargs))


def enter(label, value):
    hit(label, scroll=True)
    if not re.fullmatch("[a-zA-Z0-9 ./:-]+", value):
        raise ValueError("Only fixed synthetic input is supported")
    shell("input", "text", value.replace(" ", "%s"))
    time.sleep(.3)
    if "mInputShown=true" in shell("dumpsys", "input_method"):
        shell("input", "keyevent", "BACK")
        time.sleep(.4)


def launch():
    shell("am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    time.sleep(.7)


def main(apk):
    if not os.environ.get("ANDROID_SERIAL", "").startswith("emulator-") or shell("getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Select a dedicated AVD using ANDROID_SERIAL.")
    if f"package:{PACKAGE}" in shell("pm", "list", "packages", PACKAGE).splitlines():
        raise SystemExit("The release app is already installed.")
    manifest = subprocess.check_output(["aapt", "dump", "badging", str(apk)]).decode()
    if f"package: name='{PACKAGE}'" not in manifest or "application-debuggable" in manifest:
        raise SystemExit("Expected a release APK.")
    subprocess.run(["apksigner", "verify", str(apk)], check=True)
    print("APK SHA-256", hashlib.sha256(apk.read_bytes()).hexdigest(), flush=True)
    with socket.create_connection((LOOPBACK, PORT), timeout=2):
        pass
    if b"Success" not in adb("install", str(apk), timeout=120):
        raise RuntimeError("Installation failed")
    shell("wm", "dismiss-keyguard")
    address = f"tcp:{PORT}"
    adb("reverse", "--no-rebind", address, address)
    try:
        launch()
        hit("Connect an endpoint")
        enter("Endpoint name", "Harbour")
        enter("Base URL", f"http://{LOOPBACK}:{PORT}/demo/v1")
        hit("Save")
        point("Trusted LAN is off", contains=True, scroll=True)
        # Return to the top of the form before enabling the exact test address.
        for _ in range(2):
            width, height = dump()[0][1]
            shell("input", "swipe", width, int(height * .55), width, int(height * 1.65), 300)
        time.sleep(.7)
        hit("Trust this LAN endpoint")
        hit("Save & set up voice", scroll=True)
        point("Choose a model")
        hit("Orion")
        point("Voice setup")
        point("Listen", scroll=True)
        hit("Browse speech models", scroll=True)
        hit("Sonata")
        hit("Browse speech voices", scroll=True)
        hit("Cove")
        hit("Save")
        print("One server discovered chat, transcription, speech models and voice names.", flush=True)
        enter("Message", "Plan a morning walk")
        hit("Send message")
        point("just after sunrise", contains=True)
        point("cached", contains=True)
        print("Streamed answer and token counts received.", flush=True)
        enter("Message", "Calculate six times seven")
        hit("Send message")
        point("Use calculator?")
        hit("Allow once")
        point("Completed · 42")
        point("Six times seven is 42", contains=True)
        enter("Message", "Draft for later")
        print("Approved calculator completed and returned its result.", flush=True)

        shell("am", "start", "-W", "-a", "android.intent.action.ASSIST", "-n", f"{PACKAGE}/.AssistantActivity")
        hit("Assistant options")
        hit("Type a message")
        enter("Message", "Compare routes")
        hit("Send message")
        point("Three ways to the harbour")
        point("Choose one to see the details", contains=True)
        hit("Assistant options")
        hit("Collapse details")
        hit("Show details")
        point("Three ways to the harbour")
        hit("Close assistant")
        point("Draft for later")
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
    hit("Voice")
    hit("Realtime", scroll=True)
    point("Call", scroll=True)
    hit("Browse realtime voices", scroll=True)
    point("Wren")
    shell("input", "keyevent", "BACK")
    hit("Turn-based")
    point("Sonata", scroll=True)
    point("Cove", scroll=True)
    shell("input", "keyevent", "BACK")
    shell("input", "keyevent", "BACK")
    print("Offline service lists, Realtime and saved voice selections passed.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    main(parser.parse_args().apk)
