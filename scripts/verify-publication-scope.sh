#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

if [ ! -x "$project_root/mvnw" ]; then
    echo "Publication scope verification requires the repository Maven wrapper" >&2
    exit 1
fi

release_modules="scripts/release-modules.txt"
if [ ! -s "$release_modules" ]; then
    echo "Published module manifest is missing: $release_modules" >&2
    exit 1
fi
if ! awk -F '|' '
    NF != 3 || $1 == "" || $2 == "" || $3 == "" { invalid = 1 }
    END { exit invalid }
' "$release_modules"; then
    echo "Each published module must be artifactId|Automatic-Module-Name|path" >&2
    exit 1
fi

published_count=$(wc -l < "$release_modules" | tr -d ' ')
if [ "$published_count" -ne 19 ]; then
    echo "The 0.1 Framework publication scope must contain exactly nineteen Java artifacts" >&2
    exit 1
fi

python3 scripts/release_artifacts.py spec --root "$project_root" --version 0.0.0-scope-check >/dev/null
python3 - <<'PYCONFIG'
import xml.etree.ElementTree as E
n={'m':'http://maven.apache.org/POM/4.0.0'}
r=E.parse('pom.xml').getroot()
assert r.findtext('m:properties/m:central-publishing-maven-plugin.version',namespaces=n)=='0.12.0'
p=[p for p in r.findall('m:profiles/m:profile',n) if p.findtext('m:id',namespaces=n)=='central-publish']
assert len(p)==1
plugins=[x for x in p[0].findall('m:build/m:plugins/m:plugin',n) if x.findtext('m:artifactId',namespaces=n)=='central-publishing-maven-plugin']
assert len(plugins)==1
c=plugins[0].find('m:configuration',n)
assert c.findtext('m:skipUpload',namespaces=n)=='true'
assert c.findtext('m:ignorePublishedComponents',namespaces=n)=='false'
with open('scripts/release-modules.txt', encoding='utf-8') as source:
    published={line.split('|')[0] for line in source}
bom=E.parse('longo-bom/pom.xml').getroot()
managed=bom.findall('m:dependencyManagement/m:dependencies/m:dependency',n)
expected={('io.github.ohyusu.longo', artifact, '${project.version}') for artifact in published}
# The consumer BOM must not inherit the development parent's dependency management.
if bom.find('m:parent', n) is not None:
    raise SystemExit('Consumer BOM must be independent of the build parent')
if (bom.findtext('m:groupId', namespaces=n), bom.findtext('m:version', namespaces=n)) != (
        r.findtext('m:groupId', namespaces=n), r.findtext('m:version', namespaces=n)):
    raise SystemExit('Consumer BOM version and group must match the release reactor')
actual={(d.findtext('m:groupId',namespaces=n),d.findtext('m:artifactId',namespaces=n),
         d.findtext('m:version',namespaces=n)) for d in managed}
if len(managed)!=len(expected) or actual!=expected:
    raise SystemExit('BOM and published Java artifacts have drifted')
if any(d.findtext('m:type', 'jar', n) != 'jar' or d.findtext('m:scope', 'compile', n) != 'compile'
       or d.findtext('m:classifier', '', n) or d.findtext('m:optional', 'false', n) != 'false'
       for d in managed):
    raise SystemExit('Consumer BOM must manage ordinary published Java artifacts only')
for context in [bom, *bom.findall('m:profiles/m:profile', n)]:
    if context.find('m:dependencies', n) is not None:
        raise SystemExit('Consumer BOM cannot introduce direct dependencies')
    if context is not bom and context.find('m:dependencyManagement', n) is not None:
        raise SystemExit('Consumer BOM profiles cannot change dependency management')
central_profiles=[p for p in bom.findall('m:profiles/m:profile', n)
                  if p.findtext('m:id', namespaces=n)=='central-publish']
if len(central_profiles)!=1:
    raise SystemExit('Independent BOM requires the Central staging profile')
