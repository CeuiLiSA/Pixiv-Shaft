#!/usr/bin/env python3
"""Diff-scoped ktlint gate backed by the isolated Gradle ktlintCheck task.

Enforces ktlint formatting rules on:
- All lines of newly added Kotlin files (.kt / .kts)
- Added/modified lines of modified/renamed Kotlin files

Pre-existing violations on untouched lines of legacy files are not treated as
blocking failures so bugfix PRs do not need unrelated whole-file reformats.

Examples:
  # CI pull_request:
  python3 scripts/ktlint_changed.py --base "$BASE_SHA" --head HEAD --triple-dot

  # CI push:
  python3 scripts/ktlint_changed.py --base "$BEFORE_SHA" --head HEAD

  # Local working tree (staged + unstaged + untracked):
  python3 scripts/ktlint_changed.py --working-tree
"""

from __future__ import annotations

import argparse
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ZERO_SHA = "0" * 40
HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
KOTLIN_SUFFIXES = (".kt", ".kts")
LIBS_VERSIONS_TOML = ROOT / "gradle" / "libs.versions.toml"
KTLINT_VERSION_RE = re.compile(r'^\s*ktlint\s*=\s*"([^"]+)"\s*$', re.MULTILINE)
KTLINT_BATCH_SIZE = 200
KTLINT_SOCKET_TIMEOUT = 30
# Non-app modules are kept at 0 ktlint violations (zero baseline) and checked whole-file.
STRICT_MODULES = frozenset(
    {
        "actionqueue",
        "applock",
        "banner",
        "baselineprofile",
        "communication",
        "feeds",
        "lint-rules",
        "models",
        "panel",
        "progressmanager",
        "safe",
        "sync",
        "websocket",
        "witstudio",
    }
)


def is_strict_module_path(rel_path: str) -> bool:
    normalized = rel_path.replace("\\", "/").lstrip("./")
    first = normalized.split("/", 1)[0]
    return first in STRICT_MODULES


def validate_baseline_no_strict_modules(baseline_path: Path) -> list[str]:
    """Return any strict-module file paths illegally present in a ktlint baseline XML."""
    if not baseline_path.is_file():
        return []
    tree = ET.parse(baseline_path)
    offending: list[str] = []
    for file_el in tree.getroot().findall("file"):
        name = file_el.attrib.get("name", "").replace("\\", "/").lstrip("./")
        if name and is_strict_module_path(name) and file_el.findall("error"):
            offending.append(name)
    return sorted(set(offending))


def is_checked_kotlin_path(rel_path: str) -> bool:
    normalized = rel_path.replace("\\", "/").lstrip("./")
    if not normalized.endswith(KOTLIN_SUFFIXES):
        return False
    parts = Path(normalized).parts
    return "build" not in parts and ".gradle" not in parts


def parse_changed_lines(diff_text: str) -> dict[str, set[int]]:
    """Parse `git diff -U0` output into {posix_rel_path: {1-based changed line numbers}}."""
    changed: dict[str, set[int]] = {}
    current_file: str | None = None
    in_file_header = False

    for raw_line in diff_text.splitlines():
        if raw_line.startswith("diff --git "):
            current_file = None
            in_file_header = True
            continue

        if in_file_header and raw_line.startswith("+++ "):
            in_file_header = False
            target = raw_line[4:].strip()
            if target == "/dev/null":
                current_file = None
                continue
            if target.startswith("b/"):
                target = target[2:]
            current_file = target.replace("\\", "/")
            changed.setdefault(current_file, set())
            continue

        if current_file is None:
            continue

        match = HUNK_RE.match(raw_line)
        if not match:
            continue
        in_file_header = False
        start = int(match.group(1))
        count = 1 if match.group(2) is None else int(match.group(2))
        if count > 0:
            changed[current_file].update(range(start, start + count))

    return changed


