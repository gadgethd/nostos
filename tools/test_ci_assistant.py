"""The CI assistant check can only manipulate its own disposable AVD."""
import os
import unittest
from unittest.mock import patch

import ci_assistant as check


class AssistantCheckTest(unittest.TestCase):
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
