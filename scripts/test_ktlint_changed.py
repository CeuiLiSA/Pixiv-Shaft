"""Unit tests for scripts/ktlint_changed.py.

Run with: python3 -m unittest discover -s scripts -p 'test_ktlint_changed.py'
"""

from __future__ import annotations

import subprocess
import tempfile
import unittest
from pathlib import Path

import ktlint_changed as checker


class KtlintChangedParsingTest(unittest.TestCase):
    def test_parse_changed_lines_handles_add_modify_and_pure_delete_hunks(self):
        diff = "\n".join(
            [
                "diff --git a/app/src/main/Foo.kt b/app/src/main/Foo.kt",
                "--- a/app/src/main/Foo.kt",
                "+++ b/app/src/main/Foo.kt",
                "@@ -5,2 +5,0 @@",
                "-removed1",
                "-removed2",
                "@@ -12 +10 @@",
                "-old",
                "+new",
                "@@ -20,1 +18,3 @@",
                "-old",
                "+line18",
                "+line19",
                "+line20",
            ]
        )
        parsed = checker.parse_changed_lines(diff)
        self.assertEqual({10, 18, 19, 20}, parsed["app/src/main/Foo.kt"])

    def test_parse_changed_lines_ignores_content_lines_starting_with_triple_plus(self):
        diff = "\n".join(
            [
                "diff --git a/app/src/main/Foo.kt b/app/src/main/Foo.kt",
                "--- a/app/src/main/Foo.kt",
                "+++ b/app/src/main/Foo.kt",
                "@@ -4,0 +5,2 @@",
                "+++ count",
                "+val ok = true",
                "@@ -20,0 +22,1 @@",
                "+val trailing = 1",
            ]
        )
        parsed = checker.parse_changed_lines(diff)
        self.assertEqual({"app/src/main/Foo.kt": {5, 6, 22}}, parsed)

    def test_parse_name_status_z_splits_added_and_modified_kotlin_only(self):
        raw = b"\0".join(
            [
                b"A",
                b"app/src/main/New.kt",
                b"M",
                b"app/src/main/Existing.kt",
                b"R100",
                b"app/src/main/Old.kt",
                b"app/src/main/Moved.kt",
                b"A",
                b"app/build/generated/Gen.kt",
                b"M",
                b"app/src/main/JavaFile.java",
                b"",
            ]
        )
        added, modified = checker.parse_name_status_z(raw)
        self.assertEqual({"app/src/main/New.kt"}, added)
        self.assertEqual({"app/src/main/Existing.kt", "app/src/main/Moved.kt"}, modified)

    def test_filter_report_enforces_all_lines_for_new_files_and_only_changed_lines_for_modified(self):
        targets = {
            "app/NewFile.kt": None,
            "app/LegacyFile.kt": {42, 43},
        }
        report = [
            {
                "file": "app/NewFile.kt",
                "errors": [
                    {"line": 3, "column": 1, "rule": "standard:no-unused-imports", "message": "Unused import"},
                ],
            },
            {
                "file": "app/LegacyFile.kt",
                "errors": [
                    {"line": 10, "column": 5, "rule": "standard:indent", "message": "Pre-existing indent"},
                    {"line": 42, "column": 12, "rule": "standard:colon-spacing", "message": "Missing space"},
                ],
            },
        ]
        blocking, ignored = checker.filter_ktlint_report(report, targets)
        self.assertEqual(1, ignored)
        self.assertEqual(
            [
                {
                    "file": "app/LegacyFile.kt",
                    "line": 42,
                    "column": 12,
                    "rule": "standard:colon-spacing",
                    "message": "Missing space",
                },
                {
                    "file": "app/NewFile.kt",
                    "line": 3,
                    "column": 1,
                    "rule": "standard:no-unused-imports",
                    "message": "Unused import",
                },
            ],
            blocking,
        )


class KtlintChangedGitIntegrationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.git("init", "--quiet")
        self.write_and_commit(
            "app/src/main/Legacy.kt",
            "package demo\n\nfun legacy() {\n    val a = 1\n    val b = 2\n}\n",
            "initial",
        )

    def git(self, *args: str) -> str:
        res = subprocess.run(
            [
                "git",
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.com",
                "-c",
                "commit.gpgsign=false",
                *args,
            ],
            cwd=self.root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            check=True,
        )
        return res.stdout.strip()

    def write_and_commit(self, rel: str, content: str, msg: str) -> str:
        path = self.root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        self.git("add", rel)
        self.git("commit", "--quiet", "-m", msg)
        return self.git("rev-parse", "HEAD")

    def test_collect_targets_tracks_added_files_and_modified_lines_in_commit_range(self):
        base = self.git("rev-parse", "HEAD")
        self.write_and_commit(
            "app/src/main/Legacy.kt",
            "package demo\n\nfun legacy() {\n    val a = 1\n    val b = 22\n    val c = 3\n}\n",
            "modify legacy",
        )
        self.write_and_commit(
            "app/src/main/BrandNew.kt",
            "package demo\n\nfun fresh() = Unit\n",
            "add new",
        )
        targets = checker.collect_targets(
            base=base,
            head="HEAD",
            triple_dot=False,
            working_tree=False,
            cwd=self.root,
        )
        self.assertIsNone(targets["app/src/main/BrandNew.kt"])
        self.assertEqual({5, 6}, targets["app/src/main/Legacy.kt"])

    def test_resolve_diff_base_falls_back_to_head_parent_for_zero_sha(self):
        first = self.git("rev-parse", "HEAD")
        self.write_and_commit("app/src/main/BrandNew.kt", "package demo\n", "second")
        resolved = checker.resolve_diff_base(checker.ZERO_SHA, "HEAD", triple_dot=False, cwd=self.root)
        self.assertEqual("HEAD~1", resolved)
        self.assertEqual(first, self.git("rev-parse", resolved))

    def test_collect_targets_keeps_only_modified_lines_for_renamed_kotlin_file(self):
        lines = [f"val x{i} = {i}" for i in range(1, 51)]
        base = self.write_and_commit("app/src/main/OldName.kt", "\n".join(lines) + "\n", "add legacy")
        self.git("mv", "app/src/main/OldName.kt", "app/src/main/NewName.kt")
        lines[9] = "val x10 = 999"
        (self.root / "app/src/main/NewName.kt").write_text("\n".join(lines) + "\n", encoding="utf-8")
        self.git("add", "app/src/main/NewName.kt")
        self.git("commit", "--quiet", "-m", "rename with one line edit")

        targets = checker.collect_targets(
            base=base,
            head="HEAD",
            triple_dot=False,
            working_tree=False,
            cwd=self.root,
        )
        self.assertEqual({10}, targets["app/src/main/NewName.kt"])


if __name__ == "__main__":
    unittest.main()