bp={p.findtext('m:artifactId', namespaces=n): p
    for p in central_profiles[0].findall('m:build/m:plugins/m:plugin', n)}
for artifact in ('maven-gpg-plugin', 'central-publishing-maven-plugin'):
    if artifact not in bp or bp[artifact].findtext('m:version', namespaces=n) != r.findtext(
            'm:properties/m:'+artifact+'.version', namespaces=n):
        raise SystemExit('BOM publication plugin version differs from the release reactor: '+artifact)
bc=bp['central-publishing-maven-plugin'].find('m:configuration', n)
for key in ('publishingServerId','skipUpload','ignorePublishedComponents','autoPublish','waitUntil','checksums'):
    if bc is None or bc.findtext('m:'+key, namespaces=n)!=c.findtext('m:'+key, namespaces=n):
        raise SystemExit('BOM Central staging settings differ: '+key)
if bp['central-publishing-maven-plugin'].findtext('m:extensions', namespaces=n)!='true':
    raise SystemExit('BOM Central staging extension must be enabled')
sign=bp['maven-gpg-plugin'].find('m:executions/m:execution', n)
if (sign is None or sign.findtext('m:phase', namespaces=n)!='verify'
        or sign.findtext('m:goals/m:goal', namespaces=n)!='sign'):
    raise SystemExit('BOM must sign the POM during verify')
PYCONFIG

evidence_dir=$(mktemp -d /tmp/longo-publication-scope.XXXXXX)
cleanup() {
    case "$evidence_dir" in
        /tmp/longo-publication-scope.*) rm -rf "$evidence_dir" ;;
        *) echo "Refusing to remove unexpected temporary path: $evidence_dir" >&2 ;;
    esac
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

# Check Maven's computed model, not just the XML written in the child POM.
effective_bom="$evidence_dir/effective-bom.xml"
"$project_root/mvnw" -q -N -f longo-bom/pom.xml -Dstyle.color=never help:effective-pom \
    -Doutput="$effective_bom"
python3 - "$effective_bom" <<'PYEFFECTIVE'
import sys
import xml.etree.ElementTree as E
n={'m':'http://maven.apache.org/POM/4.0.0'}
bom=E.parse(sys.argv[1]).getroot()
if bom.tag!='{'+n['m']+'}project':
    raise SystemExit('Expected one effective BOM project')
version=bom.findtext('m:version', namespaces=n)
group=bom.findtext('m:groupId', namespaces=n)
with open('scripts/release-modules.txt', encoding='utf-8') as source:
    expected={(group,line.split('|')[0],version) for line in source if line.strip()}
deps=bom.findall('m:dependencyManagement/m:dependencies/m:dependency', n)
actual={(d.findtext('m:groupId', namespaces=n),d.findtext('m:artifactId', namespaces=n),
         d.findtext('m:version', namespaces=n)) for d in deps}
if len(deps)!=len(expected) or actual!=expected:
    raise SystemExit('Effective BOM and published Java artifacts have drifted')
if bom.find('m:dependencies/m:dependency', n) is not None:
    raise SystemExit('Effective BOM introduces direct dependencies')
print('Effective consumer BOM verified: managed-artifacts='+str(len(deps)))
PYEFFECTIVE

actual_modules="$evidence_dir/actual-modules"
expected_modules="$evidence_dir/expected-modules"

"$project_root/mvnw" -q -N -DforceStdout -Dstyle.color=never org.apache.maven.plugins:maven-help-plugin:evaluate \
    -Dexpression=project.modules \
    | sed -n 's#^[[:space:]]*<string>\([^<][^<]*\)</string>[[:space:]]*$#\1#p' \
    | LC_ALL=C sort > "$actual_modules"

{
    cut -d '|' -f 3 "$release_modules"
    printf '%s\n' longo-bom
    printf '%s\n' product/longo-code
    printf '%s\n' product/longo-app-server
    printf '%s\n' longo-web-search
    printf '%s\n' integrations/web-search/longo-web-search-deepseek
    printf '%s\n' examples/longo-example-harness
    printf '%s\n' examples/longo-example-quickstart
} | LC_ALL=C sort > "$expected_modules"

