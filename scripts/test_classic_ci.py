import unittest
from datetime import datetime, timedelta, timezone
from unittest.mock import patch

import classic_ci


BASE = "a" * 40
HEAD = "b" * 40
PR_HEAD = "c" * 40
TREE = "d" * 40
NOW = datetime(2026, 12, 11, 16, 30, tzinfo=timezone.utc)


def cache(age, commit=BASE):
    return {
        "key": classic_ci.SNAPSHOT_PREFIX + commit,
        "created_at": (NOW - age).isoformat(),
    }


def ci_run(age=timedelta(minutes=30), **updates):
    run = {
        "id": 900,
        "event": "push",
        "path": ".github/workflows/gradle.yml",
        "head_sha": HEAD,
        "head_branch": "classic",
        "head_repository": {"full_name": classic_ci.REPOSITORY},
        "created_at": (NOW - age).isoformat(),
        "status": "completed",
        "conclusion": "success",
    }
    return run | updates


class RefreshTests(unittest.TestCase):
    def test_force_refreshes_same_commit_despite_cooldown(self):
        snapshot = cache(timedelta(minutes=10), HEAD)
        snapshot["key"] += "-r123-2"
        self.assertEqual(classic_ci.snapshot_commit(snapshot), HEAD)
        self.assertIsNone(classic_ci.refresh_reason("ordinary", snapshot, HEAD, ci_run(), NOW)[0])
        self.assertEqual(classic_ci.refresh_reason("force", snapshot, HEAD, ci_run(), NOW)[0], "force")

    def test_daily_catchup_waits_until_beijing_0030_and_targets_yesterday(self):
        snapshot = cache(timedelta(minutes=10))
        yesterday = ci_run(timedelta(minutes=31))
        self.assertIsNone(classic_ci.refresh_reason("ordinary", snapshot, HEAD, ci_run(), NOW)[0])
        self.assertIsNone(classic_ci.refresh_reason("daily", snapshot, HEAD, yesterday, NOW - timedelta(seconds=1))[0])
        self.assertEqual(classic_ci.refresh_reason("daily", snapshot, HEAD, yesterday, NOW)[0], "daily")
        self.assertIsNone(classic_ci.refresh_reason("daily", snapshot, HEAD, ci_run(), NOW)[0])
        self.assertIsNone(classic_ci.refresh_reason("daily", snapshot, HEAD, ci_run(timedelta(days=2)), NOW)[0])
        self.assertIsNone(classic_ci.refresh_reason("daily", cache(timedelta(0), HEAD), HEAD, yesterday, NOW)[0])

    @patch.object(classic_ci, "merged_pr")
    @patch.object(classic_ci, "gh_api")
    def test_ordinary_refresh_classifies_cumulative_changes(self, api, merged_pr):
        snapshot = cache(timedelta(hours=3))
        api.return_value = {"status": "ahead", "files": [{"filename": "app/src/test/example.kt"}]}
        merged_pr.return_value = {"number": 1452}
        self.assertIsNone(classic_ci.refresh_reason("ordinary", snapshot, HEAD, ci_run(), NOW)[0])
        api.assert_called_with(f"compare/{BASE}...{HEAD}", per_page=1)
        merged_pr.return_value = None
        self.assertEqual(classic_ci.refresh_reason("ordinary", snapshot, HEAD, ci_run(), NOW)[0], "ordinary")
        api.return_value["files"] = [{"filename": "README.md"}]
        self.assertIsNone(classic_ci.refresh_reason("ordinary", snapshot, HEAD, ci_run(), NOW)[0])
        api.return_value["files"] = [{"filename": "gradle/libs.versions.toml"}]
        self.assertEqual(classic_ci.refresh_reason("ordinary", snapshot, HEAD, ci_run(), NOW)[0], "ordinary")

    @patch.object(classic_ci, "gh_api")
    def test_legacy_snapshot_already_published_for_latest_commit(self, api):
        snapshot = {"key": classic_ci.PREVIOUS_SNAPSHOT, "created_at": (NOW - timedelta(seconds=5)).isoformat()}
        run = {"id": 800, "head_sha": HEAD, "created_at": (NOW - timedelta(minutes=2)).isoformat(),
               "updated_at": NOW.isoformat()}
        job = {"steps": [{"name": "Publish single classic Linux snapshot", "conclusion": "success",
                          "started_at": (NOW - timedelta(seconds=20)).isoformat(), "completed_at": NOW.isoformat()}]}
        api.side_effect = [{"workflow_runs": [run]}, {"jobs": [job]}]
        self.assertIsNone(classic_ci.refresh_reason("daily", snapshot, HEAD, ci_run(timedelta(minutes=31)), NOW)[0])

    @patch.object(classic_ci, "outputs")
    @patch.object(classic_ci, "current_snapshot")
    @patch.object(classic_ci, "running_refresh")
    @patch.object(classic_ci, "gh_api")
    def test_all_routes_require_latest_successful_ci_and_no_active_refresh(self, api, active, snapshot, output):
        def check(run, mode="ordinary"):
            api.side_effect = [{"object": {"sha": HEAD}}, run]
            with patch.dict(classic_ci.os.environ, GITHUB_RUN_ID="901"):
                classic_ci.evaluate_refresh("900", mode, now=NOW)

        active.return_value = True
        check(ci_run())
        snapshot.assert_not_called()
        active.assert_called_once_with("901")
        check(ci_run(), "daily")
        output.assert_not_called()

        active.reset_mock()
        for run in (ci_run(conclusion="failure"), ci_run(status="in_progress", conclusion=None),
                    ci_run(head_sha=BASE), ci_run(event="pull_request")):
            check(run)
        active.assert_not_called()
        output.assert_not_called()

        active.return_value = False
        snapshot.return_value = None
        check(ci_run())
        output.assert_called_once_with(refresh="true", commit=HEAD, ci_run_id=900, mode="ordinary")
        output.reset_mock()
        snapshot.return_value = cache(timedelta(minutes=10))
        late_run = ci_run(timedelta(minutes=31))
        check(late_run | {"status": "in_progress", "conclusion": None}, "daily")
        output.assert_not_called()
        check(late_run)
        output.assert_called_once_with(refresh="true", commit=HEAD, ci_run_id=900, mode="daily")

    @patch.object(classic_ci, "gh_api")
    def test_detects_refresh_jobs_but_ignores_own_run_and_evaluators(self, api):
        api.side_effect = [
            {"workflow_runs": [{"id": 1}, {"id": 2}, {"id": 3}]},
            {"jobs": [{"name": "evaluate", "status": "in_progress"}]},
            {"jobs": [{"name": "refresh", "status": "in_progress"}]},
        ]
        self.assertTrue(classic_ci.running_refresh("1"))
        self.assertEqual(api.call_count, 3)


