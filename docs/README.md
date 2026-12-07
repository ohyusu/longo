# Longo documentation

English | [简体中文](README.zh.md)

Choose documentation for your task. Pages not yet available in both languages are labeled with the available language; contracts and examples are bounded by the current source and verification evidence.

## Getting started

- [Project overview and quickstart](../README.md)
- [Enterprise adoption](reference/ENTERPRISE_ADOPTION.md)
- [Capability composition and prerequisites](reference/CAPABILITY_COMPOSITION.md)
- [Longo Code product and architecture](product/LONGO_CODE.md)

## Architecture and runtime contracts

- [Architecture index and conformance tests](architecture/README.md)
- [Architecture and engineering principles](architecture/ARCHITECTURE_PRINCIPLES.md)
- [Small Kernel and Typed Extension Fabric](architecture/LONGO_ARCHITECTURE.md)
- [Kernel contract](architecture/KERNEL_CONTRACT.md)
- [Harness contract](architecture/HARNESS_CONTRACT.md)
- [Package layout](architecture/PACKAGE_LAYOUT.md)
- [Kernel artifact footprint budget](architecture/KERNEL_FOOTPRINT_BUDGET.md)
- [Model attempt accounting](guides/model-attempt-accounting.md)
- [Compatibility policy](COMPATIBILITY_POLICY.md)

## Products and integrations

- [Code Agent (Chinese)](reference/CODE_AGENT.zh.md)
- [Product Host (Chinese)](reference/PRODUCT_HOST.zh.md)
- [App Server protocol (Chinese)](reference/APP_SERVER_PROTOCOL.zh.md)
- [Provider conformance (Chinese)](reference/PROVIDER_CONFORMANCE.zh.md)
- [Web Search and Evidence](reference/WEB_SEARCH_EVIDENCE.md)
- [MCP integration](../integrations/longo-mcp/README.md)
- [ACP product edge](../product/protocols/longo-acp/README.md)
- [TypeScript client](../product/clients/typescript/README.md)
- [Terminal client](../product/clients/terminal/README.md)
- [Web client](../product/clients/web/README.md)
- [Desktop client](../product/clients/desktop/README.md)

## Durable execution and operations

- [CompileFlow Durable integration (Chinese)](../integrations/compileflow/longo-durable/README.md)
- [Durable operations (Chinese)](reference/DURABLE_OPERATIONS.zh.md)
- [Durable conformance](reference/DURABLE_CONFORMANCE.md)
- [Execution reliability](reference/EXECUTION_RELIABILITY.md)
- [PostgreSQL sessions](reference/POSTGRES_SESSION.md)
- [Persistent audit](reference/PERSISTENT_AUDIT.md)
- [OpenTelemetry](reference/OPENTELEMETRY.md)
- [Operations runbook (Chinese)](reference/OPERATIONS_RUNBOOK.zh.md)
- [Threat model (Chinese)](reference/THREAT_MODEL.zh.md)
- [HTTP session server (Chinese)](../services/longo-http/README.md)
- [Java session client](../services/longo-client/README.md)
- [Managed service](../services/longo-service/README.md)
- [File session store](../sessions/longo-session-file/README.md)

## Evaluation and releases

- [Evaluation baseline](reference/EVALUATION_BASELINE.md)
- [HarnessBench (Chinese)](reference/HARNESSBENCH.zh.md)
- [Adversarial reliability benchmark](reference/ADVERSARIAL_RELIABILITY_BENCHMARK.md)
- [Performance baseline](reference/PERFORMANCE_BASELINE.md)
- [Release criteria](reference/RELEASE_CRITERIA.md)
- [Releasing](RELEASING.md)
- [Changelog](../CHANGELOG.md)

## Contributing and support

- [Contributing](../CONTRIBUTING.md)
- [Support](../SUPPORT.md)
- [Security policy](../SECURITY.md)
- [Documentation and localization](LOCALIZATION.md)

## Maintenance

Architecture documents define ownership and semantic boundaries. Module contracts define behavior, inputs, outputs, limits and failure semantics. Release criteria define qualification gates. Keep language editions aligned with the source and with each other.

After changing documentation, run:

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py
```