if ! diff -u "$expected_modules" "$actual_modules"; then
    echo "Default reactor and published module manifest have drifted" >&2
    exit 1
fi

actual_exclusions="$evidence_dir/actual-exclusions"
expected_exclusions="$evidence_dir/expected-exclusions"
central_profile="$evidence_dir/central-profile"
awk '
    /<id>central-publish<\/id>/ { selected = 1 }
    selected { print }
    selected && /<\/profile>/ { exit }
' pom.xml > "$central_profile"

if [ "$(grep -c '<artifactId>maven-gpg-plugin</artifactId>' "$central_profile")" -ne 1 ] \
    || [ "$(grep -c '<artifactId>central-publishing-maven-plugin</artifactId>' "$central_profile")" -ne 1 ]; then
    echo "Central bundle preparation must sign and stage through the reviewed plugins" >&2
    exit 1
fi
sed -n \
    's#^[[:space:]]*<excludeArtifact>\([^<][^<]*\)</excludeArtifact>[[:space:]]*$#\1#p' \
    "$central_profile" \
    | LC_ALL=C sort > "$actual_exclusions"
printf '%s\n' \
    longo-app-server \
    longo-code \
    longo-example-harness \
    longo-example-managed \
    longo-example-quickstart \
    longo-product-host \
    longo-product-provider-anthropic \
    longo-product-provider-openai \
    longo-product-provider-zhipu \
    longo-web \
    longo-web-search \
    longo-web-search-deepseek \
    > "$expected_exclusions"

if ! diff -u "$expected_exclusions" "$actual_exclusions"; then
    echo "Central publication exclusions have drifted" >&2
    exit 1
fi

if [ "$(grep -c '<autoPublish>false</autoPublish>' "$central_profile")" -ne 1 ] \
    || [ "$(grep -c '<waitUntil>validated</waitUntil>' "$central_profile")" -ne 1 ] \
    || [ "$(grep -c '<checksums>all</checksums>' "$central_profile")" -ne 1 ]; then
    echo "Central bundle preparation must retain USER_MANAGED publication settings" >&2
    exit 1
fi

central_workflow=.github/workflows/central-validation.yml
if [ ! -s "$central_workflow" ] \
    || [ "$(grep -F -c 'verified_commit: ${{ steps.release_source.outputs.commit }}' "$central_workflow")" -ne 1 ] \
    || [ "$(grep -F -c 'ref: ${{ needs.verify.outputs.verified_commit }}' "$central_workflow")" -ne 1 ] \
    || [ "$(grep -F -c '$(git rev-parse --verify HEAD)' "$central_workflow")" -ne 1 ] \
    || [ "$(grep -F -c 'sh scripts/check-release-source.sh "$RELEASE_TAG"' "$central_workflow")" -ne 2 ]; then
    echo "Central protected deployment must consume the exact commit verified by the credential-free job" >&2
    exit 1
fi

printf 'Publication scope verified: parent=1 java-artifacts=%s excluded=longo-code,longo-app-server,longo-web,longo-product-host,longo-product-provider-openai,longo-product-provider-zhipu,longo-product-provider-anthropic,longo-web-search,longo-web-search-deepseek,longo-example-harness,longo-example-managed,longo-example-quickstart commit-handoff=pinned\n' \
    "$published_count"

if [ "$(grep -F -c 'scripts/upload-central-bundle.py' "$central_workflow")" -ne 1 ] \
    || [ "$(grep -F -c -- '--upload-user-managed' "$central_workflow")" -ne 1 ] \
    || ! grep -F -q 'if: ${{ inputs.upload_for_validation }}' "$central_workflow" \
    || ! grep -F -q 'needs.verify.outputs.staging_manifest_sha256' "$central_workflow"; then
    echo "Central workflow must verify same payload bytes before explicit sealed-bundle upload" >&2
    exit 1
fi
