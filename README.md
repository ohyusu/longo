# Longo

English | [简体中文](README.zh.md)

**AI Agent Framework & Runtime for the JVM**

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

Longo is an independently maintained open-source Java framework for building and running AI agents on the JVM. Embed model calls, tools and sessions directly in an existing JVM application. Add durable execution and service modules when you need recovery across processes, external approval or managed services.

The first-party product, **Longo Code**, applies these capabilities to software development tasks through terminal, web and desktop entry points. It connects code changes, verification results and delivery status to actual execution records.

> Current version: `0.1.0-alpha.1` / Developer Preview. Build from source. Public APIs may still change; consult the release notes for the corresponding version for published artifacts, platform support and runtime guarantees.

## Quickstart

Use JDK 17+ and run the following from the repository root:

```bash
./mvnw -B -ntp install
./mvnw -q -pl :longo-example-quickstart exec:java
```

The repository includes the Maven Wrapper. The initial build downloads dependencies; the default tests and this example do not require cloud model credentials. The example runs a tool loop that looks up an order, then prints:

```text
Order A-1 is paid.
```

Start with [QuickstartApplication.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/QuickstartApplication.java) and adapt the tool to your application. Other introductory examples:

| Scenario | Example |
|---|---|
| Minimal text agent | [MinimalTextAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/MinimalTextAgent.java) |
| JDK `Flow` event stream | [StreamingAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/StreamingAgent.java) |
| Explicit session state | [StatefulAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/StatefulAgent.java) |
| Structured final output | [StructuredOutputAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/StructuredOutputAgent.java) |
| Final result validation | [FinalizationAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/FinalizationAgent.java) |
| Multi-turn sessions | [Local two-turn example (Chinese)](examples/longo-example-harness/README.md) |

After installing the artifacts from this repository, specify a main class to run another example:

```bash
./mvnw -q -pl :longo-example-quickstart \
  -Dexec.mainClass=io.github.ohyusu.longo.example.quickstart.StreamingAgent \
  exec:java
```

## Choose an integration

| Requirement | Entry point | Prerequisites and boundaries |
|---|---|---|
| Run a tool loop inside a Java application | `Agent`, `AgentRunner` | JDK 17+; in-process execution without a database or CompileFlow |
| Manage multi-turn sessions and extensions | `HarnessAgent` | Explicit management of Session, Turn, tool selection, context and budgets |
| Access a Local Session from another process | [HTTP / Client example](examples/local-session-standalone/README.md) | Access the original owner through the common Session API; HTTP itself does not provide restart recovery |
| Publish a recoverable business agent | [Managed application](examples/managed-application-standalone/README.md) | JDK 21+, paired CompileFlow artifacts, PostgreSQL and publication configuration |
| Integrate approval and business writes | [Managed READ / WRITE example](examples/campaign-publish-consumer/MANAGED.md) | The host supplies current identity and resource permissions; the business adapter implements writes and lookup of original business receipts |
| Use the software development workbench | [Longo Code](docs/product/LONGO_CODE.md) | The Java Product Host owns execution, workspace and delivery; clients display facts and submit user actions |

The default Maven build includes the SDK, Local Harness and their adapters. Managed and Product Host use explicit Maven profiles. The entire repository is not the runtime dependency set of an embedded application. For integration details, see [Enterprise adoption](docs/reference/ENTERPRISE_ADOPTION.md) and [Capability composition and runtime prerequisites](docs/reference/CAPABILITY_COMPOSITION.md).

## Runtime semantics

- **Tool calls have explicit ownership.** Model declarations, runtime bindings, actual invocations and return values are associated with the same call. Inputs and outputs are validated at their respective boundaries.
- **Timeouts preserve what is actually known.** When an external operation may have occurred but its outcome cannot be confirmed, the runtime retains `UNKNOWN`; recovery uses that state to determine whether to reconcile or wait.
- **Each step uses a fixed configuration.** The Harness resolves the model, context, tools and runtime parameters before execution. Later configuration changes affect later steps.
- **Sessions and durable recovery have distinct responsibilities.** Sessions retain conversation and command facts; optional Durable integration owns cross-process recovery, leases and external-effect recovery.
- **The host owns execution authority.** Java tools run under the permissions of the host process. Skill content, model output and remote tool descriptions cannot grant execution eligibility by themselves.

