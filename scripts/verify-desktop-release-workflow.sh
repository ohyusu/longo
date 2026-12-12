#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

workflow=.github/workflows/desktop-platform.yml
if [ ! -s "$workflow" ]; then
    echo "Desktop platform workflow is missing: $workflow" >&2
    exit 1
fi

require_once() {
    description=$1
    pattern=$2
    count=$(grep -F -c -- "$pattern" "$workflow") || {
        grep_status=$?
        [ "$grep_status" -eq 1 ] || exit "$grep_status"
    }
    if [ "$count" -ne 1 ]; then
        echo "Desktop platform workflow must contain exactly one $description: $pattern" >&2
        exit 1
    fi
}

require_once "Managed Product build JDK" "          java-version: '21'"
require_once "explicit publication repository" '          GH_REPO: ${{ github.repository }}'

require_once "installer dispatch input" "      publish_installers:"
require_once "macOS runner dispatch input" "      macos_runner:"
require_once "native runner matrix" "        os: [\"\${{ inputs.macos_runner == 'macos-15' && 'macos-15' || 'macos-latest' }}\", ubuntu-latest, windows-latest]"
require_once "native admission fresh evidence boundary" "      - name: Record native admission evidence start"
require_once "native admission exact-method evidence gate" "          --native-admission-platform '\${{ runner.os }}'"
require_once "native admission evidence artifact" "            target/native-admission-evidence.json"
require_once "native sandbox fresh evidence boundary" "      - name: Record native sandbox evidence start"
require_once "native sandbox exact-method evidence gate" "          --local-sandbox-platform '\${{ runner.os }}'"
require_once "native sandbox raw JUnit upload" "            product/longo-code/target/surefire-reports/TEST-io.github.ohyusu.longo.code.execution.LocalSandboxCommandRunnerTest.xml"
require_once "native sandbox evidence artifact" "          name: longo-local-sandbox-\${{ runner.os }}-\${{ runner.arch }}"
require_once "packaged Desktop command" "        run: bun run package:dir"
require_once "Linux packaged Desktop command" "        run: bash ../../../scripts/run-linux-desktop-evidence.sh package:dir"
require_once "unpacked evidence archive" '          path: product/clients/desktop/longo-code-${{ runner.os }}-${{ runner.arch }}.tar.gz'
require_once "unwrapped native archive" "          archive: false"
require_once "release evidence retention" "          retention-days: 30"
require_once "signed macOS release command" "        run: bun run package:mac"
require_once "signed Windows release command" "        run: bun run package:win"
require_once "Linux installer release command" "        run: bash ../../../scripts/run-linux-desktop-evidence.sh package:linux"
# Keep each download tied to its own job, expected inputs and provenance check.
python3 - "$workflow" <<'PYTHON'
from pathlib import Path
import re
import sys

workflow = Path(sys.argv[1]).read_text()
pin = "actions/download-artifact@3e5f45b2cfb9172054b4087a40e8e0b5a5461e7c"

def job(name):
    blocks = re.findall(r"^  " + re.escape(name) + r":\n(.*?)(?=^  [^ \n#]|^\S|\Z)",
                        workflow.partition("\njobs:\n")[2], re.MULTILINE | re.DOTALL)
    if len(blocks) != 1:
        sys.exit(f"Desktop platform workflow must contain exactly one {name} job")
    return blocks[0]

def check(condition, name, contract):
    if not condition:
        sys.exit(f"Desktop platform workflow job {name} must retain {contract}")

selection = "github.event_name == 'workflow_dispatch' && inputs.publish_installers"
trigger = workflow.partition("\non:\n")[2].split("\n\n", 1)[0]
check(trigger.startswith("  workflow_dispatch:\n")
       and not re.search(r"^  (?:push|pull_request|schedule):", trigger, re.MULTILINE)
      and "  PUBLISH_INSTALLERS: ${{ " + selection + " }}" in workflow
      and "        type: boolean\n        default: false" in workflow,
      "dispatch", "explicit opt-in for installer publishing")
macos_input = re.search(r"^      macos_runner:\n((?: {8,}.+(?:\n|$))+)", trigger, re.MULTILINE)
check(macos_input is not None and macos_input[1].rstrip().endswith(
    "        type: choice\n        default: macos-latest\n        options:\n"
    "          - macos-latest\n          - macos-15"),
    "dispatch", "the two standard ARM64 macOS runner choices")
native = job("packaged-clean-room").splitlines()
check("    name: ${{ matrix.os }} packaged clean room" in native
      and "    runs-on: ${{ matrix.os }}" in native,
      "packaged-clean-room", "the selected matrix runner in its job name and execution")
