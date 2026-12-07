# Contributing to Longo

English | [简体中文](CONTRIBUTING.zh.md)

Longo is still an experimental `0.1.0-alpha.1`. Contributions
should make the runtime easier to understand or strengthen a demonstrated
correctness boundary; feature count is not a goal by itself.

## Before you start

Search existing issues before filing a bug or proposing a feature. A bug report
should include the commit/version, JDK, operating system and architecture, a
minimal reproducer, expected and actual behavior, and the smallest useful log or
event sequence. Remove credentials, prompts, Tool arguments and session data.

Open an issue before investing in a substantial public API, architecture or
behavior change. Small fixes and documentation improvements can go directly to
a focused pull request. See `SUPPORT.md` for routing and security boundaries.

## Development baseline

- JDK 17+ for the default SDK; the current Desktop source launcher and Managed
  product graph require JDK 21+ and their documented paired dependencies;
- the checked-in Maven Wrapper (Maven 3.9.13); a separate Maven installation is
  not required for normal SDK builds. Independent release-consumer verification
  uses an explicitly installed Maven executable;
- Bun 1.3.14 for first-party TypeScript, Web, or Desktop changes; use the
  checked-in lockfile in each client directory and do not regenerate it with a
  different Bun version;
- Git, Python 3.9+ and ripgrep (`rg`) for repository and offline release-contract
  checks; additional release tools are listed in `docs/RELEASING.md`;
- default tests use deterministic fixtures and do not require live Provider
  credentials; initial dependency resolution needs network access or a prepared cache.

Use the smallest relevant gate while iterating, then run the default verifier
before opening a pull request:

| Change | Command |
|---|---|
| Default Java reactor | `./mvnw -B -ntp verify` |
| One module and its dependencies | `./mvnw -B -ntp -pl :artifact-id -am test` |
| Formatting check | `./mvnw -B -ntp spotless:check` |
| Java formatter semantics | `python3 scripts/verify-java-formatting.py` |
| Documentation | `python3 scripts/verify-documentation.py` |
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

Before review, run the coverage and documentation gates used by CI:

```bash
./mvnw -B -ntp -Pcoverage verify
sh scripts/check-kernel-coverage.sh
python3 scripts/verify-documentation.py
```

The aggregate gate requires at least 80% line and 70% branch coverage across
the kernel aggregate produced through Testkit. Run plain
`./mvnw -B -ntp verify` as a fast inner loop only.

Changes to public API, dependencies or packaging must also build and verify the
same release evidence as CI:

```bash
./mvnw -B -ntp -Prelease-artifacts package -DskipTests
sh scripts/verify-release-candidate.sh
```

Do not add a compatibility exclusion without a reviewed migration decision.
The full release process is documented in `docs/RELEASING.md`.

The optional CompileFlow bridge additionally requires a local
`com.alibaba.compileflow:compileflow-api:2.0.0-SNAPSHOT` installation, then:

```bash
./mvnw -B -ntp -Pcompileflow-integration verify
```

## Design expectations

1. Preserve one owned model → tool → model control path. Provider adapters
   expose model calls; they do not execute tools or hide another loop.
2. Treat model output, remote context and tool results as untrusted at their
   boundary. Invalid schemas fail before dispatch; invalid values fail before
   business handlers or commit.
3. Do not convert timeout or cancellation after dispatch into a false proof of
   non-execution. Preserve `MODEL_OUTCOME_UNKNOWN` / `TOOL_OUTCOME_UNKNOWN`.
4. Keep `longo-api` JDK-only and protocol-neutral. Spring, MCP, A2A,
   OpenTelemetry, storage and CompileFlow belong in adapters.
5. Add a focused conformance test for every new state transition, failure
   classification or public contract. Avoid mock-heavy tests that bypass the
   real runtime path.
6. Do not add speculative Manager/Factory/Provider layers. A new abstraction
   needs at least two real callers or a correctness boundary that cannot be
   expressed locally.

Public API changes must include migration impact, serialization/event schema
impact and a reason the change cannot remain package-private. Every package
must name its semantic owner; generic visibility-oriented namespaces are
forbidden. Public bytecode required only for first-party cross-artifact
collaboration must use a semantic package and be recorded in
`scripts/unsupported-public-api-prefixes.txt`.

Keep documentation aligned with the current implementation. Use relative links,
state prerequisites and limitations, and link examples to runnable code. Run
`python3 scripts/verify-documentation.py` after adding, moving or deleting
documentation.

For the English and Simplified Chinese documentation workflow, terminology and review checks, see [Documentation and localization](docs/LOCALIZATION.md).

## Pull requests

Keep changes narrow and explain:

- the failure mode or user friction being fixed;
- alternatives considered;
- tests added;
- compatibility and dependency-size impact;
- any claim that documentation must stop making.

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

Do not include generated `target/`, IDE state, credentials, Provider responses
or session data.
