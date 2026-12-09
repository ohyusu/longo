#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

for command_name in git tar grep python3; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Non-SNAPSHOT release verification requires: $command_name" >&2
        exit 1
    fi
done

maven_java_version=$("$project_root/mvnw" -v 2>&1 \
    | sed -n 's/^Java version: \([^,]*\).*/\1/p' \
    | sed -n '1p')
case "$maven_java_version" in
    17|17.*) ;;
    *)
        echo "Non-SNAPSHOT release verification must use JDK 17; Maven uses: ${maven_java_version:-unknown}" >&2
        exit 1
        ;;
esac

release_version=${NON_SNAPSHOT_RELEASE_VERSION:-0.0.0-release-smoke}
case "$release_version" in
    ''|*-SNAPSHOT|*[!0-9A-Za-z._-]*)
        echo "Synthetic release version must be a non-SNAPSHOT Maven version: $release_version" >&2
        exit 1
        ;;
esac

evidence_dir=$(mktemp -d /tmp/longo-non-snapshot.XXXXXX)
source_archive="$evidence_dir/source.tar"
build_root="$evidence_dir/source"

cleanup() {
    gate_status=$?
    trap - 0
    case "$evidence_dir" in
        /tmp/longo-non-snapshot.*) ;;
        *) echo "Refusing to remove unexpected temporary path: $evidence_dir" >&2; exit 1 ;;
    esac

    # The synthetic build is disposable, but its verified inventory and closed
    # consumer receipts must survive even if the calling checkout is cleaned.
    # Retain the build if evidence export fails; never report successful cleanup
    # in place of an unsuccessful gate.
    export_status=0
    evidence_source="$build_root/target/release-evidence"
    if [ -d "$evidence_source" ]; then
        mkdir "$evidence_dir/receipts" || export_status=1
        for receipt in artifact-inventory.json harness-tests-provenance.json consumer; do
            if [ -e "$evidence_source/$receipt" ]; then
                cp -R "$evidence_source/$receipt" "$evidence_dir/receipts/" || export_status=1
            fi
        done
    fi
    if [ -f "$build_root/target/release-staging/SHA256SUMS" ]; then
        cp "$build_root/target/release-staging/SHA256SUMS" "$evidence_dir/staging-SHA256SUMS" || export_status=1
    fi
    if [ "$gate_status" -eq 0 ]; then
        set -- "$evidence_dir/receipts/consumer"/run-*/archive.json
        if [ ! -s "$evidence_dir/receipts/artifact-inventory.json" ] ||
           [ ! -s "$evidence_dir/staging-SHA256SUMS" ] ||
           [ "$#" -ne 1 ] || [ ! -s "$1" ]; then
            echo "Successful synthetic release is missing its retained evidence" >&2
            export_status=1
        elif ! python3 - "$1" "$release_version" <<'PY_RECEIPT'
import json
import sys
with open(sys.argv[1], encoding="utf-8") as source:
    receipt = json.load(source)
if (receipt.get("schema") != "cfa.consumer-evidence/1"
        or receipt.get("version") != sys.argv[2]
        or receipt.get("archiveState") != "COMPLETE"
        or receipt.get("consumerExitCode") != 0
        or not receipt.get("files")):
    sys.exit("Incomplete or unsuccessful retained consumer receipt")
PY_RECEIPT
        then
            export_status=1
        fi
    fi
    if [ "$export_status" -eq 0 ]; then
        rm -rf "$build_root" "$source_archive" || export_status=1
    fi
    if [ "$export_status" -ne 0 ]; then
        echo "Synthetic release evidence export or cleanup failed: $evidence_dir" >&2
        if [ "$gate_status" -eq 0 ]; then gate_status=1; fi
    fi
    printf '%s\n' "$gate_status" > "$evidence_dir/exit-code" || gate_status=1
    printf 'Synthetic release evidence retained: %s\n' "$evidence_dir"
    if [ "$gate_status" -eq 0 ]; then
        printf 'Non-SNAPSHOT release path verified: version=%s isolated-workdir=1\n' "$release_version"
    fi
    exit "$gate_status"
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

printf '%s\n' "$release_version" > "$evidence_dir/version"
printf 'Synthetic release evidence directory: %s\n' "$evidence_dir"
mkdir "$build_root"

python3 "$project_root/scripts/capture-working-tree.py" \
    --repository "$project_root" --archive "$source_archive"
python3 - "$source_archive" > "$evidence_dir/source-archive.sha256" <<'PY'
import hashlib
import sys
digest = hashlib.sha256()
with open(sys.argv[1], "rb") as source:
    for chunk in iter(lambda: source.read(1024 * 1024), b""):
        digest.update(chunk)
print(digest.hexdigest())
PY
tar -xf "$source_archive" -C "$build_root"

(
    cd "$build_root"
    ./mvnw -B -ntp org.codehaus.mojo:versions-maven-plugin:2.21.0:set \
        -DnewVersion="$release_version" \
        -DprocessAllModules=true \
        -DupdateBuildOutputTimestampPolicy=never \
        -DgenerateBackupPoms=false

    actual_version=$(./mvnw -q -DforceStdout -Dstyle.color=never \
        org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
    if [ "$actual_version" != "$release_version" ]; then
        echo "Synthetic release version was not applied: $actual_version" >&2
        exit 1
    fi

    ./mvnw -B -ntp -Prelease-artifacts clean package -DskipTests
    sh scripts/verify-release-candidate.sh

    if grep -R -n --include='*.pom' --include='*-bom.json' \
        -- 'SNAPSHOT' target/release-staging; then
        echo "Non-SNAPSHOT release evidence contains a SNAPSHOT reference" >&2
        exit 1
    fi

    if find target/release-staging -maxdepth 1 -type f \
        \( -name '*example-quickstart*' \
        -o -name '*durable*' \
        -o -name '*soak-tests*' \
        -o -name '*-compileflow-*' \) \
        | grep -q .; then
        echo "Release evidence contains a non-published module" >&2
        exit 1
    fi

    sh scripts/verify-release-consumer.sh "$release_version"
)
