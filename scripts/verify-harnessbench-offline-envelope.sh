#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
python_bin=${PYTHON:-python3}
probe=$project_root/evals/code/polybench_offline_envelope.py
admission=$project_root/evals/code/polybench_offline_admission.py
fake_source=$project_root/evals/code/polybench_evaluator_fake_runtime.py
product_stage_gate=$project_root/scripts/verify-harnessbench-product-probe-stage.sh
verification_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-polybench-offline.XXXXXX")

cleanup() {
    case "$verification_root" in
        "${TMPDIR:-/tmp}"/longo-polybench-offline.*) rm -rf "$verification_root" ;;
        *) echo "Refusing to remove unexpected verification path: $verification_root" >&2 ;;
    esac
}
trap cleanup EXIT HUP INT TERM

"$product_stage_gate" >"$verification_root/product-stage-gate.json"

mkdir -p "$verification_root/materialized/verifier" "$verification_root/bin" "$verification_root/results"
cp "$fake_source" "$verification_root/bin/podman-remote"
chmod 700 "$verification_root/bin/podman-remote"
ln -s podman-remote "$verification_root/bin/podman"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root/materialized" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
metadata = {
    "schemaVersion": 1,
    "corpusId": "longo-code-polybench-java-development-v1-synthetic-offline-gate",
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
        "taskCount": 2,
        "repositoryCount": 1,
        "categories": {"Bug Fix": 2},
        "selectedRecordsSha256": "3" * 64,
    },
    "contamination": {
        "origin": "synthetic-conformance-fixture",
        "trainingRisk": "none",
        "benchmarkEligible": False,
        "notes": "Offline-envelope control gate, not a benchmark task.",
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
    "failToPass": [
        "example.TargetTest.fixesIssue",
        "example.TargetTest.alreadyWorks",
    ],
    "passToPass": ["example.TargetTest.keepsBehavior"],
    "image": "ghcr.io/timesler/swe-polybench.eval.x86_64.example__project-1@sha256:" + "2" * 64,
}
prompts = root / "prompts"
prompts.mkdir()
for task_id in ("example__project-1", "example__project-2"):
    (prompts / f"{task_id}.md").write_text(f"For {task_id}, change the example output from old to new and preserve existing working cases.\n", encoding="utf-8")
(root / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
(root / "verifier" / "example__project-1.json").write_text(json.dumps(task), encoding="utf-8")
task_two = dict(task)
task_two.update({
    "id": "example__project-2",
    "pullNumber": 2,
    "image": "ghcr.io/timesler/swe-polybench.eval.x86_64.example__project-2@sha256:" + "4" * 64,
})
(root / "verifier" / "example__project-2.json").write_text(
    json.dumps(task_two), encoding="utf-8"
)
PY

run_probe() {
    mode=$1
    output=$2
    task=${3:-example__project-1}
    LONGO_FAKE_OCI_ROOT="$verification_root/fake-$mode" \
    LONGO_FAKE_OCI_MODE="$mode" \
    LONGO_FAKE_OCI_BASE_COMMIT="1111111111111111111111111111111111111111" \
    OPENAI_API_KEY="must-not-reach-runtime-control" \
    PYTHONDONTWRITEBYTECODE=1 \
    "$python_bin" "$probe" \
        --materialized "$verification_root/materialized" \
        --task "$task" \
        --runtime "$verification_root/bin/podman" \
        --output "$output" \
        --timeout 10 \
        --engine-timeout 10
}

run_probe unresolved "$verification_root/results/ready" >"$verification_root/ready.stdout"
run_probe unresolved "$verification_root/results/ready-second" example__project-2 \
    >"$verification_root/ready-second.stdout"
if run_probe build-failure-no-xml "$verification_root/results/build-failure" \
        >"$verification_root/build-failure.stdout" 2>"$verification_root/build-failure.stderr"; then
    echo "Offline-envelope gate admitted a build failure" >&2
    exit 1
fi
if run_probe pass "$verification_root/results/baseline-drift" \
        >"$verification_root/baseline-drift.stdout" 2>"$verification_root/baseline-drift.stderr"; then
    echo "Offline-envelope gate admitted a baseline whose F2P already passes" >&2
    exit 1
fi
if run_probe removal-failure "$verification_root/results/removal-failure" \
        >"$verification_root/removal-failure.stdout" 2>"$verification_root/removal-failure.stderr"; then
    echo "Offline-envelope gate admitted unverified preparation cleanup" >&2
    exit 1
fi

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1]) / "results"

