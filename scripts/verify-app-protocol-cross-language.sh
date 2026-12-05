#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)

if ! command -v npx >/dev/null 2>&1; then
    echo "npx is required for the pinned Java/TypeScript protocol gate" >&2
    exit 1
fi
if [ ! -x "$project_root/mvnw" ]; then
    echo "The repository Maven wrapper is required for the Java/TypeScript protocol gate" >&2
    exit 1
fi

cd "$project_root"
run_maven() {
    if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
        "$project_root/mvnw" "-Dmaven.repo.local=$MAVEN_REPO_LOCAL" "$@"
    else
        "$project_root/mvnw" "$@"
    fi
}
# Build the exact current App Server classes and dependencies. The protocol
# child below is launched by `java` directly so Maven plugin thread cleanup
# cannot change the observed App Server process-lifetime contract.
run_maven -B -ntp -q -pl :longo-app-server -am \
    -DskipTests -Dspotless.check.skip=true install
classpath_file=$(mktemp "${TMPDIR:-/tmp}/longo-app-server-cp.XXXXXX")
trap 'rm -f "$classpath_file"' EXIT HUP INT TERM
run_maven -B -ntp -q -pl :longo-app-server \
    -DincludeScope=test -Dmdep.outputFile="$classpath_file" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath
app_server_classpath="$project_root/product/longo-app-server/target/test-classes:$project_root/product/longo-app-server/target/classes:$(cat "$classpath_file")"
LONGO_CROSS_LANGUAGE=1 \
    LONGO_APP_SERVER_CLASSPATH="$app_server_classpath" \
    sh -c 'project=$1; shift; cd "$project/product/clients/typescript" && exec npx --yes bun@1.3.14 test test/cross-language.test.ts "$@"' \
    sh "$project_root" "$@"

printf '%s\n' 'Java/TypeScript app-protocol process gate verified: tests=passed'
