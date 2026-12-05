#!/usr/bin/env python3
"""Synthetic model-free adapter for the PolyBench product-trial conformance gate."""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import subprocess
from pathlib import Path


def now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00", "Z")


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument(
        "--mode",
        choices=("pass", "hidden-test", "git-metadata", "no-change", "adapter-failure"),
        default="pass",
    )
    return result


def main() -> int:
    arguments = parser().parse_args()
    if os.environ.get("LONGO_COMMAND_CONTAINER_WORKSPACE_PATH") != "/testbed":
        raise SystemExit("trial did not configure the Product Host /testbed command envelope")
    runtime = Path(os.environ["LONGO_COMMAND_CONTAINER_RUNTIME"])
    if not runtime.is_absolute() or runtime.name not in {"docker", "podman"}:
        raise SystemExit("trial did not preserve the reviewed Docker/Podman client path")
    if "OPENAI_API_KEY" in os.environ:
        raise SystemExit("undeclared Provider credential reached the synthetic adapter")
    artifacts = Path(os.environ["LONGO_ARTIFACT_DIRECTORY"])
    if (
        not artifacts.is_absolute()
        or not (artifacts / "execution-home" / ".m2" / "repository").is_dir()
    ):
        raise SystemExit("trial did not provide the prepared task-image Maven repository")
    cpus = os.environ["LONGO_COMMAND_CONTAINER_CPUS"]
    memory = os.environ["LONGO_COMMAND_CONTAINER_MEMORY"]
    pids = int(os.environ["LONGO_COMMAND_CONTAINER_PIDS"])
    flags = [f"--pids-limit={pids}", f"--memory={memory}", f"--cpus={cpus}"]
    fake_runtime = Path(__file__).with_name("polybench_evaluator_fake_runtime.py")
    if runtime.read_bytes() != fake_runtime.read_bytes():
        raise SystemExit("the synthetic adapter requires its fixture OCI runtime")
    control = artifacts / "execution-control"
    control.mkdir(exist_ok=True)
    engine_env = {**os.environ, "LONGO_FAKE_OCI_ROOT": str(control / "fixture-oci")}
    created = subprocess.run(
        [runtime, "create", "--pull=never", "--network=none", *flags,
         os.environ["LONGO_COMMAND_CONTAINER_IMAGE"], "true"],
        env=engine_env, capture_output=True, text=True, check=True, timeout=5,
    )
    container_id = created.stdout.strip()
    if re.fullmatch(r"[0-9a-f]{64}", container_id) is None:
        raise SystemExit("fixture OCI create returned an invalid container id")
    subprocess.run([runtime, "rm", "-f", container_id], env=engine_env, check=True, timeout=5)
    (control / "oci-resource-profile.json").write_text(json.dumps({
        "schemaVersion": 1, "containerId": container_id,
        "resources": {"cpus": cpus, "memory": memory, "pids": pids},
        "ociArguments": flags,
    }), encoding="utf-8")
    product_state = Path(os.environ["LONGO_SESSION_DIRECTORY"]).parent
    if (
        not product_state.is_absolute()
        or product_state.parent != Path(os.environ["HARNESSBENCH_TRAJECTORY_FILE"]).parent
        or Path(os.environ["LONGO_PRODUCT_STATE_FILE"])
        != product_state / "ui.json"
    ):
        raise SystemExit("trial did not isolate Product session and preference state")
    run_id = os.environ["HARNESSBENCH_RUN_ID"]
    workspace = Path(os.environ["HARNESSBENCH_WORKSPACE"])
    trajectory = Path(os.environ["HARNESSBENCH_TRAJECTORY_FILE"])
    if arguments.mode == "git-metadata":
        with (workspace / ".git" / "config").open("a", encoding="utf-8") as stream:
            stream.write("\n[core]\n\tworktree = ../../outside\n")
    elif arguments.mode != "no-change":
        source = workspace / ("Test.java" if arguments.mode == "hidden-test" else "Main.java")
        source.write_text(
            "final class Synthetic { static int value() { return 2; } }\n",
            encoding="utf-8",
        )
    events = [
        {"type": "run.started"},
        {"type": "model.request"},
        {
            "type": "model.response",
            "inputTokens": 0,
            "outputTokens": 0,
            "inputTokensReported": False,
            "outputTokensReported": False,
        },
        {"type": "tool.started", "tool": "apply_patch"},
        {"type": "tool.finished", "tool": "apply_patch", "outcome": "SUCCEEDED"},
        {
            "type": "usage",
            "inputTokens": 0,
            "cachedInputTokens": 0,
            "outputTokens": 0,
            "reasoningTokens": 0,
            "cost": "0",
            "inputTokensReported": False,
            "cachedInputTokensReported": False,
            "outputTokensReported": False,
            "reasoningTokensReported": False,
            "costReported": False,
        },
        {"type": "run.completed", "usageComplete": False},
    ]
    with trajectory.open("x", encoding="utf-8") as stream:
        for sequence, event in enumerate(events, start=1):
            stream.write(json.dumps({
                "schemaVersion": 1,
                "sequence": sequence,
                "runId": run_id,
                "timestamp": now(),
                **event,
            }, sort_keys=True) + "\n")
    return 7 if arguments.mode == "adapter-failure" else 0


if __name__ == "__main__":
    raise SystemExit(main())
