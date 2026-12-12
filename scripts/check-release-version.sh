#!/usr/bin/env sh

set -eu

expected_version=${1:-}
project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"
project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version) || {
    status=$?
    printf 'Unable to determine the Maven project version (exit %s)\n' "$status" >&2
    if [ -n "$project_version" ]; then
        printf '%s\n' "$project_version" >&2
    fi
    exit "$status"
}

if [ -z "$project_version" ]; then
    echo "Unable to determine the Maven project version" >&2
    exit 1
fi

if [ -n "$expected_version" ] && [ "$project_version" != "$expected_version" ]; then
    echo "Release tag/version mismatch: expected $expected_version, POM has $project_version" >&2
    exit 1
fi

case "$project_version" in
    *-SNAPSHOT)
        if [ "${ALLOW_SNAPSHOT_RELEASE:-0}" != "1" ]; then
            echo "Release candidates must not use a SNAPSHOT version: $project_version" >&2
            exit 1
        fi
        ;;
esac

printf 'Release version: %s\n' "$project_version"
