# Releasing Longo

English | [简体中文](RELEASING.zh.md)

The root POM defines the release version. Publish only reviewed, tested bytes. Maven coordinates and release tags are immutable. Source archives, the Java SDK and signed desktop installers are separate deliverables; you do not need to publish all three together.

## Preconditions

- Review the release commit and its history; use a clean checkout.
- Set JAVA_HOME and PATH to the same JDK 17 for Maven, javap and the release scripts. The official release workflows pin Temurin `17.0.20+8`.
- Install Git, Python 3.9+, ripgrep, jq and Maven. Independent consumers need access to their third-party Maven dependencies.
- Use a non-SNAPSHOT version matching the intended `v<version>` tag. The Desktop package version must also match the root POM.
- Update both editions of the changelog and the applicable API contract. Review the bilingual manifest before recording a pair.

To qualify the optional CompileFlow integration, build the [paired upstream revision](../integrations/compileflow/README.md). Managed execution has its own JDK 21+ requirement; compiling the Java SDK for 17 does not change it.

## Review publication history

Review the source, reachable commits and refs intended for publication. In a complete checkout, run:

```bash
python3 scripts/release_source_policy.py --root . --history "$(git rev-parse HEAD)"
```

This gate checks every distinct reachable tree for prohibited paths, local checkout paths in public docs and high-confidence credentials in text. Shallow histories are rejected. The tagged release source check runs the same gate. Review commit messages, author information, binary inputs and other secret formats separately.

Publish only the intended branches and tags. Do not mirror-push the working repository or publish all local refs. Remove private research, review output, generated logs and credentials from the public tree. Do not use export-ignore to conceal tracked content.

## Continuous verification

Use standard GitHub-hosted runners in the public repository. For private development, run the checks locally; a skipped job is not a passing check. Paid runners and private security add-ons are not required by this release procedure.

Ordinary pushes and pull requests run SDK, client and source checks with JDK 17. Dispatch [CI](../.github/workflows/ci.yml) with `full_validation=true` for JDK 21/25, PostgreSQL, offline evaluation and browser end-to-end checks. Release evidence invokes full CI. Dispatch the separate Desktop, physical recovery, Collector, audit and soak workflows when claiming the corresponding capabilities.

Live model conformance is optional; only request it with explicit authorization and available quota. Source and SDK releases do not require paid model requests or desktop signing credentials. Keep short-lived diagnostics separate from retained release evidence.

### Reuse validation evidence

Qualify a fixed candidate commit rather than launching the full platform matrix
for each intermediate change. Before manually dispatching a workflow, inspect
existing runs for that exact commit and required configuration, for example:

```bash
gh run list --workflow desktop-platform.yml --commit "$(git rev-parse HEAD)" \
  --limit 20 --json databaseId,displayTitle,status,conclusion,url
```

Desktop run titles distinguish unsigned evidence from publishing and record the
selected macOS runner. Reuse a matching active run or completed successful run;
missing, expired or differently configured evidence is not a pass. Coordinate a
single maintainer for each candidate. Do not dispatch another full workflow just
to check progress. For a runner acquisition failure, rerun only the affected job
on the same commit when capacity is available. For code or configuration failures,
fix the cause and validate the corrected commit. Do not repeatedly retry Maven
Central HTTP 429 responses: respect rate limits and reuse dependency caches. Never
mark a skipped, cancelled or incomplete check as passing evidence.

## Build the candidate

After review, ensure the intended local tag already exists at the exact candidate HEAD. The following commands check that tag, build the SDK and create a new source archive. They do not upload a Maven bundle or publish a GitHub Release.

```bash
sh scripts/check-release-source.sh "v$(./mvnw -q -DforceStdout org.apache.maven.plugins:maven-help-plugin:evaluate \
  -Dexpression=project.version)"
sh scripts/verify-workflow-action-pins.sh
./mvnw -B -ntp -Prelease-artifacts clean verify
sh scripts/verify-release-reproducibility.sh --compare-tested-candidate
sh scripts/package-source-release.sh \
  "/absolute/new/longo-$(./mvnw -q -DforceStdout \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)-source.tar.gz" \
  "v$(./mvnw -q -DforceStdout org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)"
```

The Java release selects nineteen artifacts listed in `scripts/release-modules.txt`. The variants manifest, `scripts/release-artifact-variants.json`, specifies the binary, source, Javadoc and POM identities, Parent/BOM POMs, Harness tests attachment and Parent CycloneDX metadata attachment. It excludes Product, examples and other non-published modules from Central. The [compatibility policy](COMPATIBILITY_POLICY.md) identifies the supported API; publication alone does not make every Protocol or codec type a stable interface.

