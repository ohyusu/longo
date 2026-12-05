"""Synthetic evaluation inputs used only by offline contract tests.

The invented task IDs, model attempts and digests below describe no executed
benchmark. Historical experiment reports are not test fixtures or release proof.
"""
from __future__ import annotations

import hashlib
import json
from pathlib import Path


def write_temporal_evidence(directory: Path) -> list[Path]:
    """Write two artificial cohorts and three excluded exploration attempts."""
    paths: list[Path] = []
    for ordinal, runs in enumerate((2, 7), 1):
        task_id = f"synthetic-temporal-{ordinal}"
        attempts = [
            {
                "model": "deepseek-v4-flash" if index % 2 == 0 else "deepseek-v4-pro",
                "verifiedTaskSuccess": ordinal == 1 and index == 0,
                "trajectorySha256": hashlib.sha256(
                    f"synthetic-cohort:{ordinal}:{index}".encode("ascii")
                ).hexdigest(),
            }
            for index in range(runs)
        ]
        evidence = {
            "schemaVersion": 1,
            "kind": "compileflow.deepseek-temporal-held-out-dogfood-audit",
            "fixture": "synthetic input; no model calls or benchmark results",
            "purpose": "held-out",
            "task": {
                "id": task_id,
                "contamination": {"origin": "upstream-public-temporal"},
            },
            "execution": {
                "realModelRuns": runs,
                "verifiedTaskSuccesses": 1 if ordinal == 1 else 0,
                "sourceEvidenceRetention": "local-ephemeral",
            },
            "attempts": attempts,
        }
        if ordinal == 2:
            evidence["deliveryBudgetAblation"] = {
                "comparisonPublished": False,
                **{
                    arm: {
                        "trajectorySha256": hashlib.sha256(
                            f"synthetic-exploration:{arm}".encode("ascii")
                        ).hexdigest(),
                        "verifiedTaskSuccess": False,
                        "stoppedByOperator": arm == "candidate",
                    }
                    for arm in ("baseline", "candidate", "screenedCandidate")
                },
            }
        path = directory / f"{task_id}.json"
        path.write_text(json.dumps(evidence) + "\n", encoding="utf-8")
        paths.append(path)
    return paths
