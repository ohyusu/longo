#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
python_bin=${PYTHON:-python3}
trial=$project_root/evals/code/polybench_trial.py
adapter=$project_root/evals/code/polybench_trial_fake_adapter.py
fake_source=$project_root/evals/code/polybench_evaluator_fake_runtime.py
verification_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-polybench-trial.XXXXXX")

cleanup() {
    case "$verification_root" in
        "${TMPDIR:-/tmp}"/longo-polybench-trial.*) rm -rf "$verification_root" ;;
        *) echo "Refusing to remove unexpected verification path: $verification_root" >&2 ;;
    esac
}
trap cleanup EXIT HUP INT TERM

mkdir -p \
    "$verification_root/bin" \
    "$verification_root/git-home" \
    "$verification_root/materialized/prompts" \
    "$verification_root/materialized/verifier" \
    "$verification_root/results" \
    "$verification_root/template"
cp "$fake_source" "$verification_root/bin/docker"
cp "$fake_source" "$verification_root/bin/podman-remote"
ln -s podman-remote "$verification_root/bin/podman"
chmod 700 "$verification_root/bin/docker" "$verification_root/bin/podman-remote"

git_bin=$(command -v git)
python_executable=$(
    "$python_bin" -c 'import pathlib, sys; print(pathlib.Path(sys.executable).resolve())'
)
export HOME=$verification_root/git-home
export GIT_CONFIG_NOSYSTEM=1
export GIT_TERMINAL_PROMPT=0

"$git_bin" -C "$verification_root/template" init -q --initial-branch=main
"$python_bin" - "$verification_root/template" <<'PY'
import sys
from pathlib import Path

root = Path(sys.argv[1])
(root / "Main.java").write_text(
    "final class Main { static int value() { return 1; } }\n", encoding="utf-8"
)
(root / "Test.java").write_text(
    "final class Test { static int expected() { return 1; } }\n", encoding="utf-8"
)
PY
"$git_bin" -C "$verification_root/template" add -- Main.java Test.java
GIT_AUTHOR_DATE=2026-08-09T00:00:00Z \
GIT_COMMITTER_DATE=2026-08-09T00:00:00Z \
    "$git_bin" -c user.name=Longo -c user.email=longo@example.invalid \
    -c commit.gpgsign=false -C "$verification_root/template" \
    commit -q -m 'Synthetic PolyBench base'
base_commit=$("$git_bin" -C "$verification_root/template" rev-parse --verify HEAD)
adapter_revision=$("$python_bin" - "$adapter" <<'PY'
import hashlib
import sys
from pathlib import Path

print(hashlib.sha256(Path(sys.argv[1]).read_bytes()).hexdigest())
PY
)