producer = job("paired-product").splitlines()
check("    uses: ./.github/workflows/compileflow-upstream.yml" in producer
      and not any(line.strip().startswith("compileflow_ref:") for line in producer),
      "paired-product", "the paired upstream workflow and selected commit")

for name in ("terminal-distribution", "packaged-clean-room", "publish-release"):
    configuration, *steps = re.split(r"^      - ", job(name), flags=re.MULTILINE)
    download = [i for i, step in enumerate(steps)
                if re.search(r"^(?:        )?uses: actions/download-artifact@", step, re.MULTILINE)]
    check(len(download) == 1, name, "exactly one artifact download action")
    index = download[0]
    step = steps[index]
    check(re.search(r"^(?:        )?uses: " + re.escape(pin) + r"(?: +#.*)?$", step, re.MULTILINE),
          name, "the immutable artifact download action")
    if name == "publish-release":
        check("    needs: packaged-clean-room" in configuration.splitlines()
              and "        with:\n          pattern: longo-code-release-*\n          merge-multiple: true\n          path: release-assets\n" in step,
              name, "the signed Desktop release artifacts")
        check("    if: github.event.repository.visibility == 'public' && " + selection + " && github.ref_type == 'tag'" in configuration.splitlines()
              and any("run: sh scripts/check-desktop-release-target.sh" in value for value in steps[:-1])
              and 'run: gh release upload "$GITHUB_REF_NAME" release-assets/*' in steps[-1],
              name, "the selected tag and an existing release")
        continue
    if name == "packaged-clean-room":
        sensitive = ("Verify selected release tag", "Prepare Apple notarization key",
                     "Build signed and notarized macOS release", "Build signed Windows release",
                     "Build Linux release under Chromium display harness", "Upload installable release assets")
        for label in sensitive:
            matching = [value for value in steps if value.startswith("name: " + label + "\n")]
            check(len(matching) == 1
                  and re.search(r"^        if: (?:\$\{\{ )?env\.PUBLISH_INSTALLERS == 'true'(?:$| && )",
                                matching[0], re.MULTILINE), name, "an opt-in gate for " + label)
    check("    needs: paired-product" in configuration.splitlines()
          and "        with:\n          name: ${{ needs.paired-product.outputs.upstream_artifact }}\n          path: ${{ runner.temp }}/upstream-transfer\n" in step,
          name, "this run's paired upstream artifact")
    verify = [
        i for i, step in enumerate(steps)
        if '''        run: >-
          python3 scripts/verify-paired-sources.py verify-upstream-transfer
          --directory "$RUNNER_TEMP/upstream-transfer"
          --compileflow-ref "$(cat integrations/compileflow/upstream.ref)"
''' in step
        and not re.search(r"^        (?:if|continue-on-error):", step, re.MULTILINE)
    ]
    first_use = ("run: sh scripts/verify-terminal-product-distribution.sh" if name == "terminal-distribution"
                 else "./mvnw -B -ntp -pl :longo-code")
    builds = [i for i, step in enumerate(steps) if first_use in step]
    check(len(verify) == 1 and builds and index < verify[0] < min(builds),
          name, "unconditional paired commit and JAR/POM verification before use")
PYTHON
require_once "release publication authority" "      contents: write"
require_once "release OIDC authority" "      id-token: write"
require_once "release attestation authority" "      attestations: write"
require_once "pinned Desktop provenance action" "        uses: actions/attest@508db95dd578ae2727ebd6217d5ba78e4fbda05d # v4.2.1"
require_once "complete Desktop provenance subject" "          subject-path: release-assets/*"

require_once "updater payload verification" "        run: bun product/clients/desktop/scripts/verify-update-manifests.ts release-assets"
require_once "macOS updater manifest" "          test -f release-assets/latest-mac.yml"
require_once "Windows updater manifest" "          test -f release-assets/latest.yml"
require_once "Linux updater manifest" "          test -f release-assets/latest-linux.yml"
require_once "macOS zip asset" '          test "$(find release-assets -maxdepth 1 -type f -name '\''*.zip'\'' | wc -l)" -ge 1'
require_once "Windows installer blockmap" '            if [[ -L "$installer.blockmap" || ! -f "$installer.blockmap" || ! -s "$installer.blockmap" ]]; then'
require_once "Linux deb asset" '          test "$(find release-assets -maxdepth 1 -type f -name '\''*.deb'\'' | wc -l)" -ge 1'

printf 'Desktop release workflow verified: publication=manual runners=3 signed=macos,windows installers=3 updater-manifests=3 oidc-provenance=yes existing-release=yes\n'
