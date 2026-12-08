# Longo

English | [简体中文](README.zh.md)

**AI agent framework and runtime for the JVM**

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

Longo is an open-source Java framework for building and running AI agents. Embed a model and Java tools in your application, manage multi-turn sessions, and add durable execution when tasks need to wait or survive a process restart.

Longo also includes [Longo Code](docs/product/LONGO_CODE.md), a local-first coding workbench built on the same runtime.

> Version: `0.1.0-alpha.1` (Developer Preview). These documents describe the current checkout. For a fixed source release, see [GitHub Releases](https://github.com/ohyusu/longo/releases) and use the documentation from that release. Read the [compatibility policy](docs/COMPATIBILITY_POLICY.md) before integrating.

## Quickstart

Install JDK 17 or later and clone the repository (or extract the matching source release). The commands below use the checked-in Maven Wrapper on macOS/Linux; on Windows, use `mvnw.cmd` in place of `./mvnw`. From the repository root, build and run the order lookup example:

```bash
./mvnw -B -ntp -pl :longo-example-quickstart -am install
./mvnw -q -pl :longo-example-quickstart exec:java
```

The first build downloads Maven dependencies. You do not need a database, CompileFlow, or a model API key for this example. A deterministic model calls a Java tool. Standard output contains the final answer below; the example also writes JSON runtime events to standard error:

```text
Order A-1 is paid.
```

[QuickstartApplication.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/QuickstartApplication.java) contains the complete example. Replace the demo model and tool with your own implementations to integrate with a real application.

## Build an agent

Use `longo-api` and `longo-core` for embedded execution, then choose a model adapter such as `longo-openai` or `longo-deepseek`. The quickstart build installs the core artifacts in your local Maven repository; build the selected adapter separately if needed. Their Maven group is `io.github.ohyusu.longo`. Follow [Connect your first model](docs/guides/FIRST_MODEL.md) for a complete standalone Maven project, model setup and result handling. For additional modules and service deployment, see the [module layout](docs/architecture/PACKAGE_LAYOUT.md) and [standalone application](examples/managed-application-standalone/README.md).

Given an `AgentModel model`, define an agent with one read-only tool:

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
    if (result.termination() != RunTermination.COMPLETED) {
        throw new IllegalStateException(result.termination().name());
    }
    System.out.println(result.text());
}
```

This tool returns sample data. In a real application, read the requested order through your own business service and enforce its access rules. `EffectKind.READ_ONLY` describes the tool's effect; it does not sandbox Java code.

## Choose how to run it

| What you need | Start here |
|---|---|
| Run an agent inside your Java application (JDK 17+) | `AgentRunner`, as above |
| Keep a conversation and configure tools, skills and context | [Multi-turn Local example](examples/longo-example-harness/README.md) |
| Access a running Local session over HTTP | [HTTP and Java client](examples/local-session-standalone/README.md) |
| Recover sessions and work after a restart | [Managed application](examples/managed-application-standalone/README.md) (JDK 21+, CompileFlow and PostgreSQL) |
| Require approval before writing to a business system | [Managed business write example](examples/campaign-publish-consumer/MANAGED.md) |

The model proposes tool calls; the runtime validates and executes them under your application's policy. Session history and durable execution are separate: adding HTTP or a file-backed transcript does not by itself recover interrupted work. When an external operation may have happened but its result is unknown, Longo preserves that uncertainty instead of assuming the operation failed.

See the [architecture guide](docs/architecture/README.md) for the runtime design and the [capability matrix](docs/reference/CAPABILITY_COMPOSITION.md) for supported combinations and prerequisites.

## Longo Code

Longo Code provides a desktop, browser and terminal interface for software development tasks. The Java host manages execution, workspace permissions, approvals, changes and verification results. The clients do not run a second agent.

- [Desktop: build and start from source](product/clients/desktop/README.md)
- [Terminal: build, configure a provider and launch](product/clients/terminal/README.md)
- [Web interface](product/clients/web/README.md)

Desktop source builds require JDK 21+, Bun 1.3.14, Node.js 22.12.0+ and the [paired CompileFlow artifacts](integrations/compileflow/README.md). See the client guides for exact build commands, provider configuration and platform requirements. The client packages are not published to npm.

## Documentation

- [Guides and examples](docs/README.md): choose an integration, use sessions, connect tools and deploy a service.
- [Architecture and modules](docs/architecture/README.md): learn how the kernel, Harness and optional integrations fit together.
- [Contributing](CONTRIBUTING.md): build, test and submit changes.
- [Release notes](CHANGELOG.md), [release process](docs/RELEASING.md), [support](SUPPORT.md) and [security](SECURITY.md).

To run the default SDK checks:

```bash
./mvnw -B -ntp verify
```

Use the optional Maven profiles described in [Contributing](CONTRIBUTING.md) and the [release guide](docs/RELEASING.md) for additional integrations and product checks.

## License

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for third-party attribution.
