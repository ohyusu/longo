#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

fail() {
    echo "Repository boundary violation: $1" >&2
    exit 1
}

command -v rg >/dev/null 2>&1 || fail 'ripgrep (rg) is required to verify repository boundaries'

# The root reactor declares current modules, including inactive profiles.
# Evidence snapshots and independent consumer POMs are not reactor members.
module_paths=$(sed -n \
    's#^[[:space:]]*<module>\([^<][^<]*\)</module>[[:space:]]*$#\1#p' \
    pom.xml | LC_ALL=C sort -u)
[ -n "$module_paths" ] || fail 'root POM declares no reactor modules'
for module_path in $module_paths; do
    module_pom="$module_path/pom.xml"
    [ -f "$module_pom" ] || fail "reactor module path has no POM: $module_path"
done

module_poms=$(printf '%s\n' "$module_paths" | sed 's#$#/pom.xml#')
source_roots="$module_paths
product/clients
testing/fixtures
evals
scripts
.github"

empty_directories=$(find $source_roots \
    \( -path '*/target' -o -path '*/node_modules' -o -path '*/dist' -o -path '*/.app-client' -o -path '*/.app-client-cache' -o -path '*/.app-client-prepare.lock' -o -path '*/.app-client-stage-*' -o -path '*/test-results' -o -path '*/playwright-report' -o -path '*/blob-report' -o -path '*/storybook-static' -o -path '*/release' -o -path 'product/clients/desktop/release-*' \) -prune \
    -o -type d -empty -print)
if [ -n "$empty_directories" ]; then
    fail "source tree contains empty directories:\n$empty_directories"
fi

generic_packages=$(find $source_roots \
    \( -path './.git' -o -path '*/target' -o -path '*/node_modules' -o -path '*/dist' -o -path '*/.app-client' -o -path '*/.app-client-cache' -o -path '*/.app-client-prepare.lock' -o -path '*/.app-client-stage-*' -o -path '*/test-results' -o -path '*/playwright-report' -o -path '*/blob-report' -o -path '*/storybook-static' -o -path '*/release' -o -path 'product/clients/desktop/release-*' \) -prune \
    -o -type d \( -name internal -o -name impl -o -name util -o -name utils -o -name support -o -name misc -o -name spi \) -print)
if [ -n "$generic_packages" ]; then
    fail "project-owned package trees must use semantic owners, not generic visibility/helper names:\n$generic_packages"
fi
if rg -n '^package io\.github\.ohyusu\.longo\..*\.(internal|impl|util|utils|support|misc|spi)([.;])' \
        --glob '*.java' --glob '!**/target/**' --glob '!**/node_modules/**' --glob '!**/dist/**' --glob '!**/.app-client/**' --glob '!**/.app-client-cache/**' --glob '!**/.app-client-prepare.lock/**' --glob '!**/.app-client-stage-*/**' $source_roots >/dev/null; then
    fail 'Java source packages must use domain-specific semantic namespaces'
fi

require_java_owner() {
    source_file=$1
    expected_package=$2
    [ -f "$source_file" ] || fail "semantic owner source is missing: $source_file"
    rg -F -x -q "package $expected_package;" "$source_file" \
        || fail "semantic owner regressed: $source_file must remain in $expected_package"
}