A successful candidate build writes `target/release-staging/` with those payloads, legal files, CycloneDX 1.6 SBOM and SHA256SUMS. It checks automatic module names, embedded LICENSE/NOTICE, the JDK-only API dependency graph, the API/Core/Protocol JAR budgets and the reviewed five-JAR, 4 MiB Core runtime allowance. Real releases reject SNAPSHOT dependencies. The Parent CycloneDX attachment uses the staged aggregate SBOM bytes; it is not another flat staging file. Derive the expected payload from the manifests, not a historical file count.

Before staging, JDK 17 regenerates the effective public classfile inventory and compares it with `docs/reference/PUBLIC_API_BASELINE.txt`. Additions, removals and changes to supported types, generic signatures, erased descriptors or constants fail until the reviewed baseline is updated.

Independent Maven consumers resolve the actual staged bytes in fresh private repositories with explicit minimal settings and controlled launch environments. They verify:

- The selected artifacts and representative public APIs on the Java 17 module path.
- A model → tool → model loop depending directly on API and Core, with Protocol resolved transitively.
- File-only consumption, both with explicit versions and with the BOM.
- Protocol-only and HTTP-only consumers importing the BOM, resolving their exact first-party dependency closures and running the strict reader or authenticated loopback HTTP fixture on both classpath and module path.

The runtime module-path checks use ALL-MODULE-PATH because the published JARs expose automatic module names. These checks verify the selected artifact graphs, not arbitrary upstream build environments or mixed-version compatibility. Source and Javadoc attachments belong to the release-artifacts profile; ordinary verify tests runtime compatibility independently of release-specific DocLint.

The release and Central workflows use the pinned JDK and save the tested staging manifest, then make two clean rebuilds of the same Git-visible source in isolated directories. All three SHA256SUMS must match. Compiler and Javadoc versions affect bytes even with --release 17. External Actions must be pinned to complete 40-character commits in both YAML extensions.

The source packager checks clean HEAD, tag identity when supplied, source policy, current protocol, Maven Wrapper checksum, retained product/license inputs, documentation links and complete bilingual coverage. It uses git archive and timestamp-free gzip, verifies every archived entry's path, bytes and mode against the Git tree, extracts one root and repeats product and documentation checks. It rejects forbidden artifacts such as node_modules, build output, local credentials and VCS data. The output and checksum must be new paths; do not overwrite previous archives. If the second file cannot be published, the first may remain; the script reports failure without deleting another owner's path.

The source policy preview `python3 scripts/release_source_policy.py --root . --working-tree` includes unignored new files but does not qualify the index. Use relative links and synthetic placeholders. Retain build reports and logs outside the public tree. The Bun license inventory check verifies retained files and digests; separately review redistribution obligations for actual binaries.

For a local preparation check of a development snapshot, use:

```bash
ALLOW_SNAPSHOT_RELEASE=1 sh scripts/verify-release-reproducibility.sh
sh scripts/verify-non-snapshot-release.sh
```

The first command checks snapshot reproducibility. The second creates `0.0.0-release-smoke` in an isolated copy, changes all reactor POMs with updateBuildOutputTimestampPolicy=never, and runs the actual non-SNAPSHOT verifier and independent consumer. Neither changes the working tree. The synthetic gate prints a private evidence directory containing source archive digest, version, exit status, staging checksums, inventory and consumer receipts. It removes large temporary build trees on success and retains failure diagnostics. Keep those files out of Git. These development checks do not qualify an actual tag or permit SNAPSHOT releases.

## Public Java API

Use JDK 17 to compare the candidate with the reviewed API inventory:

```bash
JAVA_HOME=/path/to/jdk17 sh scripts/verify-public-api.sh
```

For an intentional API change, rebuild the candidate JARs, repeat with `--update`, and review the inventory diff before committing.

## Tag and provenance

The tag must be `v${project.version}` and identify the reviewed candidate. The Release evidence workflow runs full CI, rebuilds and checks reproducibility, uploads evidence and scans resolved dependencies. A tag run attests Maven staging, the source archive and checksum through GitHub OIDC/Sigstore. Download the workflow's `longo-source-<run-id>` artifact and attach the enclosed `longo-<version>-source.tar.gz` and corresponding .sha256 to the GitHub Release. Use the exact verified bytes. Never move or reuse a release tag.

## Longo Code Terminal

Terminal archives include the verified node-licenses inventory and license texts, plus bun-runtime-licenses with pinned source references and upstream notices. Missing or changed legal files fail packaging. Review the bundled runtime's applicable source and relinking obligations before distributing a standalone binary; notices alone do not satisfy every redistribution requirement.

## Longo Code Desktop

