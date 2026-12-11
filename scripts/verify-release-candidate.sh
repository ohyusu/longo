#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"
if [ -L "$project_root/target" ]; then
    echo "Refusing a linked Maven target directory" >&2
    exit 1
fi

sh scripts/verify-workflow-action-pins.sh
sh scripts/verify-desktop-release-workflow.sh
sh scripts/verify-publication-scope.sh
sh scripts/verify-provider-ownership.sh

jdeps_command=jdeps
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jdeps" ]; then
    jdeps_command="$JAVA_HOME/bin/jdeps"
elif ! command -v jdeps >/dev/null 2>&1; then
    echo "Release verification requires a JDK 17+ jdeps executable" >&2
    exit 1
fi
if ! "$jdeps_command" --help 2>&1 | grep -q -- '--ignore-missing-deps'; then
    echo "Release verification requires JDK 17+; set JAVA_HOME and PATH consistently" >&2
    exit 1
fi

project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
ALLOW_SNAPSHOT_RELEASE=${ALLOW_SNAPSHOT_RELEASE:-0} \
    sh scripts/check-release-version.sh "$project_version"
LONGO_PROJECT_VERSION=$project_version \
    sh scripts/verify-public-api.sh
python3 scripts/release_artifacts.py public-javadoc --root "$project_root" --version "$project_version"

case "$project_version" in
    *-SNAPSHOT) ;;
    *)
        effective_pom="target/release-effective-pom.xml"
        "$project_root/mvnw" -q -Dstyle.color=never help:effective-pom \
            -Doutput="$effective_pom"
        if grep -q -- '-SNAPSHOT</version>' "$effective_pom"; then
            echo "Release reactor contains a SNAPSHOT dependency or plugin" >&2
            exit 1
        fi
        ;;
esac

sbom="target/longo-$project_version-bom.json"
if [ ! -s "$sbom" ]; then
    echo "Aggregate CycloneDX SBOM is missing: $sbom" >&2
    exit 1
fi

jq -e '
    .bomFormat == "CycloneDX"
    and .specVersion == "1.6"
    and .metadata.component.type == "framework"
    and (.components | length > 0)
' "$sbom" >/dev/null

sh scripts/verify-sbom-policy.sh "$sbom"
sh scripts/verify-kernel-footprint.sh

release_dir="$project_root/target/release-staging"
python3 scripts/release_artifacts.py prepare-staging --root "$project_root" --version "$project_version"

python3 scripts/release_artifacts.py stage --root "$project_root" \
    --version "$project_version" --staging "$release_dir"

while IFS='|' read -r module module_name module_path; do
    binary="$module_path/target/$module-$project_version.jar"
    jar tf "$binary" | grep -qx 'META-INF/LICENSE'
    jar tf "$binary" | grep -qx 'META-INF/NOTICE'
    unzip -p "$binary" META-INF/MANIFEST.MF | tr -d '\r' \
        | grep -qx "Automatic-Module-Name: $module_name"
done < scripts/release-modules.txt

api_jar="longo-api/target/longo-api-$project_version.jar"
api_dependencies=$("$jdeps_command" --multi-release 17 --ignore-missing-deps -s "$api_jar")
expected_api_dependency="$(basename "$api_jar") -> java.base"
if [ "$api_dependencies" != "$expected_api_dependency" ]; then
    echo "API JAR must depend only on java.base; found:" >&2
    printf '%s\n' "$api_dependencies" >&2
    exit 1
fi

cp LICENSE NOTICE "$release_dir/"

if command -v sha256sum >/dev/null 2>&1; then
    hash_command=sha256sum
else
    hash_command='shasum -a 256'
fi

(
    cd "$release_dir"
    find . -type f ! -name SHA256SUMS -print \
        | LC_ALL=C sort \
        | while IFS= read -r artifact; do
            # shellcheck disable=SC2086
            $hash_command "$artifact"
        done \
        | sed 's#  \./#  #' > SHA256SUMS
    # shellcheck disable=SC2086
    $hash_command -c SHA256SUMS >/dev/null
)

python3 scripts/release_artifacts.py inventory --root "$project_root" \
    --version "$project_version" --staging "$release_dir" \
    --output "$project_root/target/release-evidence/artifact-inventory.json"

artifact_count=$(find "$release_dir" -type f | wc -l | tr -d ' ')
printf 'Release evidence verified: version=%s artifacts=%s sbom-components=%s\n' \
    "$project_version" \
    "$artifact_count" \
    "$(jq '.components | length' "$sbom")"
