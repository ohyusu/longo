# Releasing Longo

English | [简体中文](RELEASING.zh.md)

The root POM defines the candidate version. Published Maven coordinates are
immutable. Run the candidate workflow before upload.

## Preconditions

- The release commit is reviewed and the worktree is clean.
- `JAVA_HOME` and `PATH` select the same JDK 17 toolchain for Maven, `javap`
  and the release verifier. The official workflow pins Temurin `17.0.20+8`.
- Git, Python 3.9+, ripgrep (`rg`), `jq` and an installed Maven executable (`mvn`)
  are available for source, artifact and isolated consumer checks. The consumer
  must be able to resolve third-party dependencies from Maven Central.
- The root POM version is non-SNAPSHOT and matches the intended `v...` tag.
- `product/clients/desktop/package.json` has the same release version as the
  root POM; the Desktop workflow rejects a mismatched tag before packaging.
- `CHANGELOG.md` and the declared API contract are complete.

Build the optional CompileFlow bridge from the [paired upstream revision](../integrations/compileflow/README.md) recorded in the release checkout.

## Review publication history

Review the source tree, reachable commits and refs intended for publication.
Do not publish private files, credentials or unrelated local refs.

For a complete checkout, run the scoped history gate before publishing:

```bash
python3 scripts/release_source_policy.py --root . --history "$(git rev-parse HEAD)"
```

The gate checks every distinct tree reachable from the exact commit for
forbidden source paths, local checkout paths in public documentation, and
high-confidence credential shapes in text source.
It rejects shallow history and does not scan unrelated local backup refs.
The real release-tag source check runs this gate automatically. It is a
narrow source-policy check, not a substitute for secret scanning or review
of commit messages, contributor information and all intended public refs.

Publish only explicitly reviewed branches and release tags. Never use a mirror
push or push all refs from a working repository: local tool snapshots, backup refs
and private review history are not part of the public project. The source archive
and release evidence must identify the final reviewed public commit and tree.

## Continuous verification

All hosted jobs are restricted to public repositories and standard GitHub-hosted
runners. In a private repository, use the local commands and do not count a
skipped job as evidence. Do not enable paid runners, private security add-ons
or automatic live Provider requests. Keep diagnostic artifacts short-lived;
retain release evidence separately from disposable CI reports.

Ordinary pushes and pull requests run the JDK 17 SDK, client and source-contract
checks. Dispatch the [CI workflow](../.github/workflows/ci.yml) with
`full_validation=true` for the additional JDK 21/25, PostgreSQL, offline evaluation
and browser end-to-end checks. Release evidence runs that full verification
before building and verifying the release candidate. The optional native
Desktop, physical database recovery, Collector, audit and soak checks are
explicitly dispatched when qualifying those capabilities.

Live Provider conformance is optional and must be explicitly requested using
existing free Provider quota; it is not a prerequisite for the offline SDK
build. The signed Desktop distribution remains separate from source and SDK
releases and requires existing signing credentials.

## Build the candidate

```bash
sh scripts/check-release-source.sh "v$(./mvnw -q -DforceStdout help:evaluate \
  -Dexpression=project.version)"
sh scripts/verify-workflow-action-pins.sh
./mvnw -B -ntp -Prelease-artifacts clean verify
sh scripts/verify-release-reproducibility.sh --compare-tested-candidate
sh scripts/package-source-release.sh \
  "/absolute/new/longo-$(./mvnw -q -DforceStdout \
    help:evaluate -Dexpression=project.version)-source.tar.gz" \
  "v$(./mvnw -q -DforceStdout help:evaluate -Dexpression=project.version)"
```

The current publication scope contains nineteen Java artifacts and is defined by
`scripts/release-modules.txt` and `scripts/release-artifact-variants.json`. It includes
the same-version first-party Protocol and Session codec artifacts, embedded HTTP
preview adapter, remote Session client and local diagnostics. The
[compatibility policy](COMPATIBILITY_POLICY.md) defines the public contracts.

