#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

for command_name in jq wc awk tr cmp sort; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Kernel footprint verification requires: $command_name" >&2
        exit 1
    fi
done

project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
api_jar="longo-api/target/longo-api-$project_version.jar"
core_jar="longo-core/target/longo-core-$project_version.jar"
protocol_jar="longo-protocol/target/longo-protocol-$project_version.jar"
sbom="target/longo-$project_version-bom.json"
for artifact in "$api_jar" "$core_jar" "$protocol_jar"; do
    if [ ! -s "$artifact" ]; then
        echo "Kernel footprint input is missing: $artifact" >&2
        exit 1
    fi
done
if [ ! -s "$sbom" ]; then
    echo "Kernel footprint SBOM is missing: $sbom" >&2
    exit 1
fi

# Reviewed JDK 17 baselines: API 728531 bytes; Core 261943 bytes; Protocol 207767 bytes.
# Keep one fixed 8 KiB allowance per artifact. Further growth requires review;
# never derive these limits from the candidate being checked.
# See docs/architecture/KERNEL_FOOTPRINT_BUDGET.md.
api_max_bytes=736723
core_max_bytes=270135
protocol_max_bytes=215959
third_party_max_bytes=4194304
api_bytes=$(wc -c < "$api_jar" | tr -d '[:space:]')
core_bytes=$(wc -c < "$core_jar" | tr -d '[:space:]')
protocol_bytes=$(wc -c < "$protocol_jar" | tr -d '[:space:]')
if [ "$protocol_bytes" -gt "$protocol_max_bytes" ]; then
    echo "Protocol JAR exceeds the reviewed byte budget: $protocol_bytes > $protocol_max_bytes" >&2
    exit 1
fi
if [ "$api_bytes" -gt "$api_max_bytes" ]; then
    echo "API JAR exceeds the reviewed byte budget: $api_bytes > $api_max_bytes" >&2
    exit 1
fi
if [ "$core_bytes" -gt "$core_max_bytes" ]; then
    echo "Core JAR exceeds the reviewed byte budget: $core_bytes > $core_max_bytes" >&2
    exit 1
fi

evidence_dir=$(mktemp -d /tmp/longo-kernel-footprint.XXXXXX)
cleanup() {
    case "$evidence_dir" in
        /tmp/longo-kernel-footprint.*)
            find "$evidence_dir" -type f -delete
            rmdir "$evidence_dir"
            ;;
        *)
            echo "Refusing to remove unexpected temporary path: $evidence_dir" >&2
            ;;
    esac
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

approved_coordinates="$evidence_dir/approved-coordinates"
approved_jars="$evidence_dir/approved-jars"
all_coordinates="$evidence_dir/runtime-coordinates"
jq -er '
    . as $bom
    | ($bom.components[]
        | select(.group == "io.github.ohyusu.longo"
            and .name == "longo-core")
        | ."bom-ref") as $root
    | (reduce $bom.dependencies[] as $dependency
        ({}; .[$dependency.ref] = $dependency.dependsOn)) as $graph
    | [$root]
    | until(
        . as $seen
        | ([.[] as $ref | $graph[$ref][]?] - $seen | length) == 0;
        . + [.[] as $ref | $graph[$ref][]?] | unique)
    | (INDEX($bom.components[]; ."bom-ref")) as $components
    | .[] as $ref
    | $components[$ref] // error("Missing component in Core runtime closure: " + $ref)
    | "\(.group)|\(.name)|\(.version)"
' "$sbom" > "$all_coordinates"
# Account for every first-party dependency, including the Protocol JAR in the embedded runtime.
awk -F '|' '$1 == "io.github.ohyusu.longo"' "$all_coordinates" | LC_ALL=C sort > "$evidence_dir/first-party"
printf 'io.github.ohyusu.longo|%s|%s\n' longo-api "$project_version" longo-core "$project_version" \
    longo-protocol "$project_version" > "$evidence_dir/expected-first-party"
if ! cmp -s "$evidence_dir/first-party" "$evidence_dir/expected-first-party"; then
    echo "Core SBOM closure must contain the reviewed API, Core and Protocol JARs at $project_version" >&2
    exit 1
fi
awk -F '|' '$1 != "io.github.ohyusu.longo"' "$all_coordinates" | LC_ALL=C sort > "$approved_coordinates"
awk -F '|' '{ print $1 "|" $2 }' "$approved_coordinates" > "$evidence_dir/third-party"
cat > "$evidence_dir/expected-third-party" <<'COORDINATES'
com.fasterxml.jackson.core|jackson-annotations
com.networknt|json-schema-validator
org.slf4j|slf4j-api
tools.jackson.core|jackson-core
tools.jackson.core|jackson-databind
COORDINATES
if ! cmp -s "$evidence_dir/third-party" "$evidence_dir/expected-third-party"; then
    echo "Core SBOM closure must contain exactly the five reviewed third-party components" >&2
    cat "$evidence_dir/third-party" >&2
    exit 1
fi

maven_repository=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=settings.localRepository)
if [ ! -d "$maven_repository" ]; then
    echo "Maven local repository is missing: $maven_repository" >&2
    exit 1
fi
: > "$approved_jars"
while IFS='|' read -r group_id artifact_id artifact_version; do
    group_path=$(printf '%s' "$group_id" | tr '.' '/')
    jar_file="$maven_repository/$group_path/$artifact_id/$artifact_version"
    jar_file="$jar_file/$artifact_id-$artifact_version.jar"
    if [ ! -s "$jar_file" ]; then
        echo "Core runtime dependency is missing: $jar_file" >&2
        exit 1
    fi
    printf '%s\n' "$jar_file" >> "$approved_jars"
done < "$approved_coordinates"

third_party_count=$(wc -l < "$approved_jars" | tr -d '[:space:]')
if [ "$third_party_count" -ne 5 ]; then
    echo "Core must have exactly five reviewed third-party runtime JARs;" \
        "found: $third_party_count" >&2
    exit 1
fi
third_party_bytes=$(while IFS= read -r jar_file; do
    jar_bytes=$(wc -c < "$jar_file" | tr -d '[:space:]')
    printf '%s\n' "$jar_bytes"
done < "$approved_jars" | awk '{ total += $1 } END { print total + 0 }')
case "$third_party_bytes" in
    ''|*[!0-9]*)
        echo "Core third-party runtime size is invalid: $third_party_bytes" >&2
        exit 1
        ;;
esac
if [ "$third_party_bytes" -gt "$third_party_max_bytes" ]; then
    echo "Core third-party runtime exceeds the 4 MiB budget: $third_party_bytes bytes" >&2
    exit 1
fi

runtime_bytes=$((api_bytes + core_bytes + protocol_bytes + third_party_bytes))
printf 'Kernel footprint verified: api-bytes=%s core-bytes=%s protocol-bytes=%s third-party-jars=%s third-party-bytes=%s runtime-bytes=%s\n' \
    "$api_bytes" "$core_bytes" "$protocol_bytes" "$third_party_count" "$third_party_bytes" "$runtime_bytes"