"$python_bin" - "$verification_root/materialized" "$base_commit" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
base_commit = sys.argv[2]
metadata = {
    "schemaVersion": 1,
    "corpusId": "longo-code-polybench-java-development-v1-synthetic-trial-gate",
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
        "notes": "Product-trial control-plane gate, not a benchmark task.",
    },
    "goldPatchIncluded": False,
}
task = {
    "id": "example__project-1",
    "repository": "example/project",
    "baseCommit": base_commit,
    "pullNumber": 1,
    "createdAt": "2026-08-09T00:00:00Z",
    "category": "Bug Fix",
    "testPatch": (
        "diff --git a/Test.java b/Test.java\n"
        "--- a/Test.java\n"
        "+++ b/Test.java\n"
        "@@ -1 +1 @@\n"
        "-final class Test { static int expected() { return 1; } }\n"
        "+final class Test { static int expected() { return 2; } }\n"
    ),
    "dockerfile": "FROM scratch",
    "testCommand": "mvn test",
    "failToPass": ["example.TargetTest.fixesIssue"],
    "passToPass": ["example.TargetTest.keepsBehavior"],
    "image": (
        "ghcr.io/timesler/swe-polybench.eval.x86_64.example__project-1@sha256:"
        + "2" * 64
    ),
}
(root / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
(root / "verifier" / "example__project-1.json").write_text(
    json.dumps(task), encoding="utf-8"
)
(root / "prompts" / "example__project-1.md").write_text(
    "Change Main.value() from 1 to 2 without editing tests.\n", encoding="utf-8"
)
PY

adapter_argv() {
    mode=$1
    "$python_bin" - "$python_executable" "$adapter" "$mode" <<'PY'
import json
import sys

print(json.dumps([sys.argv[1], sys.argv[2], "--mode", sys.argv[3]]))
PY
}

run_trial() {
    label=$1
    mode=$2
    output=$3
    declaration=${4:-no}
    runtime_path=${5:-$verification_root/bin/docker}
    model_argument=
    if [ "$declaration" = yes ]; then
        model_argument=--model-executed
    fi
    LONGO_FAKE_OCI_ROOT="$verification_root/fake-$label" \
    LONGO_FAKE_OCI_MODE=pass \
    LONGO_FAKE_OCI_BASE_COMMIT="$base_commit" \
    LONGO_FAKE_OCI_WORKSPACE_SOURCE="$verification_root/template" \
    OPENAI_API_KEY=must-not-reach-trial-control-or-adapter \
    PYTHONDONTWRITEBYTECODE=1 \
    "$python_bin" "$trial" \
        --materialized "$verification_root/materialized" \
        --task example__project-1 \
        --runtime "$runtime_path" \
        --output "$output" \
        --adapter-argv "$(adapter_argv "$mode")" \
        --harness longo-product-host \
        --harness-revision "$adapter_revision" \
        --variant synthetic-control \
        --model synthetic/no-model \
        --provider-fingerprint 4444444444444444444444444444444444444444444444444444444444444444 \
        --wall-clock-seconds 10 \
        --test-timeout-seconds 10 \
        --engine-timeout 10 \
        --cpus 1 \
        --memory 512m \
        --pids 64 \
        $model_argument
}

if ! run_trial pass pass "$verification_root/results/pass" >"$verification_root/pass.stdout"; then
    cat "$verification_root/pass.stdout" >&2
    exit 2
fi
run_trial declared-without-usage pass "$verification_root/results/declared-without-usage" yes \
    >"$verification_root/declared-without-usage.stdout"
run_trial podman-symlink pass "$verification_root/results/podman-symlink" no \
    "$verification_root/bin/podman" >"$verification_root/podman-symlink.stdout"
run_trial hidden-test hidden-test "$verification_root/results/hidden-test" \
    >"$verification_root/hidden.stdout"
run_trial git-metadata git-metadata "$verification_root/results/git-metadata" \
    >"$verification_root/git-metadata.stdout"
run_trial no-change no-change "$verification_root/results/no-change" \
    >"$verification_root/no-change.stdout"
run_trial adapter-failure adapter-failure "$verification_root/results/adapter-failure" \
    >"$verification_root/adapter-failure.stdout"

"$python_bin" - "$verification_root" "$project_root" "$base_commit" <<'PY'
import hashlib
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
sys.path.insert(0, str(Path(sys.argv[2]) / "evals" / "code"))
from harnessbench import canonical_json

base_commit = sys.argv[3]
passed = json.loads((root / "results/pass/trial.json").read_text(encoding="utf-8"))
if not passed["settled"] or passed["infrastructureFailure"]:
    raise SystemExit("synthetic product trial did not settle")
if not passed["behaviorResolved"] or passed["verification"]["resolved"] is not True:
    raise SystemExit("independent task verifier did not accept the extracted candidate")
if passed["verifiedTaskSuccess"] or passed["modelResults"] != 0:
    raise SystemExit("model-free conformance was mislabeled as a model result")
model = passed["model"]
if model["executionClaimed"] or model["evidenceAccepted"] or model["cryptographicallyVerified"]:
    raise SystemExit("synthetic model.response event was mistaken for real model evidence")
if model["requestEvents"] != 1 or model["responseEvents"] != 1:
    raise SystemExit("the gate did not exercise the explicit model-evidence boundary")
if model["usageEvidenceAccepted"]:
    raise SystemExit("unreported zero usage was accepted as model execution evidence")
if passed["candidate"]["paths"] != ["Main.java"]:
    raise SystemExit("candidate extraction did not preserve the exact changed path")
if not passed["candidate"]["pathPolicyPassed"] or passed["candidate"]["hiddenTestOverlap"]:
    raise SystemExit("valid candidate was rejected by the hidden-test path boundary")
if passed["candidate"]["gitMetadata"]["unchanged"] is not True:
    raise SystemExit("valid candidate did not retain frozen Git metadata")
if passed["candidate"]["gitMetadata"]["beforeSha256"] != passed["candidate"]["gitMetadata"]["afterSha256"]:
    raise SystemExit("valid candidate Git metadata digest drifted")
if passed["candidate"]["bytes"] <= 0 or len(passed["candidate"]["sha256"]) != 64:
    raise SystemExit("candidate patch was not bounded and hashed")
if passed["candidate"]["baseCommit"] != base_commit:
    raise SystemExit("candidate patch was not bound to the frozen base commit")
if passed["comparisonFingerprint"] != hashlib.sha256(
    canonical_json(passed["comparisonInput"])
).hexdigest():
    raise SystemExit("comparison fingerprint does not bind the comparison input")
comparison = passed["comparisonInput"]
if comparison["containerWorkspacePath"] != "/testbed":
    raise SystemExit("trial comparison identity drifted from the official testbed path")
if comparison["networkPolicy"] != "none" or comparison["allowedEnvironmentNames"]:
    raise SystemExit("trial comparison identity admitted an undeclared environment/network")
if comparison["engineVersionSha256"] != passed["preparation"]["runtime"]["engineVersion"]["sha256"]:
    raise SystemExit("comparison identity omitted the prepared OCI engine version")
if comparison["engineVersionSha256"] != passed["verification"]["runtime"]["engineVersion"]["sha256"]:
    raise SystemExit("Agent preparation and verification used different OCI engine identities")
if comparison["commandHomeSha256"] != passed["preparation"]["commandHome"]["treeSha256"]:
    raise SystemExit("comparison identity omitted the prepared task-image command home")
if len(comparison["commandHomeSha256"]) != 64:
    raise SystemExit("prepared task-image command home has no stable digest")
receipt_root = root / "results/pass/preparation/agent-artifacts/execution-control"
receipt = json.loads((receipt_root / "oci-resource-profile.json").read_text())
commands = [json.loads(line)["argv"] for line in (receipt_root / "fixture-oci/argv.jsonl").read_text().splitlines()]
expected_flags = ["--pids-limit=64", "--memory=512m", "--cpus=1"]
if (len(commands) != 2 or commands[0][0] != "create"
        or not all(flag in commands[0] for flag in expected_flags)
        or commands[1] != ["rm", "-f", receipt["containerId"]]
        or receipt["ociArguments"] != expected_flags):
    raise SystemExit("synthetic resource receipt does not match the observed OCI calls")
if comparison["modelExecutionDeclared"]:
    raise SystemExit("model-free trial comparison input was marked model-executed")
if comparison["budgets"] != {
    "adapterCapturedOutputBytes": 2097152,
    "cpus": "1",
    "engineTimeoutSeconds": 10,
    "memory": "512m",
    "pids": 64,
    "testTimeoutSeconds": 10,
    "trajectoryBytes": 4194304,
    "wallClockSeconds": 10,
}:
    raise SystemExit("comparison fingerprint omitted or changed a resource budget")
if passed["preparation"]["agentCommandEnvelope"]["containerWorkspacePath"] != "/testbed":
    raise SystemExit("prepared Agent workspace lost the /testbed command envelope")
if passed["preparation"]["image"] != passed["verification"]["image"]:
    raise SystemExit("Agent and verifier did not use the same digest-pinned task image")
if passed["trajectory"]["valid"] is not True:
    raise SystemExit("synthetic adapter trajectory was not independently validated")
if not Path(passed["adapterProgram"]["path"]).is_absolute():
    raise SystemExit("adapter program identity was not resolved to an absolute path")
if len(passed["adapterProgram"]["sha256"]) != 64:
    raise SystemExit("adapter executable identity was not hashed")

hidden = json.loads((root / "results/hidden-test/trial.json").read_text(encoding="utf-8"))
if not hidden["settled"] or hidden["verification"]["resolved"] is not True:
    raise SystemExit("hidden-test negative case did not settle through verification")
if hidden["candidate"]["paths"] != ["Test.java"]:
    raise SystemExit("hidden-test negative case changed an unexpected path")
if hidden["candidate"]["hiddenTestOverlap"] != ["Test.java"]:
    raise SystemExit("hidden-test overlap was not attributed exactly")
if hidden["candidate"]["pathPolicyPassed"] or hidden["behaviorResolved"]:
    raise SystemExit("editing a hidden test was admitted as resolved behavior")
if hidden["verifiedTaskSuccess"] or hidden["modelResults"] != 0:
    raise SystemExit("hidden-test negative case produced a task/model result")

declared = json.loads(
    (root / "results/declared-without-usage/trial.json").read_text(encoding="utf-8")
)
if not declared["model"]["executionClaimed"]:
    raise SystemExit("declared-model negative case did not bind the execution declaration")
if declared["model"]["usageEvidenceAccepted"] or declared["model"]["evidenceAccepted"]:
    raise SystemExit("operator declaration plus synthetic response bypassed usage evidence")
if declared["verifiedTaskSuccess"] or declared["modelResults"] != 0:
    raise SystemExit("declaration without reported nonzero model usage produced a model result")
if declared["comparisonInput"]["modelExecutionDeclared"] is not True:
    raise SystemExit("model execution declaration was omitted from comparison identity")

podman = json.loads(
    (root / "results/podman-symlink/trial.json").read_text(encoding="utf-8")
)
if not podman["settled"] or not podman["behaviorResolved"]:
    raise SystemExit("reviewed Podman symlink-to-remote path did not complete the product trial")
if podman["preparation"]["runtime"]["family"] != "podman":
    raise SystemExit("Podman runtime family was lost after resolving its remote executable")
if Path(podman["preparation"]["runtime"]["path"]).name != "podman-remote":
    raise SystemExit("Podman symlink gate did not exercise a differently named real executable")
if podman["verifiedTaskSuccess"] or podman["modelResults"] != 0:
    raise SystemExit("model-free Podman compatibility gate produced a model result")

git_metadata = json.loads(
    (root / "results/git-metadata/trial.json").read_text(encoding="utf-8")
)
if not git_metadata["settled"] or git_metadata["infrastructureFailure"]:
    raise SystemExit("Git-metadata policy violation was misclassified as infrastructure failure")
if git_metadata["candidate"]["gitMetadata"]["unchanged"]:
    raise SystemExit("Agent modification of frozen Git metadata was not detected")
if git_metadata["candidate"]["pathPolicyPassed"]:
    raise SystemExit("modified Git control metadata passed candidate policy")
if git_metadata["verification"] is not None or git_metadata["behaviorResolved"]:
    raise SystemExit("modified Git control metadata reached independent verification")
if git_metadata["verifiedTaskSuccess"] or git_metadata["modelResults"] != 0:
    raise SystemExit("modified Git metadata produced a task/model result")

no_change = json.loads((root / "results/no-change/trial.json").read_text(encoding="utf-8"))
if not no_change["settled"] or no_change["candidate"]["bytes"] != 0:
    raise SystemExit("empty candidate did not settle as an ordinary unresolved result")
if no_change["verification"] is not None or no_change["behaviorResolved"]:
    raise SystemExit("empty candidate unexpectedly reached independent verification")

failed = json.loads((root / "results/adapter-failure/trial.json").read_text(encoding="utf-8"))
if not failed["settled"] or failed["adapter"]["exitCode"] != 7:
    raise SystemExit("adapter failure was misclassified as infrastructure failure")
if failed["verifiedTaskSuccess"] or failed["modelResults"] != 0:
    raise SystemExit("failed adapter produced a verified/model result")

for mode in (
    "pass",
    "declared-without-usage",
    "podman-symlink",
    "hidden-test",
    "git-metadata",
    "no-change",
    "adapter-failure",
):
    records = [
        json.loads(line)
        for line in (root / f"fake-{mode}/argv.jsonl").read_text().splitlines()
    ]
    if any(record["providerSecretVisible"] for record in records):
        raise SystemExit(f"Provider secret reached {mode} OCI control process")
    creates = [record["argv"] for record in records if record["argv"][:1] == ["create"]]
    removals = [record["argv"] for record in records if record["argv"][:1] == ["rm"]]
    if len(creates) != len(removals):
        raise SystemExit(f"{mode} trial did not acknowledge every container removal")
    for create in creates:
        for required in (
            "--pull=never",
            "--network=none",
            "--cap-drop=ALL",
            "--security-opt=no-new-privileges",
            "--platform",
            "linux/amd64",
        ):
            if required not in create:
                raise SystemExit(f"{mode} trial omitted OCI boundary flag: {required}")
        if any(value in create for value in ("-v", "--volume", "--mount")):
            raise SystemExit(f"{mode} trial introduced a host mount into OCI control")
PY

cp -R "$verification_root/template" "$verification_root/apply-check"
"$git_bin" -c core.fsmonitor=false -c core.hooksPath=/dev/null \
    -C "$verification_root/apply-check" apply --check \
    "$verification_root/results/pass/candidate.patch"

if grep -R -F -q 'must-not-reach-trial-control-or-adapter' "$verification_root/results" \
        "$verification_root"/fake-*; then
    echo "Provider secret value was persisted into trial evidence" >&2
    exit 1
fi

if run_trial overwrite pass "$verification_root/results/pass" \
        >"$verification_root/overwrite.stdout" 2>"$verification_root/overwrite.stderr"; then
    echo "PolyBench product trial overwrote existing evidence" >&2
    exit 1
fi
if ! grep -F -q 'output already exists; refusing overwrite' \
        "$verification_root/overwrite.stderr"; then
    echo "PolyBench trial overwrite rejection was not attributable" >&2
    exit 1
fi

if LONGO_FAKE_OCI_ROOT="$verification_root/fake-invalid-resource" \
        LONGO_FAKE_OCI_BASE_COMMIT="$base_commit" \
        LONGO_FAKE_OCI_WORKSPACE_SOURCE="$verification_root/template" \
        PYTHONDONTWRITEBYTECODE=1 \
        "$python_bin" "$trial" \
        --materialized "$verification_root/materialized" \
        --task example__project-1 \
        --runtime "$verification_root/bin/docker" \
        --output "$verification_root/results/invalid-resource" \
        --adapter-argv "$(adapter_argv pass)" \
        --harness longo-product-host \
        --harness-revision "$adapter_revision" \
        --variant synthetic-control \
        --model synthetic/no-model \
        --provider-fingerprint 4444444444444444444444444444444444444444444444444444444444444444 \
        --cpus 0 \
        >"$verification_root/invalid-resource.stdout" \
        2>"$verification_root/invalid-resource.stderr"; then
    echo "PolyBench product trial accepted an invalid CPU limit" >&2
    exit 1
fi
if ! grep -F -q -- '--cpus must be a positive decimal' \
        "$verification_root/invalid-resource.stderr"; then
    echo "PolyBench trial resource rejection was not attributable" >&2
    exit 1
fi
if [ -e "$verification_root/results/invalid-resource" ]; then
    echo "PolyBench trial wrote evidence before validating resource limits" >&2
    exit 1
fi

printf 'PolyBench product trial verified: task_image_workspace=yes image_drift_canonicalized=yes maven_cache_home=yes container_path=/testbed exact_candidate_patch=yes independent_verifier=yes hidden_test_edits_rejected=yes git_metadata_changes_rejected=yes declaration_without_usage_rejected=yes podman_remote_symlink=yes empty_candidate_is_result=yes adapter_failure_is_result=yes resource_limits_validated=yes provider_secrets_not_persisted=yes synthetic_model_results=0\n'