def read(name):
    return json.loads((root / name / "offline-envelope.json").read_text(encoding="utf-8"))

ready = read("ready")
classification = ready["classification"]
if not classification["offlineEnvelopeReady"] or not classification["modelTrialEligible"]:
    raise SystemExit("healthy offline baseline was not admitted")
if not classification["frozenMavenCachePolicyReady"]:
    raise SystemExit("healthy offline baseline omitted the frozen Maven cache policy")
if not classification["preparationReady"] or not classification["testEvidenceReady"]:
    raise SystemExit("offline readiness did not retain preparation/test evidence")
if not classification["baselineContractHealthy"] or ready["notReadyReason"]:
    raise SystemExit("F2P-failing/P2P-passing baseline contract was not recognized")
if ready["baselineContract"]["observedFailingFailToPass"] != [
    "example.TargetTest.fixesIssue"
] or ready["baselineContract"]["observedPassingFailToPass"] != [
    "example.TargetTest.alreadyWorks"
]:
    raise SystemExit("partially passing F2P baseline semantics drifted")
if ready["verification"]["resolved"] or ready["verification"]["unresolvedReason"] != "fail-to-pass-missing":
    raise SystemExit("model-free baseline was mistaken for a task-solving patch")
if classification["taskSuccessEvaluated"] or classification["modelResults"] != 0:
    raise SystemExit("offline probe invented task success or model evidence")

build = read("build-failure")
if build["classification"]["offlineEnvelopeReady"] or build["notReadyReason"] != "offline-dependency-closure":
    raise SystemExit("build failure was not a stable offline-envelope rejection")
if not build["classification"]["preparationReady"] or build["classification"]["testEvidenceReady"]:
    raise SystemExit("build failure was not separated from workspace preparation")

drift = read("baseline-drift")
if drift["classification"]["offlineEnvelopeReady"] or drift["notReadyReason"] != "baseline-contract-drift":
    raise SystemExit("unexpected F2P baseline pass was not rejected as contract drift")
if not drift["classification"]["testEvidenceReady"] or drift["classification"]["baselineContractHealthy"]:
    raise SystemExit("test parsing and baseline health were conflated")

removal = read("removal-failure")
if removal["classification"]["preparationReady"] or removal["classification"]["verificationPerformed"]:
    raise SystemExit("unsettled preparation reached fresh verification")
if removal["notReadyReason"] != "preparation-not-ready":
    raise SystemExit("preparation cleanup failure was not attributable")

for name in ("ready", "build-failure", "baseline-drift", "removal-failure"):
    result = read(name)
    if result["classification"]["modelResults"] != 0:
        raise SystemExit(f"{name} invented a model result")
PY

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$admission" \
    --materialized "$verification_root/materialized" \
    --evidence "$verification_root/results/ready/offline-envelope.json" \
    --evidence "$verification_root/results/ready-second/offline-envelope.json" \
    --output "$verification_root/admission.json" \
    >"$verification_root/admission.stdout.json"

# Keep the release review lock intact. Give the identical admission program a lock for these two fixtures.
reviewed_cli="$verification_root/reviewed-cli"
mkdir -p "$reviewed_cli/corpus"
cp "$admission" "$probe" "$project_root/evals/code/polybench_workspace.py" "$reviewed_cli/"
PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root/materialized" "$reviewed_cli/corpus" <<'PY'
import hashlib
import json
import sys
from pathlib import Path

materialized, locks = map(Path, sys.argv[1:])
reviews = []
for task_id in ("example__project-1", "example__project-2"):
    reviews.append({
        "taskId": task_id,
        "promptSha256": hashlib.sha256((materialized / "prompts" / f"{task_id}.md").read_bytes()).hexdigest(),
        "verifierSha256": hashlib.sha256((materialized / "verifier" / f"{task_id}.json").read_bytes()).hexdigest(),
        "disposition": "ALIGNED",
        "reasonCodes": ["PUBLIC_CONTRACT_ALIGNED"],
        "rationale": "The prompt specifies the output change and preservation of working cases checked by the fixture.",
    })