See the [architecture documentation](docs/architecture/README.md) for layers, extension constraints and specific contracts.

### Minimal API

The application constructs `model` using the appropriate model adapter. For complete runnable code, see [QuickstartApplication.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/QuickstartApplication.java).

```java
Agent agent = Agent.builder()
    .id("order-assistant")
    .version("1.0.0")
    .instructions("Use lookupOrder for order status questions.")
    .model(model)
    .tool(Tool.builder("lookupOrder")
        .description("Look up one order")
        .inputSchema("""
            {"type":"object","properties":{"id":{"type":"string"}},
             "required":["id"],"additionalProperties":false}
            """)
        .outputSchema("""
            {"type":"object","properties":{
               "id":{"type":"string"},"status":{"type":"string"}},
             "required":["id","status"],"additionalProperties":false}
            """)
        .effect(EffectKind.READ_ONLY)
        .synchronous((invocation, context) ->
            ToolResult.successStructured(
                "Order A-1 is paid",
                "{\"id\":\"A-1\",\"status\":\"PAID\"}"))
        .build())
    .build();

try (AgentRunner runner = AgentRunners.create()) {
    AgentResult result = runner.run(
        agent, AgentRequest.text("What is the status of A-1?"));
}
```

`EffectKind` describes whether a tool may modify external state. Idempotency, retries, approval and outcome reconciliation are expressed by the relevant host or recovery contract.

## Session and business examples

Introductory applications use the public API shown in the quickstart. The standalone consumers and reference packages below also include same-version protocol, deployment and acceptance programs. They may use first-party internal encoders to generate precise validation evidence; this is not an application extension contract. Business code should use the [supported public API](docs/COMPATIBILITY_POLICY.md), not copy these internal verification dependencies.

| Task | Example and documentation |
|---|---|
| Publish a standalone Local / Managed application | [Research application](examples/managed-application-standalone/README.md) |
| Invoke existing read-only Java business logic | [Enterprise READ](examples/enterprise-read-standalone/README.md) |
| Combine business reads, approvals and writes | [Campaign publication](examples/campaign-publish-consumer/MANAGED.md) |
| Select skills for different sessions | [Local Skills (Chinese)](examples/skills-standalone/README.md) |
| Integrate an ACP client | [ACP stdio](examples/acp-standalone/README.md) |
| Integrate host-approved MCP tools | [MCP stdio (Chinese)](examples/mcp-standalone/README.md) |
| Delegate to a child agent and adopt its result | [Child Session](examples/child-session-standalone/README.md) |
| Explicitly use, correct and revoke memory | [Local Memory](examples/memory-standalone/README.md) / [Managed Memory (Chinese)](examples/managed-memory-standalone/README.md) |
| Bound the request size of historical tool text | [Context preview](examples/context-preview-standalone/README.md) |
| Prepare retrieval and asynchronous summaries | [Context operation](examples/context-operation-standalone/README.md) |
| Continue from a committed history prefix | [Session fork](examples/session-fork-standalone/README.md) |
| Reconcile the original outcome of an external operation | [Durable operations (Chinese)](docs/reference/DURABLE_OPERATIONS.zh.md) |

