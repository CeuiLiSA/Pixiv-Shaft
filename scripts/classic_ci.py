"""Decide whether classic can reuse PR CI or publish a hosted Gradle cache."""

import io
import json
import os
import re
import subprocess
import sys
import zipfile
from datetime import datetime, time, timedelta, timezone
from typing import NamedTuple
from zoneinfo import ZoneInfo


REPOSITORY = "CeuiLiSA/Pixiv-Shaft"
CLASSIC_REF = "refs/heads/classic"
SNAPSHOT_PREFIX = "Linux-X64-gradle-classic-v2-"
PREVIOUS_SNAPSHOT = "Linux-X64-gradle-classic-v1"
DEBUG_SNAPSHOT_KEY = re.compile(rf"{SNAPSHOT_PREFIX}([0-9a-f]{{40}})(?:-r[0-9]+-[0-9]+)?")
PROOF_ARTIFACT = "ci-tested-tree"
HOSTED_LIBRARY_CHECK = "GitHub | Library unit tests & Android lint (非app模块)"
RELEASE_SNAPSHOT_PREFIX = "Linux-X64-gradle-classic-release-v1-"
RELEASE_MANIFEST_STEP = "Upload Release task cache manifest"
BEIJING = ZoneInfo("Asia/Shanghai")


class ReusablePrRun(NamedTuple):
    id: int
    google_lite_checked: bool


def gh_api(path, **params):
    command = ["gh", "api", "--method", "GET", f"repos/{REPOSITORY}/{path}"]
    for name, value in params.items():
        command.extend(("-f", f"{name}={value}"))
    return json.loads(subprocess.check_output(command, timeout=30))


def sha(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value) is not None


def merged_pr(commit):
    return next((pr for pr in gh_api(f"commits/{commit}/pulls")
                 if pr.get("merged_at") and pr.get("merge_commit_sha") == commit
                 and pr["base"]["ref"] == "classic"), None)


def read_tree_proof(run_id):
    return read_json_artifact(run_id, PROOF_ARTIFACT, "ci-tested-tree.json", max_entry_size=4096)


def read_json_artifact(run_id, name, filename, max_entry_size):
    artifacts = gh_api(f"actions/runs/{run_id}/artifacts", name=name)["artifacts"]
    for artifact in artifacts:
        if (artifact["name"] != name or artifact["expired"]
                or not 0 < artifact["size_in_bytes"] <= 32768):
            continue
        data = subprocess.check_output([
            "gh", "api", "--allow-escape-sequences",
            f"repos/{REPOSITORY}/actions/artifacts/{int(artifact['id'])}/zip",
        ], timeout=30)
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                entry = archive.getinfo(filename)
                if entry.file_size <= max_entry_size:
                    return json.loads(archive.read(entry))
        except (KeyError, ValueError, zipfile.BadZipFile):
            print(f"Could not read the {name} manifest in run {run_id}")
    return None


def reusable_pr_run(commit, tree):
    pr = merged_pr(commit)
    if not pr or not sha(pr["head"]["sha"]):
        return None
    head = pr["head"]["sha"]
    runs = gh_api("actions/workflows/gradle.yml/runs", event="pull_request",
                  head_sha=head, per_page=10)["workflow_runs"]
    # The latest result for this PR head must be successful.
    repo = (pr["head"].get("repo") or {}).get("full_name")
    run = next((run for run in runs if repo and run["head_sha"] == head
                and (run.get("head_repository") or {}).get("full_name") == repo), None)
    if not run or run["status"] != "completed" or run["conclusion"] != "success":
        return None

    proof = read_tree_proof(run["id"])
    proof_fields = {"pr", "head", "tree"}
    if (not isinstance(proof, dict) or set(proof) not in (proof_fields, proof_fields | {"library_checks_required"})
            or ("library_checks_required" in proof and type(proof["library_checks_required"]) is not bool)
            or proof["pr"] != pr["number"] or proof["head"] != head or not sha(proof["tree"])):
        return None
    if proof["tree"] != tree:
        print(f"PR #{pr['number']} CI run {run['id']} tested tree {proof['tree']}, but classic has tree {tree}")
        return None
    jobs = gh_api(f"actions/runs/{run['id']}/jobs", filter="latest", per_page=100)["jobs"]
    passed = {job["name"] for job in jobs if job["conclusion"] == "success"}
    if proof.get("library_checks_required") is False and any(
            job["name"] == HOSTED_LIBRARY_CHECK and job["conclusion"] == "skipped" for job in jobs):
        passed.add(HOSTED_LIBRARY_CHECK)
    shared_checks = {
        "GitHub | Prepare and ktlint",
        "GitHub | Build APK",
        "GitHub | Critical androidTest (API 35)",
    }
    github_only_checks = shared_checks | {
        "GitHub | App unit tests (only github)", "GitHub | Android lint (only github)",
        HOSTED_LIBRARY_CHECK,
    }
    if github_only_checks <= passed:
        return ReusablePrRun(run["id"], google_lite_checked=False)

    hosted_checks = shared_checks | {"GitHub | App unit tests", "GitHub | Android lint"}
    required_checks = (
        hosted_checks | {HOSTED_LIBRARY_CHECK},
        hosted_checks | {"GitHub | Library unit tests"},
        {"Hosted unit tests, ktlint & Android lint", "Critical androidTest (API 35)", "Build apk"},
    )
    if any(required <= passed for required in required_checks):
        return ReusablePrRun(run["id"], google_lite_checked=True)
    return None


