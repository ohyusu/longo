#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

reject_matches() {
    ownership_message=$1
    shift
    if rg -n "$@"; then
        printf '%s\n' "$ownership_message" >&2
        exit 1
    else
        ownership_scan_status=$?
        if [ "$ownership_scan_status" -ne 1 ]; then
            printf 'Provider ownership scan failed (%s): %s\n' \
                "$ownership_scan_status" "$ownership_message" >&2
            exit "$ownership_scan_status"
        fi
    fi
}

for module in \
    longo-api \
    longo-core \
    longo-harness
do
    if [ ! -f "$module/pom.xml" ] || [ ! -d "$module/src/main" ]; then
        echo "Provider ownership target is missing: $module" >&2
        exit 1
    fi
    reject_matches \
        "$module must remain independent of Provider frameworks and SDKs" \
        'org\.springframework\.ai|com\.openai|ToolCallingAdvisor|ChatClient' \
        "$module/pom.xml" "$module/src/main"
done

if ! rg -q '<artifactId>longo-deepseek</artifactId>' \
        product/longo-product-host/pom.xml; then
    echo 'The current Product Host provider route must consume the independent DeepSeek model artifact' >&2
    exit 1
fi
reject_matches \
    'DeepSeek protocol implementation must remain owned by its model adapter' \
    'class DeepSeek(ChatCompletions)?Model|class DeepSeekModel' \
    product/longo-product-host/src/main

reject_matches \
    'The Spring AI bridge must not own an Agent or Tool loop' \
    'org\.springframework\.ai\.chat\.client|ToolCallingAdvisor|ToolCallingManager' \
    models/longo-spring-ai/src/main

reject_matches \
    'The native OpenAI adapter must not depend on Spring AI' \
    'org\.springframework\.ai' \
    models/longo-openai/pom.xml \
    models/longo-openai/src/main

if ! grep -q '<artifactId>spring-ai-model</artifactId>' \
        models/longo-spring-ai/pom.xml \
    || ! awk '
        /<dependency>/ { dependency = "" }
        { dependency = dependency $0 "\n" }
        /<\/dependency>/ {
            if (dependency ~ /<artifactId>spring-ai-(openai|anthropic)<\/artifactId>/) {
                if (dependency !~ /<scope>test<\/scope>/) invalid = 1
            }
        }
        END { exit invalid }
    ' models/longo-spring-ai/pom.xml
then
    echo "The Spring AI bridge must depend only on the provider-neutral model API at runtime" >&2
    exit 1
fi


reject_matches \
    'The Anthropic Product pack must remain the Anthropic bridge, not a second OpenAI path' \
    'spring-ai-openai|OpenAiChatModel|OpenAiProductProviderFactory' \
    product/provider-packs/longo-product-provider-anthropic/pom.xml \
    product/provider-packs/longo-product-provider-anthropic/src/main

if ! grep -q '\.maxRetries(0)' \
        product/provider-packs/longo-product-provider-openai/src/main/java/io/github/ohyusu/longo/product/provider/openai/OpenAiProductProviderFactory.java \
    || ! grep -q '\.maxRetries(0)' \
        product/provider-packs/longo-product-provider-anthropic/src/main/java/io/github/ohyusu/longo/product/provider/anthropic/AnthropicProductProviderFactory.java \
    || ! grep -q '\.maxRetries(0)' \
        product/provider-packs/longo-product-provider-zhipu/src/main/java/io/github/ohyusu/longo/product/provider/zhipu/ZhipuProductProviderFactory.java
then
    echo "First-party Provider packs must explicitly disable SDK retries" >&2
    exit 1
fi

printf '%s\n' \
    'Provider ownership verified: real framework sources scanned fail-closed; adapters and Product packs own provider decisions; first-party SDK retries disabled'
