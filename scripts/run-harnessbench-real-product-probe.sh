#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
maven_bin=${MAVEN:-mvn}
python_bin=${PYTHON:-python3}
stage_tool=$project_root/evals/code/polybench_product_probe_stage.py
runtime=
image=
platform=
workspace=
artifacts=
base_commit=
maven_settings_sha256=
output=

usage() {
    echo "usage: $0 --runtime ABSOLUTE_PODMAN_OR_DOCKER --image DIGEST_REF --platform linux/amd64 --workspace DIR --artifacts ARTIFACT_ROOT_CONTAINING_EXECUTION_HOME --base-commit HEX40 --maven-settings-sha256 HEX64 --output NEW_JSON" >&2
    exit 2
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --runtime) [ "$#" -ge 2 ] || usage; runtime=$2; shift 2 ;;
        --image) [ "$#" -ge 2 ] || usage; image=$2; shift 2 ;;
        --platform) [ "$#" -ge 2 ] || usage; platform=$2; shift 2 ;;
        --workspace) [ "$#" -ge 2 ] || usage; workspace=$2; shift 2 ;;
        --artifacts) [ "$#" -ge 2 ] || usage; artifacts=$2; shift 2 ;;
        --base-commit) [ "$#" -ge 2 ] || usage; base_commit=$2; shift 2 ;;
        --maven-settings-sha256) [ "$#" -ge 2 ] || usage; maven_settings_sha256=$2; shift 2 ;;
        --output) [ "$#" -ge 2 ] || usage; output=$2; shift 2 ;;
        *) usage ;;
    esac
done

[ -n "$runtime" ] && [ -n "$image" ] && [ -n "$platform" ] \
    && [ -n "$workspace" ] && [ -n "$artifacts" ] \
    && [ -n "$base_commit" ] && [ -n "$maven_settings_sha256" ] \
    && [ -n "$output" ] || usage
case "$runtime" in /*) ;; *) echo "--runtime must be absolute" >&2; exit 2 ;; esac
[ -x "$runtime" ] || { echo "--runtime must be executable" >&2; exit 2; }
[ -d "$workspace" ] || { echo "--workspace must be an existing directory" >&2; exit 2; }
[ -d "$artifacts" ] || { echo "--artifacts must be an existing directory" >&2; exit 2; }
[ "$platform" = "linux/amd64" ] || { echo "--platform must be linux/amd64" >&2; exit 2; }
case "$image" in
    *@sha256:????????????????????????????????????????????????????????????????) ;;
    *) echo "--image must be a digest-pinned reference" >&2; exit 2 ;;
esac
case "$base_commit" in
    ????????????????????????????????????????) ;;
    *) echo "--base-commit must contain 40 hexadecimal characters" >&2; exit 2 ;;
esac
case "$base_commit" in *[!0-9a-f]*) echo "--base-commit must be lowercase hexadecimal" >&2; exit 2 ;; esac
case "$maven_settings_sha256" in
    ????????????????????????????????????????????????????????????????) ;;
    *) echo "--maven-settings-sha256 must contain 64 hexadecimal characters" >&2; exit 2 ;;
esac
case "$maven_settings_sha256" in *[!0-9a-f]*) echo "--maven-settings-sha256 must be lowercase hexadecimal" >&2; exit 2 ;; esac
case "$output" in /*) ;; *) echo "--output must be absolute" >&2; exit 2 ;; esac
[ ! -e "$output" ] || { echo "--output must not already exist" >&2; exit 2; }
[ -d "$(dirname -- "$output")" ] || { echo "--output parent must exist" >&2; exit 2; }

probe_root=$(mktemp -d "${TMPDIR:-/tmp}/compileflow-real-product-probe.XXXXXX")
cleanup() {
    case "$probe_root" in
        "${TMPDIR:-/tmp}"/compileflow-real-product-probe.*) rm -rf "$probe_root" ;;
        *) echo "Refusing to remove unexpected probe path: $probe_root" >&2 ;;
    esac
}
trap cleanup EXIT HUP INT TERM

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$stage_tool" stage \
    --workspace "$workspace" \
    --artifacts "$artifacts" \
    --destination "$probe_root/staged" \
    --manifest "$probe_root/stage.json" \
    --final-output "$output" \
    >"$probe_root/stage.stdout.json"

maven_status=0
"$maven_bin" \
    -f "$project_root/pom.xml" \
    -Pmanaged-product \
    -pl :longo-product-host \
    -am \
    -Dtest=RealOciProductProbeIT \
    -Dsurefire.failIfNoSpecifiedTests=false \
    -Dlongo.real.product.runtime="$runtime" \
    -Dlongo.real.product.image="$image" \
    -Dlongo.real.product.platform="$platform" \
    -Dlongo.real.product.workspace="$probe_root/staged/workspace" \
    -Dlongo.real.product.artifacts="$probe_root/staged/artifacts" \
    -Dlongo.real.product.baseCommit="$base_commit" \
    -Dlongo.real.product.mavenSettingsSha256="$maven_settings_sha256" \
    -Dlongo.real.product.output="$probe_root/raw-product-result.json" \
    test || maven_status=$?

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$stage_tool" verify-sources \
    --manifest "$probe_root/stage.json" \
    >"$probe_root/source-preservation.json"
[ "$maven_status" -eq 0 ] || exit "$maven_status"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$stage_tool" finalize \
    --manifest "$probe_root/stage.json" \
    --raw "$probe_root/raw-product-result.json" \
    --output "$output" \
    >"$probe_root/finalize.stdout.json"

printf 'Real Product Host OCI probe passed: output=%s immutable_sources=yes vm_managed=no model_results=0 task_success_evaluated=no\n' "$output"
