"""Bound and safely replace the trusted classic Linux Debug cache."""

import glob
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

from classic_ci import CLASSIC_REF, DEBUG_SNAPSHOT_KEY, PREVIOUS_SNAPSHOT, REPOSITORY, gh_api, outputs
from hosted_release_cache import task_keys


SNAPSHOT_LIMIT = 7_000_000_000
REPOSITORY_LIMIT = 10_000_000_000
UPLOAD_HEADROOM = 256_000_000
HISTORY_BUDGET = 1_000_000_000
HISTORY_NAME = ".classic-task-history.json"
USED_KEY = re.compile(r"(?:Loaded|Stored) cache entry for .* with cache key ([0-9a-f]{32})\s*$")
LEGACY_KEY = re.compile(r"Linux-X64-(gradle-deps-v2-(build|instrumentation)|gradle-deps-v3-verify|gradle-tasks-v2|robolectric-sdk-v1)-")


def cache_entries(**filters):
    page = 1
    while True:
        entries = gh_api("actions/caches", per_page=100, page=page, **filters)["actions_caches"]
        yield from entries
        if len(entries) < 100:
            return
        page += 1


def observed_keys(log):
    with log.open(encoding="utf-8", errors="replace") as stream:
        return {match[1] for line in stream if (match := USED_KEY.search(line))}


def compact_task_cache(directory, hot, budget):
    keys = task_keys(directory)
    if not hot or not hot <= keys:
        print(f"Incomplete warm cache trace: {len(hot)} observed keys, {len(hot - keys)} missing")
        return False

    history_path = directory / HISTORY_NAME
    try:
        history = json.loads(history_path.read_text(encoding="ascii"))
    except (FileNotFoundError, ValueError):
        history = {}
    if not isinstance(history, dict):
        history = {}

    recent = {}
    sizes = {}
    now = time.time_ns()
    for key in keys:
        stat = (directory / key).stat()
        sizes[key] = stat.st_size
        previous = history.get(key)
        recent[key] = previous if type(previous) is int else stat.st_mtime_ns
        if key in hot:
            recent[key] = now

    kept = set(hot)
    remaining = budget
    if remaining:
        for key in sorted(keys - hot, key=lambda key: (recent[key], key), reverse=True):
            if sizes[key] <= remaining:
                kept.add(key)
                remaining -= sizes[key]

    dropped = keys - kept
    for key in dropped:
        (directory / key).unlink()
    history_path.write_text(json.dumps({key: recent[key] for key in sorted(kept)}), encoding="ascii")
    print(f"Kept {len(hot)} warm keys and {len(kept - hot)} historical keys ({budget - remaining:,} B); "
          f"removed {len(dropped)} historical keys ({sum(sizes[key] for key in dropped):,} B)")
    return True


def compressed_size(patterns):
    paths = list(dict.fromkeys(path for pattern in patterns
                               for path in sorted(glob.glob(os.path.expanduser(pattern)))))
    if not paths:
        raise ValueError("No classic cache paths exist")
    # Use the same POSIX tar and zstd compression as actions/cache on the Linux runner.
    command = ["tar", "--posix", "-P", "--use-compress-program=zstdmt", "-cf", "-", "--", *paths]
    with subprocess.Popen(command, stdout=subprocess.PIPE) as archive:
        size = sum(len(chunk) for chunk in iter(lambda: archive.stdout.read(1024 * 1024), b""))
        if archive.wait() != 0:
            raise RuntimeError("Could not measure the candidate snapshot")
    return size


def prepare(key, mode, directory, log, paths):
    caches = list(cache_entries())
    if any(entry["ref"] == CLASSIC_REF and entry["key"] == key for entry in caches):
        print(f"Snapshot {key} already exists; classic snapshot was not replaced")
        return
    used = sum(entry["size_in_bytes"] for entry in caches)
    available = min(SNAPSHOT_LIMIT, REPOSITORY_LIMIT - used - UPLOAD_HEADROOM)
    if available <= 0:
        print(f"No room to publish before retirement: repository cache uses {used:,} B")
        return

    budget = 0 if mode == "force" else HISTORY_BUDGET
    if not compact_task_cache(directory, observed_keys(log), budget):
        return
    size = compressed_size(paths)
    print(f"Candidate compressed size {size:,} B; publication budget {available:,} B; repository uses {used:,} B")
    if 0 < size <= available:
        outputs(publish="true")
    else:
        print("Candidate exceeds the snapshot or repository budget; retaining the published snapshot")


def delete_cache(entry):
    subprocess.run(["gh", "cache", "delete", str(int(entry["id"])), "--repo", REPOSITORY],
                   check=True, timeout=30)


def promote(key):
    for _ in range(6):
        caches = list(cache_entries(ref=CLASSIC_REF))
        exact = [entry for entry in caches if entry["ref"] == CLASSIC_REF and entry["key"] == key]
        if len(exact) > 1:
            raise RuntimeError(f"Ambiguous publication for {key}; previous snapshots retained")
        if exact and exact[0]["size_in_bytes"] > 0:
            break
        time.sleep(2)
    else:
        raise RuntimeError(f"Could not verify publication of {key}; previous snapshots retained")

    candidate = exact[0]
    size = candidate["size_in_bytes"]
    if size > SNAPSHOT_LIMIT:
        delete_cache(candidate)
        print(f"Rejected {key}: uploaded snapshot was {size:,} B; previous snapshots retained")
        return

    for entry in caches:
        old_key = entry["key"]
        if (entry["ref"] == CLASSIC_REF and old_key != key and
                (old_key == PREVIOUS_SNAPSHOT or DEBUG_SNAPSHOT_KEY.fullmatch(old_key) or LEGACY_KEY.match(old_key))):
            delete_cache(entry)
    print(f"Published and verified classic snapshot {key} ({size:,} B)")
    outputs(replaced="true")


def main():
    operation = sys.argv[1]
    key = os.environ["CACHE_KEY"]
    if not DEBUG_SNAPSHOT_KEY.fullmatch(key):
        raise ValueError(f"Unexpected classic snapshot key: {key}")
    if operation == "prepare":
        prepare(key, os.environ["REFRESH_MODE"], Path.home() / ".gradle/caches/build-cache-1",
                Path(os.environ["RUNNER_TEMP"]) / "classic-gradle-warm.log",
                [line.strip() for line in os.environ["SNAPSHOT_PATHS"].splitlines() if line.strip()])
    elif operation == "promote":
        promote(key)
    else:
        raise ValueError(f"Unknown classic cache operation: {operation}")


if __name__ == "__main__":
    main()