class MergeDeduplicationTests(unittest.TestCase):
    @patch.object(classic_ci, "read_tree_proof")
    @patch.object(classic_ci, "gh_api")
    def test_reuses_success_only_for_matching_merge_tree_and_checks(self, api, proof):
        repo = {"full_name": "wangwang-code/Pixiv-Shaft"}
        pr = {"number": 1452, "base": {"ref": "classic"}, "head": {"sha": PR_HEAD, "repo": repo},
              "merged_at": NOW.isoformat(), "merge_commit_sha": HEAD}
        run = {"id": 900, "head_sha": PR_HEAD, "head_repository": repo,
               "status": "completed", "conclusion": "success"}
        jobs = {"jobs": [{"name": name, "conclusion": "success"} for name in (
            "GitHub | Prepare and ktlint", "GitHub | App unit tests", "GitHub | Android lint",
            "GitHub | Library unit tests", "GitHub | Build APK", "GitHub | Critical androidTest (API 35)")]}
        proof.return_value = {"pr": 1452, "head": PR_HEAD, "tree": TREE}
        api.side_effect = [[pr], {"workflow_runs": [run]}, jobs]
        self.assertEqual(classic_ci.reusable_pr_run(HEAD, TREE), classic_ci.ReusablePrRun(900, True))

        api.side_effect = [[pr], {"workflow_runs": [run]}]
        self.assertIsNone(classic_ci.reusable_pr_run(HEAD, BASE))

        legacy_jobs = {"jobs": [{"name": name, "conclusion": "success"} for name in (
            "Hosted unit tests, ktlint & Android lint", "Critical androidTest (API 35)", "Build apk")]}
        api.side_effect = [[pr], {"workflow_runs": [run]}, legacy_jobs]
        self.assertEqual(classic_ci.reusable_pr_run(HEAD, TREE), classic_ci.ReusablePrRun(900, True))

        for job in jobs["jobs"]:
            with self.subTest(missing=job["name"]):
                partial = {"jobs": [check for check in jobs["jobs"] if check != job]}
                api.side_effect = [[pr], {"workflow_runs": [run]}, partial]
                self.assertIsNone(classic_ci.reusable_pr_run(HEAD, TREE))

        jobs["jobs"][2]["conclusion"] = "failure"
        api.side_effect = [[pr], {"workflow_runs": [run]}, jobs]
        self.assertIsNone(classic_ci.reusable_pr_run(HEAD, TREE))

        api.side_effect = [[pr], {"workflow_runs": [run | {"conclusion": "failure"}]}]
        self.assertIsNone(classic_ci.reusable_pr_run(HEAD, TREE))

    @patch.object(classic_ci, "read_tree_proof")
    @patch.object(classic_ci, "gh_api")
    def test_reuses_skipped_library_checks_only_with_matching_scope_proof(self, api, proof):
        repo = {"full_name": "wangwang-code/Pixiv-Shaft"}
        pr = {"number": 1460, "base": {"ref": "classic"}, "head": {"sha": PR_HEAD, "repo": repo},
              "merged_at": NOW.isoformat(), "merge_commit_sha": HEAD}
        run = {"id": 900, "head_sha": PR_HEAD, "head_repository": repo,
               "status": "completed", "conclusion": "success"}
        tree_proof = {"pr": 1460, "head": PR_HEAD, "tree": TREE}
        other_jobs = [{"name": name, "conclusion": "success"} for name in (
            "GitHub | Prepare and ktlint", "GitHub | App unit tests (only github)",
            "GitHub | Android lint (only github)",
            "GitHub | Build APK", "GitHub | Critical androidTest (API 35)")]
        library_job = {"name": classic_ci.HOSTED_LIBRARY_CHECK, "conclusion": "skipped"}

        def reusable(proof_value, library_checks):
            proof.return_value = proof_value
            api.side_effect = [[pr], {"workflow_runs": [run]}, {"jobs": other_jobs + library_checks}]
            return classic_ci.reusable_pr_run(HEAD, TREE)

        unchanged = tree_proof | {"library_checks_required": False}
        changed = tree_proof | {"library_checks_required": True}
        github_only = classic_ci.ReusablePrRun(900, False)
        self.assertEqual(reusable(unchanged, [library_job]), github_only)
        self.assertIsNone(reusable(changed, [library_job]))
        self.assertIsNone(reusable(tree_proof, [library_job]))
        self.assertIsNone(reusable(tree_proof | {"library_checks_required": "false"}, [library_job]))
        self.assertIsNone(reusable(unchanged, []))
        self.assertIsNone(reusable(unchanged, [library_job | {"conclusion": "failure"}]))
        self.assertEqual(reusable(changed, [library_job | {"conclusion": "success"}]), github_only)
        other_jobs[2]["conclusion"] = "failure"
        self.assertIsNone(reusable(unchanged, [library_job]))

    @patch.object(classic_ci, "reusable_pr_run")
    @patch.object(classic_ci.subprocess, "check_output", return_value=TREE)
    @patch.object(classic_ci, "outputs")
    def test_deduplication_requires_google_lite_only_when_pr_did_not_check_it(self, output, git, pr_run):
        with patch.dict(classic_ci.os.environ, GITHUB_SHA=HEAD), \
                patch.object(classic_ci.sys, "argv", ["classic_ci.py", "deduplicate"]):
            pr_run.return_value = classic_ci.ReusablePrRun(900, False)
            classic_ci.main()
            output.assert_called_once_with(skip_ci="true", google_lite_required="true")
            output.reset_mock()

            pr_run.return_value = classic_ci.ReusablePrRun(900, True)
            classic_ci.main()
            output.assert_called_once_with(skip_ci="true", google_lite_required="false")