(locks / "polybench-java-development-v1-contract-reviews.lock.json").write_text(json.dumps({
    "schemaVersion": 1,
    "lock": "compileflow-polybench-prompt-verifier-contract-reviews-v1",
    "corpusId": "longo-code-polybench-java-development-v1",
    "reviews": reviews,
}), encoding="utf-8")
PY

PYTHONPATH="$project_root/evals/code" PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$reviewed_cli/polybench_offline_admission.py" \
    --materialized "$verification_root/materialized" \
    --evidence "$verification_root/results/ready/offline-envelope.json" \
    --evidence "$verification_root/results/ready-second/offline-envelope.json" \
    --output "$verification_root/reviewed-admission.json" >"$verification_root/reviewed-admission.stdout.json"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root" <<'PY'
import hashlib
import json
import shutil
import sys
from pathlib import Path

root = Path(sys.argv[1])
admission = json.loads((root / "admission.json").read_text(encoding="utf-8"))
reviewed = json.loads((root / "reviewed-admission.json").read_text(encoding="utf-8"))
for count in ("reverifiedEnvelopeTasks", "promptVerifierContractsReviewed", "admittedTasks", "officialImagesEligibleForModelTrial"):
    if reviewed["counts"][count] != 2:
        raise SystemExit(f"two hash-locked reviewed tasks did not pass {count}")
if (not reviewed["allInputsFullyReverified"] or not reviewed["allPromptVerifierContractsAligned"]
        or not reviewed["allModelTrialEligible"] or reviewed["modelResults"] != 0):
    raise SystemExit("reviewed fixtures did not retain model-free admission evidence")
if admission["counts"] != {
    "reverifiedEnvelopeTasks": 2,
    "admittedTasks": 0,
    "repositories": 1,
    "officialImagesExecutedWithRealEngine": 2,
    "officialImagesProvenPreparationReady": 2,
    "officialImagesProvenOfflineTestReady": 2,
    "promptVerifierContractsReviewed": 0,
    "officialImagesEligibleForModelTrial": 0,
}:
    raise SystemExit("portable admission did not retain the exact two-task denominator")
if [task["taskId"] for task in admission["tasks"]] != [
    "example__project-1", "example__project-2"
]:
    raise SystemExit("portable admission did not sort and preserve task identities")
if not admission["allInputsFullyReverified"] or not admission["allOfflineEnvelopeReady"]:
    raise SystemExit("portable admission did not fully reverify raw task evidence")
if admission["allPromptVerifierContractsAligned"] or admission["allModelTrialEligible"]:
    raise SystemExit("unreviewed synthetic contracts were admitted to model trials")
if admission["taskSuccessEvaluated"] or admission["modelResults"] != 0:
    raise SystemExit("portable admission invented task success or model results")

tamper_root = root / "tamper"
shutil.copytree(root / "results" / "ready", tamper_root / "workspace")
(tamper_root / "workspace" / "preparation" / "workspace" / "late.txt").write_text(
    "late mutation\n", encoding="utf-8"
)
shutil.copytree(root / "results" / "ready", tamper_root / "command-home")
(tamper_root / "command-home" / "preparation" / "agent-artifacts" /
 "execution-home" / "late.json").write_text("{}\n", encoding="utf-8")
