#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
python_bin=${PYTHON:-python3}
preparer=$project_root/evals/code/polybench_workspace.py
fake_source=$project_root/evals/code/polybench_evaluator_fake_runtime.py
verification_root=$(mktemp -d "${TMPDIR:-/tmp}/compileflow-polybench-workspace.XXXXXX")

cleanup() {
    case "$verification_root" in
        "${TMPDIR:-/tmp}"/compileflow-polybench-workspace.*) rm -rf "$verification_root" ;;
        *) echo "Refusing to remove unexpected verification path: $verification_root" >&2 ;;
    esac
}
trap cleanup EXIT HUP INT TERM

mkdir -p "$verification_root/materialized/verifier" "$verification_root/bin" "$verification_root/results"
cp "$fake_source" "$verification_root/bin/docker"
chmod 700 "$verification_root/bin/docker"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root/materialized" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
metadata = {
    "schemaVersion": 1,
    "corpusId": "longo-code-polybench-java-development-v1-synthetic-workspace-gate",
    "purpose": "development",
    "source": {
        "dataset": "AmazonScience/SWE-PolyBench_Verified",
        "url": "https://huggingface.co/datasets/AmazonScience/SWE-PolyBench_Verified/resolve/main/test.csv",
        "sha256": "0" * 64,
        "bytes": 1,
        "license": "MIT",
    },
    "evaluator": {
        "repository": "https://github.com/amazon-science/SWE-PolyBench",
        "revision": "9c836c5d7f3cb991934132b77d29e6941d912a07",
        "registryPrefix": "ghcr.io/timesler/swe-polybench.eval.x86_64.",
        "imageTag": "v1.1",
        "architecture": "linux/amd64",
    },
    "selection": {
        "taskCount": 1,
        "repositoryCount": 1,
        "categories": {"Bug Fix": 1},
        "selectedRecordsSha256": "3" * 64,
    },
    "contamination": {
        "origin": "synthetic-conformance-fixture",
        "trainingRisk": "none",
        "benchmarkEligible": False,
        "notes": "Workspace control-plane gate, not a benchmark task.",
    },
    "goldPatchIncluded": False,
}
task = {
    "id": "example__project-1",
    "repository": "example/project",
    "baseCommit": "1" * 40,
    "pullNumber": 1,
    "createdAt": "2026-08-09T00:00:00Z",
    "category": "Bug Fix",
    "testPatch": "diff --git a/Test.java b/Test.java\n--- a/Test.java\n+++ b/Test.java\n@@ -1 +1 @@\n-old\n+new\n",
    "dockerfile": "FROM scratch",
    "testCommand": "mvn test",
    "failToPass": ["example.TargetTest.fixesIssue"],
    "passToPass": ["example.TargetTest.keepsBehavior"],
    "image": "ghcr.io/timesler/swe-polybench.eval.x86_64.example__project-1@sha256:" + "2" * 64,
}
(root / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
(root / "verifier" / "example__project-1.json").write_text(json.dumps(task), encoding="utf-8")
PY

run_preparer() {
    mode=$1
    output=$2
    LONGO_FAKE_OCI_ROOT="$verification_root/fake-$mode" \
    LONGO_FAKE_OCI_MODE="$mode" \
    LONGO_FAKE_OCI_BASE_COMMIT="1111111111111111111111111111111111111111" \
    OPENAI_API_KEY="must-not-reach-workspace-control" \
    PYTHONDONTWRITEBYTECODE=1 \
    "$python_bin" "$preparer" \
        --materialized "$verification_root/materialized" \
        --task example__project-1 \
        --runtime "$verification_root/bin/docker" \
        --output "$output" \
        --engine-timeout 10
}

run_preparer dirty-image "$verification_root/results/pass" >"$verification_root/pass.stdout"
if run_preparer removal-failure "$verification_root/results/removal-failure" \
        >"$verification_root/removal.stdout" 2>"$verification_root/removal.stderr"; then
    echo "PolyBench workspace preparer accepted an unverified container removal" >&2
    exit 1
fi
if run_preparer base-mismatch "$verification_root/results/base-mismatch" \
        >"$verification_root/base.stdout" 2>"$verification_root/base.stderr"; then
    echo "PolyBench workspace preparer accepted the wrong base commit" >&2
    exit 1
fi
if run_preparer canonicalization-failure \
        "$verification_root/results/canonicalization-failure" \
        >"$verification_root/canonicalization.stdout" \
        2>"$verification_root/canonicalization.stderr"; then
    echo "PolyBench workspace preparer accepted a failed base canonicalization" >&2
    exit 1
fi
if run_preparer cache-symlink "$verification_root/results/cache-symlink" \
        >"$verification_root/cache-symlink.stdout" \
        2>"$verification_root/cache-symlink.stderr"; then
    echo "PolyBench workspace preparer accepted a Maven cache symbolic link" >&2
    exit 1
fi

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
passed = json.loads((root / "results/pass/preparation.json").read_text())
if not passed["prepared"] or not passed["settled"] or not passed["cleanupVerified"]:
    raise SystemExit("synthetic task workspace was not prepared and settled")
if passed["taskSuccessEvaluated"] or passed["modelResults"] != 0:
    raise SystemExit("workspace preparation was mislabeled as a model or task result")
envelope = passed["agentCommandEnvelope"]
if envelope["containerWorkspacePath"] != "/testbed" or envelope["network"] != "none":
    raise SystemExit("Agent command envelope did not preserve the official testbed identity")
if envelope["image"] != passed["image"] or envelope["platform"] != passed["platform"]:
    raise SystemExit("Agent command envelope drifted from the preparation image")
if passed["baseRevisionCheck"]["stdoutTail"].strip() != "1" * 40:
    raise SystemExit("frozen base commit was not evidenced")
if passed["cleanTreeCheck"]["stdoutTail"]:
    raise SystemExit("prepared base tree was not clean")
if passed["baseCanonicalization"]["exitCode"] != 0:
    raise SystemExit("image-build tracked drift was not reset to the frozen base")
if passed["workspace"]["files"] < 2 or len(passed["workspace"]["treeSha256"]) != 64:
    raise SystemExit("copied workspace tree was not independently bounded and hashed")
command_home = passed["commandHome"]
if command_home["files"] < 1 or len(command_home["treeSha256"]) != 64:
    raise SystemExit("task-image Maven repository was not exported and hashed")
if not (root / "results/pass/agent-artifacts/execution-home/.m2/repository").is_dir():
    raise SystemExit("prepared Product Host command home has no Maven repository")
settings = root / "results/pass/agent-artifacts/execution-home/.m2/settings.xml"
if not settings.is_file() or len(command_home["mavenSettingsSha256"]) != 64:
    raise SystemExit("prepared Product Host command home has no frozen Maven settings")
cache_policy = passed["mavenCachePolicy"]
if not cache_policy["applied"] or cache_policy["network"] != "none":
    raise SystemExit("workspace did not apply the frozen Maven cache policy")
if cache_policy["releaseUpdatePolicy"] != "never" or cache_policy["pluginReleaseUpdatePolicy"] != "never":
    raise SystemExit("prepared command HOME retained refreshable Maven metadata")
if cache_policy["checksumPolicy"] != "fail" or cache_policy["settingsSha256"] != command_home["mavenSettingsSha256"]:
    raise SystemExit("prepared Maven settings digest/checksum posture drifted")
if len(passed["runtime"]["engineVersion"]["sha256"]) != 64:
    raise SystemExit("OCI engine version identity was not bound into workspace evidence")
if not (root / "results/pass/workspace/.git").is_dir():
    raise SystemExit("workspace did not retain a real Git directory")

records = [
    json.loads(line)
    for line in (root / "fake-dirty-image/argv.jsonl").read_text().splitlines()
]
if any(record["providerSecretVisible"] for record in records):
    raise SystemExit("Provider secret reached workspace OCI control process")
create = next(record["argv"] for record in records if record["argv"] and record["argv"][0] == "create")
for required in (
    "--pull=never",
    "--network=none",
    "--cap-drop=ALL",
    "--security-opt=no-new-privileges",
    "linux/amd64",
):
    if required not in create:
        raise SystemExit(f"missing workspace preparation flag: {required}")
if "--read-only" in create or passed["preparationIsolation"]["rootFilesystemReadOnly"]:
    raise SystemExit("workspace preparer could not canonicalize a disposable image overlay")
if any(arg in {"-v", "--volume", "--mount"} for arg in create):
    raise SystemExit("workspace preparation unexpectedly used a host mount")
commands = [record["argv"] for record in records]
version_index = next(i for i, argv in enumerate(commands) if argv[:1] == ["version"])
create_index = next(i for i, argv in enumerate(commands) if argv[:1] == ["create"])
revision_index = next(i for i, argv in enumerate(commands) if "rev-parse" in argv)
reset_index = next(i for i, argv in enumerate(commands) if "reset" in argv)
status_index = next(i for i, argv in enumerate(commands) if "status" in argv)
preflight_indices = [
    i for i, argv in enumerate(commands) if argv[:1] == ["exec"] and "sh" in argv
]
copy_indices = [i for i, argv in enumerate(commands) if argv[:1] == ["cp"]]
remove_index = next(i for i, argv in enumerate(commands) if argv[:1] == ["rm"])
if len(preflight_indices) != 2 or len(copy_indices) != 2:
    raise SystemExit("workspace/cache preflight or copy surface drifted")
if not (
    version_index
    < create_index
    < revision_index
    < reset_index
    < status_index
    < preflight_indices[0]
    < preflight_indices[1]
    < copy_indices[0]
    < copy_indices[1]
    < remove_index
):
    raise SystemExit("workspace validation/copy/removal order drifted")
if commands[copy_indices[0]][1] != "a" * 64 + ":/testbed/.":
    raise SystemExit("workspace was not copied from the verified /testbed container")
if commands[copy_indices[1]][1] != "a" * 64 + ":/root/.m2/repository/.":
    raise SystemExit("Maven repository was not copied from the verified task image")

removal = json.loads((root / "results/removal-failure/preparation.json").read_text())
if removal["prepared"] or removal["settled"] or removal["cleanupVerified"]:
    raise SystemExit("unverified workspace container removal produced a settled workspace")
base = json.loads((root / "results/base-mismatch/preparation.json").read_text())
if base["prepared"] or base["settled"] or not base["cleanupVerified"]:
    raise SystemExit("base-commit mismatch was not rejected with verified cleanup")
if "does not match the frozen base commit" not in base["infrastructureFailure"]:
    raise SystemExit("base-commit mismatch was not attributable")
canonicalization = json.loads(
    (root / "results/canonicalization-failure/preparation.json").read_text()
)
if canonicalization["prepared"] or canonicalization["settled"]:
    raise SystemExit("failed base canonicalization produced a prepared workspace")
if "could not be reset" not in canonicalization["infrastructureFailure"]:
    raise SystemExit("base canonicalization failure was not attributable")
cache_symlink = json.loads(
    (root / "results/cache-symlink/preparation.json").read_text()
)
if cache_symlink["prepared"] or cache_symlink["settled"]:
    raise SystemExit("Maven cache symbolic link produced a prepared workspace")
if "symbolic links are not allowed" not in cache_symlink["infrastructureFailure"]:
    raise SystemExit("Maven cache symbolic-link rejection was not attributable")
PY

if run_preparer pass "$verification_root/results/pass" \
        >"$verification_root/overwrite.stdout" 2>"$verification_root/overwrite.stderr"; then
    echo "PolyBench workspace preparer overwrote existing evidence" >&2
    exit 1
fi
if ! grep -F -q 'output already exists; refusing overwrite' "$verification_root/overwrite.stderr"; then
    echo "PolyBench workspace overwrite rejection was not attributable" >&2
    exit 1
fi

printf 'PolyBench Agent workspace verified: digest_pinned=yes base_commit=yes image_drift_canonicalized=yes clean_tree=yes bounded_copy=yes maven_cache_exported=yes frozen_maven_cache_policy=yes cache_symlinks_rejected=yes container_path=/testbed network=none host_mounts=0 provider_secrets=0 removal_proof_required=yes task_success_evaluated=no model_results=0\n'