class ReleaseCacheTests(unittest.TestCase):
    @patch.object(classic_ci, "release_task_keys")
    @patch.object(classic_ci, "reusable_pr_run")
    @patch.object(classic_ci, "outputs")
    @patch.object(classic_ci, "running_refresh")
    @patch.object(classic_ci, "current_snapshot")
    @patch.object(classic_ci, "gh_api")
    def test_release_evaluates_independently_of_debug_and_checks_existing_tree(
            self, api, snapshot, active, output, pr_ci, release_keys):
        key = classic_ci.RELEASE_SNAPSHOT_PREFIX + TREE
        pr_ci.return_value = classic_ci.ReusablePrRun(700, False)
        release_keys.return_value = ["f" * 32]

        def evaluate(run, caches):
            api.side_effect = [{"object": {"sha": HEAD}}, run,
                               {"tree": {"sha": TREE}}, {"actions_caches": caches}]
            classic_ci.evaluate_release("900")

        with patch.dict(classic_ci.os.environ, RELEASE_CHECKOUT=HEAD):
            evaluate(ci_run(), [])
            output.assert_called_once_with(refresh="true", commit=HEAD, ci_run_id=900, key=key,
                                           task_keys='["' + "f" * 32 + '"]')
            pr_ci.assert_called_once_with(HEAD, TREE)
            release_keys.assert_called_once_with(700, TREE)
            output.reset_mock()
            pr_ci.reset_mock()
            evaluate(ci_run(), [{"key": key, "size_in_bytes": 1000}])
            evaluate(ci_run(conclusion="failure"), [])
            output.assert_not_called()
            pr_ci.assert_not_called()

        snapshot.assert_not_called()
        active.assert_not_called()

    @patch.object(classic_ci, "read_json_artifact")
    @patch.object(classic_ci, "gh_api")
    def test_release_manifest_requires_a_real_successful_linux_test_in_the_same_attempt(self, api, read):
        steps = [{"name": name, "conclusion": "success"} for name in (
            "Run critical instrumented tests (Linux)", "Upload Release task cache manifest")]
        job = {"name": "GitHub | Critical androidTest (API 35)", "conclusion": "success", "steps": steps}

        def read_keys():
            api.side_effect = [{"run_attempt": 2}, {"jobs": [job]}]
            return classic_ci.release_task_keys(700, TREE)

        read.return_value = {"tree": TREE, "task_keys": ["a" * 32]}
        self.assertEqual(read_keys(), ["a" * 32])
        read.assert_called_once_with(700, "hosted-release-task-keys-2", "release-task-keys.json",
                                     max_entry_size=16384)
        read.return_value = {"tree": BASE, "task_keys": ["a" * 32]}
        self.assertIsNone(read_keys())
        read.return_value = {"tree": TREE, "task_keys": ["../../unsafe"]}
        self.assertIsNone(read_keys())
        read.reset_mock()
        steps[0]["conclusion"] = "skipped"
        self.assertIsNone(read_keys())
        read.assert_not_called()


if __name__ == "__main__":
    unittest.main()
