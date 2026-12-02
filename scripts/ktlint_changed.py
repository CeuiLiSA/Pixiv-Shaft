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
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
ZERO_SHA = "0" * 40
HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
KOTLIN_SUFFIXES = (".kt", ".kts")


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
        "--gradlew",
        type=Path,
        default=ROOT / "gradlew",
        help="Path to the gradlew executable.",
    )
    args = parser.parse_args(argv)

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
