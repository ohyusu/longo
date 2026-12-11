#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

compare_tested=0
if [ "$#" -gt 0 ]; then
    if [ "$#" -ne 1 ] || [ "$1" != --compare-tested-candidate ]; then
        echo "Usage: verify-release-reproducibility.sh [--compare-tested-candidate]" >&2
        exit 2
    fi
    compare_tested=1
fi

for command_name in git tar diff python3; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Release reproducibility verification requires: $command_name" >&2
        exit 1
    fi
done

maven_java_version=$("$project_root/mvnw" -v 2>&1 \
    | sed -n 's/^Java version: \([^,]*\).*/\1/p' \
    | sed -n '1p')
case "$maven_java_version" in
    17|17.*) ;;
    *)
        echo "Release reproducibility must use the pinned JDK 17 toolchain; Maven uses: ${maven_java_version:-unknown}" >&2
        exit 1
        ;;
esac

evidence_dir=$(mktemp -d "${RUNNER_TEMP:-/tmp}/longo-reproducibility.XXXXXX")
cleanup() {
    rm -rf "$evidence_dir"
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

source_archive="$evidence_dir/source.tar"
first_build="$evidence_dir/first"
second_build="$evidence_dir/second"
mkdir "$first_build" "$second_build"

if [ "$compare_tested" -eq 1 ]; then
    ALLOW_SNAPSHOT_RELEASE=${ALLOW_SNAPSHOT_RELEASE:-0} sh scripts/verify-release-candidate.sh
    cp target/release-staging/SHA256SUMS "$evidence_dir/tested.SHA256SUMS"
fi

python3 "$project_root/scripts/capture-working-tree.py" \
    --repository "$project_root" --archive "$source_archive"
tar -xf "$source_archive" -C "$first_build"

build_and_stage() {
    build_root=$1
    (
        cd "$build_root"
        ./mvnw -B -ntp -Prelease-artifacts clean package -DskipTests
        ALLOW_SNAPSHOT_RELEASE=${ALLOW_SNAPSHOT_RELEASE:-0} \
            sh scripts/verify-release-candidate.sh
    )
}

build_and_stage "$first_build"
cp "$first_build/target/release-staging/SHA256SUMS" \
    "$evidence_dir/first.SHA256SUMS"

# Keep the first verified manifest while retiring only its private build tree.
# The second build still gets an independent extraction of the same source archive.
rm -rf "$first_build"
tar -xf "$source_archive" -C "$second_build"
build_and_stage "$second_build"
cp "$second_build/target/release-staging/SHA256SUMS" \
    "$evidence_dir/second.SHA256SUMS"

if ! diff -u \
    "$evidence_dir/first.SHA256SUMS" \
    "$evidence_dir/second.SHA256SUMS"; then
    echo "Release artifacts are not reproducible with the same JDK 17 toolchain" >&2
    exit 1
fi

if [ "$compare_tested" -eq 1 ]; then
    diff -u "$evidence_dir/tested.SHA256SUMS" "$evidence_dir/second.SHA256SUMS"
fi

project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
python3 scripts/release_artifacts.py prepare-staging --root "$project_root" --version "$project_version"
cp -R "$second_build/target/release-staging/." target/release-staging/

artifact_count=$(wc -l < "$evidence_dir/second.SHA256SUMS" | tr -d ' ')
printf 'Release reproducibility verified: java=%s hashed-artifacts=%s builds=2 isolated-workdirs=2\n' \
    "$maven_java_version" \
    "$artifact_count"
