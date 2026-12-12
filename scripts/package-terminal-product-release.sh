#!/usr/bin/env sh

set -eu

if [ "$#" -ne 2 ]; then
    echo "Usage: $0 <verified-bundle-directory> <new-output.tar.gz>" >&2
    exit 2
fi

bundle_directory=$1
output_archive=$2

case "$bundle_directory" in
    /*) ;;
    *)
        echo "Verified bundle path must be absolute: $bundle_directory" >&2
        exit 2
        ;;
esac
case "$output_archive" in
    /*.tar.gz) ;;
    *)
        echo "Output must be a new absolute .tar.gz path: $output_archive" >&2
        exit 2
        ;;
esac
if [ ! -d "$bundle_directory" ] || [ -L "$bundle_directory" ]; then
    echo "Verified bundle must be a real directory: $bundle_directory" >&2
    exit 2
fi
if [ -e "$output_archive" ] || [ -L "$output_archive" ] \
        || [ -e "$output_archive.sha256" ] || [ -L "$output_archive.sha256" ]; then
    echo "Output archive or checksum already exists; refusing to overwrite" >&2
    exit 2
fi
output_parent=$(dirname "$output_archive")
if [ ! -d "$output_parent" ]; then
    echo "Output parent must already exist: $output_parent" >&2
    exit 2
fi
if ! command -v python3 >/dev/null 2>&1; then
    echo "Archive publication requires Python 3" >&2
    exit 2
fi
if [ ! -x "$bundle_directory/longo" ] \
        || [ ! -x "$bundle_directory/runtime/bin/longo-app-server" ] \
        || [ ! -x "$bundle_directory/runtime/bin/longo-web" ] \
        || [ ! -x "$bundle_directory/runtime/jre/bin/java" ] \
        || [ ! -f "$bundle_directory/SHA256SUMS" ]; then
    echo "Bundle is missing a required product executable or manifest" >&2
    exit 1
fi

metadata_entry=$(find "$bundle_directory" \
    \( -name '._*' -o -name '.DS_Store' -o -name '__MACOSX' \) \
    -print -quit)
if [ -n "$metadata_entry" ]; then
    echo "Bundle contains non-portable macOS metadata: $metadata_entry" >&2
    exit 1
fi

bundle_parent=$(CDPATH= cd -- "$(dirname "$bundle_directory")" && pwd -P)
bundle_name=$(basename "$bundle_directory")
canonical_bundle=$bundle_parent/$bundle_name
if [ "$canonical_bundle" != "$(CDPATH= cd -- "$bundle_directory" && pwd -P)" ]; then
    echo "Bundle path must identify one direct child of its canonical parent" >&2
    exit 2
fi
case "$bundle_name" in
    ''|.|..|*/*)
        echo "Bundle directory has an unsafe archive root name" >&2
        exit 2
        ;;
esac

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
python3 "$project_root/scripts/verify-client-license-materials.py" "$canonical_bundle" --bun-runtime

verify_bundle_manifest() {
    python3 - "$1" <<'PYMANIFEST'
from pathlib import Path
import re
import sys

root = Path(sys.argv[1])
actual = set()
for path in root.rglob("*"):
    if path.is_symlink() or not (path.is_dir() or path.is_file()):
        sys.exit(f"Unsupported terminal package entry: {path}")
    if path.is_file() and path != root / "SHA256SUMS":
        actual.add(path.relative_to(root).as_posix())
expected = set()
for line in (root / "SHA256SUMS").read_text(encoding="utf-8").splitlines():
    match = re.fullmatch(r"[0-9a-f]{64}  (?:\./)?(.+)", line)
    if not match or match[1] not in actual or match[1] in expected:
        sys.exit(f"Invalid or duplicate terminal manifest entry: {line}")
    expected.add(match[1])
if actual != expected:
    sys.exit(f"Unlisted terminal package files: {sorted(actual - expected)}")
PYMANIFEST
    (cd "$1" && shasum -a 256 -c SHA256SUMS >/dev/null)
}

