"""Exercise publication decisions with a simulated repository, without credentials or a network."""

import copy
import os
from pathlib import Path
import unittest
from unittest.mock import patch

import publish
import verify_apk


class SigningIdentityTest(unittest.TestCase):
    def test_only_historical_tags_use_the_original_signer(self):
        self.assertNotEqual(verify_apk.CERTIFICATE, verify_apk.LEGACY_CERTIFICATE)
        for patch_number in range(5):
            tag = f"v0.1.{patch_number}"
            self.assertEqual(verify_apk.signing_certificate(tag), verify_apk.LEGACY_CERTIFICATE)
        for tag in ("v0.1.5", "v0.2.0", "v0.10.0", "v1.0.0"):
            self.assertEqual(verify_apk.signing_certificate(tag), verify_apk.CERTIFICATE)


class PublicationTest(unittest.TestCase):
    tag = "v0.1.2"
    repo = "example/nostos"
    head = "a" * 40

    def setUp(self):
        self.repository = dict(id=1, full_name=self.repo, archived=False, disabled=False, visibility="private")
        self.draft = dict(
            id=7, name=f"Nostos {self.tag}", tag_name=self.tag, draft=True, prerelease=False,
            target_commitish=self.head, body=Path("releases", self.tag + ".md").read_text(encoding="utf-8"),
            assets=[dict(id=i, name="Nostos-" + self.tag + ext, state="uploaded", updated_at="initial")
                    for i, ext in enumerate((".apk", ".apk.sha256"))]
        )
        self.current = copy.deepcopy(self.draft)
        self.remote = self.head
        self.writes = []

    def api(self, route, *args):
        root = "repos/" + self.repo
        if args:
            self.assertEqual(route, root + "/releases/7")
            self.assertIn("PATCH", args)
            self.assertIn("draft=false", args)
            self.assertIn(f"tag_name={self.tag}", args)
            self.assertIn(f"target_commitish={self.head}", args)
            self.writes.append(route)
            return dict(self.current, draft=False)
        return {
            root: self.repository,
            root + "/releases?per_page=100": [dict(tag_name="v0.1.1", draft=False), self.draft],
            root + "/releases/7": self.current,
            root + "/commits/" + self.tag: {"sha": self.remote}
        }[route]

    def run_check(self, promote=True, on_verify=None):
        env = dict(GITHUB_REPOSITORY=self.repo, GITHUB_REF="refs/tags/" + self.tag)
        with patch.dict(os.environ, env), patch.object(publish, "api", self.api), \
                patch.object(publish, "output", return_value=self.head), \
                patch.object(publish.subprocess, "run"), patch.object(publish, "verify", side_effect=on_verify):
            with patch("builtins.print"):
                publish.main(self.tag, promote)

    def test_private_and_public_destinations_require_the_same_checks(self):
        for visibility in ("private", "public"):
            self.repository["visibility"] = visibility
            self.writes.clear()
            self.run_check(promote=False)
            self.assertEqual(self.writes, [])
            self.run_check()
            self.assertEqual(len(self.writes), 1)

    def test_visibility_change_stops_promotion(self):
        def change(*_):
            self.repository["visibility"] = "public"
        with self.assertRaises(SystemExit):
            self.run_check(on_verify=change)
        self.assertFalse(self.writes)

    def test_wrong_destination_stops_promotion(self):
        self.repository["full_name"] = "other/nostos"
        with self.assertRaises(SystemExit):
            self.run_check()
        self.assertFalse(self.writes)

    def test_changed_tag_or_asset_stops_promotion(self):
        self.remote = "b" * 40
        with self.assertRaises(SystemExit):
            self.run_check()
        self.remote = self.head
        self.current["assets"][0]["id"] = 42
        with self.assertRaises(SystemExit):
            self.run_check()
        self.assertFalse(self.writes)

    def test_invalid_signature_or_checksum_stops_promotion(self):
        with self.assertRaises(SystemExit):
            self.run_check(on_verify=SystemExit("Verification failed"))
        self.assertFalse(self.writes)

    def test_wrong_draft_fails_closed(self):
        for field, value in (("name", "other"), ("body", ""), ("prerelease", True), ("draft", False),
                             ("target_commitish", "main"), ("assets", [])):
            with self.subTest(field=field), self.assertRaises(SystemExit):
                publish.check_draft(self.tag, self.head, [dict(self.draft, **{field: value})])


if __name__ == "__main__":
    unittest.main()
