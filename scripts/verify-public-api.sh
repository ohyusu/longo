#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

baseline="$project_root/docs/reference/PUBLIC_API_BASELINE.txt"
unsupported_api="$project_root/scripts/unsupported-public-api-prefixes.txt"
mode=${1:---check}
case "$mode" in
    --check|--update) ;;
    *)
        echo "Usage: $0 [--check|--update]" >&2
        exit 2
        ;;
esac

if [ ! -s "$unsupported_api" ]; then
    echo "Unsupported public API ledger is missing: $unsupported_api" >&2
    exit 1
fi

if [ -n "${JAVA_HOME:-}" ]; then
    javap_command="$JAVA_HOME/bin/javap"
    jar_command="$JAVA_HOME/bin/jar"
else
    javap_command=javap
    jar_command=jar
fi

for command_path in "$javap_command" "$jar_command" xargs python3; do
    if ! command -v "$command_path" >/dev/null 2>&1; then
        echo "Public API verification requires JDK tools: $command_path" >&2
        exit 1
    fi
done

if ! javap_output=$("$javap_command" -version 2>&1); then
    printf 'Public API JDK inspection failed: %s\n' "$javap_command" >&2
    printf '%s\n' "$javap_output" >&2
    exit 1
fi
javap_version=$(printf '%s\n' "$javap_output" | sed -n '1p')
case "$javap_version" in
    17|17.*) ;;
    *)
        echo "Public API signatures must be generated with JDK 17; javap is: ${javap_version:-unknown}" >&2
        exit 1
        ;;
esac

if [ -n "${LONGO_PROJECT_VERSION:-}" ]; then
    project_version=$LONGO_PROJECT_VERSION
else
    if [ ! -x "$project_root/mvnw" ]; then
        echo "Public API verification requires the repository Maven wrapper" >&2
        exit 1
    fi
    project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
        org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
fi

temporary_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-public-api.XXXXXX")
cleanup() {
    case "$temporary_root" in
        */longo-public-api.*) rm -rf "$temporary_root" ;;
        *) echo "Refusing to remove unexpected temporary path: $temporary_root" >&2 ;;
    esac
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

generated="$temporary_root/PUBLIC_API_BASELINE.txt"
signature_manifest="$temporary_root/modules.txt"
: > "$signature_manifest"

module_count=0
while IFS='|' read -r module module_name module_path || [ -n "$module" ]; do
    [ -n "$module" ] || continue
    module_count=$((module_count + 1))
    jar_path="$module_path/target/$module-$project_version.jar"
    if [ ! -s "$jar_path" ]; then
        echo "Public API candidate JAR is missing: $jar_path" >&2
        exit 1
    fi

    class_list="$temporary_root/$module.classes"
    raw_signatures="$temporary_root/$module.javap"
    javap_errors="$temporary_root/$module.javap-errors"

    jar_entries="$temporary_root/$module.jar-entries"
    jar_errors="$temporary_root/$module.jar-errors"
    unsorted_classes="$temporary_root/$module.unsorted-classes"
    if ! "$jar_command" tf "$jar_path" > "$jar_entries" 2> "$jar_errors"; then
        printf 'Public API candidate JAR inspection failed: %s\n' "$jar_path" >&2
        sed -n '1,120p' "$jar_errors" >&2
        exit 1
    fi
    # Every producer must finish successfully before its output becomes evidence.
    sed -n '/\.class$/ { /module-info\.class$/d; /package-info\.class$/d; /META-INF\/versions\//d; s#/#.#g; s#\.class$##; p; }' \
        "$jar_entries" > "$unsorted_classes"
    LC_ALL=C sort "$unsorted_classes" > "$class_list"
    if [ ! -s "$class_list" ]; then
        echo "Candidate JAR contains no classes: $jar_path" >&2
        exit 1
    fi

    # Use one javap process per module for each output, rather than one per class.
    # -sysinfo supplies class boundaries and checksums for both passes; metadata
    # paths and timestamps do not enter the supported signature baseline.
    if ! LC_ALL=C xargs "$javap_command" --multi-release 17 -sysinfo -public -s -constants \
            -classpath "$jar_path" < "$class_list" > "$raw_signatures" 2> "$javap_errors"; then
        sed -n '1,120p' "$javap_errors" >&2
        exit 1
    fi

    # Public accessibility comes from class attributes, not a dollar-sign guess.
    # Include private metadata so no enclosing level is filtered out by javap.
    raw_metadata="$temporary_root/$module.metadata"
    metadata_errors="$temporary_root/$module.metadata-errors"
    if ! LC_ALL=C xargs "$javap_command" --multi-release 17 -sysinfo -v -private \
            -classpath "$jar_path" < "$class_list" > "$raw_metadata" 2> "$metadata_errors"; then
        sed -n '1,120p' "$metadata_errors" >&2
        exit 1
    fi
    printf '%s|%s|%s|%s\n' "$module" "$module_name" "$raw_signatures" "$raw_metadata" >> "$signature_manifest"
done < scripts/release-modules.txt

if [ "$module_count" -eq 0 ]; then
    echo "Public API verification found no release modules" >&2
    exit 1
fi

# Rules are explicit and exact; generic signatures are not reduced to erased
# JVM descriptors. Removed or changed declarations make their rules stale.
public_type_count=$(python3 "$project_root/scripts/public_api_surface.py" \
    --policy "$unsupported_api" --manifest "$signature_manifest" --output "$generated")

if [ "$mode" = "--update" ]; then
    cp "$generated" "$baseline"
    printf 'Public API baseline updated: modules=%s public-types=%s file=%s\n' \
        "$module_count" "$public_type_count" "$baseline"
    exit 0
fi

if [ ! -s "$baseline" ]; then
    echo "Reviewed public API baseline is missing: $baseline" >&2
    echo "Generate it explicitly with --update and review the complete diff" >&2
    exit 1
fi

if ! diff -u "$baseline" "$generated"; then
    echo "Public Java surface changed; review it and update the baseline intentionally" >&2
    exit 1
fi

printf 'Public API baseline verified: modules=%s public-types=%s\n' \
    "$module_count" "$public_type_count"
