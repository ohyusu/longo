#!/usr/bin/env sh

set -eu

if [ "$#" -ne 1 ]; then
    echo "Usage: $0 <new-output-directory>" >&2
    exit 2
fi

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
destination=$1
case "$destination" in
    /*) ;;
    *) destination=$(pwd -P)/$destination ;;
esac

if [ -e "$destination" ] || [ -L "$destination" ]; then
    echo "Distribution output already exists; refusing to overwrite: $destination" >&2
    exit 2
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/jlink" ]; then
    echo "JAVA_HOME must select a JDK 17 distribution containing jlink" >&2
    exit 1
fi
if [ "$("$JAVA_HOME/bin/java" -version 2>&1 | awk -F\" '/version/ { print $2; exit }' | cut -d. -f1)" != "17" ]; then
    echo "The distribution gate requires JDK 17" >&2
    exit 1
fi
if ! command -v bun >/dev/null 2>&1 || [ "$(bun --version)" != "1.3.14" ]; then
    echo "Bun 1.3.14 is required to compile the terminal executable" >&2
    exit 1
fi
if [ ! -x "$project_root/mvnw" ]; then
    echo "The repository Maven wrapper is required to assemble Runtime libraries" >&2
    exit 1
fi
if ! command -v unzip >/dev/null 2>&1; then
    echo "unzip is required to verify Runtime class coverage" >&2
    exit 1
fi

if ! command -v python3 >/dev/null 2>&1; then
    echo "Python 3 is required to publish a new distribution directory" >&2
    exit 1
fi
output_parent=$(dirname "$destination")
mkdir -p "$output_parent"
build_root=$(mktemp -d "$output_parent/.longo-distribution-build.XXXXXX")
trap 'rm -rf "$build_root"' 0
trap 'exit 130' HUP INT TERM
output_directory=$build_root/bundle

cd "$project_root"
project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
case "$project_version" in
    ''|*[!A-Za-z0-9._+-]*)
        echo "Maven returned an invalid project version: $project_version" >&2
        exit 1
        ;;
esac
"$project_root/mvnw" -q -pl :longo-app-server,:longo-session-file -am install -DskipTests

for module in longo-app-server longo-core longo-session-file; do
    "$project_root/mvnw" -q -pl ":$module" \
        org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
        -DincludeScope=runtime \
        -Dmdep.outputFile="$build_root/$module.classpath"
done

cd "$project_root/product/clients/terminal"
bun run prepare:client
bun run check
bun run build:standalone

mkdir -p "$output_directory/runtime/bin" "$output_directory/runtime/lib"
cp "$project_root/product/clients/terminal/dist/longo" "$output_directory/longo"
# This bundle exercises the deterministic golden Host, not Provider execution.
cp "$project_root/testing/fixtures/terminal-distribution/longo-app-server" \
    "$output_directory/runtime/bin/longo-app-server"
cp "$project_root/LICENSE" "$project_root/NOTICE" "$output_directory/"

for classpath_file in "$build_root"/*.classpath; do
    tr ':' '\n' < "$classpath_file" | while IFS= read -r dependency \
            || [ -n "$dependency" ]; do
        if [ -n "$dependency" ]; then
            cp "$dependency" "$output_directory/runtime/lib/"
        fi
    done
done
cp "$project_root/product/longo-app-server/target/longo-app-server-$project_version.jar" \
    "$output_directory/runtime/lib/"
cp "$project_root/testing/longo-testkit/target/longo-testkit-$project_version.jar" \
    "$output_directory/runtime/lib/"
cp "$project_root/longo-core/target/longo-core-$project_version.jar" \
    "$output_directory/runtime/lib/"
cp "$project_root/sessions/longo-session-file/target/longo-session-file-$project_version.jar" \
    "$output_directory/runtime/lib/"
"$JAVA_HOME/bin/jar" --create \
    --file "$output_directory/runtime/lib/longo-app-server-golden-fixture.jar" \
    -C "$project_root/product/longo-app-server/target/test-classes" .

require_class() {
    required_class=$1
    found=false
    for runtime_jar in "$output_directory"/runtime/lib/*.jar; do
        if unzip -Z1 "$runtime_jar" \
                | grep -F -x -q "$required_class"; then
            found=true
            break
        fi
    done
    if [ "$found" != true ]; then
        echo "Distribution is missing required class: $required_class" >&2
        exit 1
    fi
}

require_class io/github/ohyusu/longo/appserver/LongoAppServerMain.class
require_class io/github/ohyusu/longo/appserver/AppServerGoldenProductHost.class
require_class io/github/ohyusu/longo/core/AgentRunners.class
require_class io/github/ohyusu/longo/testkit/ScriptedModel.class
require_class io/github/ohyusu/longo/session/file/FileSessionStore.class
require_class io/github/ohyusu/longo/session/codec/SessionEntryCodec.class
require_class tools/jackson/core/JacksonException.class

"$JAVA_HOME/bin/jlink" \
    --add-modules java.base,java.logging,java.management,java.naming,java.net.http,java.sql,java.xml,jdk.crypto.ec \
    --strip-debug \
    --no-header-files \
    --no-man-pages \
    --compress=2 \
    --generate-cds-archive \
    --output "$output_directory/runtime/jre"

chmod 0755 "$output_directory/longo" \
    "$output_directory/runtime/bin/longo-app-server"

cd "$output_directory"
find . -type f ! -name SHA256SUMS -print \
    | LC_ALL=C sort \
    | while IFS= read -r artifact; do
        shasum -a 256 "$artifact"
    done > SHA256SUMS

cd "$project_root"
python3 scripts/publish-new-directory.py "$output_directory" "$destination"
printf '%s\n' "Distribution smoke bundle assembled at $destination"
