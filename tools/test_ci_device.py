"""Offline checks for the first-boot gate on the dedicated CI emulator."""
import subprocess
import unittest
from unittest.mock import patch

import ci_device as check


class EmulatorBootTest(unittest.TestCase):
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
