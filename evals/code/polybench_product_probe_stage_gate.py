#!/usr/bin/env python3
"""Exercise immutable Product Host probe staging without any OCI engine or VM."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path


TOOL = Path(__file__).with_name("polybench_product_probe_stage.py")
RUNNER = Path(__file__).parents[2] / "scripts" / "run-harnessbench-real-product-probe.sh"


def run(*arguments: str, expected: int = 0) -> subprocess.CompletedProcess[str]:
    environment = dict(os.environ)
    environment["PYTHONDONTWRITEBYTECODE"] = "1"
    completed = subprocess.run(
        [sys.executable, str(TOOL), *arguments],
        check=False,
        capture_output=True,
        text=True,
        env=environment,
    )
    if completed.returncode != expected:
        raise AssertionError(
            f"unexpected exit {completed.returncode}, expected {expected}: "
            f"stdout={completed.stdout!r} stderr={completed.stderr!r}"
        )
    return completed


def run_runner(
    arguments: list[str], environment: dict[str, str]
) -> subprocess.CompletedProcess[str]:
    completed = subprocess.run(
        [str(RUNNER), *arguments],
        check=False,
        capture_output=True,
        text=True,
        env=environment,
    )
    if completed.returncode != 0:
        raise AssertionError(
            f"runner failed: stdout={completed.stdout!r} stderr={completed.stderr!r}"
        )
    return completed


def fixture(root: Path, name: str) -> tuple[Path, Path]:
    source = root / name
    workspace = source / "workspace"
    artifacts = source / "artifacts"
    (workspace / ".git").mkdir(parents=True)
    (workspace / "src").mkdir()
    (workspace / ".git" / "HEAD").write_text("ref: refs/heads/main\n", encoding="utf-8")
    executable = workspace / "mvnw"
    executable.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    executable.chmod(0o755)
    target = workspace / "src" / "Target.java"
    target.write_text("final class Target {}\n", encoding="utf-8")
    (workspace / "Target.java").symlink_to("src/Target.java")
    settings = artifacts / "execution-home" / ".m2" / "settings.xml"
    settings.parent.mkdir(parents=True)
    settings.write_text("<settings/>\n", encoding="utf-8")
    return workspace, artifacts


def raw_result(path: Path) -> None:
    value = {
        "schemaVersion": 1,
        "probe": "compileflow-real-oci-product-v2",
        "runtimeTermination": "COMPLETED",
        "productStatus": "ANSWERED",
        "productReasonCode": "code.answered",
        "providerCredentialForwarded": False,
        "workspaceChangesPresent": False,
        "gitTrackedProductChangesPresent": False,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    path.write_text(json.dumps(value), encoding="utf-8")


def stage(root: Path, name: str) -> tuple[Path, Path, Path, Path]:
    workspace, artifacts = fixture(root, name)
    case = root / f"{name}-run"
    case.mkdir()
    destination = case / "staged"
    manifest = case / "stage.json"
    output = case / "final.json"
    run(
        "stage",
        "--workspace",
        str(workspace),
        "--artifacts",
        str(artifacts),
        "--destination",
        str(destination),
        "--manifest",
        str(manifest),
        "--final-output",
        str(output),
    )
    return workspace, artifacts, destination, manifest


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="longo-product-stage-gate.") as temporary:
        root = Path(temporary).resolve()

        workspace, artifacts, disposable, manifest = stage(root, "positive")
        (disposable / "workspace" / ".git" / "index").write_bytes(b"probe-mutated-copy")
        retained = disposable / "artifacts" / "execution-home" / "retained.json"
        retained.write_text("{}\n", encoding="utf-8")
        raw = root / "positive-run" / "raw.json"
        output = root / "positive-run" / "final.json"
        raw_result(raw)
        run(
            "finalize",
            "--manifest",
            str(manifest),
            "--raw",
            str(raw),
            "--output",
            str(output),
        )
        final = json.loads(output.read_text(encoding="utf-8"))
        isolation = final["probeIsolation"]
        if not isolation["sourceWorkspaceUnchanged"] or not isolation["sourceArtifactsUnchanged"]:
            raise AssertionError("positive probe did not prove immutable sources")
        if not isolation["disposableWorkspace"]["mutatedDuringProbe"]:
            raise AssertionError("disposable workspace mutation was not reported")
        if not isolation["disposableArtifacts"]["mutatedDuringProbe"]:
            raise AssertionError("disposable artifact mutation was not reported")
        if isolation["runnerCreatesOrManagesVm"] or isolation["evidenceAdmissionRequiresVm"]:
            raise AssertionError("staging gate invented a VM dependency")
        if final["taskSuccessEvaluated"] or final["modelResults"] != 0:
            raise AssertionError("staging gate invented task or model evidence")
        if not (workspace / "Target.java").is_symlink() or not artifacts.is_dir():
            raise AssertionError("source fixture was changed")

        runner_workspace, runner_artifacts = fixture(root, "runner")
        runner_case = root / "runner-run"
        runner_case.mkdir()
        fake_runtime = runner_case / "podman"
        fake_runtime.write_text("#!/bin/sh\nexit 99\n", encoding="utf-8")
        fake_runtime.chmod(0o700)
        fake_maven = runner_case / "fake-maven"
        fake_maven.write_text(
            f"""#!{sys.executable}
import json
import os
import sys
from pathlib import Path

properties = {{}}
for argument in sys.argv[1:]:
    if argument.startswith("-Dlongo.real.product."):
        name, value = argument[2:].split("=", 1)
        properties[name] = value
workspace = Path(properties["longo.real.product.workspace"])
artifacts = Path(properties["longo.real.product.artifacts"])
if workspace.resolve() == Path(os.environ["LONGO_GATE_SOURCE_WORKSPACE"]).resolve():
    raise SystemExit("runner passed the source workspace to Maven")
