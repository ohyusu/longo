#!/usr/bin/env sh

set -eu

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
    echo "Usage: $0 <new-output.tar.gz> [release-tag]" >&2
    exit 2
fi

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd -P)
output_archive=$1
release_tag=${2:-}

case "$output_archive" in
    /*.tar.gz) ;;
    *)
        echo "Output must be a new absolute .tar.gz path: $output_archive" >&2
        exit 2
        ;;
esac
if [ -e "$output_archive" ] || [ -L "$output_archive" ] || \
        [ -e "$output_archive.sha256" ] || [ -L "$output_archive.sha256" ]; then
    echo "Output archive or checksum already exists; refusing to overwrite" >&2
    exit 2
fi
output_parent=$(dirname "$output_archive")
if [ ! -d "$output_parent" ]; then
    echo "Output parent must already exist: $output_parent" >&2
    exit 2
fi

# Keep packaging independent of user and system Git settings.
unset GIT_CONFIG GIT_CONFIG_PARAMETERS GIT_CONFIG_COUNT GIT_DIR GIT_WORK_TREE \
    GIT_COMMON_DIR GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES \
    GIT_NAMESPACE GIT_REPLACE_REF_BASE GIT_SHALLOW_FILE GIT_EXEC_PATH \
    GIT_CEILING_DIRECTORIES GIT_DISCOVERY_ACROSS_FILESYSTEM
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_SYSTEM=/dev/null GIT_CONFIG_GLOBAL=/dev/null \
    GIT_ATTR_NOSYSTEM=1 GIT_OPTIONAL_LOCKS=0 GIT_NO_REPLACE_OBJECTS=1
export GIT_CONFIG_COUNT=7 \
    GIT_CONFIG_KEY_0=core.attributesFile GIT_CONFIG_VALUE_0=/dev/null \
    GIT_CONFIG_KEY_1=core.hooksPath GIT_CONFIG_VALUE_1=/dev/null \
    GIT_CONFIG_KEY_2=core.fsmonitor GIT_CONFIG_VALUE_2=false \
    GIT_CONFIG_KEY_3=core.autocrlf GIT_CONFIG_VALUE_3=false \
    GIT_CONFIG_KEY_4=core.filemode GIT_CONFIG_VALUE_4=true \
    GIT_CONFIG_KEY_5=init.templateDir GIT_CONFIG_VALUE_5= \
    GIT_CONFIG_KEY_6=tar.umask GIT_CONFIG_VALUE_6=0022

for command_name in git gzip tar find shasum python3; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Source packaging requires: $command_name" >&2
        exit 1
    fi
done

cd "$project_root"
source_commit=$(git rev-parse --verify HEAD^{commit})
source_tree=$(git rev-parse --verify "$source_commit^{tree}")
if [ -n "$release_tag" ]; then
    sh scripts/check-release-source.sh "$release_tag"
else
    sh scripts/check-release-source.sh
fi

project_version=$("$project_root/mvnw" -q -DforceStdout -Dstyle.color=never \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)
case "$project_version" in
    ''|*/*|*' '*)
        echo "Project version is unsafe for an archive root: $project_version" >&2
        exit 1
        ;;
esac
normalized_version=$(printf '%s' "$project_version" | tr -d '\r\n')
if [ "$normalized_version" != "$project_version" ]; then
    echo "Project version contains a line break" >&2
    exit 1
fi
archive_root=longo-$project_version

package_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-source-package.XXXXXX")
temporary_tar=$package_root/source.tar
temporary_archive=$package_root/source.tar.gz
extraction_root=$package_root/extracted

cleanup() {
    case "$package_root" in
        "${TMPDIR:-/tmp}"/longo-source-package.*)
            rm -rf "$package_root"
            ;;
        *)
            echo "Refusing to remove unexpected package path: $package_root" >&2
            ;;
    esac
}
trap cleanup EXIT HUP INT TERM

mkdir "$extraction_root"
if COPYFILE_DISABLE=1 git archive \
        --format=tar \
        --prefix="$archive_root/" \
        "$source_commit" > "$temporary_tar"; then
    :
else
    archive_status=$?
    echo "git archive failed (exit $archive_status); compression was not started" >&2
    exit "$archive_status"
fi
if gzip -n -9 < "$temporary_tar" > "$temporary_archive"; then
    :
else
    gzip_status=$?
    echo "gzip failed (exit $gzip_status); source archive was not published" >&2
    exit "$gzip_status"
fi

if python3 "$project_root/scripts/verify-source-archive.py" \
    --repository "$project_root" --commit "$source_commit" --tree "$source_tree" \
    --archive "$temporary_archive" --prefix "$archive_root" \
    > "$package_root/source-verification.json"; then
    :
else
    verification_status=$?
    cat "$package_root/source-verification.json"
    exit "$verification_status"
fi
cat "$package_root/source-verification.json"

COPYFILE_DISABLE=1 tar -xzf "$temporary_archive" -C "$extraction_root"
extracted_source=$extraction_root/$archive_root
if [ ! -d "$extracted_source" ]; then
    echo "Source archive does not contain the expected single root" >&2
    exit 1