def parse_name_status_z(raw_output: bytes) -> tuple[set[str], set[str]]:
    """Parse `git diff -z --name-status --diff-filter=ACMR` into (added_files, modified_files)."""
    tokens = [t.decode("utf-8", errors="surrogateescape") for t in raw_output.split(b"\0") if t]
    added: set[str] = set()
    modified: set[str] = set()
    i = 0
    while i < len(tokens):
        status = tokens[i]
        i += 1
        if status.startswith(("R", "C")):
            if i + 1 >= len(tokens):
                break
            # Skip old path, keep destination path.
            dest = tokens[i + 1].replace("\\", "/")
            i += 2
            if is_checked_kotlin_path(dest):
                modified.add(dest)
        else:
            if i >= len(tokens):
                break
            path = tokens[i].replace("\\", "/")
            i += 1
            if not is_checked_kotlin_path(path):
                continue
            if status == "A":
                added.add(path)
            else:
                modified.add(path)
    return added, modified


def git_run(args: list[str], cwd: Path = ROOT, text: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", "-c", "core.quotepath=false", *args],
        cwd=cwd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=text,
        check=False,
    )


def commit_exists(rev: str, cwd: Path = ROOT) -> bool:
    if not rev or rev == ZERO_SHA:
        return False
    res = git_run(["cat-file", "-e", f"{rev}^{{commit}}"], cwd=cwd)
    return res.returncode == 0


def resolve_diff_base(base: str | None, head: str, triple_dot: bool, cwd: Path = ROOT) -> str | None:
    """Resolve effective comparison commit, falling back safely to HEAD~1 when needed."""
    candidate = base
    if not commit_exists(candidate or "", cwd=cwd):
        candidate = f"{head}~1"
        if not commit_exists(candidate, cwd=cwd):
            return None

    if triple_dot:
        mb = git_run(["merge-base", candidate, head], cwd=cwd)
        if mb.returncode == 0 and mb.stdout.strip():
            return mb.stdout.strip()
    return candidate


def collect_targets(
    base: str | None,
    head: str,
    triple_dot: bool,
    working_tree: bool,
    cwd: Path = ROOT,
) -> dict[str, set[int] | None]:
    """Return {rel_path: None (check whole file) | set[int] (check specific lines)}."""
    targets: dict[str, set[int] | None] = {}

    if working_tree:
        effective_base = base if commit_exists(base or "", cwd=cwd) else "HEAD"
        if commit_exists(effective_base, cwd=cwd):
            ns = git_run(
                ["diff", "-z", "-M", "--name-status", "--diff-filter=ACMR", effective_base, "--"],
                cwd=cwd,
                text=False,
            )
            if ns.returncode != 0:
                raise RuntimeError(f"git diff --name-status failed: {ns.stderr.decode('utf-8', 'replace')}")
            added, modified = parse_name_status_z(ns.stdout)
            for path in added:
                if (cwd / path).is_file():
                    targets[path] = None
            existing_mod = sorted(p for p in modified if (cwd / p).is_file())
            if existing_mod:
                # Filter by *.kt / *.kts instead of destination paths so git -M keeps rename pairs intact.
                diff = git_run(
                    ["diff", "-U0", "-M", "--no-color", "--diff-filter=ACMR", effective_base, "--", "*.kt", "*.kts"],
                    cwd=cwd,
                )
                if diff.returncode != 0:
                    raise RuntimeError(f"git diff -U0 failed: {diff.stderr}")
                lines_by_file = parse_changed_lines(diff.stdout)
                for path in existing_mod:
                    if is_strict_module_path(path):
                        targets[path] = None
                        continue
                    lines = lines_by_file.get(path, set())
                    if lines:
                        targets[path] = lines

        untracked = git_run(["ls-files", "-z", "--others", "--exclude-standard"], cwd=cwd, text=False)
        if untracked.returncode == 0:
            for raw in untracked.stdout.split(b"\0"):
                if not raw:
                    continue
                path = raw.decode("utf-8", errors="surrogateescape").replace("\\", "/")
                if is_checked_kotlin_path(path) and (cwd / path).is_file():
                    targets[path] = None
        return targets

    effective_base = resolve_diff_base(base, head, triple_dot, cwd=cwd)
    if effective_base is None:
        return targets

    ns = git_run(
        ["diff", "-z", "-M", "--name-status", "--diff-filter=ACMR", effective_base, head, "--"],
        cwd=cwd,
        text=False,
    )
    if ns.returncode != 0:
        raise RuntimeError(f"git diff --name-status failed: {ns.stderr.decode('utf-8', 'replace')}")
    added, modified = parse_name_status_z(ns.stdout)

    for path in added:
        if (cwd / path).is_file():
            targets[path] = None

    existing_mod = sorted(p for p in modified if (cwd / p).is_file())
    if existing_mod:
        # Filter by *.kt / *.kts instead of destination paths so git -M keeps rename pairs intact.
        diff = git_run(
            ["diff", "-U0", "-M", "--no-color", "--diff-filter=ACMR", effective_base, head, "--", "*.kt", "*.kts"],
            cwd=cwd,
        )
        if diff.returncode != 0:
            raise RuntimeError(f"git diff -U0 failed: {diff.stderr}")
        lines_by_file = parse_changed_lines(diff.stdout)
        for path in existing_mod:
            if is_strict_module_path(path):
                targets[path] = None
                continue
            lines = lines_by_file.get(path, set())
            if lines:
                targets[path] = lines

    return targets


