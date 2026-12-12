#!/usr/bin/env sh

set -eu

if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [new-verified-output-directory]" >&2
    exit 2
fi

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
verified_output=${1:-}

if [ -n "$verified_output" ]; then
    case "$verified_output" in
        /*) ;;
        *)
            echo "Verified output path must be absolute: $verified_output" >&2
            exit 2
            ;;
    esac
    if [ -e "$verified_output" ] || [ -L "$verified_output" ]; then
        echo "Verified output already exists; refusing to overwrite: $verified_output" >&2
        exit 2
    fi
    if [ ! -d "$(dirname "$verified_output")" ]; then
        echo "Verified output parent must already exist: $(dirname "$verified_output")" >&2
        exit 2
    fi
fi

PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover \
    -s "$project_root/scripts/tests" -p 'test_distribution_output_ownership.py'
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover \
    -s "$project_root/scripts/tests" -p 'test_terminal_distribution_promotion.py'

verification_parent=${TMPDIR:-/tmp}
if [ -n "$verified_output" ]; then
    verification_parent=$(dirname "$verified_output")
fi
verification_root=$(mktemp -d "$verification_parent/longo-product-distribution-verify.XXXXXX")
bundle=$verification_root/longo-code
workspace=$verification_root/workspace

cleanup() {
    case "$verification_root" in
        "$verification_parent"/longo-product-distribution-verify.*)
            rm -rf "$verification_root"
            ;;
        *)
            echo "Refusing to remove unexpected verification path: $verification_root" >&2
            ;;
    esac
}
trap cleanup EXIT HUP INT TERM

mkdir -p "$workspace"

cd "$project_root"
"$project_root/mvnw" -B -ntp clean verify
# Both protocol clients launch Java directly. Resolve their test classpath
# against the App Server reactor just verified in this checkout.
"$project_root/mvnw" -B -ntp -pl :longo-app-server -am -DskipTests install
classpath_file=$verification_root/app-server-test-classpath
"$project_root/mvnw" -B -ntp -q -pl :longo-app-server \
    -DincludeScope=test -Dmdep.outputFile="$classpath_file" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath
app_server_classpath="$project_root/product/longo-app-server/target/test-classes:$project_root/product/longo-app-server/target/classes:$(cat "$classpath_file")"

cd "$project_root/product/clients/typescript"
bun install --frozen-lockfile --ignore-scripts \
    --registry=https://registry.npmjs.org
bun run check
bun test
bun run build

cd "$project_root"
LONGO_CROSS_LANGUAGE=1 \
    LONGO_APP_SERVER_CLASSPATH="$app_server_classpath" \
    bun test product/clients/typescript/test/cross-language.test.ts

cd "$project_root/product/clients/terminal"
bun run prepare:client
bun run check
bun run test

cd "$project_root"
LONGO_TERMINAL_CROSS_LANGUAGE=1 \
    LONGO_APP_SERVER_CLASSPATH="$app_server_classpath" \
    bun test product/clients/terminal/test/cross-language.test.ts

sh "$project_root/scripts/build-terminal-product-distribution.sh" "$bundle"
python3 "$project_root/scripts/verify-client-license-materials.py" "$bundle" --bun-runtime

for terminal_marker in \
    'RUNTIME DELIVERY EVIDENCE' \
    'FINAL RESPONSE' \
    'NO WORKSPACE CHANGE' \
    'ARTIFACT EVIDENCE' \
    'Artifact page disagrees with the terminal evidence' \
    'EXACT ARGUMENTS VERIFIED' \
    'Approval arguments disagree with their SHA-256 evidence' \
    'WORKSPACE PERMISSIONS' \
    'this workspace always' \
    'revoke exactly this permission' \
    '/permissions' \
    'CHANGES NEED VERIFICATION' \
    'Use /verify to recover the exact prior change evidence' \
    'Changed-path query failed' \
    'Shift+Enter/Ctrl+J newline' \
    'Paste rejected because it is not valid UTF-8 text' \
    'Invalid /fork; use /fork [--at N] [--current-model-profile]' \
    'Invalid /artifact; use /artifact <positive artifact number>'
do
    if ! LC_ALL=C grep -a -F -q "$terminal_marker" "$bundle/longo"; then
        echo "Packaged Terminal is missing product behavior: $terminal_marker" >&2
        exit 1
    fi
done

cd "$bundle"
shasum -a 256 -c SHA256SUMS >/dev/null
env -i TERM=xterm-256color PATH=/usr/bin:/bin \
    "$bundle/longo" --help >/dev/null

config_directory=$verification_root/config
if env -i PATH=/usr/bin:/bin \
        LONGO_CONFIG_DIRECTORY="$config_directory" \
        "$bundle/longo" configure \
        --provider anthropic \
        --model unavailable-in-this-product \
        >"$verification_root/unavailable-provider.stdout" \
        2>"$verification_root/unavailable-provider.stderr"; then
    echo "Product unexpectedly accepted an absent Provider pack" >&2
    exit 1
fi
grep -F -q 'Provider pack is not installed: anthropic' \
    "$verification_root/unavailable-provider.stderr"

for available_provider in openai zhipu; do
    case "$available_provider" in
        openai) available_model=gpt-5.6-terra ;;
        zhipu) available_model=glm-5.2 ;;
    esac
    env -i PATH=/usr/bin:/bin \
        LONGO_CONFIG_DIRECTORY="$config_directory" \
        "$bundle/longo" configure \
        --provider "$available_provider" \
        --model "$available_model" \
        >"$verification_root/configure-$available_provider.stdout"
    env -i PATH=/usr/bin:/bin \
        LONGO_CONFIG_DIRECTORY="$config_directory" \
        "$bundle/longo" config show \
        >"$verification_root/config-show-$available_provider.stdout"
    grep -F -q "\"provider\": \"$available_provider\"" \
        "$verification_root/config-show-$available_provider.stdout"
    grep -F -q "\"model\": \"$available_model\"" \
        "$verification_root/config-show-$available_provider.stdout"
done
env -i PATH=/usr/bin:/bin \
    LONGO_CONFIG_DIRECTORY="$config_directory" \
    "$bundle/longo" configure \
    --provider openai-compatible \
    --model compatible-smoke \
    --base-url https://example.invalid/v1 \
    >"$verification_root/configure-openai-compatible.stdout"
env -i PATH=/usr/bin:/bin \
    LONGO_CONFIG_DIRECTORY="$config_directory" \
    "$bundle/longo" config show \
    >"$verification_root/config-show-openai-compatible.stdout"
grep -F -q '"provider": "openai-compatible"' \
    "$verification_root/config-show-openai-compatible.stdout"
grep -F -q '"baseUrl": "https://example.invalid/v1"' \
    "$verification_root/config-show-openai-compatible.stdout"

env -i PATH=/usr/bin:/bin \
    LONGO_CONFIG_DIRECTORY="$config_directory" \
    "$bundle/longo" configure \
    --provider deepseek \
    --model deepseek-v4-flash \
    --reasoning-effort high \
    >"$verification_root/configure.stdout"
env -i PATH=/usr/bin:/bin \
    LONGO_CONFIG_DIRECTORY="$config_directory" \
    "$bundle/longo" config show \
    >"$verification_root/config-show.stdout"
grep -F -q '"provider": "deepseek"' "$verification_root/config-show.stdout"
grep -F -q '"model": "deepseek-v4-flash"' "$verification_root/config-show.stdout"
if grep -E -q 'API_KEY|apiKey|credential' "$config_directory/config.json"; then
    echo "Product configuration persisted a credential-shaped field" >&2
    exit 1
fi
case "$(uname -s)" in
    Darwin)
        config_directory_mode=$(/usr/bin/stat -f '%Lp' "$config_directory")
        config_file_mode=$(/usr/bin/stat -f '%Lp' "$config_directory/config.json")
        ;;
    Linux)
        config_directory_mode=$(stat -c '%a' "$config_directory")
        config_file_mode=$(stat -c '%a' "$config_directory/config.json")
        ;;
    *)
        echo "Unsupported permission-verification platform" >&2
        exit 1
        ;;
esac
if [ "$config_directory_mode" != 700 ] || [ "$config_file_mode" != 600 ]; then
    echo "Product configuration is not owner-only" >&2
    exit 1
fi

doctor_session_directory=$verification_root/doctor-sessions
doctor_credential=non-secret-offline-doctor-shape-smoke
env -i PATH=/usr/bin:/bin \
    LONGO_CONFIG_DIRECTORY="$config_directory" \
    LONGO_SESSION_DIRECTORY="$doctor_session_directory" \
    LONGO_WORKSPACE="$workspace" \
    DEEPSEEK_API_KEY="$doctor_credential" \
    "$bundle/longo" doctor --json \
    >"$verification_root/doctor.json"
grep -F -q '"status": "ready"' "$verification_root/doctor.json"
grep -F -q '"networkRequestPerformed": false' "$verification_root/doctor.json"
grep -F -q '"modelStarted": false' "$verification_root/doctor.json"
grep -F -q '"localSessionStateValidated": true' "$verification_root/doctor.json"
grep -F -q '"credentialStoreReadPerformed": false' "$verification_root/doctor.json"
grep -F -q '"id": "runtime"' "$verification_root/doctor.json"
if grep -F -q "$doctor_credential" "$verification_root/doctor.json"; then
    echo "Product doctor leaked its environment credential" >&2
    exit 1
fi
case "$(uname -s)" in
    Darwin)
        doctor_session_mode=$(/usr/bin/stat -f '%Lp' "$doctor_session_directory")
        ;;
    Linux)
        doctor_session_mode=$(stat -c '%a' "$doctor_session_directory")
        ;;
esac
if [ "$doctor_session_mode" != 700 ]; then
    echo "Product doctor did not initialize owner-only session state" >&2
    exit 1
fi

env -i PATH=/usr/bin:/bin \
    LONGO_CONFIG_DIRECTORY="$config_directory" \
    LONGO_SESSION_DIRECTORY="$doctor_session_directory" \
    LONGO_WORKSPACE="$workspace" \
    "$bundle/longo" doctor --json \
    >"$verification_root/doctor-no-credential.json"
grep -F -q '"status": "attention"' \
    "$verification_root/doctor-no-credential.json"
grep -F -q '"credentialStoreInspectionRequested": false' \
    "$verification_root/doctor-no-credential.json"
grep -F -q '"credentialStoreReadPerformed": false' \
    "$verification_root/doctor-no-credential.json"

if env -i PATH=/usr/bin:/bin \
        "$bundle/runtime/bin/longo-app-server" \
        </dev/null >"$verification_root/missing-provider.stdout" \
        2>"$verification_root/missing-provider.stderr"; then
    echo "Product Runtime unexpectedly started without provider configuration" >&2
    exit 1
fi
if ! grep -F -q 'LONGO_PROVIDER is required' \
        "$verification_root/missing-provider.stderr"; then
    echo "Missing-provider failure was not actionable" >&2
    exit 1
fi

if env -i PATH=/usr/bin:/bin \
        LONGO_PROVIDER=anthropic \
        LONGO_MODEL=unavailable-in-this-product \
        ANTHROPIC_API_KEY=non-secret-offline-construction-smoke \
        LONGO_WORKSPACE="$workspace" \
        "$bundle/runtime/bin/longo-app-server" \
        </dev/null >"$verification_root/unavailable-runtime.stdout" \
        2>"$verification_root/unavailable-runtime.stderr"; then
    echo "Runtime unexpectedly accepted an absent Provider pack" >&2
    exit 1
fi
grep -F -q 'Provider pack is not installed: anthropic' \
    "$verification_root/unavailable-runtime.stderr"

for available_provider in openai zhipu; do
    case "$available_provider" in
        openai)
            available_model=gpt-5.6-terra
            available_key=OPENAI_API_KEY
            ;;
        zhipu)
            available_model=glm-5.2
            available_key=ZHIPU_API_KEY
            ;;
    esac
    env -i \
        PATH=/usr/bin:/bin \
        JAVA_HOME=/compileflow/product-bundle-does-not-use-java-home \
        LONGO_PROVIDER="$available_provider" \
        LONGO_MODEL="$available_model" \
        "$available_key"=non-secret-offline-construction-smoke \
        LONGO_WORKSPACE="$workspace" \
        "$bundle/runtime/bin/longo-app-server" \
        </dev/null >"$verification_root/runtime-$available_provider.stdout"
done

env -i \
    PATH=/usr/bin:/bin \
    JAVA_HOME=/compileflow/product-bundle-does-not-use-java-home \
    LONGO_PROVIDER=openai-compatible \
    LONGO_MODEL=compatible-smoke \
    LONGO_BASE_URL=https://example.invalid/v1 \
    OPENAI_COMPATIBLE_API_KEY=non-secret-offline-construction-smoke \
    LONGO_WORKSPACE="$workspace" \
    "$bundle/runtime/bin/longo-app-server" \
    </dev/null >"$verification_root/runtime-openai-compatible.stdout"

env -i \
    PATH=/usr/bin:/bin \
    JAVA_HOME=/compileflow/product-bundle-does-not-use-java-home \
    LONGO_PROVIDER=deepseek \
    LONGO_MODEL=deepseek-v4-pro \
    DEEPSEEK_API_KEY=non-secret-offline-construction-smoke \
    LONGO_WORKSPACE="$workspace" \
    "$bundle/runtime/bin/longo-app-server" \
    </dev/null >/dev/null

cd "$project_root/product/clients/terminal"
resource_budget_report=$verification_root/resource-budget.json
if ! LONGO_PROVIDER=deepseek \
        LONGO_MODEL=deepseek-v4-pro \
        DEEPSEEK_API_KEY=non-secret-offline-construction-smoke \
        LONGO_WORKSPACE="$workspace" \
        LONGO_BUNDLED_RUNTIME="$bundle/runtime/bin/longo-app-server" \
        bun run verify:distribution-budget >"$resource_budget_report"; then
    cat "$resource_budget_report"
    exit 1
fi
cat "$resource_budget_report"

product_protocol_report=$verification_root/product-protocol-smoke.json
if ! LONGO_BUNDLED_RUNTIME="$bundle/runtime/bin/longo-app-server" \
        bun run verify:product-distribution >"$product_protocol_report"; then
    cat "$product_protocol_report"
    exit 1
fi
cat "$product_protocol_report"

bundle_bytes=$(du -sk "$bundle" | awk '{ print $1 * 1024 }')
jre_bytes=$(du -sk "$bundle/runtime/jre" | awk '{ print $1 * 1024 }')
printf 'Unsigned multi-Provider terminal bundle verified without user Java/Node/Bun: bundle_bytes=%s jre_bytes=%s\n' \
    "$bundle_bytes" "$jre_bytes"
if [ -n "$verified_output" ]; then
    python3 "$project_root/scripts/publish-new-directory.py" "$bundle" "$verified_output"
    printf '%s\n' "Verified product bundle promoted to $verified_output"
fi
