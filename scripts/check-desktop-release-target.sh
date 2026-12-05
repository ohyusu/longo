#!/usr/bin/env sh
set -eu

version=$(python3 - <<'PY'
import json
from pathlib import Path
from xml.etree import ElementTree

version = json.loads(Path("product/clients/desktop/package.json").read_text())["version"]
pom = ElementTree.parse("pom.xml").getroot()
if version != pom.findtext("{http://maven.apache.org/POM/4.0.0}version"):
    raise SystemExit("Desktop and Maven release versions differ")
print(version)
PY
)
if [ "$GITHUB_REF_TYPE" != tag ] || [ "$GITHUB_REF_NAME" != "v$version" ]; then
    echo "Select the existing v$version tag to publish Desktop installers" >&2
    exit 1
fi
git fetch --quiet --no-tags origin "refs/tags/$GITHUB_REF_NAME"
if [ "$(git rev-parse HEAD)" != "$GITHUB_SHA" ] || [ "$(git rev-parse 'FETCH_HEAD^{commit}')" != "$GITHUB_SHA" ]; then
    echo "The release tag and checked-out commit must match the workflow commit" >&2
    exit 1
fi
gh release view "$GITHUB_REF_NAME" --repo "$GITHUB_REPOSITORY" --json tagName --jq .tagName \
    | grep -Fxq -- "$GITHUB_REF_NAME"
