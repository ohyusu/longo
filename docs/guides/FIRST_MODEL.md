# Connect your first model

English | [简体中文](FIRST_MODEL.zh.md)

The [repository quickstart](../../README.md) runs without an API key. This guide connects a real model from a standalone Java application. You do not need Spring, a database, CompileFlow, or the Longo product clients.

## Choose an adapter

| Dependency | When to use it |
|---|---|
| longo-deepseek | Native DeepSeek Chat Completions, as used below |
| longo-openai | Native OpenAI Responses; construct [OpenAiResponsesModel](../../models/longo-openai/src/main/java/io/github/ohyusu/longo/openai/OpenAiResponsesModel.java) with your configured asynchronous SDK client |
| longo-spring-ai | An application that already configures a Spring AI ChatModel; wrap it with [SpringAiModel](../../models/longo-spring-ai/src/main/java/io/github/ohyusu/longo/springai/SpringAiModel.java) |

The adapter maps requests and responses. Longo owns the agent loop and tool execution. Check [provider conformance](../reference/PROVIDER_CONFORMANCE.md) before depending on particular media, continuation, structured-output or streaming features. With a borrowed SDK or ChatModel, the application remains responsible for its lifecycle and transport configuration.

## Install the libraries

Install JDK 17+ and Maven for the standalone project. Clone Longo and use the same source revision for all Longo artifacts. On Windows, use `mvnw.cmd` in place of `./mvnw`. From the Longo repository root, install the BOM and required libraries with the Maven Wrapper:

```bash
./mvnw -B -ntp -pl :longo-bom,:longo-core,:longo-deepseek -am install
```

This installs locally; it does not publish to Maven Central. The first build resolves dependencies over the network. The version below matches this guide, 0.1.0-alpha.1. For another source version, change the BOM version to match your installed artifacts.

## Create a standalone application

In a new directory outside the Longo checkout, create `pom.xml`:

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>example</groupId>
  <artifactId>first-longo-agent</artifactId>
  <version>1.0.0</version>
  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <longo.version>0.1.0-alpha.1</longo.version>
  </properties>
  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>io.github.ohyusu.longo</groupId>
        <artifactId>longo-bom</artifactId>
        <version>${longo.version}</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.ohyusu.longo</groupId>
      <artifactId>longo-core</artifactId>
    </dependency>
    <dependency>
      <groupId>io.github.ohyusu.longo</groupId>
      <artifactId>longo-deepseek</artifactId>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.15.0</version>
      </plugin>
      <plugin>
        <groupId>org.codehaus.mojo</groupId>
        <artifactId>exec-maven-plugin</artifactId>
        <version>3.6.3</version>
        <configuration>
          <mainClass>example.FirstAgent</mainClass>
        </configuration>
      </plugin>
    </plugins>
  </build>
</project>
```

Save the following as `src/main/java/example/FirstAgent.java`:

```java
package example;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import java.net.URI;
import java.time.Duration;

public final class FirstAgent {
    public static void main(String[] args) {
        String key = required("DEEPSEEK_API_KEY");
        String modelId = required("DEEPSEEK_MODEL");
        URI endpoint = URI.create(System.getenv().getOrDefault(
                "DEEPSEEK_BASE_URL", "https://api.deepseek.com"));
        try (var model = new DeepSeekChatCompletionsModel(
                endpoint, key, modelId, 256,
                DeepSeekReasoningEffort.OFF, Duration.ofSeconds(60));
             var runner = AgentRunners.create()) {
            var agent = Agent.builder()
                    .id("first-agent")
                    .version("1.0.0")
                    .instructions("Answer in one short sentence.")
                    .model(model)
                    .build();
            var limits = RunLimits.builder()
                    .maxProviderTurns(1)
                    .maxToolCalls(0)
                    .maxDuration(Duration.ofSeconds(90))
                    .build();
            var result = runner.run(agent,
                    AgentRequest.text("Explain what an Agent is.").withLimits(limits));
            if (result.termination() != RunTermination.COMPLETED) {
                String code = result.terminalFailure()
                        .map(failure -> failure.reasonCode())
                        .orElse("no-reason-code");
                throw new IllegalStateException(result.termination() + ": " + code);
            }
            System.out.println(result.text());
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + name);
        }
        return value;
    }
}
```

Compile first:

```bash
mvn -B -ntp compile
```

Compilation does not contact a model service. To run the application, supply DEEPSEEK_API_KEY and DEEPSEEK_MODEL through your environment or secret manager. Choose a model your account can access, for example deepseek-flash if it is available to you. The default endpoint is https://api.deepseek.com. DEEPSEEK_BASE_URL is an optional trusted endpoint override; use a separate test credential with a local HTTP fixture. Never put a real key in source files, arguments, or public logs.

## Run and interpret the result

The following command contacts the configured model service and may incur a charge. Run it only when you intend to make that request:

```bash
mvn -q exec:java
```

A successful run prints one short answer; its wording depends on the model. The code checks the terminal outcome before printing the result. The request permits one model turn, no tools and a bounded duration; the adapter requests up to 256 output tokens. These controls do not guarantee a monetary cap. Timeout or cancellation does not establish that a dispatched request was never processed.

The application closes the runner and the DeepSeek adapter. The adapter owns its request resources. The example neither persists history nor retries unknown calls. To exercise the exact tutorial without a live service, run `python3 scripts/verify-first-model-guide.py --offline` from the Longo checkout with JDK 17+, Maven and the prepared dependency cache. The check builds both the source libraries and the standalone project and verifies successful and truncated responses using its own loopback service.

## Next steps

- [Add tools and keep conversation state](../../examples/longo-example-harness/README.md).
- [Choose execution capabilities](../reference/CAPABILITY_COMPOSITION.md) before adopting Managed or Durable execution.
- [Set up model attempt accounting](model-attempt-accounting.md) to track physical attempts and usage uncertainty.