def current_snapshot():
    caches = gh_api("actions/caches", ref=CLASSIC_REF, key="Linux-X64-gradle-classic-",
                    per_page=100)["actions_caches"]
    snapshots = [cache for cache in caches if cache["ref"] == CLASSIC_REF
                 and cache["size_in_bytes"] > 0 and (cache["key"] == PREVIOUS_SNAPSHOT
                      or DEBUG_SNAPSHOT_KEY.fullmatch(cache["key"]))]
    return max(snapshots, key=lambda cache: timestamp(cache["created_at"]), default=None)


def timestamp(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def snapshot_commit(snapshot):
    if not snapshot:
        return None
    match = DEBUG_SNAPSHOT_KEY.fullmatch(snapshot["key"])
    if match:
        return match.group(1)

    # The old key carried no SHA. Associate it with the run that actually published it.
    published = timestamp(snapshot["created_at"])
    runs = gh_api("actions/workflows/gradle-hosted-cache.yml/runs", branch="classic",
                  status="success", per_page=10)["workflow_runs"]
    for run in runs:
        if not timestamp(run["created_at"]) <= published < timestamp(run["updated_at"]) + timedelta(seconds=1):
            continue
        jobs = gh_api(f"actions/runs/{run['id']}/jobs")["jobs"]
        for job in jobs:
            for step in job["steps"]:
                if (step["name"] == "Publish single classic Linux snapshot" and step["conclusion"] == "success"
                        and timestamp(step["started_at"]) <= published < timestamp(step["completed_at"]) + timedelta(seconds=1)):
                    return run["head_sha"]
    return None


def running_refresh(run_id):
    runs = gh_api("actions/workflows/gradle-hosted-cache.yml/runs", branch="classic",
                  status="in_progress", per_page=100)["workflow_runs"]
    for run in runs:
        if str(run["id"]) == run_id:
            continue
        jobs = gh_api(f"actions/runs/{run['id']}/jobs")["jobs"]
        if any(job["name"] == "refresh" and job["status"] == "in_progress" for job in jobs):
            return True
    return False


def is_successful_classic_ci(run, commit):
    return (run.get("event") == "push" and run.get("path") == ".github/workflows/gradle.yml"
            and run.get("head_branch") == "classic" and run.get("head_sha") == commit
            and (run.get("head_repository") or {}).get("full_name") == REPOSITORY
            and run.get("status") == "completed" and run.get("conclusion") == "success")


def affects_gradle(path, from_pr):
    if (path == "gradlew" or path == "gradlew.bat" or path.startswith("gradle/")
            or path.endswith((".gradle", ".gradle.kts", "gradle.properties", "libs.versions.toml"))):
        return True
    if any(part in path for part in ("/src/main/", "/src/github/", "/src/debug/", "/libs/")):
        return True
    return not from_pr and ("/src/test/" in path or "/src/testGithub/" in path
                           or "/src/testDebug/" in path or "/schemas/" in path)


def daily_catchup_due(ci_run, now):
    push_day = timestamp(ci_run["created_at"]).astimezone(BEIJING).date()
    beijing_now = now.astimezone(BEIJING)
    return (push_day == beijing_now.date() - timedelta(days=1)
            and beijing_now.time() >= time(0, 30))


def refresh_reason(mode, snapshot, commit, ci_run, now):
    if mode == "force":
        return "force", "Manual cleanup will keep only task outputs used by this refresh"
    if mode == "daily":
        if not daily_catchup_due(ci_run, now):
            return None, "The latest classic commit is outside the Beijing 00:30 catch-up"
    elif snapshot and now - timestamp(snapshot["created_at"]) < timedelta(hours=3):
        return None, "The Linux cache was published less than 3 hours ago"

    base = snapshot_commit(snapshot)
    if base == commit:
        return None, "The Linux cache already covers this classic commit"
    if mode == "daily":
        return "daily", "The Beijing 00:30 catch-up is due for yesterday's final classic commit"
    if not base:
        return "ordinary", "No previous Linux cache source commit is known"

    diff = gh_api(f"compare/{base}...{commit}", per_page=1)
    files = diff["files"]
    if diff["status"] not in ("ahead", "identical") or len(files) >= 300:
        return "ordinary", "The cumulative diff could not be fully classified"
    from_pr = merged_pr(commit) is not None
    paths = (path for file in files for path in (file["filename"], file.get("previous_filename")) if path)
    if any(affects_gradle(path, from_pr) for path in paths):
        return "ordinary", "The cumulative changes affect GitHub Debug or its dependencies"
    return None, "No ordinary refresh needed for these changes"


def evaluate_refresh(source_run_id, mode, now=None):
    commit, ci_run = classic_ci_candidate(source_run_id)
    if not ci_run:
        return
    if running_refresh(os.environ["GITHUB_RUN_ID"]):
        print("A cache refresh is already running")
        return

    now = now or datetime.now(timezone.utc)
    # A CI that finishes after the nightly check can still make yesterday's commit eligible.
    if mode == "ordinary" and daily_catchup_due(ci_run, now):
        mode = "daily"
    reason, detail = refresh_reason(mode, current_snapshot(), commit, ci_run, now)
    print(detail)
    if reason:
        outputs(refresh="true", commit=commit, ci_run_id=ci_run["id"], mode=reason)


def classic_ci_candidate(source_run_id):
    commit = gh_api("git/ref/heads/classic")["object"]["sha"]
    if not sha(commit):
        raise ValueError("Invalid classic SHA")
    if source_run_id:
        ci_run = gh_api(f"actions/runs/{int(source_run_id)}")
    else:
        runs = gh_api("actions/workflows/gradle.yml/runs", branch="classic",
                      event="push", head_sha=commit, per_page=1)["workflow_runs"]
        ci_run = runs[0] if runs else {}
    if not is_successful_classic_ci(ci_run, commit):
        print("The latest classic SHA does not have a completed, successful push CI")
        return commit, None
    return commit, ci_run


def release_task_keys(run_id, tree):
    attempt = int(gh_api(f"actions/runs/{run_id}")["run_attempt"])
    jobs = gh_api(f"actions/runs/{run_id}/attempts/{attempt}/jobs", per_page=100)["jobs"]
    job = next((job for job in jobs if job["name"] == "GitHub | Critical androidTest (API 35)"
                and job["conclusion"] == "success"), None)
    successful_steps = {step["name"] for step in (job or {}).get("steps", [])
                        if step["conclusion"] == "success"}
    if not {"Run critical instrumented tests (Linux)", RELEASE_MANIFEST_STEP} <= successful_steps:
        return None
    manifest = read_json_artifact(run_id, f"hosted-release-task-keys-{attempt}",
                                  "release-task-keys.json", max_entry_size=16384)
    if not isinstance(manifest, dict) or manifest.get("tree") != tree:
        return None
    keys = manifest.get("task_keys")
    if not isinstance(keys, list) or not keys:
        return None
    if any(not isinstance(key, str) or not re.fullmatch(r"[0-9a-f]{32}", key) for key in keys):
        return None
    return sorted(set(keys))


def evaluate_release(source_run_id):
    commit, ci_run = classic_ci_candidate(source_run_id)
    if not ci_run:
        return
    if os.environ.get("RELEASE_CHECKOUT") and os.environ["RELEASE_CHECKOUT"] != commit:
        print("classic advanced before the Release cache could be built")
        return
    tree = gh_api(f"git/commits/{commit}")["tree"]["sha"]
    if not sha(tree):
        raise ValueError("Invalid classic tree")
    cache_key = RELEASE_SNAPSHOT_PREFIX + tree
    caches = gh_api("actions/caches", ref=CLASSIC_REF, key=cache_key)["actions_caches"]
    if any(cache["key"] == cache_key and cache["size_in_bytes"] > 0 for cache in caches):
        print("The Release cache already covers this classic tree")
        return
    pr_run = reusable_pr_run(commit, tree)
    if not pr_run:
        print("No matching successful PR CI for Release caching")
        return
    keys = release_task_keys(pr_run.id, tree)
    if not keys:
        print("The matching androidTest did not report a Release task cache delta")
        return
    print(f"PR CI run {pr_run.id} reported {len(keys)} new Release task outputs")
    outputs(refresh="true", commit=commit, ci_run_id=ci_run["id"], key=cache_key,
            task_keys=json.dumps(keys, separators=(",", ":")))


def outputs(**values):
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        for name, value in values.items():
            output.write(f"{name}={value}\n")


def main():
    command = sys.argv[1]
    try:
        if command == "deduplicate":
            commit = os.environ["GITHUB_SHA"]
            tree = subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], text=True).strip()
            pr_run = reusable_pr_run(commit, tree)
            if pr_run:
                print(f"The merge tree passed PR CI in run {pr_run.id}")
                outputs(skip_ci="true", google_lite_required=str(not pr_run.google_lite_checked).lower())
            else:
                print("No matching successful PR CI proof; run normal classic CI")
        elif command == "evaluate":
            mode = os.environ.get("REFRESH_MODE", "daily")
            if mode not in ("ordinary", "daily", "force"):
                raise ValueError("Invalid refresh mode")
            evaluate_refresh(os.environ.get("SOURCE_CI_RUN_ID"), mode)
        elif command == "evaluate-release":
            evaluate_release(os.environ.get("SOURCE_CI_RUN_ID"))
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        if command != "deduplicate":
            raise
        print(f"Could not verify PR CI ({type(error).__name__}); run normal classic CI")


if __name__ == "__main__":
    main()
