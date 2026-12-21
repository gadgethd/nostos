"""The CI assistant check can only manipulate its own disposable AVD."""
import os
import unittest
from unittest.mock import patch

import ci_assistant as check


class AssistantCheckTest(unittest.TestCase):
    def test_only_known_microphone_switch_states_are_accepted(self):
        base = "SENSOR PRIVACY MANAGER STATE (dumpsys sensor_privacy)\n{\n  storage_implementation=Test\n"
        user = "users={\n user_id=0\n sensors={\n  sensor=1\n  toggles={\n toggle_type=1\n  state_type="
        for fields, expected in [("", False), (user + "1", True), (user + "2", False)]:
            with self.subTest(fields=fields), patch.object(check.ui, "shell", return_value=base + fields):
                self.assertIs(check.microphone_blocked(), expected)
        for invalid in ["", base + user, base + user + "9", base + user + "2\nsensor=2",
                        base + user.replace("sensor=1", "sensor=2") + "2",
                        base + user.replace("user_id=0", "user_id=1") + "2"]:
            with self.subTest(state=invalid), patch.object(check.ui, "shell", return_value=invalid):
                with self.assertRaises(SystemExit):
                    check.microphone_blocked()

    def test_preexisting_block_and_network_mapping_are_never_changed(self):
        for api, mapping, blocked in [("31", b"", False), ("34", b"reverse", False), ("34", b"", True)]:
            with self.subTest(api=api, mapping=mapping, blocked=blocked), \
                    patch.object(check, "verify_emulator", return_value=api), \
                    patch.object(check.ui, "adb", return_value=mapping), \
                    patch.object(check, "microphone_blocked", return_value=blocked), \
                    patch.object(check.ui, "shell") as shell:
                with self.assertRaises(SystemExit):
                    check.check_microphone_switch()
                shell.assert_not_called()

    def test_privacy_switch_is_restored_even_if_recovery_ui_fails(self):
        with patch.object(check, "verify_emulator", return_value="34"), \
                patch.object(check.ui, "adb", return_value=b""), \
                patch.object(check, "microphone_blocked", side_effect=[False, True, False]), \
                patch.object(check.ui, "shell") as shell, \
                patch.object(check.ui, "point", side_effect=[(0, 0), RuntimeError("missing sheet")]), \
                patch.object(check, "capturing", return_value=True):
            with self.assertRaisesRegex(RuntimeError, "missing sheet"):
                check.check_microphone_switch()
            self.assertEqual([call.args for call in shell.call_args_list], [
                ("input", "keyevent", "KEYCODE_ASSIST"),
                ("cmd", "sensor_privacy", "enable", "0", "microphone"),
                ("cmd", "sensor_privacy", "disable", "0", "microphone"),
            ])

    def test_appops_idle_during_the_block_cannot_hide_an_unwanted_restart(self):
        with patch.object(check, "verify_emulator", return_value="34"), \
                patch.object(check.ui, "adb", return_value=b""), \
                patch.object(check, "microphone_blocked", side_effect=[False, True, False]), \
                patch.object(check.ui, "shell"), patch.object(check.ui, "point", return_value=(0, 0)), \
                patch.object(check.ui, "tap") as tap, \
                patch.object(check, "capturing", side_effect=[True, False, True]):
            with self.assertRaisesRegex(SystemExit, "resumed capture"):
                check.check_microphone_switch()
            tap.assert_not_called()

    def test_android_12_assistant_role_with_and_without_default(self):
        other = "{\n    name=android.app.role.HOME\n    holders=test.launcher\n  }"
        for holder in ("", "test.voice"):
            block = "{\n    name=android.app.role.ASSISTANT\n"
            block += ("    holders=" + holder + "\n" if holder else "") + "  }"
            with patch.object(check.ui, "shell", return_value="\n".join([other, block, other])) as shell:
                self.assertEqual(check.current_holder("31"), holder)
                shell.assert_called_once_with("dumpsys", "role")

    def test_unrecognized_and_ambiguous_results_fail_before_modifying_role(self):
        block = "{\n    name=android.app.role.ASSISTANT\n    holders=test.voice\n  }"
        for level, value in [("31", ""), ("31", block + "\n" + block), ("31", block.replace("holders=", "x=")),
                             ("31", block.replace("test.voice", "test.voice\n    holders=test.second")),
                             ("34", "test.first\ntest.second"), ("37", "error: not ready")]:
            with self.subTest(level=level, value=value), patch.object(check.ui, "shell", return_value=value):
                with self.assertRaises(RuntimeError):
                    check.current_holder(level)

    def test_unrelated_devices_are_untouched(self):
        for emulator, name, api in [("0", "nostos-ci-31", "31"), ("1", "another-avd", "31"),
                                    ("1", "nostos-ci-31", "34")]:
            with patch.dict(os.environ, ANDROID_TEST_API="31"), \
                    patch.object(check.ui, "adb", return_value=name.encode()), \
                    patch.object(check.ui, "shell", side_effect=[emulator, api]) as shell:
                with self.assertRaises(SystemExit):
                    check.main()
                self.assertTrue(all(c.args[0] == "getprop" for c in shell.call_args_list))
