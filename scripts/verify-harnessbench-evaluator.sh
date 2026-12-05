#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
python_bin=${PYTHON:-python3}
evaluator=$project_root/evals/code/polybench_evaluator.py
fake_source=$project_root/evals/code/polybench_evaluator_fake_runtime.py

PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s "$project_root/evals/code" -p 'polybench_maven_hydration*_test.py'
PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s "$project_root/evals/code" -p 'process_reader_start_test.py'
PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s "$project_root/evals/code" -p 'polybench_utf8_integrity_test.py'

verification_root=$(mktemp -d "${TMPDIR:-/tmp}/compileflow-polybench-evaluator.XXXXXX")

cleanup() {
    case "$verification_root" in
        "${TMPDIR:-/tmp}"/compileflow-polybench-evaluator.*) rm -rf "$verification_root" ;;
        *) echo "Refusing to remove unexpected verification path: $verification_root" >&2 ;;
    esac
}
trap cleanup EXIT HUP INT TERM

mkdir -p "$verification_root/materialized/verifier" "$verification_root/bin" "$verification_root/results"
cp "$fake_source" "$verification_root/bin/docker"
chmod 700 "$verification_root/bin/docker"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root/materialized" "$verification_root/candidate.patch" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
metadata = {
    "schemaVersion": 1,
    "corpusId": "longo-code-polybench-java-development-v1-synthetic-gate",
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
        "notes": "Checked-in evaluator control-plane gate, not a benchmark task.",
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
Path(sys.argv[2]).write_text("diff --git a/Main.java b/Main.java\n--- a/Main.java\n+++ b/Main.java\n@@ -1 +1 @@\n-old\n+new\n", encoding="utf-8")
PY

run_evaluator() {
    mode=$1
    output=$2
    LONGO_FAKE_OCI_ROOT="$verification_root/fake-$mode" \
    LONGO_FAKE_OCI_MODE="$mode" \
    OPENAI_API_KEY="must-not-reach-runtime-control" \
    PYTHONDONTWRITEBYTECODE=1 \
    "$python_bin" "$evaluator" \
        --materialized "$verification_root/materialized" \
        --task example__project-1 \
        --patch "$verification_root/candidate.patch" \
        --runtime "$verification_root/bin/docker" \
        --output "$output" \
        --timeout 10 \
        --engine-timeout 10
}

run_evaluator pass "$verification_root/results/pass.json" >"$verification_root/pass.stdout"
run_evaluator unresolved "$verification_root/results/unresolved.json" >"$verification_root/unresolved.stdout"
run_evaluator nonzero-test "$verification_root/results/nonzero-test.json" \
    >"$verification_root/nonzero-test.stdout"
run_evaluator build-failure-no-xml \
    "$verification_root/results/build-failure-no-xml.json" \
    >"$verification_root/build-failure-no-xml.stdout"
run_evaluator candidate-apply-failure "$verification_root/results/candidate-apply-failure.json" \
    >"$verification_root/candidate-apply.stdout"

if run_evaluator removal-failure "$verification_root/results/removal-failure.json" \
        >"$verification_root/removal.stdout" 2>"$verification_root/removal.stderr"; then
    echo "PolyBench evaluator accepted an unverified container removal" >&2
    exit 1
fi

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root" <<'PY'
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
passed = json.loads((root / "results/pass.json").read_text())
if not passed["resolved"] or not passed["settled"] or not passed["cleanupVerified"]:
    raise SystemExit("synthetic passing patch did not resolve with settled cleanup")
if passed["imageDigest"] != "2" * 64 or passed["platform"] != "linux/amd64":
    raise SystemExit("image digest/platform evidence drifted")
if len(passed["runtime"]["engineVersion"]["sha256"]) != 64:
    raise SystemExit("OCI engine version identity was not bound into evaluator evidence")
if passed["corpus"]["selectedRecordsSha256"] != "3" * 64:
    raise SystemExit("corpus selection identity was not bound into result evidence")
for key in ("metadataSha256", "sourceSha256", "taskContractSha256"):
    if len(passed["corpus"][key]) != 64:
        raise SystemExit(f"corpus evidence digest is missing: {key}")
if passed["isolation"]["hostMounts"] or passed["isolation"]["providerCredentialEnvironmentForwarded"]:
    raise SystemExit("evaluator claimed host mounts or Provider credential forwarding")
cache_policy = passed["mavenCachePolicy"]
if not cache_policy["applied"] or cache_policy["network"] != "none":
    raise SystemExit("frozen Maven cache policy was not applied inside the evaluator")
if cache_policy["releaseUpdatePolicy"] != "never" or cache_policy["pluginReleaseUpdatePolicy"] != "never":
    raise SystemExit("Maven release/plugin metadata remained refreshable")
if cache_policy["checksumPolicy"] != "fail" or len(cache_policy["settingsSha256"]) != 64:
    raise SystemExit("Maven cache policy digest/checksum posture was not evidenced")

unresolved = json.loads((root / "results/unresolved.json").read_text())
if unresolved["resolved"] or not unresolved["settled"]:
    raise SystemExit("ordinary unresolved patch was not distinguished from infrastructure failure")
if unresolved["testEvidence"]["missingFailToPass"] != ["example.TargetTest.fixesIssue"]:
    raise SystemExit("missing fail-to-pass evidence was not attributable")
if unresolved["unresolvedReason"] != "fail-to-pass-missing":
    raise SystemExit("ordinary test failure did not expose a stable unresolved reason")

nonzero = json.loads((root / "results/nonzero-test.json").read_text())
if not nonzero["resolved"] or not nonzero["settled"]:
    raise SystemExit("upstream-compatible F2P/P2P scoring was changed by process exit status")
if nonzero["testRun"]["exitCode"] != 7 or nonzero["unresolvedReason"]:
    raise SystemExit("nonzero test-process evidence was not preserved independently of scoring")

build_failure = json.loads((root / "results/build-failure-no-xml.json").read_text())
if build_failure["resolved"] or not build_failure["settled"]:
    raise SystemExit("ordinary dependency/build failure was not a settled unresolved result")
if not build_failure["testEvidence"]["buildFailure"]:
    raise SystemExit("explicit build failure was not retained in test evidence")
if build_failure["testEvidence"]["parsedXmlFiles"] != 0:
    raise SystemExit("zero-XML build-failure fixture unexpectedly produced parsed reports")
if build_failure["unresolvedReason"] != "build-failure":
    raise SystemExit("specific build failure did not take precedence over absent XML")

candidate_apply = json.loads((root / "results/candidate-apply-failure.json").read_text())
if candidate_apply["resolved"] or not candidate_apply["settled"]:
    raise SystemExit("an inapplicable candidate patch was not recorded as a settled unresolved result")
if candidate_apply["candidatePatchApplied"] or candidate_apply["testRun"] is not None:
    raise SystemExit("an inapplicable candidate patch reached task execution")
if candidate_apply["infrastructureFailure"]:
    raise SystemExit("candidate patch rejection was misclassified as evaluator infrastructure failure")
if candidate_apply["unresolvedReason"] != "candidate-patch-not-applicable":
    raise SystemExit("candidate patch rejection did not expose a stable unresolved reason")
candidate_check = candidate_apply["patchApplication"]["candidateCheck"]
if candidate_check is None or candidate_check["exitCode"] != 1:
    raise SystemExit("candidate patch rejection did not retain bounded command evidence")

removal = json.loads((root / "results/removal-failure.json").read_text())
if removal["resolved"] or removal["settled"] or removal["cleanupVerified"]:
    raise SystemExit("unverified removal produced a settled result")
if removal["unresolvedReason"] != "infrastructure-failure":
    raise SystemExit("container removal failure was not classified as infrastructure failure")

if passed["reportCleanup"] is None or passed["reportCleanup"]["exitCode"] != 0:
    raise SystemExit("stale Surefire report cleanup was not evidenced")

records = [json.loads(line) for line in (root / "fake-pass/argv.jsonl").read_text().splitlines()]
if any(record["providerSecretVisible"] for record in records):
    raise SystemExit("Provider secret reached OCI control process")
create = next(record["argv"] for record in records if record["argv"] and record["argv"][0] == "create")
if records[0]["argv"][:1] != ["version"]:
    raise SystemExit("evaluator did not capture engine identity before container creation")
for required in (
    "--pull=never",
    "--network=none",
    "--cap-drop=ALL",
    "--security-opt=no-new-privileges",
    "--platform",
    "linux/amd64",
):
    if required not in create:
        raise SystemExit(f"missing evaluator isolation flag: {required}")
if any("-v" == arg or "--volume" == arg or "--mount" == arg for arg in create):
    raise SystemExit("host mount unexpectedly entered evaluator container")
copy_calls = [record["argv"] for record in records if record["argv"] and record["argv"][0] == "cp"]
if (
    len(copy_calls) != 3
    or not copy_calls[0][1].endswith("maven-settings.xml")
    or not copy_calls[0][2].endswith(":/root/.m2/settings.xml")
    or "compileflow-polybench-control-" not in copy_calls[2][1]
):
    raise SystemExit("candidate bytes were not copied from the evaluator's private control snapshot")
if copy_calls[2][1] == str(root / "candidate.patch"):
    raise SystemExit("candidate patch was copied from its mutable caller-owned path")
apply_calls = [record["argv"] for record in records if "apply" in record["argv"]]
if len(apply_calls) != 4 or "compileflow-test.patch" not in apply_calls[0][-1] or "compileflow-candidate.patch" not in apply_calls[2][-1]:
    raise SystemExit("test patch was not checked/applied before candidate patch")
PY

if run_evaluator pass "$verification_root/results/pass.json" \
        >"$verification_root/overwrite.stdout" 2>"$verification_root/overwrite.stderr"; then
    echo "PolyBench evaluator overwrote an existing evidence file" >&2
    exit 1
fi
if ! grep -F -q 'output already exists; refusing overwrite' "$verification_root/overwrite.stderr"; then
    echo "PolyBench evaluator overwrite rejection was not attributable" >&2
    exit 1
fi

cp -R "$verification_root/materialized" "$verification_root/mutable-image"
PYTHONDONTWRITEBYTECODE=1 "$python_bin" - \
    "$verification_root/mutable-image/verifier/example__project-1.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
task = json.loads(path.read_text(encoding="utf-8"))
task["image"] = "ghcr.io/timesler/swe-polybench.eval.x86_64.example__project-1:v1.1"
path.write_text(json.dumps(task), encoding="utf-8")
PY
if LONGO_FAKE_OCI_ROOT="$verification_root/fake-mutable-image" \
        PYTHONDONTWRITEBYTECODE=1 \
        "$python_bin" "$evaluator" \
        --materialized "$verification_root/mutable-image" \
        --task example__project-1 \
        --patch "$verification_root/candidate.patch" \
        --runtime "$verification_root/bin/docker" \
        --output "$verification_root/results/mutable-image.json" \
        --timeout 10 \
        --engine-timeout 10 \
        >"$verification_root/mutable-image.stdout" 2>"$verification_root/mutable-image.stderr"; then
    echo "PolyBench evaluator accepted a mutable task image reference" >&2
    exit 1
fi
if ! grep -F -q "verifier.image must be the task's digest-pinned GHCR image" \
        "$verification_root/mutable-image.stderr"; then
    echo "PolyBench evaluator mutable-image rejection was not attributable" >&2
    exit 1
fi
if [ -e "$verification_root/results/mutable-image.json" ]; then
    echo "PolyBench evaluator wrote evidence for an invalid image contract" >&2
    exit 1
fi

printf 'PolyBench OCI evaluator verified: digest_pinned=yes mutable_tags_rejected=yes network=none frozen_maven_cache_policy=yes host_mounts=0 provider_secrets=0 exact_test_sets=yes upstream_exit_semantics=yes build_failure_precedence=yes candidate_apply_failure_is_result=yes unresolved_is_result=yes removal_proof_required=yes model_results=0\n'