shutil.copytree(root / "results" / "ready", tamper_root / "stdout")
verification_path = tamper_root / "stdout" / "verification.json"
verification = json.loads(verification_path.read_text(encoding="utf-8"))
verification["testRun"]["stdoutTail"] = verification["testRun"]["stdoutTail"][:-1]
verification_path.write_text(
    json.dumps(verification, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
    encoding="utf-8",
)
summary_path = tamper_root / "stdout" / "offline-envelope.json"
summary = json.loads(summary_path.read_text(encoding="utf-8"))
summary["verification"]["sha256"] = hashlib.sha256(verification_path.read_bytes()).hexdigest()
summary_path.write_text(
    json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
    encoding="utf-8",
)
shutil.copytree(root / "results" / "ready", tamper_root / "xml-result")
xml_verification_path = tamper_root / "xml-result" / "verification.json"
xml_verification = json.loads(xml_verification_path.read_text(encoding="utf-8"))
xml_verification["testEvidence"]["passedTests"].append("example.FabricatedTest.passes")
xml_verification_path.write_text(
    json.dumps(xml_verification, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
    encoding="utf-8",
)
xml_summary_path = tamper_root / "xml-result" / "offline-envelope.json"
xml_summary = json.loads(xml_summary_path.read_text(encoding="utf-8"))
xml_summary["verification"]["sha256"] = hashlib.sha256(
    xml_verification_path.read_bytes()
).hexdigest()
xml_summary_path.write_text(
    json.dumps(xml_summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
    encoding="utf-8",
)
PY

mkdir -p "$verification_root/rejections"
reject_admission() {
    name=$1
    fragment=$2
    shift 2
    if PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$admission" \
        --materialized "$verification_root/materialized" \
        "$@" \
        --output "$verification_root/rejections/$name.json" \
        >"$verification_root/rejections/$name.stdout" \
        2>"$verification_root/rejections/$name.stderr"; then
        echo "Offline admission accepted negative case: $name" >&2
        exit 1
    fi
    if ! grep -F -q "$fragment" "$verification_root/rejections/$name.stderr"; then
        echo "Offline admission rejection was not attributable: $name" >&2
        cat "$verification_root/rejections/$name.stderr" >&2
        exit 1
    fi
}

reject_admission workspace-tamper 'workspace.treeSha256' \
    --evidence "$verification_root/tamper/workspace/offline-envelope.json"
reject_admission command-home-tamper 'commandHome.treeSha256' \
    --evidence "$verification_root/tamper/command-home/offline-envelope.json"
reject_admission truncated-stdout 'complete bounded test output' \
    --evidence "$verification_root/tamper/stdout/offline-envelope.json"
reject_admission xml-result-tamper 'testEvidence.passedTests' \
    --evidence "$verification_root/tamper/xml-result/offline-envelope.json"
reject_admission duplicate-path 'evidence paths must be unique' \
    --evidence "$verification_root/results/ready/offline-envelope.json" \
    --evidence "$verification_root/results/ready/offline-envelope.json"

if PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$admission" \
    --materialized "$verification_root/materialized" \
    --evidence "$verification_root/results/ready/offline-envelope.json" \
    --output "$verification_root/admission.json" \
    >"$verification_root/rejections/overwrite.stdout" \
    2>"$verification_root/rejections/overwrite.stderr"; then
    echo "Offline admission overwrote prior aggregate evidence" >&2
    exit 1
fi
if ! grep -F -q 'output already exists; refusing overwrite' \
        "$verification_root/rejections/overwrite.stderr"; then
    echo "Offline admission overwrite rejection was not attributable" >&2
    exit 1
fi

if run_probe unresolved "$verification_root/results/ready" \
        >"$verification_root/overwrite.stdout" 2>"$verification_root/overwrite.stderr"; then
    echo "Offline-envelope gate overwrote prior evidence" >&2
    exit 1
fi
if ! grep -F -q 'output already exists; refusing overwrite' "$verification_root/overwrite.stderr"; then
    echo "Offline-envelope overwrite rejection was not attributable" >&2
    exit 1
fi

printf 'PolyBench offline envelope verified: preparation_separate=yes product_probe_staging=yes podman_remote_symlink=yes frozen_maven_cache_policy=yes raw_xml_reparsed=yes healthy_unresolved_baseline=yes build_failure_rejected=yes cleanup_required=yes reverified_envelopes=2 admitted_unreviewed_tasks=0 admitted_reviewed_tasks=2 workspace_tamper_rejected=yes command_home_tamper_rejected=yes truncated_stdout_rejected=yes xml_result_tamper_rejected=yes no_vm_required=yes no_overwrite=yes model_results=0\n'
