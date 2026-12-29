"""Unit tests for scripts/ktlint_changed.py.

Run with: python3 -m unittest discover -s scripts -p 'test_ktlint_changed.py'
"""

from __future__ import annotations

import http.client
import io
import json
import subprocess
import tempfile
import unittest
import urllib.error
import zipfile
from pathlib import Path
from unittest import mock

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

    def test_strict_module_modified_files_are_checked_whole_file(self):
        base = self.write_and_commit(
            "safe/src/main/Token.kt",
            "package demo\n\nval a = 1\nval b = 2\n",
            "add strict module file",
        )
        self.write_and_commit(
            "safe/src/main/Token.kt",
            "package demo\n\nval a = 1\nval b = 3\n",
            "modify strict module file",
        )
        targets = checker.collect_targets(
            base=base,
            head="HEAD",
            triple_dot=False,
            working_tree=False,
            cwd=self.root,
        )
        self.assertIsNone(targets["safe/src/main/Token.kt"])

    def test_validate_baseline_rejects_strict_module_entries(self):
        baseline = self.root / "ktlint-baseline.xml"
        baseline.write_text(
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<baseline version="1.0">\n'
            '  <file name="app/src/main/Legacy.kt"><error line="1" column="1" source="standard:indent" /></file>\n'
            '  <file name="safe/src/main/Token.kt"><error line="2" column="1" source="standard:indent" /></file>\n'
            "</baseline>\n",
            encoding="utf-8",
        )
        self.assertEqual(["safe/src/main/Token.kt"], checker.validate_baseline_no_strict_modules(baseline))


class KtlintStandaloneRunnerTest(unittest.TestCase):
    def test_read_ktlint_version_and_download_urls(self):
        with tempfile.TemporaryDirectory() as tmp:
            toml = Path(tmp) / "libs.versions.toml"
            toml.write_text('[versions]\nktlint = "1.8.0"\n', encoding="utf-8")
            version = checker.read_ktlint_version(toml)
        self.assertEqual("1.8.0", version)
        urls = checker.ktlint_download_urls(version)
        self.assertIn("repo.maven.apache.org", urls[0])
        self.assertTrue(any("googleapis.com" in u for u in urls))
        self.assertTrue(any("aliyun.com" in u for u in urls))
        self.assertTrue(any("github.com/pinterest/ktlint/releases/download/1.8.0/ktlint" in u for u in urls))

    def test_download_ktlint_jar_falls_back_to_next_mirror_and_validates_zip(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        valid_jar_bytes = buf.getvalue()

        def fake_urlopen(req, timeout=30):
            url = req.full_url
            if "fail-1" in url:
                raise urllib.error.URLError("connection reset")
            if "bad-zip" in url:
                return io.BytesIO(b"not a jar")
            return io.BytesIO(valid_jar_bytes)

        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "ktlint-cli-1.8.0-all.jar"
            with mock.patch("ktlint_changed.urllib.request.urlopen", side_effect=fake_urlopen) as mocked:
                result = checker.download_ktlint_jar(
                    version="1.8.0",
                    dest=dest,
                    urls=[
                        "https://fail-1.example/ktlint.jar",
                        "https://bad-zip.example/ktlint.jar",
                        "https://ok.example/ktlint.jar",
                    ],
                )
            self.assertEqual(dest, result)
            self.assertEqual(valid_jar_bytes, dest.read_bytes())
            self.assertEqual(3, mocked.call_count)

    def test_download_ktlint_jar_falls_back_when_mirror_exceeds_time_budget(self):
        jar = io.BytesIO()
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        jar.seek(0)

        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "ktlint.jar"
            with (
                mock.patch("ktlint_changed.time.monotonic", side_effect=[0, 2, 2, 2]),
                mock.patch(
                    "ktlint_changed.urllib.request.urlopen",
                    side_effect=[io.BytesIO(b"partial response"), jar],
                ) as urlopen,
            ):
                checker.download_ktlint_jar(
                    version="1.8.0",
                    dest=dest,
                    urls=["https://slow.example/ktlint.jar", "https://ok.example/ktlint.jar"],
                    timeout=1,
                )

            self.assertEqual(2, urlopen.call_count)
            self.assertTrue(zipfile.is_zipfile(dest))
            self.assertFalse(dest.with_suffix(".jar.part").exists())

    def test_download_ktlint_jar_falls_back_on_http_incomplete_read(self):
        jar = io.BytesIO()
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        jar.seek(0)

        class TruncatedChunkedResponse:
            def __enter__(self):
                return self

            def __exit__(self, exc_type, exc, tb):
                return False

            def read1(self, size=-1):
                raise http.client.IncompleteRead(b"partial")

        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "ktlint.jar"
            with mock.patch(
                "ktlint_changed.urllib.request.urlopen",
                side_effect=[TruncatedChunkedResponse(), jar],
            ) as urlopen:
                checker.download_ktlint_jar(
                    version="1.8.0",
                    dest=dest,
                    urls=["https://truncated.example/ktlint.jar", "https://ok.example/ktlint.jar"],
                )

            self.assertEqual(2, urlopen.call_count)
            self.assertTrue(zipfile.is_zipfile(dest))
            self.assertFalse(dest.with_suffix(".jar.part").exists())

    def test_run_standalone_ktlint_accepts_exit_code_1_and_batches_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jar = root / "ktlint.jar"
            jar.write_bytes(b"placeholder")
            calls = []

            def fake_run(cmd, cwd, stdout, stderr, text):
                calls.append(cmd)
                reporter_arg = next(a for a in cmd if a.startswith("--reporter=json,output="))
                report_path = Path(reporter_arg.split("output=", 1)[1])
                file_args = [a for a in cmd if a.endswith(".kt")]
                report_path.write_text(
                    json.dumps([{"file": f, "errors": []} for f in file_args]),
                    encoding="utf-8",
                )
                return subprocess.CompletedProcess(cmd, returncode=1, stdout="", stderr="")

            with mock.patch("ktlint_changed.subprocess.run", side_effect=fake_run):
                report = checker.run_standalone_ktlint(
                    files=["A.kt", "B.kt", "C.kt"],
                    jar_path=jar,
                    cwd=root,
                    batch_size=2,
                )

            self.assertEqual(2, len(calls))
            self.assertEqual(["A.kt", "B.kt", "C.kt"], [e["file"] for e in report])
            self.assertIn("-jar", calls[0])
            self.assertIn("--relative", calls[0])


if __name__ == "__main__":
    unittest.main()
