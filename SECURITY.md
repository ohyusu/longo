# Security Policy

English | [简体中文](SECURITY.zh.md)

Longo is a Developer Preview. Evaluate its boundaries in your deployment before
using it with sensitive data or externally visible actions. It does not provide
a general sandbox or an exactly-once execution guarantee.

## Reporting a vulnerability

Use GitHub private vulnerability reporting for
[`ohyusu/longo`](https://github.com/ohyusu/longo/security/advisories/new) when it
is enabled. If private reporting is unavailable, ask the maintainer for a private
contact channel without including the vulnerability details in a public issue.

Include the affected version or commit, a minimal reproducer, impact and any
known mitigation. Do not post credentials, exploit payloads, model transcripts,
Tool arguments or Session data publicly.

## Runtime and deployment boundaries

- Tool schema, limits and exact-call admission run before the Host handler.
  Policy or approval does not isolate the handler from the JVM's permissions.
- In-process extensions can access the Host's filesystem, network and credentials.
  Use a separately qualified process, container or operating-system boundary for
  lower-trust code.
- The Code runtime has an opt-in Docker/Podman boundary for `run_command`.
  It requires a digest-pinned image and explicit Host policy, keeps Provider
  credentials on the Host, and treats unconfirmed cleanup as `UNKNOWN`.
  Read/search/patch and other handlers do not automatically move into that
  container. Qualification is specific to the engine, platform and task used.
- Remote context, Skills and protocol metadata cannot grant local permission.
  The Host selects the exact tool binding and authorizes its exact call.
- JSON, complete Provider responses, stream aggregation, event replay, Session
  stores and Skill packages have input and retention bounds. Applications and
  custom adapters must preserve them.
- File Sessions and file attestation are not encrypted. Their directories and
  operational identifiers require Host-level access controls and retention
  policies. A file store is not a distributed external-effect journal.
- Timeout or cancellation after dispatch can leave Provider or WRITE outcomes
  unknown. Reconcile the original operation before deciding whether to retry;
  a failed client observation does not prove rollback or non-execution.
- Event attributes and built-in metrics avoid raw payloads by default, but
  custom metadata, adapters and exported diagnostics require their own data
  review. Do not encode credentials or personal data in names or correlation IDs.

The [threat model](docs/reference/THREAT_MODEL.md) records the maintained risk
boundaries. The [operations runbook](docs/reference/OPERATIONS_RUNBOOK.md) covers
containment, investigation and recovery. Architecture ownership is defined in
the [architecture index](docs/architecture/README.md).

## Evaluation tooling and third-party licenses

Optional evaluation tooling can refer to external task images and evaluator
code with separate licenses. An upstream repository's root license does not
override file-level notices.

External evaluation materials are not part of the Longo license grant.
Review applicable notices and restrictions before using them.

Evaluation methodology and its limits are documented in
[HarnessBench](docs/reference/HARNESSBENCH.md) and the [evaluation tools](evals/code/README.md).

## Development and release checks

The repository defines dependency, license, CodeQL, OSV and release-artifact
checks. Verify their actual results for the candidate being reviewed.
Release evidence must include current dependency and license inventories,
checksums, provenance and the applicable Java, Node/Electron and Chromium
third-party notices. Historical passing logs are not a current security review.

Hosted workflows use only standard GitHub-hosted runners in public repositories.
Dependency review checks pull requests. OSV scans the main branch and release
tags. Java CodeQL checks the independent SDK reactor on ordinary changes and
all security workflow runs. The separate full Java analysis includes the
CompileFlow integration and Managed product on release tags, the weekly
security schedule or explicit dispatch. JavaScript and TypeScript analysis also
checks ordinary changes. Tag attestation uses GitHub's public-repository service.

Private checkouts use the same local tests, dependency inventory and license
verification without hosted paid features. A skipped workflow is not passing
security evidence. Release qualification requires the actual applicable scan
and attestation results; do not substitute historical results or lower a gate.

These checks supplement review; they do not prove that a deployment is isolated
or that every dependency is safe. Security fixes target the current development
branch until a public release establishes a version-support policy.