def normalize_report_path(report_file: str, cwd: Path = ROOT) -> str:
    candidate = Path(report_file)
    if candidate.is_absolute():
        try:
            candidate = candidate.relative_to(cwd.resolve())
        except ValueError:
            pass
    return candidate.as_posix().lstrip("./")


def filter_ktlint_report(
    report_data: list[dict],
    targets: dict[str, set[int] | None],
    cwd: Path = ROOT,
) -> tuple[list[dict], int]:
    """Filter ktlint JSON report entries down to blocking violations on added/modified lines."""
    blocking: list[dict] = []
    ignored = 0

    for entry in report_data:
        rel_path = normalize_report_path(entry.get("file", ""), cwd=cwd)
        if rel_path not in targets:
            continue
        allowed_lines = targets[rel_path]
        for err in entry.get("errors", []):
            line = int(err.get("line", 0))
            if allowed_lines is None or line in allowed_lines:
                blocking.append(
                    {
                        "file": rel_path,
                        "line": line,
                        "column": int(err.get("column", 1)),
                        "rule": err.get("rule", ""),
                        "message": err.get("message", ""),
                    }
                )
            else:
                ignored += 1

    blocking.sort(key=lambda item: (item["file"], item["line"], item["column"], item["rule"]))
    return blocking, ignored


def read_ktlint_version(libs_toml: Path = LIBS_VERSIONS_TOML) -> str:
    content = libs_toml.read_text(encoding="utf-8")
    match = KTLINT_VERSION_RE.search(content)
    if not match:
        raise RuntimeError(f"Could not find ktlint version in {libs_toml}")
    return match.group(1)


def ktlint_download_urls(version: str) -> list[str]:
    jar_path = f"com/pinterest/ktlint/ktlint-cli/{version}/ktlint-cli-{version}-all.jar"
    return [
        f"https://repo.maven.apache.org/maven2/{jar_path}",
        f"https://maven-central.storage-download.googleapis.com/maven2/{jar_path}",
        f"https://maven.aliyun.com/repository/public/{jar_path}",
        f"https://github.com/pinterest/ktlint/releases/download/{version}/ktlint",
    ]


