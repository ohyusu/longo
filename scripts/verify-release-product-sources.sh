#!/usr/bin/env sh

set -eu

if [ "$#" -ne 1 ]; then
    echo "Usage: $0 <source-root>" >&2
    exit 2
fi

source_root=$1
case "$source_root" in
    /*) ;;
    *)
        echo "Source root must be absolute: $source_root" >&2
        exit 2
        ;;
esac
if [ ! -d "$source_root" ]; then
    echo "Source root does not exist: $source_root" >&2
    exit 2
fi

# These are representative owned sources, not generated outputs. Together they
# prevent a clean but incomplete archive from omitting the Agent authority,
# Product Host, either shared-renderer host, the native Provider or its release
# and evaluation boundaries.
required_paths='
LICENSE
NOTICE
pom.xml
longo-api/pom.xml
longo-core/pom.xml
longo-harness/pom.xml
longo-protocol/pom.xml
longo-protocol/README.md
longo-protocol/src/main/java/io/github/ohyusu/longo/protocol/json/StrictJsonReader.java
longo-protocol/src/main/java/io/github/ohyusu/longo/protocol/decode/SelectedCommandReader.java
services/longo-http/pom.xml
services/longo-http/README.md
services/longo-http/src/main/java/io/github/ohyusu/longo/http/SessionHttpServer.java
examples/longo-example-harness/pom.xml
examples/longo-example-harness/README.md
examples/longo-example-harness/src/main/java/io/github/ohyusu/longo/example/harness/EmbeddedOrderAgent.java
models/longo-deepseek/pom.xml
sessions/longo-session-codec/pom.xml
sessions/longo-session-codec/src/main/java/io/github/ohyusu/longo/session/codec/SessionEntryCodec.java
sessions/longo-session-codec/src/main/java/io/github/ohyusu/longo/session/codec/SessionEntryCodecException.java
sessions/longo-session-file/pom.xml
sessions/longo-session-file/src/main/java/io/github/ohyusu/longo/session/file/SessionStorageKey.java
sessions/longo-session-file/src/main/java/io/github/ohyusu/longo/session/file/SessionRecordReader.java
sessions/longo-session-file/src/main/java/io/github/ohyusu/longo/session/file/FileSessionStore.java
product/longo-code/pom.xml
product/longo-app-server/pom.xml
product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/task/CodeProductHost.java
product/longo-product-host/pom.xml
product/longo-web/pom.xml
product/longo-web/src/main/java/io/github/ohyusu/longo/web/LongoWebMain.java
product/clients/prepare-app-client.ts
product/clients/app-client-package.ts
docs/protocol/app-protocol-v2.schema.json
product/clients/protocol/generated/app-protocol.ts
product/clients/protocol/golden/app-protocol-v2-corpus.json
product/clients/typescript/package.json
product/clients/typescript/bun.lock
product/clients/typescript/src/index.ts
product/clients/terminal/package.json
product/clients/terminal/bun.lock
product/clients/terminal/src/main.tsx
product/clients/web/package.json
product/clients/web/bun.lock
product/clients/web/src/app/bootstrap/create-app-runtime.ts
product/clients/desktop/package.json
product/clients/desktop/bun.lock
product/clients/desktop/electron-builder.config.cjs
product/clients/desktop/build/icon.svg
product/clients/desktop/build/icon.png
product/clients/desktop/build/icon.icns
product/clients/desktop/build/icon.ico
product/clients/desktop/main/index.ts
product/clients/desktop/preload/index.ts
packaging/runtime/bin/longo-web
evals/code/README.md
evals/code/deepseek_pair.py
docs/product/LONGO_CODE.zh.md
scripts/package-source-release.sh
scripts/release_source_policy.py
scripts/node-license-notices.ts
scripts/bun-runtime-notices.ts
scripts/read-build-file.ts
scripts/verify-client-license-materials.py
packaging/licenses/node-overrides.json
packaging/licenses/react-devtools-core-7.0.1/LICENSE
packaging/licenses/lru_map-0.4.1/LICENSE
packaging/licenses/lazy-val-1.0.5/UPSTREAM-package.json
packaging/licenses/standard/SPDX-MIT.txt
packaging/licenses/bun-1.3.14/sources.json
packaging/licenses/bun-1.3.14/UPSTREAM-NOTICE.txt
packaging/licenses/bun-1.3.14/JavaScriptCore-COPYING.LIB
scripts/capture-working-tree.py
scripts/public_api_surface.py
scripts/release-artifact-variants.json
scripts/release_artifacts.py
scripts/upload-central-bundle.py
testing/fixtures/release-protocol-consumer/pom.xml
testing/fixtures/release-protocol-consumer/src/main/java/example/protocolconsumer/ProtocolConsumer.java
testing/fixtures/release-protocol-consumer/jpms/module-info.java
testing/fixtures/release-http-consumer/pom.xml
testing/fixtures/release-http-consumer/src/main/java/example/httpconsumer/HttpConsumer.java
testing/fixtures/release-http-consumer/jpms/module-info.java
testing/fixtures/release-openai-consumer/pom.xml
testing/fixtures/release-openai-consumer/OpenAiConsumer.java
testing/fixtures/release-harness-tests-consumer/pom.xml
testing/fixtures/release-harness-tests-consumer/src/test/java/example/harnesstests/HarnessTestsLink.java
scripts/windows-batch-command.ts
'

for required_path in $required_paths; do
    if [ ! -f "$source_root/$required_path" ]; then
        echo "Release source is missing required product input: $required_path" >&2
        exit 1
    fi
done

# The required files above are the complete set of versioned App Protocol exports.
check_single_export() {
    if [ "$#" -ne 1 ]; then
        echo "Release source contains multiple App Protocol exports: $*" >&2
        return 1
    fi
}
check_single_export "$source_root"/docs/protocol/app-protocol-v*.schema.json
check_single_export "$source_root"/product/clients/protocol/golden/app-protocol-v*-corpus.json

# The checker comes from this trusted script directory, not the inspected source tree.
script_dir=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
python3 "$script_dir/verify-client-license-materials.py" "$source_root" --source-tree

printf 'Release product sources verified: root=%s\n' "$source_root"