fi
top_level_count=$(find "$extraction_root" -mindepth 1 -maxdepth 1 -print \
    | wc -l | tr -d ' ')
if [ "$top_level_count" != "1" ]; then
    echo "Source archive must contain exactly one top-level root" >&2
    exit 1
fi

for required_path in \
        mvnw \
        mvnw.cmd \
        .mvn/wrapper/maven-wrapper.properties; do
    if [ ! -f "$extracted_source/$required_path" ]; then
        echo "Source archive is missing Maven Wrapper input: $required_path" >&2
        exit 1
    fi
done
if [ ! -x "$extracted_source/mvnw" ]; then
    echo "Source archive Maven Wrapper is not executable" >&2
    exit 1
fi

sh "$project_root/scripts/verify-release-product-sources.sh" "$extracted_source"
python3 -B "$extracted_source/scripts/verify-documentation.py"
python3 -B "$extracted_source/scripts/verify-documentation-localization.py" --require-complete

forbidden_entry=$(find "$extracted_source" \
    \( -name '._*' -o -name '.DS_Store' -o -name '__MACOSX' \
       -o -name target -o -name node_modules -o -name '.git' \
       -o -name '.env' -o -name '.npmrc' -o -name '.pypirc' \
       -o -name 'settings-security.xml' \) \
    -print -quit)
if [ -n "$forbidden_entry" ]; then
    echo "Source archive contains forbidden local/build metadata: $forbidden_entry" >&2
    exit 1
fi

if [ "$(git rev-parse --verify HEAD^{commit})" != "$source_commit" ] || \
        [ "$(git rev-parse --verify HEAD^{tree})" != "$source_tree" ]; then
    echo "Source HEAD/tree changed during packaging" >&2
    exit 1
fi
final_source_status=$(git status --porcelain=v1 --untracked-files=all)
if [ -n "$final_source_status" ]; then
    echo "Source worktree/index changed during packaging" >&2
    exit 1
fi

if shasum -a 256 "$temporary_archive" > "$package_root/checksum-output.txt"; then
    :
else
    checksum_status=$?
    echo "shasum failed (exit $checksum_status); source archive was not published" >&2
    exit "$checksum_status"
fi
archive_sha256=$(python3 - "$package_root/checksum-output.txt" "$temporary_archive" \
        "$package_root/source-verification.json" <<'CHECKSUM_PY'
import json
import os
from pathlib import Path
import re
import sys

value = Path(sys.argv[1]).read_bytes()
match = re.fullmatch(rb'([0-9a-f]{64})  ' + re.escape(os.fsencode(sys.argv[2])) + rb'\n', value)
if match is None:
    raise SystemExit('Invalid shasum output: expected one lowercase SHA-256 result for the source archive')
verified = json.loads(Path(sys.argv[3]).read_bytes())
if type(verified) is not dict or verified.get('status') != 'PASS' or verified.get('archiveSha256') != match[1].decode('ascii'):
    raise SystemExit('Source archive checksum differs from the verified bytes')
print(match[1].decode('ascii'))
CHECKSUM_PY
)
# Publish complete bytes on the destination filesystem without replacing any pathname.
# The two files are not a transaction: if the second link fails, retain the first
# and report failure. Checking an inode before unlinking would still race another owner.
python3 - "$temporary_archive" "$output_archive" "$archive_sha256" <<'PUBLISH_PY'
import hashlib
import os
from pathlib import Path
import shutil
import sys
import tempfile

source, output = Path(sys.argv[1]), Path(sys.argv[2])
expected_digest = sys.argv[3]
checksum = Path(str(output) + '.sha256')
published = []
try:
    if os.path.lexists(output) or os.path.lexists(checksum):
        raise FileExistsError('Output archive or checksum is already occupied')
    with tempfile.TemporaryDirectory(prefix='.longo-source-publish-', dir=output.parent) as directory:
        staged_archive = Path(directory) / 'source.tar.gz'
        staged_checksum = Path(directory) / 'source.tar.gz.sha256'
        shutil.copyfile(source, staged_archive)
        digest = hashlib.sha256()
        with staged_archive.open('rb') as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b''):
                digest.update(chunk)
        if digest.hexdigest() != expected_digest:
            raise ValueError('Staged archive differs from the verified bytes')
        staged_checksum.write_text(expected_digest + '  ' + output.name + '\n', encoding='utf-8')
        for staged, destination in ((staged_archive, output), (staged_checksum, checksum)):
            os.link(staged, destination, follow_symlinks=False)
            published.append(str(destination))
except (OSError, ValueError) as failure:
    print('Source archive publication failed: ' + str(failure), file=sys.stderr)
    if published:
        print('Partial publication retained; no occupied path was removed: ' + ', '.join(published), file=sys.stderr)
    raise SystemExit(1)
PUBLISH_PY

printf 'Verified source archive: path=%s sha256=%s commit=%s tree=%s\n' \
    "$output_archive" "$archive_sha256" "$source_commit" "$source_tree"
