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
        self.assertEqual(classic_ci.reusable_pr_run(HEAD, TREE), 900)

        api.side_effect = [[pr], {"workflow_runs": [run]}]
        self.assertIsNone(classic_ci.reusable_pr_run(HEAD, BASE))

        legacy_jobs = {"jobs": [{"name": name, "conclusion": "success"} for name in (
            "Hosted unit tests, ktlint & Android lint", "Critical androidTest (API 35)", "Build apk")]}
        api.side_effect = [[pr], {"workflow_runs": [run]}, legacy_jobs]
        self.assertEqual(classic_ci.reusable_pr_run(HEAD, TREE), 900)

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


if __name__ == "__main__":
    unittest.main()
