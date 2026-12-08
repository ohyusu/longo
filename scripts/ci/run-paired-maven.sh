#!/usr/bin/env bash
# Run the paired checkout's Maven Wrapper from its root.
set -euo pipefail

if output=$(./mvnw --version 2>&1); then
  exec ./mvnw "$@"
else
  status=$?
fi
printf '%s\n' "$output" >&2

properties=.mvn/wrapper/maven-wrapper.properties
url=$(sed -n 's/^distributionUrl=//p' "$properties")
digest=$(sed -n 's/^distributionSha256Sum=//p' "$properties")
filename=${url##*/}
version=${filename#apache-maven-}
version=${version%-bin.zip}
relative=org/apache/maven/apache-maven/$version/$filename

# Only an HTTP 429 for this exact, checksum-pinned Maven release qualifies.
if [[ "$output" != *"response code: 429 for URL: $url"* ||
      ! "$version" =~ ^[1-9][0-9]*\.[0-9]+\.[0-9]+$ ||
      "$filename" != "apache-maven-$version-bin.zip" ||
      "$url" != "https://repo.maven.apache.org/maven2/$relative" ||
      ! "$digest" =~ ^[0-9a-f]{64}$ ]]; then
  exit "$status"
fi

mirror=$(mktemp -d /tmp/longo-maven.XXXXXXXX)
trap 'rm -rf -- "$mirror"' EXIT
mkdir -p -- "$mirror/${relative%/*}"
archive="https://archive.apache.org/dist/maven/maven-${version%%.*}/$version/binaries/$filename"
printf 'Maven Central returned HTTP 429. Fetching the pinned distribution from %s\n' "$archive" >&2
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --connect-timeout 10 --max-time 120 --output "$mirror/$relative" "$archive"
# Python is already required by paired source verification. Avoid GNU-specific
# checksum options, and hash the exact bytes before the wrapper can use them.
python3 - "$mirror/$relative" "$digest" <<'PYTHON'
import hashlib
import sys

with open(sys.argv[1], "rb") as archive:
    actual = hashlib.sha256()
    for chunk in iter(lambda: archive.read(1024 * 1024), b""):
        actual.update(chunk)
if actual.hexdigest() != sys.argv[2]:
    sys.exit("Pinned Maven distribution checksum mismatch")
PYTHON
# MVNW_REPOURL only selects the wrapper distribution source for this invocation.
MVNW_REPOURL="file://$mirror" ./mvnw "$@"
