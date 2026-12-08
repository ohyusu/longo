#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd -P)
cd "$project_root"

if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    echo "Release source must come from a Git worktree" >&2
    exit 1
fi

repository_root=$(git rev-parse --show-toplevel)
if [ "$repository_root" != "$project_root" ]; then
    echo "Release source must be the repository root: $project_root" >&2
    exit 1
fi

python3 scripts/verify-current-protocol.py

wrapper_properties=.mvn/wrapper/maven-wrapper.properties
for wrapper_path in mvnw mvnw.cmd "$wrapper_properties"; do
    if [ ! -f "$wrapper_path" ]; then
        echo "Release source is missing Maven Wrapper input: $wrapper_path" >&2
        exit 1
    fi
done
if [ ! -x mvnw ]; then
    echo "Release source Maven Wrapper is not executable" >&2
    exit 1
fi
if [ "$(grep -c '^distributionUrl=' "$wrapper_properties")" -ne 1 ]; then
    echo "Maven Wrapper must declare exactly one distributionUrl" >&2
    exit 1
fi
wrapper_url=$(sed -n 's/^distributionUrl=//p' "$wrapper_properties")
case "$wrapper_url" in
    https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/*/apache-maven-*-bin.zip) ;;
    *)
        echo "Maven Wrapper must use an HTTPS Apache Maven Central distribution" >&2
        exit 1
        ;;
esac
if [ "$(grep -Ec '^distributionSha256Sum=[0-9a-f]{64}$' \
        "$wrapper_properties")" -ne 1 ]; then
    echo "Maven Wrapper must pin exactly one lowercase SHA-256 checksum" >&2
    exit 1
fi

sh scripts/verify-release-product-sources.sh "$project_root"

python3 scripts/release_source_policy.py --root "$project_root"
python3 -B scripts/verify-documentation.py
python3 -B scripts/verify-documentation-localization.py --require-complete

worktree_status=$(git status --porcelain=v1 --untracked-files=all)
if [ -n "$worktree_status" ]; then
    echo "Release source worktree is not clean:" >&2
    printf '%s\n' "$worktree_status" >&2
    exit 1
fi

release_tag=${1:-}
if [ -n "$release_tag" ]; then
    case "$release_tag" in
        v[0-9]*) ;;
        *)
            echo "Release tag must use the form v<project-version>: $release_tag" >&2
            exit 1
            ;;
    esac

    if ! git rev-parse --verify --quiet "refs/tags/$release_tag^{commit}" >/dev/null; then
        echo "Release tag does not exist or does not resolve to a commit: $release_tag" >&2
        exit 1
    fi

    head_commit=$(git rev-parse --verify HEAD)
    tag_commit=$(git rev-parse --verify "refs/tags/$release_tag^{commit}")
    if [ "$tag_commit" != "$head_commit" ]; then
        echo "Release tag must point at HEAD: tag=$tag_commit HEAD=$head_commit" >&2
        exit 1
    fi

    # A real tag exposes its reachable history, not merely the clean tip.
    python3 scripts/release_source_policy.py --root "$project_root" --history "$head_commit"
    sh scripts/check-release-version.sh "${release_tag#v}"
else
    sh scripts/check-release-version.sh
fi

printf 'Release source verified: commit=%s%s\n' \
    "$(git rev-parse --verify HEAD)" \
    "${release_tag:+ tag=$release_tag}"
