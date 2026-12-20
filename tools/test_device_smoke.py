"""Synthetic accessibility trees for the signed-APK driver. No device required."""
import unittest
from unittest.mock import patch

import device_smoke as runner


def tree(bounds):
    return f"""<?xml version="1.0"?>
    <hierarchy>
      <node package="dev.nostos" bounds="[0,0][1000,2200]">
        <node package="dev.nostos" text="Search pages" bounds="{bounds}" />
      </node>
    </hierarchy>""".encode()


class DeviceSmokeTest(unittest.TestCase):
    def test_empty_bounds_do_not_produce_tap_targets(self):
        for bounds in ["[0,0][0,0]", "[150,200][150,210]", "[150,200][250,200]"]:
            with self.subTest(bounds=bounds), patch.object(runner, "adb", return_value=tree(bounds)):
                self.assertEqual(len(runner.dump()), 1)

    def test_scroll_looks_for_a_nonempty_target(self):
        frames = [tree("[0,0][0,0]"), tree("[100,800][900,920]")]
        with patch.object(runner, "adb", side_effect=frames), patch.object(runner, "shell") as shell, \
                patch.object(runner.time, "sleep"):
            self.assertEqual(runner.point("Search pages", scroll=True), (500, 860))
            shell.assert_called_once()
            self.assertEqual(shell.call_args.args[:2], ("input", "swipe"))
