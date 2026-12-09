# Security Policy

English | [简体中文](SECURITY.zh.md)

Longo is a developer preview. Before giving it sensitive data or permission to change an external system, review the safeguards in your deployment. Longo does not isolate arbitrary Java code or guarantee exactly-once execution.

## Reporting a vulnerability

Use GitHub private vulnerability reporting for
[`ohyusu/longo`](https://github.com/ohyusu/longo/security/advisories/new) when it
is enabled. If private reporting is unavailable, ask the maintainer for a private
contact channel without including the vulnerability details in a public issue.

Include the affected version or commit, a minimal reproducer, impact and any
known mitigation. Do not post credentials, exploit payloads, model transcripts,
Tool arguments or Session data publicly.

## Runtime and deployment boundaries

- The runtime checks tool arguments and execution limits, and applies configured admission policies before calling the handler. Applications must supply the authorization rules they need. Policies and approvals do not restrict the handler's JVM privileges.
- In-process extensions can access the Host's filesystem, network and credentials.
  Use a separately qualified process, container or operating-system boundary for
  lower-trust code.
- Longo Code can restrict `run_command` using the local OS sandbox (Seatbelt on macOS, bubblewrap on Linux) or an explicitly configured Docker/Podman container. The local sandbox limits writes and denies network access; it does not provide a persistent cleanup receipt for recovery after a host crash. Full-access host commands are not sandboxed. Recoverable command execution requires OCI, with a digest-pinned image and verified cleanup. File, search and patch handlers still run on the host. For the bundled local Product Host, admission checks the configured OCI launcher, or the required local sandbox launcher for a coding task, before recording a new task. Launcher availability is not proof that isolation will succeed. Native Windows does not support the default local sandbox. With no configured OCI runner, read-only Plan mode does not require a command launcher and forbids workspace mutations and command dispatch even under `FULL_ACCESS`. See [command execution and recovery](docs/reference/EXECUTION_RELIABILITY.md) before choosing a backend.
- Remote context, skills and protocol metadata cannot grant permissions. The host selects the tool implementation and authorizes each invocation.
- Longo limits JSON input, model responses, streamed data, event replay, session storage and skill packages. Applications and custom adapters must enforce the same limits.
- File Sessions and file attestation are not encrypted. Their directories and
  operational identifiers require Host-level access controls and retention
  policies. A file store is not a distributed external-effect journal.
- A timeout or cancellation after dispatch can leave a model call or external write in an unknown state. Check the outcome of the original operation before retrying; a client-side failure does not prove rollback or non-execution.
- Raw runtime events can contain generated text, tool-argument deltas and provider attributes. The built-in OpenTelemetry mapping excludes those payloads; other event subscribers, CLI event output, adapters and exported diagnostics require their own data review. Do not encode credentials or personal data in names or correlation IDs.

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