Run Desktop platform evidence explicitly on the three native runners. Ordinary changes verify the shared UI and shell without building installers for every platform. For signed installers, create the tagged release first and dispatch the [Desktop workflow](../.github/workflows/desktop-platform.yml) on that tag with `publish_installers=true`. See the [Desktop release guide](../product/clients/desktop/README.md#release-boundary).

Each passing unpacked application is available as `longo-code-<OS>-<ARCH>.tar.gz` for 30 days. Extract the archive with `tar -xzpf` to preserve executable permissions and symbolic links.

| Platform | Public artifacts | Protected inputs |
|---|---|---|
| macOS | Signed/notarized DMG, ZIP, latest-mac.yml | MACOS_CSC_LINK, MACOS_CSC_KEY_PASSWORD, APPLE_API_KEY, APPLE_API_KEY_ID, APPLE_API_ISSUER |
| Windows | Signed NSIS EXE, blockmap, latest.yml | WINDOWS_CSC_LINK, WINDOWS_CSC_KEY_PASSWORD |
| Linux | AppImage, DEB, latest-linux.yml | None |

Source releases and local unsigned packages need no paid signing service. Do not request signed installers without the existing signing credentials. Local unsigned packages are not signed or notarized installers.

The macOS and Windows jobs keep signing credentials on their respective runners. Each platform checks the packaged layout and lifecycle. The upload job checks all three update manifests, writes SHA256SUMS, attests assets and checksums, and rechecks the tag before attaching to the existing release. Preserve existing asset bytes.

Prereleases can accept prerelease updates; stable versions do not. Downgrades, background downloads and install-on-quit are disabled. The release matrix covers only the actual runner architectures. Additional architectures require native packaged smoke tests and one canonical same-platform update manifest.

## Maven Central

First verify that the Central Portal grants publication of `io.github.ohyusu`. A matching GitHub handle or groupId is not sufficient. Protect the release environment, signing key and Central credentials.

Run Maven Central validation for an immutable tag. The credential-free job verifies source, candidate and reproducibility and exports commit, version and SHA256SUMS digest. The protected job checks out that exact commit and checks the tag again. Configure environment reviewers and MAVEN_GPG_PRIMARY_FINGERPRINT; signing subkeys must belong to that primary key.

Central plugin 0.12.0 uses skipUpload=true and ignorePublishedComponents=false. Consequently `-Dcentral.publish=true clean deploy` prepares a local signed bundle only, not a remote VALIDATED deployment. The workflow rebuilds staging, compares its unsigned manifest with the first job, and verifies the actual ZIP inventory, bytes, four checksums and every detached signature. A formal bundle and upload require commit/tree/tag/version identity; absent source identity denotes local preparation. Do not regenerate upload bytes with a later deploy.

`upload_for_validation` defaults to false. Only after explicit selection and protected-environment approval does the upload step receive Central credentials. It uploads the verified ZIP as USER_MANAGED through the Portal API, using the rehashed bytes from a private file descriptor. It records deploymentId before polling for VALIDATED. If upload times out or its outcome is unknown, investigate the original deployment and continue using its ID. Do not submit another upload merely because the first response was lost. There is no automatic publish or drop. Final public publication is a separate authorized Portal action; manual upload of the same ZIP is a fallback only after resolving the original attempt.

For status recovery, download the original sealed artifact. Repeat the original upload command with `--resume-only` in place of `--upload-user-managed`, retaining the original ZIP, bundle receipt, expected hashes, output path and adjacent `upload-receipt.ack.json`. The command verifies the source and bundle and only polls that deployment. An intent without an acknowledgment requires Portal reconciliation. Workflow reruns and new dispatches with a retained per-tag intent are blocked. Artifact retention is finite, so reconcile older deployments independently before authorizing a new attempt.

The Harness tests attachment contains the actual test sources and LICENSE/NOTICE. It is same-version internal test collaboration, not SDK API. Its provenance check binds frozen source and compiler input/output lists to actual class and JAR bytes. The independent tests consumer explicitly provides JUnit/AssertJ and compiles the inherited corpus seam; it does not execute conformance tests or put two same-module-name JARs on module path. Store this evidence in target/release-evidence rather than the reproducible payload. Unknown classifiers and metadata are rejected. Record the real signed bundle inventory, not a projected staging count.

Before using Central, exercise the offline rejection checks and a synthetic non-SNAPSHOT bundle-only build with a disposable signing key and no Portal credentials. Those results do not qualify the real signer, release or upload.

## Failure and rollback

- Before publication, inspect the original deployment, explicitly discard it if appropriate, fix source and create a new candidate.
- After publication, never overwrite or retag. Publish a corrected patch or prerelease with migration notes.
- Attestation proves provenance, not correctness. Verify tests, compatibility, SBOM and hashes independently.