A successful current-candidate run produces `target/release-staging/` containing the selected published binary,
source and Javadoc JAR sets, POMs, legal files, the aggregate CycloneDX 1.6
SBOM and `SHA256SUMS`. The verifier also checks stable automatic module names,
embedded LICENSE/NOTICE files, the API's JDK-only dependency surface and the
kernel footprint budget (API/Core/Protocol JAR sizes plus a five-JAR, 4 MiB reviewed
Core runtime allowlist), and the absence of SNAPSHOT dependencies in a real
release. Before staging, JDK 17 also regenerates the effective public classfile
surface of all selected JARs and compares supported public types, their generic
signatures, erased descriptors and constants with the reviewed
`docs/reference/PUBLIC_API_BASELINE.txt`; any addition, removal or change fails.
`scripts/release-modules.txt` records the Java module identities;
`scripts/release-artifact-variants.json` additionally fixes their exact variants,
parent/BOM POMs, the sole Harness `tests` test-classpath attachment and the
existing parent `cyclonedx` JSON metadata attachment. The publication-scope gate proves that the
default reactor is exactly those selected Java artifacts, the BOM and the explicitly non-published Product/example and incubating artifacts,
and that the Central profile excludes those artifacts while retaining manual review of a
`VALIDATED` deployment. A downstream smoke consumer then reconstructs a Maven
repository from staged Parent/JAR/POM bytes, resolves all selected coordinates into
a fresh local repository, compares the resolved bytes, and compiles representative
supported public entry points on the Java 17 module path. Internal Protocol/codec
publication does not turn their collaboration types into supported public API.
The gate then builds a second named consumer that depends directly on API and
Core. Core brings in Protocol as a transitive dependency. This consumer runs a
model → tool → model owned loop from the resolved artifacts. The external consumer uses private repositories, explicit minimal
user/global settings and a controlled Maven/JVM launch environment. This consumer
boundary does not certify the environment of upstream builds. The separate File-only
plain/BOM lanes retain their fixed business fixture and compare actual resolved graphs;
BOM-managed coordinates alone do not add runtime dependencies. Protocol and HTTP
have separate staged consumers: each imports the candidate BOM and declares
only its own artifact without an explicit dependency version. The release
consumer gate resolves each in a fresh private Maven repository, checks the exact
first-party dependency closure and staged JAR and POM bytes, and runs the strict
reader or authenticated loopback HTTP fixture on both the classpath and module
path. These are bounded smoke tests, not general Protocol API stability or
remote deployment qualification. Neither File nor the all-modules fixture
substitutes for these lanes.
Published JARs currently expose stable automatic module names, so the runtime
smoke resolves the complete Maven-derived path with `ALL-MODULE-PATH`; it does
not pretend that a partially explicit JPMS graph can carry automatic-module
transitive dependencies.
Derive the expected Maven payload and staged file identities from those two
machine-readable manifests. Java variants, parent/BOM POMs, the Harness tests
attachment, release metadata and distribution legal files have distinct roles.
The parent CycloneDX attachment uses the same staged aggregate SBOM bytes under
its Maven filename; do not duplicate it in flat staging. Exact identity sets and
hashes govern admission. Record the actual signed Central bundle inventory from
the plugin output rather than inferring it from historical staging counts.

The source check requires a
clean repository and proves that the release tag resolves to `HEAD`. The
release evidence and Central validation workflows pin Temurin `17.0.20+8`.
Each saves the staged manifest from the tested build, then runs two clean
rebuilds of the same Git-visible source in isolated directories. All three
builds must have identical `SHA256SUMS` for the candidate to pass. Different
compiler or Javadoc versions can produce different bytes even with `--release 17`.
All external GitHub Actions are independently checked for full 40-character
commit revisions across both `.yml` and `.yaml` workflows; version comments
remain review aids, never executable trust anchors.

The source packager accepts only a clean Git `HEAD` (and, for a release, a tag
pointing to that exact commit), uses `git archive` plus timestamp-free gzip,
requires the complete checksum-pinned Maven Wrapper, extracts and revalidates
one archive root, and rejects AppleDouble, `.DS_Store`, build output,
`node_modules`, VCS state and common local credential files. Its checksum log
also reports the exact commit and tree identities so CI evidence can bind the
source archive, tests, SBOM and published artifacts to one revision.

Source admission also compares every archive entry against the reviewed Git tree,
including each file's bytes and mode. All intended source, tests, resources, build
inputs and public documentation must be in that commit; a partial verification
snapshot is not a source release. Remove private research, local review reports,
generated evidence, logs and credentials from the public tree before release.
Do not hide tracked content with `export-ignore` or weaken the full-tree check.
The source policy checks public documentation for absolute local checkout paths
and text source for high-confidence credential shapes in the Git index.
Use repository-relative paths, environment variables and synthetic placeholders.
The diagnostic identifies the file and rule, not the matched credential.
Binary payloads and other secret formats require independent review.
`python3 scripts/release_source_policy.py --root . --working-tree` previews the
prospective tree, including unignored new files, but cannot qualify the index.
This narrow content check supplements, rather than replaces, secret scanning
and human review of the intended public history.

