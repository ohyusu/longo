# Longo documentation

English | [简体中文](README.zh.md)

Choose a guide for what you want to do. If you are new to Longo, run the example without a model API key, then choose Local or Managed execution. All maintained pages have English and Simplified Chinese editions.

## Get started

- [Run the first example](../README.md#quickstart)
- [Connect your first model in a standalone Java application](guides/FIRST_MODEL.md)
- [Embed an agent with two conversation turns](../examples/longo-example-harness/README.md)
- [Build your own Local or Managed application](../examples/managed-application-standalone/README.md)
- [Choose runtime capabilities and dependencies](reference/CAPABILITY_COMPOSITION.md)

## Build applications

- [Call existing business services with current authorization](../examples/enterprise-read-standalone/README.md)
- **Add file or PostgreSQL session storage:** [File SessionStore](../sessions/longo-session-file/README.md) · [PostgreSQL Session runtime contract](reference/POSTGRES_SESSION.md)
- **Use Local sessions through Direct and HTTP clients:** [Independent Local Session consumer](../examples/local-session-standalone/README.md) · [Longo Client](../services/longo-client/README.md) · [Longo HTTP](../services/longo-http/README.md)
- **Connect MCP tools:** [MCP: standalone Local Session consumer](../examples/mcp-standalone/README.md) · [MCP Client / Local READ](../integrations/longo-mcp/README.md)
- **Use ACP with an external client:** [Independent Local ACP application](../examples/acp-standalone/README.md) · [ACP v1 edge over the common Session](../product/protocols/longo-acp/README.md)
- [Select skills for a session](../examples/skills-standalone/README.md)
- **Use memory, retrieval and context summaries:** [Explicit Local Memory from an independent application](../examples/memory-standalone/README.md) · [Explicit tool-text previews from an independent application](../examples/context-preview-standalone/README.md) · [Local Context application](../examples/context-operation-standalone/README.md)
- [Delegate work to another session](../examples/child-session-standalone/README.md)
- [Fork a conversation from an earlier turn](../examples/session-fork-standalone/README.md)
- [Account for model attempts and cost](guides/model-attempt-accounting.md)
- [Diagnose and replay recorded decisions](../examples/diagnostics-standalone/README.md)
- [Connect web search and evidence](reference/WEB_SEARCH_EVIDENCE.md)

## Deploy and recover durable applications

- [Enterprise integration overview](reference/ENTERPRISE_ADOPTION.md)
- [Build the paired CompileFlow dependencies](../integrations/compileflow/README.md)
- [CompileFlow Durable: build and assemble](../integrations/compileflow/longo-durable/README.md)
- [Same-database admission and session projection](../integrations/compileflow/longo-durable/SAME_POSTGRESQL_PROFILE.md)
- **Managed service and installation:** [Longo Service](../services/longo-service/README.md) · [Managed product installation (PREVIEW)](../packaging/managed/README.md) · [Managed reference package](../examples/longo-example-managed/README.md)
- **Approve and publish a business change:** [Managed business WRITE consumer](../examples/campaign-publish-consumer/MANAGED.md) · [Independent campaign publication consumer](../examples/campaign-publish-consumer/README.md)
- **Reconcile an uncertain business outcome:** [Original business outcome reconciliation: integration and operations guide](reference/DURABLE_OPERATIONS.md) · [Recover business operations safely](../integrations/compileflow/longo-durable/BUSINESS_RECOVERY.md)
- **Wait for asynchronous business operations:** [Standalone consumer of native asynchronous business operations](../examples/durable-async-operation-standalone/README.md) · [Asynchronous business operations and Durable tools](../integrations/compileflow/longo-durable/ASYNC_BUSINESS_OPERATIONS.md)
- **Show transient model progress:** [Standalone Durable model progress consumer](../examples/durable-model-progress-standalone/README.md) · [Durable model progress previews](../integrations/compileflow/longo-durable/TRANSIENT_MODEL_PROGRESS.md)
- **Managed child sessions, context and memory:** [Managed Child: public authoring entry point and HTTP consumer](../examples/managed-child-standalone/README.md) · [Managed Context standalone consumer](../examples/managed-context-standalone/README.md) · [Standalone controlled Host](../examples/managed-context-standalone/host/README.md) · [Managed explicit Memory public consumer](../examples/managed-memory-standalone/README.md)
- **Managed summaries and session forks:** [Managed Summary independent application](../examples/managed-summary-standalone/README.md) · [Managed Summary Host and controlled peer](../examples/managed-summary-standalone/host/README.md) · [Managed Branch: public fork consumer of actual Child history](../examples/session-fork-standalone/managed/README.md)
- [Back up and recover PostgreSQL](../integrations/compileflow/longo-durable/POSTGRES_RECOVERY_DRILL.md)

## Use or extend Longo Code

- [Product overview](product/LONGO_CODE.md)
- **Desktop:** [Longo Code Desktop](../product/clients/desktop/README.md) · [Desktop packaging boundary](../product/clients/desktop/packaging/README.md)
- [Terminal](../product/clients/terminal/README.md)
- [Web](../product/clients/web/README.md)
- **Java product host and coding tools:** [First-party Coding Product Host and Developer Distribution](reference/PRODUCT_HOST.md) · [Local coding tools and execution](reference/CODE_AGENT.md)
- **App Server, protocol and TypeScript client:** [Longo App Server](../product/longo-app-server/README.md) · [Longo App Server Alpha protocol contract](reference/APP_SERVER_PROTOCOL.md) · [Longo App Protocol TypeScript client](../product/clients/typescript/README.md)
- [Connect a Managed App Server](../examples/managed-appserver-standalone/README.md)

## Architecture and technical reference

- [Architecture index](architecture/README.md)
- **Architecture principles and detailed design:** [Longo Architecture & Engineering Principles](architecture/ARCHITECTURE_PRINCIPLES.md) · [Longo architecture](architecture/LONGO_ARCHITECTURE.md)
- **Kernel and Harness contracts:** [Longo Kernel Contract](architecture/KERNEL_CONTRACT.md) · [Longo Harness Contract](architecture/HARNESS_CONTRACT.md)
- **Package layout and dependency budget:** [Longo Java package layout](architecture/PACKAGE_LAYOUT.md) · [Kernel artifact footprint budget](architecture/KERNEL_FOOTPRINT_BUDGET.md)
- **Public API compatibility and protocol readers:** [Longo compatibility policy](COMPATIBILITY_POLICY.md) · [Longo Protocol](../longo-protocol/README.md)
- [Model provider conformance](reference/PROVIDER_CONFORMANCE.md)
- **Execution reliability and durable conformance:** [Execution reliability and recovery contract](reference/EXECUTION_RELIABILITY.md) · [Longo Durable implementation and evidence](reference/DURABLE_CONFORMANCE.md)

## Operate and troubleshoot

- [Operations and incident response](reference/OPERATIONS_RUNBOOK.md)
- **Telemetry and persistent audit:** [OpenTelemetry observation-layer runtime contract](reference/OPENTELEMETRY.md) · [Persistent audit runtime contract](reference/PERSISTENT_AUDIT.md)
- **Security policy and threat model:** [Security Policy](../SECURITY.md) · [Longo Threat Model](reference/THREAT_MODEL.md)
- [Report a bug or ask for help](../SUPPORT.md)

## Test and evaluate

- **Evaluation baseline and performance tests:** [Coding + Cost + Causal + Chaos Evaluation Baseline](reference/EVALUATION_BASELINE.md) · [Local Runtime performance and resource baseline](reference/PERFORMANCE_BASELINE.md)
- **Coding task evaluation: HarnessBench:** [Longo Code HarnessBench v1 Contract](reference/HARNESSBENCH.md) · [Longo Code HarnessBench](../evals/code/README.md)
- [Reliability and fault-injection benchmark](reference/ADVERSARIAL_RELIABILITY_BENCHMARK.md)
- [Provider metering for evaluation](../evals/code/provider-meter-host-src/README.md)
- **Managed service and CI job conformance examples:** [Managed Service external consumer acceptance](../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.md) · [CI job Tool: reuse the original Effect until the final result](../testing/conformance/longo-durable-conformance/CI_JOB_EXAMPLE.md)
- [Managed binary cutover verifier](../scripts/managed-binary-consumer-src/README.md)

## Contribute and release

- [Contributing](../CONTRIBUTING.md)
- [Documentation and localization](LOCALIZATION.md)
- **Release criteria and release process:** [Longo 0.1 release criteria and evidence matrix](reference/RELEASE_CRITERIA.md) · [Releasing Longo](RELEASING.md)
- [Changelog](../CHANGELOG.md)

## Maintenance

When editing documentation, update both languages in the same change and check the result:

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py
```
