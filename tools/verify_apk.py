"""Verify a release against the version, package, signer, permissions and committed checksum."""

import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import zipfile

LEGACY_CERTIFICATE = "5ee036fa2a07d832f97e230a45486206f27c0d5315c77af1a5ae5f85852138c1"
CERTIFICATE = "9e6ecb78d12b3e42f8ef3a0a28f9506d6dfb9e84bcd148bc1901aee87341304b"
LEGACY_TAGS = frozenset(("v0.1.0", "v0.1.1", "v0.1.2", "v0.1.3", "v0.1.4"))
PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_LOCAL_NETWORK",
    "android.permission.RECORD_AUDIO",
    "android.permission.MODIFY_AUDIO_SETTINGS",
    "dev.nostos.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}


def output(*args):
    return subprocess.check_output(args, text=True)


def check(condition, reason):
    if not condition:
        raise SystemExit(reason)


def signing_certificate(tag):
    return LEGACY_CERTIFICATE if tag in LEGACY_TAGS else CERTIFICATE


def verify(tag, directory):
    check(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag), "Invalid release tag")
    apk = directory / f"Nostos-{tag}.apk"
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    checksum = f"{digest}  {apk.name}\n".encode("ascii")
    check((directory / f"{apk.name}.sha256").read_bytes() == checksum, "Asset digest mismatch")
    check((Path("releases") / f"{tag}.sha256").read_bytes() == checksum, "The APK differs from the tested build")
    report = output("apksigner", "verify", "--verbose", "--print-certs", str(apk))
    check(re.findall(r"Signer #\d+ certificate SHA-256 digest: (\w+)", report) == [signing_certificate(tag)],
          "Signing certificate mismatch")
    check(re.search(r"Verified using v[23] scheme.*: true", report), "Expected APK signing scheme v2 or newer")
    badging = output("aapt", "dump", "badging", str(apk))
    check("package: name='dev.nostos'" in badging and f"versionName='{tag[1:]}'" in badging,
          "Incorrect package or version")
    check("sdkVersion:'31'" in badging and "targetSdkVersion:'37'" in badging, "Unexpected Android API range")
    codes = {"v0.1.0": 1, "v0.1.1": 2, "v0.1.2": 4, "v0.1.3": 6, "v0.1.4": 7, "v0.2.0": 8, "v0.2.1": 9}
    if tag in codes:
        check(f"versionCode='{codes[tag]}'" in badging, "Unexpected version code")
    check("application-debuggable" not in badging, "A debug package cannot be released")
    allowed = PERMISSIONS
    if tag not in LEGACY_TAGS and tag != "v0.2.0":
        allowed = allowed | {"android.permission.ACCESS_COARSE_LOCATION", "android.permission.READ_CALENDAR",
                             "android.permission.POST_NOTIFICATIONS", "android.permission.RECEIVE_BOOT_COMPLETED",
                             "com.android.alarm.permission.SET_ALARM"}
    check(set(re.findall(r"^uses-permission[^:]*: name='([^']+)'", badging, flags=re.M)) == allowed,
          "Permission list changed. Review before shipping.")
    tree = output("aapt", "dump", "xmltree", str(apk), "AndroidManifest.xml")
    check(re.search(r"android:allowBackup.*0x0$", tree, re.M), "Application backups enabled")
    check("android.intent.action.ASSIST" in tree and "android:networkSecurityConfig" in tree,
          "Missing assistant or network configuration")
    with zipfile.ZipFile(apk) as archive:
        check(not archive.testzip(), "Corrupt package")
        check(not any(name.lower().endswith((".jks", ".keystore", ".p12", ".pem", ".key", ".wav", ".mp3", ".pcm"))
                      for name in archive.namelist()), "Unexpected credentials or sound assets")
    print(f"Verified {tag} · {digest}")


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("tag")
    cli.add_argument("directory", type=Path, default=Path("dist"), nargs="?")
    args = cli.parse_args()
    verify(args.tag, args.directory)
