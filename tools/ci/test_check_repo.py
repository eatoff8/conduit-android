#!/usr/bin/env python3
"""Unit tests for tools/ci/check_repo.py guardrails."""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_repo  # noqa: E402


class CheckRepoTest(unittest.TestCase):
    def test_count_placeholders_ignores_escaped_percent(self):
        self.assertEqual(check_repo.count_placeholders("100%% done"), 0)
        self.assertEqual(check_repo.count_placeholders("Step %s of %s"), 2)
        self.assertEqual(check_repo.count_placeholders("%1$s of %2$s (100%%)"), 2)

    def test_parse_l10n_xml_detects_duplicates_and_bad_xml(self):
        with tempfile.TemporaryDirectory() as tmp:
            dup_path = os.path.join(tmp, "dup.xml")
            with open(dup_path, "w", encoding="utf-8") as fh:
                fh.write('<resources><string name="a">One</string><string name="a">Two</string></resources>')
            errors = []
            entries = check_repo.parse_l10n_xml(dup_path, errors)
            self.assertEqual(entries, {"a": "One"})
            self.assertTrue(any("duplicate" in e for e in errors))

            bad_path = os.path.join(tmp, "bad.xml")
            with open(bad_path, "w", encoding="utf-8") as fh:
                fh.write("<resources><string>")
            bad_errors = []
            check_repo.parse_l10n_xml(bad_path, bad_errors)
            self.assertTrue(any("invalid XML" in e for e in bad_errors))

    def test_live_repo_passes_all_guardrails(self):
        errors = []
        check_repo.check_l10n_resources(errors)
        check_repo.check_manifest_invariants(errors)
        check_repo.check_tracked_secrets(errors)
        self.assertEqual(errors, [])


if __name__ == "__main__":
    unittest.main()