for ownership in \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/LongoCodeProductHost.java|io.github.ohyusu.longo.producthost' \
    'longo-harness/src/main/java/io/github/ohyusu/longo/harness/context/ContextContributor.java|io.github.ohyusu.longo.harness.context' \
    'longo-harness/src/main/java/io/github/ohyusu/longo/harness/model/StepModelSelector.java|io.github.ohyusu.longo.harness.model' \
    'longo-harness/src/main/java/io/github/ohyusu/longo/harness/tool/ToolProvider.java|io.github.ohyusu.longo.harness.tool' \
    'longo-harness/src/main/java/io/github/ohyusu/longo/harness/step/HarnessStepSnapshot.java|io.github.ohyusu.longo.harness.step' \
    'longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/input/SessionInputInbox.java|io.github.ohyusu.longo.harness.session.input' \
    'integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/binding/DurableAgentBindingIdentity.java|io.github.ohyusu.longo.durable.binding' \
    'integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/effect/DurableToolExecutor.java|io.github.ohyusu.longo.durable.effect' \
    'integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/protocol/DurableAgentFrame.java|io.github.ohyusu.longo.durable.protocol' \
    'integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/runtime/DurableAgentRun.java|io.github.ohyusu.longo.durable.runtime' \
    'longo-governance/src/main/java/io/github/ohyusu/longo/governance/manifest/ApplicationManifest.java|io.github.ohyusu.longo.governance.manifest' \
    'longo-governance/src/main/java/io/github/ohyusu/longo/governance/attestation/FileStepAttestor.java|io.github.ohyusu.longo.governance.attestation' \
    'longo-governance/src/main/java/io/github/ohyusu/longo/governance/policy/ToolPolicyAdmissionGate.java|io.github.ohyusu.longo.governance.policy' \
    'product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/protocol/AppProtocol.java|io.github.ohyusu.longo.appserver.protocol' \
    'product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/runtime/AppServerRuntime.java|io.github.ohyusu.longo.appserver.runtime' \
    'product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/session/CodeSessionSummary.java|io.github.ohyusu.longo.appserver.session' \
    'product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/task/CodeProductHost.java|io.github.ohyusu.longo.appserver.task' \
    'product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/store/ProductStateStore.java|io.github.ohyusu.longo.appserver.store' \
    'product/longo-code/src/main/java/io/github/ohyusu/longo/code/evidence/CodeRunOutcome.java|io.github.ohyusu.longo.code.evidence' \
    'product/longo-code/src/main/java/io/github/ohyusu/longo/code/workspace/CodeWorkspace.java|io.github.ohyusu.longo.code.workspace' \
    'product/longo-code/src/main/java/io/github/ohyusu/longo/code/execution/CommandRunner.java|io.github.ohyusu.longo.code.execution' \
    'product/longo-code/src/main/java/io/github/ohyusu/longo/code/context/RepositoryInstructionsContextContributor.java|io.github.ohyusu.longo.code.context' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/configuration/ProductHostConfiguration.java|io.github.ohyusu.longo.producthost.configuration' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/provider/ProductProviderFactory.java|io.github.ohyusu.longo.producthost.provider' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/ProductSessionStore.java|io.github.ohyusu.longo.producthost.session' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/context/ProductPromptResolver.java|io.github.ohyusu.longo.producthost.context' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/workspace/ProductWorkspaceReferenceCatalog.java|io.github.ohyusu.longo.producthost.workspace' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/evidence/ProductRunEvidenceStore.java|io.github.ohyusu.longo.producthost.evidence' \
    'product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/state/ProductUiStateStore.java|io.github.ohyusu.longo.producthost.state'; do
    source_file=${ownership%%|*}
    expected_package=${ownership#*|}
    require_java_owner "$source_file" "$expected_package"
done

durable_main=integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable
if rg -n 'com\.alibaba\.compileflow\.durable\.jdbc([.;])' --glob '*.java' "$durable_main" >/dev/null; then
    fail 'Agent storage must own its connection cleanup; native admission uses the documented PostgreSQL integration'
fi
for admission_value in DurableAgentCommand DurableAgentReceipt DurableAgentSubmission \
    DurableAgentBackgroundJob DurableAgentNotification DurableAgentProtocolException; do
    admission_source="$durable_main/admission/$admission_value.java"
    require_java_owner "$admission_source" io.github.ohyusu.longo.durable.admission
    if rg -n 'java\.sql\.|javax\.sql\.|io\.github\.ohyusu\.longo\.durable\.postgres\.|com\.alibaba\.compileflow\.durable\.(postgres|spi|runtime)\.' \
            "$admission_source" >/dev/null; then
        fail "application admission values must not depend on provider or native runtime internals: $admission_source"
    fi
done
if rg -n 'DefaultDurableProcessEngine|DurableStore\.NewRun' "$durable_main/DurableAgentService.java" >/dev/null; then
    fail 'Agent service must prepare a native start value without downcasting the engine or exposing Store.NewRun'
fi

retired_product_host_name='ProductCode''TaskFactory'
if rg -n "\\b${retired_product_host_name}\\b" \
        --glob '*.java' --glob '*.ts' --glob '*.sh' --glob 'META-INF/services/*' \
        --glob '!**/target/**' --glob '!**/node_modules/**' --glob '!**/dist/**' --glob '!**/.app-client/**' --glob '!**/.app-client-cache/**' --glob '!**/.app-client-prepare.lock/**' --glob '!**/.app-client-stage-*/**' $source_roots >/dev/null; then
    fail 'retired task-factory implementation naming must not return; use the Product Host owner'
fi

retired_appserver_host_property='longo.appserver.''factory'
retired_golden_host_name='AppServerGoldenTask''Factory'
if rg -F -n "$retired_appserver_host_property" \
        --glob '*.java' --glob '*.ts' --glob '*.sh' \
        --glob '!**/target/**' --glob '!**/node_modules/**' --glob '!**/dist/**' --glob '!**/.app-client/**' --glob '!**/.app-client-cache/**' --glob '!**/.app-client-prepare.lock/**' --glob '!**/.app-client-stage-*/**' $source_roots >/dev/null \
        || rg -n "\\b${retired_golden_host_name}\\b" \
        --glob '*.java' --glob 'META-INF/services/*' \
        --glob '!**/target/**' --glob '!**/node_modules/**' --glob '!**/dist/**' --glob '!**/.app-client/**' --glob '!**/.app-client-cache/**' --glob '!**/.app-client-prepare.lock/**' --glob '!**/.app-client-stage-*/**' $source_roots >/dev/null; then
    fail 'App Server selection must use Product Host naming rather than the retired factory vocabulary'
fi

for git_boundary_source in \
    product/longo-code/src/main/java/io/github/ohyusu/longo/code/workspace/WorkspaceEvidence.java \
    product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/workspace/ProductHostInfoProbe.java \
    product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/workspace/ProductManagedWorktreeService.java \
    product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/delivery/ProductGitDeliveryService.java; do
    rg -F -q 'GitProcessBoundary.isolate' "$git_boundary_source" \
        || fail "automatic Git process bypasses the shared isolated environment: $git_boundary_source"
    rg -F -q 'GitProcessBoundary.requireNoExecutableFilters' "$git_boundary_source" \
        || fail "automatic Git process bypasses executable-filter admission: $git_boundary_source"
done

if rg -n 'io\.github\.ohyusu\.longo\.(harness\.(ContextContributor|StepModelSelector|ToolProvider|CanonicalProviderRequestEvidence|ContributionRegistration|ContributionRequirement|HarnessStepAdmissionGate|HarnessStepContext|HarnessStepMaterializer|HarnessStepSnapshot|ContributionIdentity|StepDigests|StepDraft|StepMaterializationException|StepProblem)|harness\.session\.(SessionInputInbox|SessionInputItem|SessionInputMutationOutcome|SessionInputMutationResult|SessionInputPlacement|SessionInputStatus|InMemorySessionInputInbox)|durable\.(DurableAgentBindingIdentity|DurableToolExecutor|DurableAgentActionBridge|DurableAgentRun|DurableAgentCodec|DurableAgentProcess|DurableAgentFrame|DurableAgentOutcome|DurableAgentResult|DurableAgentRunLimitsCodec|DurableAgentStateCodec|DurableStepEvidence)|governance\.(ApplicationManifest|StepAttestationAdmissionGate|CanonicalDigests|FileStepAttestor|GovernanceSnapshotRecorder|ManifestAgent|ManifestProblem|ManifestTool|ManifestVerification|ManifestVerifier|ManifestViolationException|ToolContractDigests|ToolPolicyAdmissionGate)|appserver\.(AppProtocol|AppProtocolSchema|ProtocolJson|ProtocolTransport|ApprovalBroker|CodeApprovalReceipt|CodeRunEvidenceProjection|RunEventProjector|SessionApprovalGrants|CodeSessionSummary|CodeProductHost|ProductStateStore)|code\.(ArtifactStore|CodeDigests|CodeJson|CodeWorkspace|CommandSettlement|CommandTool|ExecutionBackend|FaultInjector|OciContainerExecutionBackend|PatchJournal|ProjectBaseline|RepositoryInstructionsContextContributor|WorkspaceEnvironmentContextContributor|WorkspaceEvidence|WorkspaceIgnoreSnapshot|WorkspacePaths|WorkspaceReferenceService|WorkspaceTools|CodeArtifactPage|CodeDeliveryRecoveryState|CodeRunOutcome|CodeWorkspaceDiffEntry)|producthost\.(ProductArtifactIngressStore|ToolResultCompactionProjector|ProviderContinuationIsolationProjector|ProductDeliveryRecoveryStore|ProductProjectApprovalGrantStore|ProductPromptResolver|ProductRecoveryContextContributor|ProductReviewReferenceResolver|ProductRunEvidenceStore|ProductSessionStore|ProductSessionInputInbox|ProductSessionTitle|ProductSkillRegistry|ToolLoopGuidanceProjector|ProductUiStateStore|ProductHostInfoProbe|ProductWorkspaceReferenceCatalog|ProductHostConfiguration|ProductProviderFactory))' \
        --glob '*.java' --glob '!**/target/**' $source_roots >/dev/null; then
    fail 'semantic package migration must not retain legacy Java type names'
fi

for provider_pack in anthropic openai zhipu; do
    provider_service="product/provider-packs/longo-product-provider-$provider_pack/src/main/resources/META-INF/services/io.github.ohyusu.longo.producthost.provider.ProductProviderFactory"
    [ -s "$provider_service" ] || fail "Provider pack must advertise the semantic Provider service: $provider_service"
done

for module_pom in $module_poms; do
    artifact_id=$(awk '
        /<parent>/ { inside_parent = 1 }
        inside_parent && /<\/parent>/ { inside_parent = 0; next }
        !inside_parent && /<artifactId>/ {
            value = $0
            sub(/^.*<artifactId>/, "", value)
            sub(/<\/artifactId>.*$/, "", value)
            print value
            exit
        }
    ' "$module_pom")
    [ -n "$artifact_id" ] || fail "Maven module POM has no artifactId: $module_pom"
    module_path=${module_pom%/pom.xml}
    module_leaf=${module_path##*/}
    [ "$module_leaf" = "$artifact_id" ] \
        || fail "Maven module leaf must match artifactId: $module_path != $artifact_id"

    module_name=$(sed -n \
        's#^[[:space:]]*<longo.module.name>\([^<][^<]*\)</longo.module.name>[[:space:]]*$#\1#p' \
        "$module_pom")
    [ -z "$module_name" ] || {
        # Nested test fixtures are compiled independently, not as sources of this Maven module.
        owned_packages=$(find "$module_path/src/main/java" "$module_path/src/test/java" \
            -type f -name '*.java' -exec awk '
                /^package / {
                    value = $0
                    sub(/^package /, "", value)
                    sub(/;.*$/, "", value)
                    print value
                }
            ' {} + 2>/dev/null | LC_ALL=C sort -u)
        for owned_package in $owned_packages; do
            case "$owned_package" in
                "$module_name"|"$module_name".*) ;;
                *) fail "Java main/test package must be owned by its module namespace: $module_path: $owned_package != $module_name" ;;
            esac
        done
    }
done

duplicate_artifact_ids=$(
    for module_pom in pom.xml $module_poms; do
        awk '
            /<parent>/ { inside_parent = 1 }
            inside_parent && /<\/parent>/ { inside_parent = 0; next }
            !inside_parent && /<artifactId>/ {
                value = $0
                sub(/^.*<artifactId>/, "", value)
                sub(/<\/artifactId>.*$/, "", value)
                print value
                exit
            }
        ' "$module_pom"
    done | LC_ALL=C sort | uniq -d
)
if [ -n "$duplicate_artifact_ids" ]; then
    fail "duplicate Maven artifactIds:\n$duplicate_artifact_ids"
fi

duplicate_module_names=$(
    for module_pom in pom.xml $module_poms; do
        sed -n \
            's#^[[:space:]]*<longo.module.name>\([^<][^<]*\)</longo.module.name>[[:space:]]*$#\1#p' \
            "$module_pom"
    done | LC_ALL=C sort | uniq -d
)
if [ -n "$duplicate_module_names" ]; then
    fail "duplicate JPMS/Automatic-Module-Names:\n$duplicate_module_names"
fi

# Inspect source paths in one process instead of forking awk/tr for every file.
# Include nested independent Java fixtures, but never confuse their package with
# the enclosing module's production/test namespace ownership above.
python3 - "$module_paths" <<'PY_JAVA_SOURCE_PATHS'
from pathlib import Path
import os
import sys


def fail_walk(error):
    raise error


for module in sys.argv[1].splitlines():
    for source_root in (Path(module) / "src/main", Path(module) / "src/test"):
        if not source_root.exists():
            continue
        if not source_root.is_dir():
            raise SystemExit("Java source root is not a directory: " + str(source_root))
        for directory, dirs, files in os.walk(source_root, onerror=fail_walk):
            dirs.sort()
            for name in sorted(files):
                if not name.endswith(".java") or name == "module-info.java":
                    continue
                source = Path(directory) / name
                if source.is_symlink() or not source.is_file():
                    continue
                with source.open("rb") as stream:
                    package = next((line[8:].split(b";", 1)[0].rstrip(b"\r\n").decode("utf-8")
                                    for line in stream if line.startswith(b"package ")), "")
                if not package:
                    continue
                suffix = ("java", *package.split("."))
                if source.parent.parts[-len(suffix):] != suffix:
                    raise SystemExit("Java source path does not match its package: "
                                     + str(source) + " != " + package)
PY_JAVA_SOURCE_PATHS
split_packages=$(
    for module_pom in $module_poms; do
        module_path=${module_pom%/pom.xml}
        find "$module_path/src/main" -type f -name '*.java' -exec awk -v owner="$module_path" '
            /^package / {
                value = $0
                sub(/^package /, "", value)
                sub(/;.*$/, "", value)
                print value "|" owner
            }
        ' {} + 2>/dev/null
    done | LC_ALL=C sort -u | awk -F '|' '
        $1 == previous && !reported { print $1; reported = 1 }
        $1 != previous { previous = $1; reported = 0 }
    '
)
if [ -n "$split_packages" ]; then
    fail "production split packages span Maven modules:\n$split_packages"
fi

for forbidden_aggregator in \
    models/pom.xml \
    sessions/pom.xml \
    integrations/pom.xml \
    integrations/compileflow/pom.xml \
    integrations/web-search/pom.xml \
    product/pom.xml \
    product/protocols/pom.xml \
    product/provider-packs/pom.xml \
    product/clients/pom.xml \
    testing/pom.xml \
    testing/conformance/pom.xml \
    testing/fixtures/pom.xml \
    examples/pom.xml; do
    [ ! -e "$forbidden_aggregator" ] \
        || fail "category directories must not become ceremonial Maven aggregators: $forbidden_aggregator"
done

framework_poms=$(printf '%s\n' pom.xml $module_poms \
    | sed '/^product\//d; /^testing\//d; /^examples\//d')
# Check declared production edges at project/profile scope only. Every profile is
# checked conservatively; this is not effective-POM or property/activation resolution.
# An absent scope means Maven's compile default; unresolved coordinates/scopes fail.
# Python 3 is also required by external release-consumer verification.
python3 - "$framework_poms" "$module_poms" <<'PY_PRODUCTION_DEPENDENCIES'
import re
import sys
import xml.etree.ElementTree as ET

ns = {"m": "http://maven.apache.org/POM/4.0.0"}
owner = "io.github.ohyusu.longo"
framework = set(sys.argv[1].splitlines())
products = {pom for pom in sys.argv[2].splitlines() if pom.startswith("product/")}
product_edge = re.compile(r"longo-(code|app-server|product-host|web|product-provider-.+|acp)")
kernel_edge = re.compile(r"longo-(protocol|http|harness|extension|skills|governance|web-search.*|session-.+|openai|deepseek|spring-ai|opentelemetry|diagnostics|process|durable|code|app-server|product-host|web)")
harness_edge = re.compile(r"longo-(http|skills|governance|web-search.*|session-.+|openai|deepseek|spring-ai|opentelemetry|diagnostics|process|durable|code|app-server|product-host|web)")
protocol_allowed = {(owner, "longo-api"), ("tools.jackson.core", "jackson-core")}
spring_provider_packs = {
    "product/provider-packs/longo-product-provider-anthropic/pom.xml",
    "product/provider-packs/longo-product-provider-zhipu/pom.xml",
}
spring_edges = spring_provider_packs | {"models/longo-spring-ai/pom.xml"}

for pom in sorted(framework | products):
    root = ET.parse(pom).getroot()
    if root.tag != "{" + ns["m"] + "}project":
        raise SystemExit("Unsupported POM namespace: " + pom)
    contexts = [("project", dependencies) for dependencies in root.findall("m:dependencies", ns)]
    contexts.extend(("profile[" + str(index) + "]", dependencies)
                    for index, profile in enumerate(root.findall("m:profiles/m:profile", ns))
                    for dependencies in profile.findall("m:dependencies", ns))
    protocol_base = []
    for context, dependencies in contexts:
        for dependency in dependencies.findall("m:dependency", ns):
            def fail(message):
                raise SystemExit(pom + " " + context + ": " + message)

            def value(name, default=None):
                fields = dependency.findall("m:" + name, ns)
                if not fields:
                    if default is None:
                        fail("missing dependency " + name)
                    return default
                if len(fields) != 1 or list(fields[0]):
                    fail("ambiguous dependency " + name)
                text = (fields[0].text or "").strip()
                if not text:
                    fail("empty dependency " + name)
                return text

            scope = value("scope", "compile")
            if scope not in {"compile", "runtime", "provided", "system", "test"}:
                fail("unresolved or unsupported dependency scope: " + scope)
            if scope == "test":
                continue
            group, artifact = value("groupId"), value("artifactId")
            if not all(re.fullmatch(r"[A-Za-z0-9_.-]+", part) for part in (group, artifact)):
                fail("unresolved or unsupported dependency coordinate")
            if (group == "org.springframework" or group.startswith("org.springframework.")) and pom not in spring_edges:
                fail("Spring dependencies belong to explicit optional integration edges: " + artifact)
            if group == owner and artifact == "longo-spring-ai" and pom not in spring_provider_packs:
                fail("Spring AI bridge must not become a mandatory runtime dependency")
            if group == owner:
                if pom in framework and product_edge.fullmatch(artifact):
                    fail("Framework must not depend on Product: " + artifact)
                # Core owns offline schema validation through the leaf Protocol
                # codec. API remains independent of Protocol and every upper layer.
                if pom in {"longo-api/pom.xml", "longo-core/pom.xml"} \
                        and kernel_edge.fullmatch(artifact) \
                        and not (pom == "longo-core/pom.xml"
                                 and artifact == "longo-protocol"):
                    fail("API/Core must not depend on an upper layer: " + artifact)
                if pom == "longo-harness/pom.xml" and harness_edge.fullmatch(artifact):
                    fail("Harness must not depend on an optional domain or adapter: " + artifact)
                if artifact == "longo-testkit":
                    fail("production module has a non-test dependency on testkit")
            if pom == "longo-protocol/pom.xml":
                coordinate = (group, artifact)
                version = value("version", "")
                if (coordinate not in protocol_allowed or scope != "compile"
                        or value("type", "jar") != "jar" or value("classifier", "")
                        or value("optional", "false") != "false"
                        or (version and not (coordinate == (owner, "longo-api")
                                             and version == "${project.version}"))):
                    fail("Protocol requires the managed API/Jackson Core compile dependencies")
                if context == "project":
                    protocol_base.append(coordinate)
    if pom == "longo-protocol/pom.xml" and (
            len(protocol_base) != len(protocol_allowed) or set(protocol_base) != protocol_allowed):
        raise SystemExit("Protocol must directly declare API and Jackson Core exactly once")
PY_PRODUCTION_DEPENDENCIES

process_module=integrations/compileflow/longo-process
if ! rg -q '<longo.module.name>io.github.ohyusu.longo.process</longo.module.name>' \
        "$process_module/pom.xml"; then
    fail 'CompileFlow Process JPMS identity must match the Process artifact'
fi
if rg -n 'io\.github\.ohyusu\.longo\.compileflow|io/github/ohyusu/longo/compileflow' \
        "$process_module/src" >/dev/null; then
    fail 'CompileFlow Process must not retain the legacy compileflow Java package'
fi
if rg -n 'CompileFlowTools|AgentProcessAction' "$process_module/src" >/dev/null; then
    fail 'CompileFlow Process must use domain-owned ProcessTools and ProcessAgentAction type names'
fi

soak_module=testing/longo-soak-tests
if ! rg -q '<longo.module.name>io.github.ohyusu.longo.soak</longo.module.name>' \
        "$soak_module/pom.xml"; then
    fail 'Soak JPMS identity must use the natural soak domain without a redundant tests suffix'
fi

skills_module=longo-skills
if ! rg -q '<longo.module.name>io.github.ohyusu.longo.skill</longo.module.name>' \
        "$skills_module/pom.xml"; then
    fail 'Skills artifact must expose the singular Java domain identity io.github.ohyusu.longo.skill'
fi
if rg -n 'io\.github\.ohyusu\.longo\.skills|io/github/ohyusu/longo/skills' \
        "$skills_module/src" product testing/fixtures scripts/release-modules.txt >/dev/null; then
    fail 'Skills Java namespace must not regress to the collection-shaped legacy package'
fi
if rg -n 'io\.github\.ohyusu\.longo\.soak\.tests|io/github/ohyusu/longo/soak/tests' \
        "$soak_module/src" >/dev/null; then
    fail 'Soak Java tests must remain in the natural io.github.ohyusu.longo.soak package'
fi

invalid_reactor_selectors=$(
    # Verify current instructions; research records are not release instructions.
    rg -n --glob '*.sh' --glob '*.yml' --glob '*.yaml' --glob '*.md' \
        --glob '!docs/greenfield/**' --glob '!docs/research/**' \
        -- '-pl[ =]+longo-|-pl[ =]+:[^[:space:]]*,longo-' \
        scripts .github docs README.md \
        | rg -v '^\.github/workflows/compileflow-upstream\.yml:' \
        || true
)
if [ -n "$invalid_reactor_selectors" ]; then
    fail "relocated reactor modules must use unambiguous :artifactId selectors:\n$invalid_reactor_selectors"
fi

sh scripts/verify-source-size-budgets.sh

for assembly in '' managed-product compileflow-durable \
        managed-product,desktop-product-providers,compileflow-durable-conformance \
        compileflow-durable,compileflow-durable-conformance; do
    python3 scripts/verify-reactor-closure.py --profiles "$assembly"
done

printf '%s\n' 'Repository boundaries verified: one-way Product dependency, closed spine, artifact-aligned module leaves and selectors, natural package ownership, test-scope evidence, no category aggregators or empty source directories'
