#!/usr/bin/env sh

set -eu

case "$#:${1-}:${2-}" in
    "2:--no-open:--startup-frame=json"|"2:--startup-frame=json:--no-open")
        :
        ;;
    "3:--no-open:--startup-frame=json"|"3:--startup-frame=json:--no-open")
        case "${3-}" in
            --parent-pid=) echo "Invalid parent pid" >&2; exit 2 ;;
            --parent-pid=*) parent_pid=${3#--parent-pid=}; case "$parent_pid" in
                *[!0-9]*) echo "Invalid parent pid" >&2; exit 2 ;;
                *) : ;;
            esac ;;
            *) echo "Usage: run-source-web-host.sh --no-open --startup-frame=json [--parent-pid=<pid>] | --provider-status=json" >&2; exit 2 ;;
        esac
        ;;
    "1:--provider-status=json:") : ;;
    *)
        echo "Usage: run-source-web-host.sh --no-open --startup-frame=json [--parent-pid=<pid>] | --provider-status=json" >&2
        exit 2
        ;;
esac

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)

case "${LONGO_EXECUTION_MODE-local}" in
    local)
        product_profile=-Pmanaged-product,desktop-product-providers
        product_host_class=io.github.ohyusu.longo.producthost.LongoCodeProductHost
        ;;
    managed)
        product_profile=-Pmanaged-product,desktop-product-providers
        product_host_class=io.github.ohyusu.longo.producthost.session.ManagedSessionProductHost
        ;;
    *) echo "LONGO_EXECUTION_MODE must be local or managed" >&2; exit 2 ;;
esac

# Match the distribution's single product dependency graph and Provider manifest.
LONGO_AVAILABLE_PROVIDERS=deepseek,openai,openai-compatible,zhipu
export LONGO_AVAILABLE_PROVIDERS

# Keep the source launcher aligned with the Electron child-process boundary.
# Some shell/Maven combinations preserve an inherited empty variable even
# when the parent deleted it; Java treats presence (including empty) as a
# credential and correctly rejects that ambiguous state.
if [ "${LONGO_CREDENTIAL_STATE-}" = "missing-v1" ]; then
    unset DEEPSEEK_API_KEY OPENAI_API_KEY OPENAI_COMPATIBLE_API_KEY ZHIPU_API_KEY ANTHROPIC_API_KEY
fi

# Source-only Desktop seam. Rebuild and install the complete upstream reactor
# before starting the Host. Running only process-resources in the Web module can
# otherwise combine the current Renderer with stale App Protocol bytecode from
# the local Maven repository, which turns a valid source checkout into a
# fail-closed startup. Keep build output away from stdout: Electron requires the
# Java startup frame to be the first stdout line.
"$project_root/mvnw" \
    -q \
    -Dstyle.color=never \
    -Djansi.force=false \
    -f "$project_root/pom.xml" \
    "$product_profile" \
    -pl :longo-web \
    -am \
    -DskipTests \
    install \
    1>&2

# The execution authority must run in its own real Java classpath. exec:java
# hides Product bytes in Maven's class loader, which cannot be used to freeze
# the application artifact or compile native Durable process code.
classpath_file=$(mktemp "${TMPDIR:-/tmp}/longo-product-classpath.XXXXXX")
trap 'rm -f "$classpath_file"' 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
"$project_root/mvnw" \
    -q \
    -Dstyle.color=never \
    -Djansi.force=false \
    -f "$project_root/pom.xml" \
    "$product_profile" \
    -pl :longo-web \
    -DincludeScope=runtime \
    -Dmdep.regenerateFile=true \
    "-Dmdep.outputFile=$classpath_file" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    1>&2
runtime_classpath=$(cat "$classpath_file")
if [ -z "$runtime_classpath" ]; then
    echo "Source Product runtime dependency classpath is empty" >&2
    exit 1
fi
rm -f "$classpath_file"
trap - 0 HUP INT TERM
if [ -n "${JAVA_HOME-}" ]; then
    java_command="$JAVA_HOME/bin/java"
else
    java_command=java
fi
exec "$java_command" \
    -Xms16m -Xmx4g -XX:+UseSerialGC -XX:TieredStopAtLevel=1 \
    -Dfile.encoding=UTF-8 -Djava.awt.headless=true \
    "-Dlongo.appserver.host=$product_host_class" \
    -Dlongo.appserver.statusHost=io.github.ohyusu.longo.producthost.LongoCodeProductHost \
    -cp "$project_root/product/longo-web/target/classes:$runtime_classpath" \
    io.github.ohyusu.longo.web.LongoWebMain \
    "$@"
