# Contributing to Longo

English | [简体中文](CONTRIBUTING.zh.md)

Longo `0.1.0-alpha.1` is a developer preview. We welcome bug fixes, clearer documentation and improvements backed by a real use case.

## Before you start

Search existing issues before filing a bug or proposing a feature. A bug report
should include the commit/version, JDK, operating system and architecture, a
minimal reproducer, expected and actual behavior, and the smallest useful log or
event sequence. Remove credentials, prompts, Tool arguments and session data.

Open an issue before investing in a substantial public API, architecture or
behavior change. Small fixes and documentation improvements can go directly to
a focused pull request. See [Support](SUPPORT.md) for where to report bugs and security issues.

## Development baseline

- JDK 17+ for the default SDK; the current Desktop source launcher and Managed
  product graph require JDK 21+ and the [paired CompileFlow dependencies](integrations/compileflow/README.md);
- the checked-in Maven Wrapper (Maven 3.9.13); a separate Maven installation is
  not required for normal SDK builds. Independent release-consumer verification
  uses an explicitly installed Maven executable;
- Bun 1.3.14 for first-party TypeScript, Web, or Desktop changes; Desktop and Web tooling also need Node.js 22.12.0+. Use the
  checked-in lockfile in each client directory and do not regenerate it with a
  different Bun version;
- Git, Python 3.9+ and ripgrep (`rg`) for repository and offline release-contract
  checks; see the [release guide](docs/RELEASING.md) for additional tools;
- default tests use deterministic fixtures and do not require live Provider
  credentials; initial dependency resolution needs network access or a prepared cache.

Run the checks relevant to your change. For prose-only edits, run both documentation verifiers; run affected examples when changing their instructions or code. Java changes require the relevant module tests and the default build; kernel changes also require coverage. CI runs the complete applicable checks on each pull request.

| Change | Command |
|---|---|
| Default Java reactor | `./mvnw -B -ntp verify` |
| One module and its dependencies | `./mvnw -B -ntp -pl :artifact-id -am test` |
| Formatting check | `./mvnw -B -ntp spotless:check` |
| Java formatter semantics | `python3 scripts/verify-java-formatting.py` |
| Documentation | `python3 scripts/verify-documentation.py` and `python3 scripts/verify-documentation-localization.py` |
| Repository boundaries | `sh scripts/verify-repository-boundaries.sh` |
| Coverage | `./mvnw -B -ntp -Pcoverage verify` then `sh scripts/check-kernel-coverage.sh` |
| Shared Web renderer | `cd product/clients/web && bun install --frozen-lockfile --ignore-scripts && bun run verify` |
| Electron Desktop shell | `cd product/clients/desktop && bun install --frozen-lockfile --ignore-scripts && bun run verify` |

Java formatting currently checks trailing whitespace and the final newline. Preserve
existing indentation and wrapping when editing source. Structural formatting is disabled
because PrinceOfSpace 2.2.0 changed the executed values of escaped Java string literals.
The formatter regression applies the exact root POM configuration to a temporary Java
fixture, compiles and executes it before and after formatting, and compares UTF-16 values
for escaped JSON, backslashes, Unicode, text blocks and character literals. CI runs this
regression on each supported JDK; any future structural formatter must pass it before
being enabled. These formatting settings do not change Java compilation or test behavior.

For kernel or cross-cutting runtime changes, run the coverage and documentation checks used by CI:

```bash
./mvnw -B -ntp -Pcoverage verify
sh scripts/check-kernel-coverage.sh
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py
```

The combined kernel coverage report produced through Testkit must have at least 80% line coverage and 70% branch coverage. The default `./mvnw -B -ntp verify` does not check these thresholds.

Changes to public API, dependencies or packaging must also build and verify the
same release evidence as CI:

```bash
./mvnw -B -ntp -Prelease-artifacts clean package -DskipTests
sh scripts/verify-release-candidate.sh
```

Do not add a compatibility exclusion without a reviewed migration decision.
The full release process is documented in `docs/RELEASING.md`.

For the optional CompileFlow integration, first [build the pinned dependencies](integrations/compileflow/README.md), including `com.alibaba.compileflow:compileflow-api:2.0.0-SNAPSHOT`. Then run:

```bash
./mvnw -B -ntp -Pcompileflow-integration verify
```

## Design expectations

1. Preserve one owned model → tool → model control path. Provider adapters
   expose model calls; they do not execute tools or hide another loop.
2. Treat model output, remote context and tool results as untrusted at their
   boundary. Invalid schemas fail before dispatch; invalid values fail before
   business handlers or commit.
3. If a model or tool call may already have reached an external service, a timeout or cancellation does not prove it was never executed. Preserve `MODEL_OUTCOME_UNKNOWN` / `TOOL_OUTCOME_UNKNOWN`.
4. Keep `longo-api` JDK-only and protocol-neutral. Spring, MCP, A2A,
   OpenTelemetry, storage and CompileFlow belong in adapters.
5. Add a focused conformance test for every new state transition, failure
   classification or public contract. Avoid mock-heavy tests that bypass the
   real runtime path.
6. Introduce a shared abstraction when at least two real callers need it, or when it is necessary to enforce a guarantee that cannot be enforced locally.

Public API changes must include migration impact, serialization/event schema
impact and a reason the change cannot remain package-private. Name packages after the functionality they contain, not their visibility. Public bytecode required only for first-party cross-artifact
collaboration must use a semantic package and be recorded in
`scripts/unsupported-public-api-prefixes.txt`.

Keep documentation aligned with the current implementation. State prerequisites, expected results and limitations; link to runnable source and use same-language navigation. When changing the standalone model tutorial, run `python3 scripts/verify-first-model-guide.py` with JDK 17+ and Maven. This check uses a loopback fixture, not a live model.

For the English and Simplified Chinese documentation workflow, terminology and review checks, see [Documentation and localization](docs/LOCALIZATION.md).

## Pull requests

Keep changes narrow and explain:

- the failure mode or user friction being fixed;
- alternatives considered;
- tests added;
- compatibility and dependency-size impact;
- any changes to documented behavior.

Before requesting review, confirm that:

- the PR contains one logical change and identifies related issues;
- behavior changes have focused tests and user-visible changes update the
  changelog or explain why no entry is needed;
- public API changes describe migration, compatibility, serialization and event
  impact;
- relevant local commands and their results are recorded in the PR;
- documentation and examples match the final implementation;
- no generated output, credentials or sensitive Provider/Session data is
  included.
