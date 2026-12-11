"""Stage Gradle task outputs for the Linux Release instrumentation cache."""

import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path


TASK_KEY = re.compile(r"[0-9a-f]{32}")


def task_keys(directory):
    return {entry.name for entry in directory.iterdir()
            if TASK_KEY.fullmatch(entry.name) and not entry.is_symlink() and entry.is_file()}


def main():
    command = sys.argv[1]
    temp = Path(os.environ["RUNNER_TEMP"])
    gradle_cache = Path.home() / ".gradle/caches/build-cache-1"
    release_cache = temp / "hosted-release-gradle-cache"
    before = temp / "release-task-keys-before.txt"
    gradle_cache.mkdir(parents=True, exist_ok=True)

    if command == "restore":
        if release_cache.is_dir():
            for key in task_keys(release_cache) - task_keys(gradle_cache):
                shutil.copyfile(release_cache / key, gradle_cache / key)
        return
    if command == "record":
        before.write_text("\n".join(sorted(task_keys(gradle_cache))), encoding="ascii")
        return

    entries = task_keys(gradle_cache) - set(before.read_text(encoding="ascii").splitlines())
    if command == "report":
        if not entries:
            print("Release generated no new Gradle task outputs")
            return
        tree = subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], text=True).strip()
        manifest = {"tree": tree, "task_keys": sorted(entries)}
        (temp / "release-task-keys.json").write_text(json.dumps(manifest), encoding="ascii")
    elif command == "collect":
        expected = json.loads(os.environ["EXPECTED_RELEASE_TASK_KEYS"])
        common = entries.intersection(expected)
        if not common:
            print("The trusted build produced none of the reported Release task outputs")
            return
        release_cache.mkdir()
        for key in entries:
            shutil.copyfile(gradle_cache / key, release_cache / key)
        print(f"Staged {len(entries)} Release task outputs, including {len(common)} reported by PR CI")
    else:
        raise ValueError(f"Unknown Release cache operation: {command}")

    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write("exists=true\n")


if __name__ == "__main__":
    main()