def download_ktlint_jar(
    version: str,
    dest: Path,
    urls: list[str] | None = None,
    timeout: int = 60,
) -> Path:
    candidates = urls if urls is not None else ktlint_download_urls(version)
    if not candidates:
        raise RuntimeError("No ktlint download URLs configured.")

    dest.parent.mkdir(parents=True, exist_ok=True)
    errors: list[str] = []
    for url in candidates:
        tmp_path = dest.with_suffix(dest.suffix + ".part")
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Pixiv-Shaft-ktlint-ci/1.0"})
            deadline = time.monotonic() + timeout
            socket_timeout = min(timeout, KTLINT_SOCKET_TIMEOUT)
            with urllib.request.urlopen(req, timeout=socket_timeout) as resp, tmp_path.open("wb") as out:
                # read1 returns available data so a trickling response cannot keep read(size) waiting.
                while chunk := resp.read1(64 * 1024):
                    if time.monotonic() >= deadline:
                        raise TimeoutError(f"download exceeded {timeout} seconds")
                    out.write(chunk)
            if tmp_path.stat().st_size == 0 or not zipfile.is_zipfile(tmp_path):
                raise ValueError("downloaded file is empty or not a valid JAR/ZIP archive")
            tmp_path.replace(dest)
            print(f"ktlint: downloaded {version} from {url}")
            return dest
        except (http.client.HTTPException, urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
            tmp_path.unlink(missing_ok=True)
            errors.append(f"  - {url}: {exc}")

    raise RuntimeError(
        f"Failed to download ktlint {version} from all configured mirrors:\n" + "\n".join(errors)
    )


def run_standalone_ktlint(
    files: list[str],
    jar_path: Path,
    cwd: Path = ROOT,
    java_bin: str = "java",
    batch_size: int = KTLINT_BATCH_SIZE,
) -> list[dict]:
    if not jar_path.is_file():
        raise RuntimeError(f"ktlint jar not found: {jar_path}")

    merged: list[dict] = []
    with tempfile.TemporaryDirectory(prefix="ktlint_changed_") as tmp:
        tmp_dir = Path(tmp)
        for idx in range(0, len(files), batch_size):
            batch = files[idx : idx + batch_size]
            report_file = tmp_dir / f"report_{idx}.json"
            cmd = [
                java_bin,
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "-jar",
                str(jar_path),
                "--relative",
                f"--reporter=json,output={report_file}",
                *batch,
            ]
            res = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            # Standalone ktlint exits 0 when clean and 1 when style violations are reported.
            if res.returncode not in (0, 1) or not report_file.is_file():
                detail = (res.stderr or res.stdout or "").strip()
                raise RuntimeError(
                    f"ktlint execution failed (exit={res.returncode}, report_exists={report_file.is_file()}):\n{detail}"
                )
            content = report_file.read_text(encoding="utf-8").strip()
            if content:
                merged.extend(json.loads(content))
    return merged


def run_gradle_ktlint(
    files: list[str],
    gradlew: Path,
    cwd: Path = ROOT,
) -> list[dict]:
    with tempfile.TemporaryDirectory(prefix="ktlint_changed_") as tmp:
        tmp_dir = Path(tmp)
        list_file = tmp_dir / "files.txt"
        report_file = tmp_dir / "report.json"
        list_file.write_text("\n".join(files) + "\n", encoding="utf-8")

        cmd = [
            str(gradlew),
            "--quiet",
            "ktlintCheck",
            f"-PktlintFilesFrom={list_file}",
            f"-PktlintReporter=json,output={report_file}",
            "-PktlintIgnoreFailures=true",
        ]
        res = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        if res.returncode != 0 or not report_file.is_file():
            detail = (res.stderr or res.stdout or "").strip()
            raise RuntimeError(
                f"ktlintCheck execution failed (exit={res.returncode}, report_exists={report_file.is_file()}):\n{detail}"
            )
        content = report_file.read_text(encoding="utf-8").strip()
        return json.loads(content) if content else []


def format_violation(v: dict, github_annotations: bool) -> str:
    rule = v["rule"]
    if github_annotations:
        prefix = f"[{rule}] " if rule else ""
        return f"::error file={v['file']},line={v['line']},col={v['column']}::{prefix}{v['message']}"
    suffix = f" ({rule})" if rule else ""
    return f"{v['file']}:{v['line']}:{v['column']}: {v['message']}{suffix}"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run diff-scoped ktlint check via Gradle ktlintCheck.")
    parser.add_argument("--base", default=None, help="Git base commit/ref for diff.")
    parser.add_argument("--head", default="HEAD", help="Git head commit/ref for diff (default: HEAD).")
    parser.add_argument(
        "--triple-dot",
        action="store_true",
        help="Compare against merge-base(base, head) (recommended for pull requests).",
    )
    parser.add_argument(
        "--working-tree",
        action="store_true",
        help="Check staged, unstaged, and untracked Kotlin files in the working tree.",
    )
    parser.add_argument(
        "--github-annotations",
        action="store_true",
        default=os.environ.get("GITHUB_ACTIONS", "").lower() == "true",
        help="Emit GitHub Actions ::error annotations.",
    )
    parser.add_argument(
        "--ktlint-jar",
        type=Path,
        default=None,
        help="Run standalone ktlint-cli fat jar directly via java -jar (skips Gradle).",
    )
    parser.add_argument(
        "--download-ktlint",
        action="store_true",
        help="Download ktlint-cli fat jar on the fly from Maven mirrors / GitHub Releases and run it via java -jar (skips Gradle).",
    )
    parser.add_argument(
        "--ktlint-version",
        default=None,
        help="Override ktlint version for --download-ktlint (defaults to gradle/libs.versions.toml).",
    )
    parser.add_argument(
        "--gradlew",
        type=Path,
        default=ROOT / "gradlew",
        help="Path to the gradlew executable.",
    )
    parser.add_argument(
        "--verify-baseline",
        type=Path,
        default=None,
        help="Optional ktlint baseline XML to verify contains zero strict-module entries.",
    )
    args = parser.parse_args(argv)

    if args.verify_baseline is not None:
        bad_baseline_files = validate_baseline_no_strict_modules(args.verify_baseline)
        if bad_baseline_files:
            print(
                "ktlint baseline must not contain strict non-app modules:\n  "
                + "\n  ".join(bad_baseline_files),
                file=sys.stderr,
            )
            return 1

    targets = collect_targets(
        base=args.base,
        head=args.head,
        triple_dot=args.triple_dot,
        working_tree=args.working_tree,
        cwd=ROOT,
    )
    if not targets:
        print("ktlint: no added or modified Kotlin files to check.")
        return 0

    files = sorted(targets.keys())
    if args.ktlint_jar is not None:
        report = run_standalone_ktlint(files=files, jar_path=args.ktlint_jar, cwd=ROOT)
    elif args.download_ktlint:
        version = args.ktlint_version or read_ktlint_version()
        with tempfile.TemporaryDirectory(prefix="ktlint_jar_") as jar_tmp:
            jar_path = download_ktlint_jar(version=version, dest=Path(jar_tmp) / f"ktlint-cli-{version}-all.jar")
            report = run_standalone_ktlint(files=files, jar_path=jar_path, cwd=ROOT)
    else:
        report = run_gradle_ktlint(files=files, gradlew=args.gradlew, cwd=ROOT)
    blocking, ignored = filter_ktlint_report(report, targets, cwd=ROOT)

    if ignored:
        print(f"ktlint: ignored {ignored} pre-existing issue(s) on untouched lines.")

    if blocking:
        for v in blocking:
            print(format_violation(v, github_annotations=args.github_annotations))
        offending_files = sorted({v["file"] for v in blocking})
        print(
            f"\nktlint failed with {len(blocking)} issue(s) in {len(offending_files)} file(s).\n"
            f"Auto-format with: ./gradlew ktlintFormat -PktlintFiles={','.join(offending_files)}",
            file=sys.stderr,
        )
        return 1

    print(f"ktlint OK: checked {len(files)} changed Kotlin file(s), 0 issues in added/modified lines.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
