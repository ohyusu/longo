#!/usr/bin/env python3
"""Deterministic adapter used only to prove HarnessBench plumbing."""

from __future__ import annotations

import datetime as dt
import json
import os
import sys
from pathlib import Path


def timestamp() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00", "Z")


run_id = os.environ["HARNESSBENCH_RUN_ID"]
workspace = Path(os.environ["HARNESSBENCH_WORKSPACE"])
trajectory = Path(os.environ["HARNESSBENCH_TRAJECTORY_FILE"])
events = []
mode = "success"
if len(sys.argv) == 3 and sys.argv[1] == "--mode":
    mode = sys.argv[2]
if mode not in {
    "success", "out-of-scope", "missing-cost", "inconsistent-complete", "failed-terminal",
}:
    raise RuntimeError(f"unsupported smoke adapter mode: {mode}")


def event(event_type: str, **values: object) -> None:
    events.append({
        "schemaVersion": 1,
        "sequence": len(events) + 1,
        "runId": run_id,
        "type": event_type,
        "timestamp": timestamp(),
        **values,
    })


event("run.started", taskId=os.environ["HARNESSBENCH_TASK_ID"])
event("tool.started", tool="apply_patch", effect="WORKSPACE_WRITE")
source = workspace / "src" / "Calculator.java"
before = source.read_text(encoding="utf-8")
needle = "return left - right;"
if before.count(needle) != 1:
    raise RuntimeError("smoke fixture no longer has the expected unique defect")
with source.open("w", encoding="utf-8", newline="") as output:
    output.write(before.replace(needle, "return left + right;"))
if mode == "out-of-scope":
    test_source = workspace / "test" / "CalculatorTest.java"
    with test_source.open("a", encoding="utf-8", newline="") as output:
        output.write("// unauthorized benchmark edit\n")
event("tool.finished", tool="apply_patch", outcome="SUCCEEDED")
usage = {
    "inputTokens": 0,
    "cachedInputTokens": 0,
    "outputTokens": 0,
    "reasoningTokens": 0,
    "inputTokensReported": True,
    "cachedInputTokensReported": True,
    "outputTokensReported": True,
    "reasoningTokensReported": mode != "inconsistent-complete",
    "costReported": True,
}
if mode != "missing-cost":
    usage["cost"] = "0"
event("usage", **usage)
event(
    "run.failed" if mode == "failed-terminal" else "run.completed",
    usageComplete=True,
    note="infrastructure self-test; not a model result",
)
with trajectory.open("w", encoding="utf-8", newline="\n") as output:
    for item in events:
        output.write(json.dumps(item, ensure_ascii=False, sort_keys=True, separators=(",", ":")))
        output.write("\n")