The product source gate also validates the complete pinned Bun licensing
inventory before creating or accepting a source archive. Every declared
material must be a nonempty regular file with the recorded SHA-256; the
native component inventory and the retained Bun source directory must agree.
This verifies the retained materials, not whether every possible third-party
obligation has been satisfied for every distributed target binary.

Raw execution evidence has a separate retention/checksum boundary: local `target/`
and `*.log` files are ignored, and tracked `target` paths are forbidden in a source
release. Do not force-track build output to satisfy an evidence manifest or assume
ordinary `git add` includes every raw execution file.

Source and Javadoc attachment is deliberately scoped to the
`release-artifacts` profile. A normal `./mvnw verify` is the JDK 17/21/25 runtime
compatibility path and does not depend on version-specific Javadoc behavior;
the fixed JDK 17 release path remains the sole authority for full DocLint and
the bytes published to Central.

For a local dry run of the current development snapshot only:

```bash
ALLOW_SNAPSHOT_RELEASE=1 sh scripts/verify-release-reproducibility.sh
sh scripts/verify-non-snapshot-release.sh
```

The synthetic non-SNAPSHOT gate prints its private temporary evidence directory.
It retains the captured source archive digest, synthetic version, actual exit
status, staging checksums, artifact inventory and bounded consumer receipts
outside the checkout. Successful export removes the large temporary build tree;
failed export retains it for diagnosis. These local receipts do not qualify a
Git commit or replace the tagged release evidence. Keep them out of Git.

The first command exercises reproducibility for the current development
snapshot. The second creates `0.0.0-release-smoke` only in an isolated temporary
copy and updates all reactor POMs. The version conversion uses
`-DupdateBuildOutputTimestampPolicy=never` to preserve the source-controlled
`project.build.outputTimestamp`, so repeating the conversion does not introduce
wall-clock timestamps into the parent POM and JAR entries. The gate runs the real
non-SNAPSHOT verifier, rejects any staged SNAPSHOT reference or non-published
module, and compiles the isolated downstream Maven consumer. Neither command
changes the working tree.
The snapshot escape does not weaken the real tag workflow; a release tag still
rejects SNAPSHOT versions.

## Public Java API

Verify the candidate JARs against the reviewed public API inventory with JDK 17:

```bash
JAVA_HOME=/path/to/jdk17 sh scripts/verify-public-api.sh
```

For an intentional API change, rebuild the candidate JARs, run the same command
with `--update`, and review the inventory diff.

## Tag and provenance

The tag must be `v${project.version}`. The `Release evidence` workflow runs full
CI, rebuilds the candidate on JDK 17, verifies reproducibility, uploads evidence
and scans the resolved dependency inventory. A tag run also packages the reviewed
Git tree and attests the Maven staging files, source archive and checksum with
GitHub OIDC/Sigstore. After the workflow succeeds, download its
`longo-source-<run-id>` artifact and attach the enclosed
`longo-<version>-source.tar.gz` and its matching `.sha256` file to the GitHub
Release. Use those exact bytes. Tags are never moved or reused.

## Longo Code Terminal

Terminal archives must include the verified `node-licenses/` notices, inventory
and license texts, plus `bun-runtime-licenses/` with the pinned runtime source
references and upstream notices. The distribution verifier and release packager
check the inventory and actual file bytes; missing legal inputs fail the build.
Before publishing a standalone binary, review the bundled runtime's applicable
source and relinking obligations for that binary. Carrying notices alone does
not establish that all redistribution requirements are satisfied.

## Longo Code Desktop