Each example documents its own prerequisites and verification scope. By default, a Local owner admits at most 64 Sessions cumulatively, and the common Session API admits at most 128 Turns per Session cumulatively. Closing a handle does not replenish the cumulative allowance. See [Local Session lifetime budgets and ownership](examples/local-session-standalone/README.md#local-lifetime-budgets-and-ownership).

## Longo Code

### Start the desktop client from source

Prepare Bun 1.3.14, Node.js 22.12.0+, JDK 21+ and the paired CompileFlow artifacts. Node.js is used for the Electron installer and CLI. Both Local and Managed modes of the current Desktop source launcher assemble the full product dependency graph and require JDK 21+. See [runtime prerequisites (Chinese)](docs/reference/CAPABILITY_COMPOSITION.md#5-host-configuration) for the separate JDK configuration of the Git resource worker.

On macOS / Linux, run from the repository root:

```bash
cd product/clients/web
bun run prepare:client

cd ../desktop
bun run prepare:client
node node_modules/electron/install.js
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

`prepare:client` uses the pinned lockfiles and keeps dependency installation scripts disabled. Then run only the installer included in the pinned Electron package to download and verify the current platform's Electron runtime. Initial preparation requires access to its download service.

The source launcher builds the Java product assembly and Renderer. The desktop shell and browser share the Renderer; the Java Host supplies session, approval, change and verification state. The initial build may take several minutes. See the [Desktop README](product/clients/desktop/README.md) for development and smoke commands.

### Configure a model

After building and installing the Terminal product, use the `longo` command to configure the model and credentials, for example:

```bash
longo configure --provider deepseek --model deepseek-flash --reasoning-effort auto
longo auth login deepseek
longo doctor --check-credential
longo --web
```

Web and Desktop provide the product session interface. The Terminal package provides launch, configuration and diagnostic commands; the interactive TUI uses the App protocol. Run `longo --web` to open a session when Session authority is enabled.

Available providers depend on the current product package. See [Product Host (Chinese)](docs/reference/PRODUCT_HOST.zh.md) for model catalogs, configuration and credential rules. Credentials are supplied through the system credential store or provider environment variables. The current client packages are private; the source repository does not provide an npm installation entry point.

## Build and verify

| Scope | Command |
|---|---|
| Default SDK verification | `./mvnw -B -ntp verify` |
| One module and its dependencies | `./mvnw -B -ntp -pl :artifact-id -am test` |
| Documentation | `python3 scripts/verify-documentation.py` |
| Default assembly dependency closure | `python3 scripts/verify-reactor-closure.py` |
| Managed product dependency closure | `python3 scripts/verify-reactor-closure.py --profiles managed-product` |
| Product Host and Web | `./mvnw -Pmanaged-product -pl :longo-web -am clean install` |
| Standalone Managed Service | `./mvnw -Pcompileflow-durable -pl :longo-service -am clean install` |
| CompileFlow Process bridge | `./mvnw -Pcompileflow-integration verify` |
| Durable conformance | `./mvnw -Pcompileflow-durable,compileflow-durable-conformance -pl :longo-durable-conformance -am test` |

CompileFlow integration requires the necessary `2.0.0-SNAPSHOT` artifacts installed from a specified source revision. Select either `managed-product` or `compileflow-durable`; `compileflow-durable-conformance` adds fault verification and `desktop-product-providers` adds product providers.

Product CI uses `COMPILEFLOW_UPSTREAM_REF` to specify a reviewed full 40-character commit SHA from the public `alibaba/compileflow` repository. The [paired build](.github/workflows/compileflow-upstream.yml) pins upstream source and artifact digests. See [Releasing](docs/RELEASING.md) for release steps, standalone consumer verification, platform verification and external service gates.

## Modules

| Responsibility | Module |
|---|---|
| Dependency management | `longo-bom` |
| Agent API and execution kernel | `longo-api`, `longo-core` |
| Sessions and extension assembly | `longo-harness`, `longo-extension` |
| Governance and skills | `longo-governance`, `longo-skills` |
| Model adapters | `longo-openai`, `longo-deepseek`, `longo-spring-ai` |
| Session storage | `longo-session-file`, `longo-session-postgres` |
| Common protocol and encoding | `longo-protocol`, `longo-session-codec` |
| Remote session access | `longo-http`, `longo-client` |
| Diagnostics and observability | `longo-diagnostics`, `longo-opentelemetry` |
| Development and testing | `longo-cli`, `longo-testkit` |
| Optional integrations and products | `integrations/`, `services/longo-service`, `product/` |

For the precise public API, internal collaboration types and package responsibilities, see [Package Layout](docs/architecture/PACKAGE_LAYOUT.md). Published artifacts are defined by [release-modules.txt](scripts/release-modules.txt); products, examples and incubating capabilities have their own publication boundaries.

## Documentation and contributing

- [Documentation](docs/README.md)
- [Contributing](CONTRIBUTING.md)
- [Release criteria](docs/reference/RELEASE_CRITERIA.md) and [Compatibility policy](docs/COMPATIBILITY_POLICY.md)
- [Support](SUPPORT.md) and [Security reporting](SECURITY.md)

## License

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for third-party attribution.
