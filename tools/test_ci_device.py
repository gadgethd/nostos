"""Offline checks for the first-boot gate on the dedicated CI emulator."""
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import ci_device as check


class EmulatorBootTest(unittest.TestCase):
    def test_android_37_decimal_target_is_repaired_only_on_the_new_ci_device(self):
        with tempfile.TemporaryDirectory() as folder, patch("builtins.print"):
            home = Path(folder)
            avd = home / "nostos-ci-37.avd"
            avd.mkdir()
            ini = avd.with_suffix(".ini")
            image = "system-images;android-37.0;google_apis;x86_64"
            header = f"avd.ini.encoding=UTF-8\npath={avd}\n"
            for value in ["android-0", "android-37", "android-37.0"]:
                ini.write_text(header + f"target={value}\n")
                check.check_image(home, "37", image)
                self.assertEqual(ini.read_text(), header + "target=android-37.0\n")
            for data in [header, header + "target=android-35\n", header + "target=android-0\ntarget=android-37.0\n",
                         "path=/other/device\ntarget=android-0\n"]:
                ini.write_text(data)
                with self.assertRaises(SystemExit):
                    check.check_image(home, "37", image)
                self.assertEqual(ini.read_text(), data)

    def test_image_and_target_must_match_the_ci_matrix(self):
        with tempfile.TemporaryDirectory() as folder, patch("builtins.print"):
            home = Path(folder)
            for api in ("31", "34"):
                avd = home / f"nostos-ci-{api}.avd"
                avd.mkdir()
                ini = avd.with_suffix(".ini")
                image = f"system-images;android-{api};google_apis;x86_64"
                expected = f"path={avd}\ntarget=android-{api}\n"
                ini.write_text(expected)
                check.check_image(home, api, image)
                self.assertEqual(ini.read_text(), expected)
                with self.assertRaises(SystemExit):
                    check.check_image(home, "37", image)
                ini.write_text(f"path={avd}\ntarget=android-0\n")
                with self.assertRaises(SystemExit):
                    check.check_image(home, api, image)

    def test_wait_is_only_for_the_system_ui_dialog_before_install(self):
        header = "mCurrentFocus=Window{a u0 Application Not Responding: "
        wait = {"package": "android", "resource-id": "android:id/aerr_wait", "text": "Wait"}
        close = dict(wait, text="Close app")
        targets = [(close, (0, 0)), (dict(wait, package="another.app"), (10, 10)),
                   (dict(wait, **{"resource-id": "other"}), (20, 20)), (wait, (30, 30))]
        with patch.object(check.ui, "shell", return_value=header + "com.android.systemui}"), \
                patch.object(check.ui, "dump", return_value=targets), patch.object(check.ui, "tap") as tap:
            self.assertEqual(check.boot_state(), "waiting for System UI")
            tap.assert_called_once_with((30, 30))
        for other in ["dev.nostos.debug", "com.android.systemui.extra", "another.launcher"]:
            with patch.object(check.ui, "shell", return_value=header + other + "}"), \
                    patch.object(check.ui, "dump", return_value=targets), patch.object(check.ui, "tap") as tap:
                self.assertNotEqual(check.boot_state(), "launcher")
                tap.assert_not_called()

    def test_recheck_display_and_wait_for_a_stable_launcher_after_service_startup(self):
        states = ["initializing home"] + ["launcher"] * 7 + ["lock screen"] + ["launcher"] * 8
        with patch.object(check, "verify_emulator", return_value="37") as verify, \
                patch.object(check, "prepare_display", side_effect=[subprocess.TimeoutExpired("adb", 1), False, True, True]) as display, \
                patch.object(check, "boot_state", side_effect=states) as boot, \
                patch.object(check.time, "sleep"), patch("builtins.print"):
            check.main()
        self.assertEqual(display.call_count, 4)
        self.assertEqual(boot.call_count, len(states))
        self.assertEqual(verify.call_count, 2)
