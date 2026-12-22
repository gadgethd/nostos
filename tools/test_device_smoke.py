"""Synthetic accessibility trees for the signed-APK driver. No device required."""
import os
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import patch

import device_smoke as runner


def tree(bounds):
    return f"""<?xml version="1.0"?>
    <hierarchy>
      <node package="dev.nostos" bounds="[0,0][1000,2200]" scrollable="true">
        <node package="dev.nostos" text="Search pages" bounds="{bounds}" />
      </node>
    </hierarchy>""".encode()


class DeviceSmokeTest(unittest.TestCase):
    def test_first_run_checks_each_address_character_before_the_next(self):
        value = "http://127.0.0.1:8765/demo/v1/"
        events = []
        with patch.object(runner, "hit"), patch.object(runner, "shell", side_effect=lambda *args: events.append(args)), \
                patch.object(runner, "check_editor", side_effect=lambda *args: events.append(args)):
            runner.enter("Server address", value)
        expected = [("Server address", "")]
        for index, char in enumerate(value, 1):
            expected.extend([("input", "text", char), ("Server address", value[:index])])
        self.assertEqual(events, expected)

    def test_missing_port_character_stops_setup_without_replaying_input(self):
        value = "http://127.0.0.1:8765/demo/v1/"

        def verify(label, expected):
            if expected == "http://127.0.0.1:8":
                raise RuntimeError("received 17 of 18 expected characters")

        with patch.object(runner, "hit"), patch.object(runner, "shell") as shell, \
                patch.object(runner, "check_editor", side_effect=verify):
            with self.assertRaisesRegex(RuntimeError, "received 17 of 18"):
                runner.enter("Server address", value)
        self.assertEqual([c.args for c in shell.call_args_list],
                         [("input", "text", char) for char in value[:18]])

    def test_input_uses_short_batches_and_checks_the_visible_value_without_back(self):
        value = "Visit the pier at 5"
        with patch.object(runner, "hit") as hit, patch.object(runner, "shell") as shell, \
                patch.object(runner, "check_editor") as check:
            runner.enter("Message", value)
            hit.assert_called_once_with("Message", scroll=True)
            batches = []
            for call in shell.call_args_list:
                self.assertEqual(call.args[:2], ("input", "text"))
                batches.append(call.args[2].replace("%s", " "))
            self.assertTrue(all(len(batch) <= 6 for batch in batches))
            self.assertEqual("".join(batches), value)
            self.assertEqual([c.args for c in check.call_args_list],
                             [("Message", "".join(batches[:i])) for i in range(len(batches) + 1)])

    def test_waits_for_the_labelled_editor_and_exact_value_in_a_fresh_tree(self):
        def editor(value, focused=True):
            field = ET.Element("node", {"package": runner.PACKAGE, "class": "android.widget.EditText",
                                         "focused": str(focused).lower(), "text": value,
                                         "password": "false", "enabled": "true"})
            ET.SubElement(field, "node", text="Server address")
            return field, (12, 23)
        wrong, centre = editor("abc")
        wrong.set("package", "another.app")
        secret, _ = editor("abc")
        secret.set("password", "true")
        echoes = [(wrong, centre), (secret, centre), editor("abc", focused=False), editor("a")]
        with patch.object(runner, "dump", side_effect=[echoes, [editor("abc")]]) as peek:
            runner.check_editor("Server address", "abc")
            self.assertEqual(peek.call_count, 2)

    def test_content_description_on_message_field_is_also_supported(self):
        field = ET.Element("node", {"package": runner.PACKAGE, "class": "android.widget.EditText",
                                     "focused": "true", "text": "one", "content-desc": "Message",
                                     "password": "false", "enabled": "true"})
        with patch.object(runner, "dump", side_effect=[[(field, (1, 2))]]):
            runner.check_editor("Message", "one")

    def test_refocus_is_limited_to_the_verified_editor_and_never_retypes(self):
        def node(text, focused):
            return [(ET.Element("node", {"package": runner.PACKAGE, "class": "android.widget.EditText",
                                         "focused": focused, "text": text, "content-desc": "Server address",
                                         "password": "false", "enabled": "true"}), (60, 80))]
        partial = node("wrong", "false")
        good = node("http:/", "false")
        with patch.object(runner, "dump", side_effect=[partial, partial, good, good, good, good, node("http:/", "true")]), \
                patch.object(runner, "tap") as tap, patch.object(runner, "shell") as shell:
            runner.check_editor("Server address", "http:/")
            tap.assert_called_once_with((60, 80))
            shell.assert_called_once_with("input", "keyevent", "KEYCODE_MOVE_END")

    def test_wrong_input_stops_before_another_batch_and_keeps_tree_text_out_of_logs(self):
        def field(text):
            return [(ET.Element("node", {"package": runner.PACKAGE, "class": "android.widget.EditText",
                                          "focused": "true", "text": text, "content-desc": "Message",
                                          "password": "false", "enabled": "true"}), (10, 20))]
        with patch.object(runner, "hit"), patch.object(runner, "shell") as shell, \
                patch.object(runner.time, "monotonic", side_effect=[0, 1, 2, 3, 30]), \
                patch.object(runner, "dump", side_effect=[field(""), field("other input")]):
            with self.assertRaisesRegex(RuntimeError, "11 of 6") as failure:
                runner.enter("Message", "Find another path")
            shell.assert_called_once_with("input", "text", "Find%sa")
            self.assertNotIn("other input", str(failure.exception))
            self.assertNotIn("Find", str(failure.exception))

    def test_swipes_stay_inside_the_form_even_when_the_keyboard_covers_the_bottom(self):
        items = [({"package": "dev.nostos", "bounds": "[0,0][864,1872]"}, (432, 936)),
                 ({"package": "other", "scrollable": "true", "bounds": "[0,0][864,1872]"}, (432, 936)),
                 ({"package": "dev.nostos", "scrollable": "true", "class": "android.widget.EditText",
                   "bounds": "[0,60][800,1500]"}, (400, 780))]
        with patch.object(runner, "shell") as shell, patch.object(runner.time, "sleep"):
            runner.scroll_form(items)
            shell.assert_not_called()
            items.append(({"package": "dev.nostos", "scrollable": "true", "bounds": "[0,234][864,1205]"}, (432, 719)))
            for back in (False, True):
                runner.scroll_form(items, to_start=back)
                _, _, x1, y1, x2, y2, _ = shell.call_args.args
                self.assertEqual((x1, x2), (432, 432))
                self.assertTrue(234 < min(y1, y2) < max(y1, y2) < 1205)
                self.assertEqual(y1 < y2, back)

    def test_refuses_invalid_input_before_interacting_with_the_device(self):
        with patch.object(runner, "adb") as adb, self.assertRaises(ValueError):
            runner.enter("Message", "unsafe & extra")
        adb.assert_not_called()

    def test_guard_rejects_unset_serial_physical_targets_and_missing_emulator_flag(self):
        for serial, flag in [("", "1"), ("usb", "1"), ("emulator-5554", "0"), ("emulator-5554", "")]:
            with self.subTest(serial=serial), patch.dict(os.environ, ANDROID_SERIAL=serial), \
                    patch.object(runner, "shell", return_value=flag), self.assertRaises(SystemExit):
                runner.guard_device()

    def test_guard_fails_closed_for_all_installations_and_unavailable_package_lists(self):
        for existing in ["", "Error: package manager unavailable", "package:dev.nostos",
                         "package:dev.nostos.debug", "package:dev.nostos.debug.test"]:
            with self.subTest(existing=existing), patch.dict(os.environ, ANDROID_SERIAL="emulator-5554"), \
                    patch.object(runner, "shell", side_effect=["1", existing]) as shell, self.assertRaises(SystemExit):
                runner.guard_device()
            self.assertEqual(shell.call_args.args, ("pm", "list", "packages", "-u"))
        with patch.dict(os.environ, ANDROID_SERIAL="emulator-5554"), \
                patch.object(runner, "shell", side_effect=["1", "package:android\npackage:dev.nostosunrelated"]):
            runner.guard_device()

    def test_apk_must_match_requested_variant_and_debug_flag(self):
        for package, flag, debug in [("dev.nostos", True, False), ("dev.nostos.debug", False, True),
                                     ("dev.nostos", False, True), ("dev.nostos.other", False, False)]:
            manifest = f"package: name='{package}'\n" + ("application-debuggable\n" if flag else "")
            with self.subTest(package=package, debug=debug), \
                    patch.object(runner.subprocess, "check_output", return_value=manifest.encode()), \
                    self.assertRaises(SystemExit):
                runner.guard_apk(Path("synthetic.apk"), debug)

    def test_no_install_or_rebind_when_emulator_port_is_in_use(self):
        with patch.object(runner, "guard_device"), patch.object(runner, "guard_apk", return_value=runner.APP_ID), \
                patch.object(runner, "fixture_counts", return_value={}), \
                patch.object(runner, "adb", return_value=b"UsbFfs tcp:8765 tcp:19001\n") as adb, \
                self.assertRaisesRegex(SystemExit, "already in use"):
            runner.main(Path("synthetic.apk"))
        adb.assert_called_once_with("reverse", "--list")

    def test_fixture_identity_and_counters_required_before_device_may_connect(self):
        for status, raw in [(302, b""), (200, b"[]"), (200, b'{"counts":{}}'),
                            (200, b'{"fixture":"nostos-local-v1","counts":{"chat":-1}}')]:
            with self.subTest(status=status), patch.object(runner.http.client, "HTTPConnection") as connect:
                response = connect.return_value.getresponse.return_value
                response.status = status
                response.read.return_value = raw
                with self.assertRaises(SystemExit):
                    runner.fixture_counts(5000)
                connect.assert_called_once_with(runner.LOOPBACK, 5000, timeout=4)
                connect.return_value.close.assert_called_once()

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
