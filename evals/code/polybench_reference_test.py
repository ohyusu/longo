from __future__ import annotations

import copy
import json
import tempfile
import unittest
from pathlib import Path

from polybench_evaluator import EvaluationError
from polybench_reference import REFERENCE_LOCK, load_reference_lock, reference_identity


class PolyBenchReferenceTest(unittest.TestCase):
    def test_checked_in_reference_lock_covers_all_frozen_tasks(self) -> None:
        value = load_reference_lock()

        self.assertEqual(30, len(value["tasks"]))
        apollo = reference_identity("apolloconfig__apollo-4207")
        self.assertEqual(5462, apollo["bytes"])
        self.assertEqual(
            "bb16f9cf0207a4d99f40c3d66c80e69758d7abf4a4c398f047332ebce1566853",
            apollo["sha256"],
        )

    def test_reference_lock_rejects_duplicate_task_identity(self) -> None:
        value = copy.deepcopy(load_reference_lock())
        value["tasks"][1]["taskId"] = value["tasks"][0]["taskId"]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "lock.json"
            path.write_text(json.dumps(value), encoding="utf-8")

            with self.assertRaisesRegex(EvaluationError, "task 1 is invalid"):
                load_reference_lock(path)

    def test_reference_lock_rejects_unreviewed_patch_digest(self) -> None:
        value = copy.deepcopy(load_reference_lock())
        value["tasks"][0]["sha256"] = "not-a-digest"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "lock.json"
            path.write_text(json.dumps(value), encoding="utf-8")

            with self.assertRaisesRegex(EvaluationError, "task 0 is invalid"):
                load_reference_lock(path)

    def test_reference_lock_is_not_a_gold_patch_payload(self) -> None:
        raw = REFERENCE_LOCK.read_text(encoding="utf-8")

        self.assertNotIn("diff --git", raw)
        self.assertNotIn("newText", raw)


if __name__ == "__main__":
    unittest.main()