if artifacts.resolve() == Path(os.environ["LONGO_GATE_SOURCE_ARTIFACTS"]).resolve():
    raise SystemExit("runner passed the source artifacts to Maven")
(workspace / ".git" / "index").write_bytes(b"fake-product-copy-mutation")
(artifacts / "execution-home" / "retained.json").write_text("{{}}\\n", encoding="utf-8")
result = {{
    "schemaVersion": 1,
    "probe": "compileflow-real-oci-product-v2",
    "runtimeTermination": "COMPLETED",
    "productStatus": "ANSWERED",
    "productReasonCode": "code.answered",
    "providerCredentialForwarded": False,
    "workspaceChangesPresent": False,
    "gitTrackedProductChangesPresent": False,
    "taskSuccessEvaluated": False,
    "modelResults": 0,
}}
Path(properties["longo.real.product.output"]).write_text(
    json.dumps(result), encoding="utf-8"
)
""",
            encoding="utf-8",
        )
        fake_maven.chmod(0o700)
        runner_output = runner_case / "final.json"
        runner_environment = dict(os.environ)
        runner_environment.update(
            {
                "MAVEN": str(fake_maven),
                "PYTHON": sys.executable,
                "PYTHONDONTWRITEBYTECODE": "1",
                "LONGO_GATE_SOURCE_WORKSPACE": str(runner_workspace),
                "LONGO_GATE_SOURCE_ARTIFACTS": str(runner_artifacts),
            }
        )
        run_runner(
            [
                "--runtime",
                str(fake_runtime),
                "--image",
                "ghcr.io/timesler/swe-polybench.eval.x86_64.example__project-1@sha256:"
                + "2" * 64,
                "--platform",
                "linux/amd64",
                "--workspace",
                str(runner_workspace),
                "--artifacts",
                str(runner_artifacts),
                "--base-commit",
                "1" * 40,
                "--maven-settings-sha256",
                "9" * 64,
                "--output",
                str(runner_output),
            ],
            runner_environment,
        )
        runner_result = json.loads(runner_output.read_text(encoding="utf-8"))
        runner_isolation = runner_result["probeIsolation"]
        if not runner_isolation["sourceWorkspaceUnchanged"]:
            raise AssertionError("runner did not preserve its source workspace")
        if not runner_isolation["sourceArtifactsUnchanged"]:
            raise AssertionError("runner did not preserve its source artifacts")
        if Path(runner_isolation["disposableWorkspace"]["path"]).exists():
            raise AssertionError("runner retained its disposable workspace")
        if Path(runner_isolation["disposableArtifacts"]["path"]).exists():
            raise AssertionError("runner retained its disposable artifacts")

        run(
            "finalize",
            "--manifest",
            str(manifest),
            "--raw",
            str(raw),
            "--output",
            str(output),
            expected=2,
        )

        changed_workspace, _, _, changed_manifest = stage(root, "workspace-tamper")
        (changed_workspace / "src" / "Target.java").write_text(
            "final class Changed {}\n", encoding="utf-8"
        )
        rejected = run(
            "verify-sources", "--manifest", str(changed_manifest), expected=2
        )
        if "source workspace changed" not in rejected.stderr:
            raise AssertionError("workspace tamper rejection was not attributable")

        _, changed_artifacts, _, changed_artifacts_manifest = stage(root, "artifact-tamper")
        (changed_artifacts / "execution-home" / "late.json").write_text(
            "{}\n", encoding="utf-8"
        )
        rejected = run(
            "verify-sources", "--manifest", str(changed_artifacts_manifest), expected=2
        )
        if "source artifacts changed" not in rejected.stderr:
            raise AssertionError("artifact tamper rejection was not attributable")

        unsafe_workspace, unsafe_artifacts = fixture(root, "unsafe-link")
        (unsafe_workspace / "escape").symlink_to("../../")
        unsafe_run = root / "unsafe-link-run"
        unsafe_run.mkdir()
        rejected = run(
            "stage",
            "--workspace",
            str(unsafe_workspace),
            "--artifacts",
            str(unsafe_artifacts),
            "--destination",
            str(unsafe_run / "staged"),
            "--manifest",
            str(unsafe_run / "stage.json"),
            "--final-output",
            str(unsafe_run / "final.json"),
            expected=2,
        )
        if "symbolic link escapes" not in rejected.stderr:
            raise AssertionError("escaping symlink rejection was not attributable")

        output_workspace, output_artifacts = fixture(root, "unsafe-output")
        output_run = root / "unsafe-output-run"
        output_run.mkdir()
        rejected = run(
            "stage",
            "--workspace",
            str(output_workspace),
            "--artifacts",
            str(output_artifacts),
            "--destination",
            str(output_run / "staged"),
            "--manifest",
            str(output_run / "stage.json"),
            "--final-output",
            str(output_workspace / "evidence.json"),
            expected=2,
        )
        if "--final-output must remain outside" not in rejected.stderr:
            raise AssertionError("source-contained output rejection was not attributable")

        print(
            json.dumps(
                {
                    "schemaVersion": 1,
                    "gate": "longo-product-probe-stage-gate-v1",
                    "immutableSources": True,
                    "disposableMutationObserved": True,
                    "sourceWorkspaceTamperRejected": True,
                    "sourceArtifactTamperRejected": True,
                    "escapingSymlinkRejected": True,
                    "sourceContainedOutputRejected": True,
                    "overwriteRejected": True,
                    "runnerOrchestrationWithoutVm": True,
                    "disposableTreesRemoved": True,
                    "ociEngineInvoked": False,
                    "vmRequired": False,
                    "taskSuccessEvaluated": False,
                    "modelResults": 0,
                },
                sort_keys=True,
            )
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
