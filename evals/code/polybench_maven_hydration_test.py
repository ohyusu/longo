from __future__ import annotations

import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from polybench_evaluator import EvaluationError
from polybench_maven_hydration import (
    EVIDENCE_RESERVE_BYTES,
    require_host_storage,
    reserve_evidence_space,
    write_result_using_reserve,
)


class PolyBenchMavenHydrationTest(unittest.TestCase):
    def test_storage_admission_returns_observed_free_bytes(self) -> None:
        with patch(
            "polybench_maven_hydration.shutil.disk_usage",
            return_value=SimpleNamespace(free=2048),
        ):
            self.assertEqual(
                2048,
                require_host_storage(Path("/unused"), 1024, "insufficient storage"),
            )

    def test_storage_admission_fails_before_copy_when_margin_is_missing(self) -> None:
        with patch(
            "polybench_maven_hydration.shutil.disk_usage",
            return_value=SimpleNamespace(free=1023),
        ):
            with self.assertRaisesRegex(EvaluationError, "insufficient storage"):
                require_host_storage(Path("/unused"), 1024, "insufficient storage")

    def test_evidence_reuses_preallocated_reserve_and_renames_atomically(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reserve = root / ".hydration-evidence-reserve"
            target = root / "hydration.json"
            reserve_evidence_space(reserve)

            write_result_using_reserve(reserve, target, {"settled": False})

            self.assertFalse(reserve.exists())
            self.assertEqual('{\n  "settled": false\n}\n', target.read_text())
            self.assertLess(target.stat().st_size, EVIDENCE_RESERVE_BYTES)

    def test_evidence_refuses_to_allocate_beyond_reserved_bound(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reserve = root / ".hydration-evidence-reserve"
            target = root / "hydration.json"
            reserve_evidence_space(reserve)

            with self.assertRaisesRegex(EvaluationError, "reserved space"):
                write_result_using_reserve(
                    reserve,
                    target,
                    {"payload": "x" * EVIDENCE_RESERVE_BYTES},
                )

            self.assertFalse(target.exists())
            self.assertEqual(EVIDENCE_RESERVE_BYTES, reserve.stat().st_size)


if __name__ == "__main__":
    unittest.main()