verify_bundle_manifest "$canonical_bundle"

package_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-product-package.XXXXXX")
temporary_archive=$package_root/product.tar.gz
extraction_root=$package_root/extracted

cleanup() {
    case "$package_root" in
        "${TMPDIR:-/tmp}"/longo-product-package.*)
            rm -rf "$package_root"
            ;;
        *)
            echo "Refusing to remove unexpected package path: $package_root" >&2
            ;;
    esac
}
trap cleanup EXIT HUP INT TERM

mkdir "$extraction_root"
COPYFILE_DISABLE=1 tar -czf "$temporary_archive" \
    -C "$bundle_parent" "$bundle_name"
COPYFILE_DISABLE=1 tar -xzf "$temporary_archive" -C "$extraction_root"

top_level_count=$(find "$extraction_root" -mindepth 1 -maxdepth 1 -print \
    | wc -l | tr -d ' ')
if [ "$top_level_count" != "1" ] \
        || [ ! -d "$extraction_root/$bundle_name" ]; then
    echo "Archive must contain exactly the verified bundle root" >&2
    exit 1
fi

extracted_bundle=$extraction_root/$bundle_name
metadata_entry=$(find "$extracted_bundle" \
    \( -name '._*' -o -name '.DS_Store' -o -name '__MACOSX' \) \
    -print -quit)
if [ -n "$metadata_entry" ]; then
    echo "Archive contains non-portable macOS metadata: $metadata_entry" >&2
    exit 1
fi
cmp "$canonical_bundle/SHA256SUMS" "$extracted_bundle/SHA256SUMS"
verify_bundle_manifest "$extracted_bundle"
env -i TERM=xterm-256color PATH=/usr/bin:/bin \
    "$extracted_bundle/longo" --help >/dev/null

archive_name=$(basename "$output_archive")
archive_sha256=$(shasum -a 256 "$temporary_archive" | awk '{ print $1 }')
printf '%s  %s\n' "$archive_sha256" "$archive_name" \
    > "$package_root/product.tar.gz.sha256"
archive_bytes=$(stat -f %z "$temporary_archive" 2>/dev/null \
    || stat -c %s "$temporary_archive")

# Complete both files on the destination filesystem before publishing either name.
# Each link atomically refuses existing files, directories and symbolic links.
# The pair is not a filesystem transaction; consumers must verify the checksum.
python3 - "$temporary_archive" "$package_root/product.tar.gz.sha256" \
    "$output_archive" "$archive_sha256" <<'PY'
import hashlib
import os
from pathlib import Path
import shutil
import stat
import sys
import tempfile

archive, checksum, destination = map(Path, sys.argv[1:4])
with tempfile.TemporaryDirectory(prefix=".longo-product-publish-", dir=destination.parent) as temporary:
    staged = Path(temporary)
    local_archive, local_checksum = staged / "archive", staged / "checksum"
    shutil.copyfile(archive, local_archive)
    shutil.copyfile(checksum, local_checksum)
    digest = hashlib.sha256()
    with local_archive.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != sys.argv[4] or local_checksum.read_bytes() != checksum.read_bytes():
        raise SystemExit("Staged publication bytes differ from the verified archive")
    published = []
    try:
        for source, target in ((local_archive, destination),
                               (local_checksum, Path(str(destination) + ".sha256"))):
            identity = source.lstat()
            os.link(source, target, follow_symlinks=False)
            published.append((target, identity.st_dev, identity.st_ino))
    except BaseException:
        # Reclaim only names still referring to this invocation's published files.
        for target, device, inode in reversed(published):
            try:
                current = target.lstat()
            except FileNotFoundError:
                continue
            if stat.S_ISREG(current.st_mode) and (current.st_dev, current.st_ino) == (device, inode):
                target.unlink()
        raise
PY
printf 'Verified terminal product archive: path=%s bytes=%s sha256=%s\n' \
    "$output_archive" "$archive_bytes" "$archive_sha256"
