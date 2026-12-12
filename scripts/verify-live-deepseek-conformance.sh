#!/usr/bin/env sh

set -eu

if [ "$#" -ne 0 ]; then
    echo "Usage: $0" >&2
    exit 2
fi
if [ "${LONGO_ALLOW_PAID_DEEPSEEK_LIVE_TEST:-}" != "true" ]; then
    echo "Set LONGO_ALLOW_PAID_DEEPSEEK_LIVE_TEST=true to authorize three paid live requests" >&2
    exit 2
fi
if [ -z "${DEEPSEEK_API_KEY:-}" ]; then
    echo "DEEPSEEK_API_KEY is required; load a rotated key from a secret manager" >&2
    exit 2
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    echo "JAVA_HOME must select JDK 17 or newer" >&2
    exit 2
fi
java_major=$("$JAVA_HOME/bin/java" -version 2>&1 \
    | awk -F\" '/version/ { print $2; exit }' \
    | cut -d. -f1)
if [ "$java_major" -lt 17 ]; then
    echo "JAVA_HOME must select JDK 17 or newer" >&2
    exit 2
fi

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"
model=${LONGO_DEEPSEEK_MODEL:-deepseek-flash}
case "$model" in
    deepseek-flash|deepseek-v4-flash|deepseek-v4-pro) ;;
    *)
        echo "LONGO_DEEPSEEK_MODEL must be deepseek-flash, deepseek-v4-flash, or deepseek-v4-pro" >&2
        exit 2
        ;;
esac

python_bin=${PYTHON:-python3}
execution=$("$python_bin" -c 'import uuid; print(uuid.uuid4().hex)')
not_before=$("$python_bin" -c 'import time; print(time.time())')
"$project_root/mvnw" -B -ntp -pl :longo-product-host -am \
    -Pmanaged-product,live-providers \
    "-Dlongo.live.execution=$execution" \
    -Dspotless.check.skip=true \
    -Dtest=__NoUnitTests__ \
    -Dsurefire.failIfNoSpecifiedTests=false \
    '-Dit.test=DeepSeekProductLiveIT#liveThinkingTextBoundary+liveThinkingToolContinuationBoundary' \
    verify

report=$project_root/product/longo-product-host/target/failsafe-reports/TEST-io.github.ohyusu.longo.producthost.DeepSeekProductLiveIT.xml
"$python_bin" scripts/check_conformance_evidence.py deepseek "$report" "$model" "$execution" "$not_before"
printf 'DeepSeek live Product conformance verified: model=%s boundaries=2 requests=3 secret_retained=no\n' "$model"
