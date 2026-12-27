# Changelog

English | [简体中文](CHANGELOG.zh.md)

## Unreleased

- Removing a managed task now preserves the Git index and staged changes of other
  worktrees, including temporarily disconnected ones. Cleanup retries verify the
  missing checkout's path and task branch before removing its registration.
- Java Session reads now report `ReadFailure.Reason.ITEM_LIMIT` when a fixed page exceeds
  the requested number of items. Retry the same cursor with a higher item limit.
- Added English and Simplified Chinese documentation throughout the project, a runnable standalone Java model tutorial, and CI checks for documentation navigation and executable examples.
- Longo Code checks the selected command launcher before admitting a new task. An unsupported approval policy or missing configured launcher is rejected before the task is recorded; this check does not launch a container or establish its readiness.
- A tool that times out or is cancelled during a source check no longer enters
  its handler afterward. A concurrent summary can update the model budget
  without consuming the main request's admission twice.
- Desktop platform evidence retains the validated unpacked application with executable permissions and symbolic links, and reports packaged startup measurements.
- A strict model attempt that reports a charge above its reservation now stops even when
  the provider returns a retryable failure. Replay preserves the original charge and error
  evidence. Settled model calls also release pending window and retry timers.
- Historical session forks now require an accepted final assistant response. A cut ending
  at a discarded finalization candidate is incomplete and can be recovered.
- PostgreSQL business receipts keep conflicting proofs unresolved even when a late
  response matches the original receipt. Automatic execution stops for reconciliation.
- Opening a terminal preserves startup output for the first read. The App Client checks
  each terminal page against the text delivered and any reported truncation.
- If the terminal loses the task start acknowledgement, it keeps the original error
  and shows the session and input IDs to check before retrying. Shutdown now has a
  deadline even when the host never acknowledges it.
- Concurrent TypeScript App Client close requests now share one transport exit. Queued
  requests rejected before their first write report `AppRequestNotSent`. Requests already
  handed to the transport retain their original outcome or failure.
- Background output preserves the current task title and archive state while streaming.
  Changes to a background task’s status still update the directory.
- Managed streaming previews start a fresh stream for each model retry. Text
  and truncation markers from earlier attempts stay out of the new preview.
- Event observers can resubscribe or reject asynchronously during replay and live delivery
  without duplicating the current event or interrupting other observers.
- Accounted model calls recheck cancellation and deadlines after reserving an attempt.
  If the runtime stops before entering the provider, `ModelAttemptStore.cancelBeforeDispatch`
  records zero usage. Concurrent callers observe the stored outcome.
- Tagged release workflows now retain the source archive and its checksum alongside
  the Maven artifacts and include both source files in the provenance attestation.

## 0.1.0-alpha.1

First developer preview of Longo.

### JVM framework

- Embeddable Java Agent runtime with a provider-neutral model/tool loop, streaming,
  structured output and explicit execution limits.
- Local Harness with typed extensions, session management, skills, policy checks and model-call accounting.
- OpenAI, DeepSeek and Spring AI adapters; HTTP and Java Session client.
- Optional CompileFlow-backed Durable execution and Managed applications with
  PostgreSQL persistence, approval, recovery and external-effect reconciliation.

### Longo Code

- Terminal, browser and desktop entry points for project-scoped coding tasks.
- Java-owned execution, workspace isolation, approval, session recovery and delivery.
- Shared client protocol and renderer, with explicit runtime and packaging boundaries.

### Compatibility and availability

- Longo's Java packages and Maven coordinates use `io.github.ohyusu.longo`.
- The SDK targets Java 17+. Managed and product hosts have additional prerequisites.
- APIs and implementation details may change in this preview. Optional integrations and platform packages have separate release requirements.
  See [release criteria](docs/reference/RELEASE_CRITERIA.md) and the
  [compatibility policy](docs/COMPATIBILITY_POLICY.md).
- Source availability does not imply Maven Central, npm or signed installer availability.
  Use the [README](README.md) to build from the matching source version.
