# 接入第一个真实模型

[English](FIRST_MODEL.md) | 简体中文

[仓库快速开始](../../README.zh.md)不需要模型密钥。本篇继续完成下一步：在独立 Java 应用中调用真实模型。无需 Spring、数据库、CompileFlow 或 Longo 客户端。

## 选择模型适配器

| 依赖 | 适用场景 |
|---|---|
| longo-deepseek | 原生 DeepSeek Chat Completions，下面采用此方式 |
| longo-openai | 原生 OpenAI Responses；将已配置的异步 SDK 客户端交给 [OpenAiResponsesModel](../../models/longo-openai/src/main/java/io/github/ohyusu/longo/openai/OpenAiResponsesModel.java) |
| longo-spring-ai | 应用已有 Spring AI ChatModel，可通过 [SpringAiModel](../../models/longo-spring-ai/src/main/java/io/github/ohyusu/longo/springai/SpringAiModel.java) 接入 |

适配器负责请求与响应映射，Agent 循环和工具执行由 Longo 负责。需要多媒体、模型私有续接、结构化输出或流式能力时，先核对[模型适配器一致性验证](../reference/PROVIDER_CONFORMANCE.zh.md)。如果借用现有 SDK 或 ChatModel，其生命周期及传输配置仍由应用管理。

## 安装依赖

独立应用需要 JDK 17+ 和 Maven。克隆 Longo，使用同一源码版本的所有 Longo 制品。Windows 下将 `./mvnw` 替换为 `mvnw.cmd`。在 Longo 仓库根目录使用自带 Maven Wrapper 安装 BOM 及依赖：

```bash
./mvnw -B -ntp -pl :longo-bom,:longo-core,:longo-deepseek -am install
```

此命令只安装到本地 Maven 仓库，不发布到 Maven Central。首次构建需要联网解析依赖。下面使用本指南对应的源码版本 0.1.0-alpha.1；如使用其他源码版本，请将 BOM 版本改为实际安装的版本。

## 创建独立应用

在 Longo 仓库以外新建目录，创建 `pom.xml`：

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

将下面的代码保存为 `src/main/java/example/FirstAgent.java`：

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

先编译：

```bash
mvn -B -ntp compile
```

编译不会访问模型服务。运行前通过环境变量或凭据管理器提供 DEEPSEEK_API_KEY 和 DEEPSEEK_MODEL。选择当前账户有权限使用的模型，例如账户支持时可使用 deepseek-flash。默认端点为 https://api.deepseek.com；可选 DEEPSEEK_BASE_URL 用于指定可信端点，本地 HTTP 测试服务使用独立测试凭据。不要将真实密钥写进源码、命令参数或公开日志。

## 运行及判断结果

下面的命令会访问已配置的模型服务，可能产生费用。仅在确实希望发起该请求时运行：

```bash
mvn -q exec:java
```

成功时打印一句简短回答，具体措辞由模型决定。代码先检查运行终态，再输出结果。此次请求最多允许一轮模型调用、零个工具调用和有限运行时长，适配器请求最多 256 个输出 token。这些限制不等于金额上限；超时或取消也不能证明已经发出的请求未被远端处理。

应用负责关闭 runner 与 DeepSeek 适配器，后者管理自身请求资源。示例不保存会话历史，也不重试结果未知的调用。如果不希望访问真实模型，可在 Longo 仓库根目录使用 JDK 17+、Maven 和已准备的依赖缓存执行 `python3 scripts/verify-first-model-guide.py --offline`。该检查构建源码依赖与独立工程，并使用自己启动的本地测试服务验证成功及响应截断场景。

## 下一步

- [接入工具并管理多轮会话](../../examples/longo-example-harness/README.zh.md)。
- 在选择 Managed 或 Durable 前，[核对所需运行能力](../reference/CAPABILITY_COMPOSITION.zh.md)。
- 需要记录实际模型请求次数及用量不确定性时，[接入模型调用计量](model-attempt-accounting.zh.md)。