Dispatch Desktop platform evidence explicitly to build unpacked applications
on the three native runners. Ordinary changes verify the shared Renderer and
Desktop shell without packaging all platforms. To attach signed installers,
create the tagged
release first and dispatch the [Desktop workflow](../.github/workflows/desktop-platform.yml)
with its tag and `publish_installers=true`. The
[Desktop release guide](../product/clients/desktop/README.md#release-boundary)
gives the command and the signing requirements.

| Platform | Public artifacts | Protected release inputs |
|---|---|---|
| macOS | signed/notarized DMG, ZIP, `latest-mac.yml` | `MACOS_CSC_LINK`, `MACOS_CSC_KEY_PASSWORD`, `APPLE_API_KEY`, `APPLE_API_KEY_ID`, `APPLE_API_ISSUER` |
| Windows | signed NSIS EXE, blockmap, `latest.yml` | `WINDOWS_CSC_LINK`, `WINDOWS_CSC_KEY_PASSWORD` |
| Linux | AppImage, DEB, `latest-linux.yml` | none |

Source releases and local unsigned packages do not require paid signing
services. Do not request signed installers without already available credentials;
an unsigned local package is not a signed/notarized public installer.

macOS and Windows signing credentials stay in their native build jobs. Each
platform verifies the packaged layout and runs its lifecycle smoke test.
The upload job checks all three updater manifests, writes `SHA256SUMS` and
attests the assets and checksum file through GitHub OIDC. It verifies the
selected tag again before attaching the assets to the existing release.
Existing assets retain their original bytes.

Prerelease application versions accept prerelease updates; stable versions do
not. Downgrades, background downloads and install-on-quit remain disabled. The
GitHub Release therefore supplies the metadata already consumed by the thin
Electron host without creating update state in the shared Renderer or Java
Agent Runtime.

The current matrix releases the native architecture selected by each hosted
runner. Do not claim an additional architecture until its native packaged smoke
passes and any same-platform updater manifests are merged into one canonical
manifest.

## Maven Central

- The real GitHub repository and protected release environment are configured,
  and Central Portal shows the publisher's `io.github.ohyusu` namespace as
  **Verified**. A matching GitHub handle or POM groupId alone does not grant
  publication authority.
- A signing key is available only to the protected preparation job. Central
  Portal credentials are injected only into its explicit upload step.

Run `Maven Central validation` for an immutable release tag. Its credential-free
job verifies the exact source commit, full candidate and reproducibility, then
exports the commit/version and SHA256SUMS digest. The protected job checks out
that exact commit and proves the tag still identifies it. Configure environment
reviewers and the authorized primary GPG fingerprint as
`MAVEN_GPG_PRIMARY_FINGERPRINT`. Signing subkeys must bind to that primary key.

The pinned Central plugin 0.12.0 always has `skipUpload=true` and
`ignorePublishedComponents=false`. `-Dcentral.publish=true clean deploy` therefore
prepares a local signed bundle only; this does not produce a remote VALIDATED
receipt. After preparation the workflow rebuilds staging, compares the unsigned
manifest digest with the first job, and verifies the actual ZIP payload set,
bytes, four checksums and each detached signature. Signatures use local keys only.
Source commit/tree/tag/version are mandatory for formal bundle/upload admission;
null source identity remains local preparation. No post-verification Maven deploy
is permitted to regenerate upload bytes.

`upload_for_validation` defaults to false. When explicitly enabled and protected
environment approval succeeds, only the upload step receives Central credentials.
It uploads the verified ZIP through the Portal API as USER_MANAGED, using a private
open file descriptor whose bytes were rehashed. It records deploymentId before
polling for VALIDATED. A timeout or unknown upload response is not permission to
retry: retain evidence, inspect the original deployment, and continue with its ID.
There is no automatic publish/drop operation. Final public publication remains a
separate authorized Portal action. Manual upload of the same verified ZIP is a
fallback after investigating the API failure, not an unrecorded second attempt.

The Harness tests attachment is same-version internal test-classpath collaboration,
not stable SDK API or a new module. It includes its actual test Java sources and
LICENSE/NOTICE. The provenance gate binds frozen sources and compiler input/output
lists to every actual class and JAR byte; it does not prove compiler semantics.
The independent tests consumer explicitly supplies JUnit/AssertJ, compiles an
inherited corpus seam and loads the actual tests/main JARs. It does not execute
conformance behavior or put the two same-module-name JARs on module-path.
`target/release-evidence/` retains these checks separately from reproducible staged
payloads. Unknown classifiers/metadata are rejected rather than silently published.

Before adopting the path, run offline helper negatives and a real bundle-only
synthetic non-SNAPSHOT preparation with a disposable signing key and no Central
credentials. That does not qualify the real release signer, complete current
release, or external upload. The actual protected formal run supplies those
independent qualifications; this configuration alone does not.

## Failure and rollback

- Before Central publish: discard the deployment, fix the source and create a
  new candidate.
- After Central publish: never overwrite, delete or retag. Publish a corrected
  patch/pre-release version with explicit migration notes.
- A GitHub attestation proves provenance, not correctness; consumers and the
  release job must still verify tests, compatibility, SBOM and hashes.
