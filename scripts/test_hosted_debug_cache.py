import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import hosted_debug_cache as cache


HOT = "a" * 32
RECENT = "b" * 32
COLD = "c" * 32
NEW_KEY = "Linux-X64-gradle-classic-v2-" + "d" * 40 + "-r123-1"
OLD_KEY = "Linux-X64-gradle-classic-v2-" + "e" * 40


def entry(id_, key, size, ref=cache.CLASSIC_REF):
    return {"id": id_, "key": key, "size_in_bytes": size, "ref": ref}


class CompactionTests(unittest.TestCase):
    def test_keeps_every_hot_key_and_newest_history_within_budget(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for key, size in ((HOT, 11), (RECENT, 4), (COLD, 5)):
                (root / key).write_bytes(b"x" * size)
            (root / cache.HISTORY_NAME).write_text(json.dumps({RECENT: 2, COLD: 1}), encoding="ascii")
            (root / "gc.properties").touch()

            self.assertTrue(cache.compact_task_cache(root, {HOT}, 7))
            self.assertEqual(cache.task_keys(root), {HOT, RECENT})
            self.assertTrue((root / "gc.properties").exists())
            self.assertEqual(set(json.loads((root / cache.HISTORY_NAME).read_text())), {HOT, RECENT})

    def test_missing_warm_entry_keeps_existing_outputs(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / COLD).touch()
            self.assertFalse(cache.compact_task_cache(root, {HOT}, 0))
            self.assertFalse(cache.compact_task_cache(root, set(), 0))
            self.assertEqual(cache.task_keys(root), {COLD})

    def test_force_retains_observed_loads_and_stores_only(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            log = root / "warm.log"
            log.write_text(f"Loaded cache entry for task ':lib:compileDebugKotlin' with cache key {HOT}\n"
                           f"Stored cache entry for transform classes with cache key {RECENT}\n"
                           f"Build cache key for task ':cold' is {COLD}\n")
            for key in (HOT, RECENT, COLD):
                (root / key).touch()
            self.assertTrue(cache.compact_task_cache(root, cache.observed_keys(log), 0))
            self.assertEqual(cache.task_keys(root), {HOT, RECENT})


class PublicationTests(unittest.TestCase):
    @patch.object(cache, "outputs")
    @patch.object(cache, "compressed_size")
    @patch.object(cache, "compact_task_cache", return_value=True)
    @patch.object(cache, "observed_keys", return_value={HOT})
    @patch.object(cache, "cache_entries")
    def test_checks_both_limits_and_force_does_not_override_them(self, entries, observed, compact, size, output):
        entries.return_value = [entry(1, OLD_KEY, 4_200_000_000)]
        size.return_value = 6_000_000_000
        cache.prepare(NEW_KEY, "force", Path("cache"), Path("warm.log"), ["cache"])
        compact.assert_called_once_with(Path("cache"), {HOT}, 0)
        output.assert_not_called()

        entries.return_value = []
        size.return_value = cache.SNAPSHOT_LIMIT + 1
        cache.prepare(NEW_KEY, "ordinary", Path("cache"), Path("warm.log"), ["cache"])
        output.assert_not_called()
        size.return_value = cache.SNAPSHOT_LIMIT
        cache.prepare(NEW_KEY, "ordinary", Path("cache"), Path("warm.log"), ["cache"])
        output.assert_called_once_with(publish="true")

    @patch.object(cache, "outputs")
    @patch.object(cache, "delete_cache")
    @patch.object(cache, "cache_entries")
    def test_retires_only_classic_debug_snapshots_after_verified_publish(self, entries, delete, output):
        old = entry(1, OLD_KEY, 4_200_000_000)
        release = entry(3, "Linux-X64-gradle-classic-release-v1-" + HOT, 100_000_000)
        pr_cache = entry(4, OLD_KEY, 200, "refs/pull/1460/merge")
        unrelated = entry(5, "unrelated", 100)
        entries.return_value = [old, entry(2, NEW_KEY, cache.SNAPSHOT_LIMIT), release, pr_cache, unrelated]
        cache.promote(NEW_KEY)
        delete.assert_called_once_with(old)
        output.assert_called_once_with(replaced="true")

    @patch.object(cache, "outputs")
    @patch.object(cache, "delete_cache")
    @patch.object(cache, "cache_entries")
    def test_oversize_upload_preserves_previous_snapshot_and_skips_release(self, entries, delete, output):
        rejected = entry(2, NEW_KEY, cache.SNAPSHOT_LIMIT + 1)
        entries.return_value = [entry(1, OLD_KEY, 4_200_000_000), rejected]
        cache.promote(NEW_KEY)
        delete.assert_called_once_with(rejected)
        output.assert_not_called()

    @patch.object(cache.time, "sleep")
    @patch.object(cache, "outputs")
    @patch.object(cache, "delete_cache")
    @patch.object(cache, "cache_entries")
    def test_missing_or_empty_upload_never_retires_previous_snapshot(self, entries, delete, output, sleep):
        entries.return_value = [entry(1, OLD_KEY, 4_200_000_000), entry(2, NEW_KEY, 0)]
        with self.assertRaises(RuntimeError):
            cache.promote(NEW_KEY)
        delete.assert_not_called()
        output.assert_not_called()


if __name__ == "__main__":
    unittest.main()
