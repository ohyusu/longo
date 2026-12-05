#!/usr/bin/env sh

set -eu

if [ "$#" -ne 1 ]; then
    echo "Usage: verify-sbom-policy.sh <cyclonedx-json>" >&2
    exit 2
fi

sbom=$1
if [ ! -s "$sbom" ]; then
    echo "CycloneDX SBOM is missing: $sbom" >&2
    exit 1
fi

policy=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)/sbom-license-policy.json
if [ ! -s "$policy" ]; then
    echo "SBOM license policy is missing: $policy" >&2
    exit 1
fi

violations=$(jq --slurpfile policy "$policy" -r '
    def license_name:
        .license.id // .license.name // .expression // "";
    ($policy[0].allowed) as $allowed
    |
    .components[] as $component
    | ($component.licenses // []) as $licenses
    | if ($licenses | length) == 0 then
          "\($component.group // ""):\($component.name):\($component.version) has no declared license"
      else
          $licenses[]
          | (license_name) as $license
          | select(($allowed | index($license)) == null)
          | "\($component.group // ""):\($component.name):\($component.version) has unreviewed license \($license)"
      end
' "$sbom")

if [ -n "$violations" ]; then
    echo "SBOM license policy failed:" >&2
    printf '%s\n' "$violations" >&2
    exit 1
fi

component_count=$(jq '.components | length' "$sbom")
printf 'SBOM policy verified: components=%s all-licenses-reviewed\n' \
    "$component_count"
