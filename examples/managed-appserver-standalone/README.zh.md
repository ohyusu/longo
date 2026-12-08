# Managed App Server 公开消费者

[English](README.md) | 简体中文

这个独立的 Maven 消费者在子 JVM 中启动 `LongoAppServerMain`，显式指定 `ManagedSessionProductHost` 类，并驱动以下协议序列：

`initialize → session/authority → session/creationScope → session/create → session/workspaceReadiness → session/submit → turn/read`。

消费者从 `session/authority` 读取 Managed authority 的 `defaultCreateRequest.releaseRef`，并在 CREATE 中原样传回该值。它既不凭空生成 Release 摘要，也不接受不可信环境变量提供的摘要。CREATE 后轮询只读工作区就绪观察，总期限为两分钟；每次 RPC 等待取 30 秒与剩余就绪预算中的较小值。Managed 资源准备是异步的，因此不能将立即返回的 `NOT_READY` 视为永久失败。

夹具不实例化 Product Host、服务、存储、测试装配或第二个 authority。它使用公开的 JSONL 帧与文档规定的 `cfa.command-intent/1` 请求体。成功运行打印 `STATUS=PASS stage=CREATE_READY_SUBMIT_READ`；每个配置或协议失败都带阶段码报告。PASS 仅验证上述协议顺序，不代表模型任务成功或工作区修改已完成。程序使用固定的 CREATE、SUBMIT 命令键；请使用专用测试部署，调查响应丢失时保留原标识，不要将重复执行视作新的独立任务。

## 编译

本示例采用独立 Maven 工程。使用 JDK 21+，[构建配套 CompileFlow 依赖](../../integrations/compileflow/README.zh.md)，保持同一 Maven 仓库配置。从 Longo 仓库根目录通过 Managed 产品 profile 安装匹配的源码制品，再构建示例：

```sh
cd /absolute/path/to/longo
./mvnw -B -ntp -Pmanaged-product \
  -pl :longo-product-host,:longo-app-server -am install
./mvnw -B -ntp -f examples/managed-appserver-standalone/pom.xml package
```

`target/runtime-classpath.txt` 由解析出的依赖图生成。进行发行资格验证时，应将 `LONGO_RUNTIME_CLASSPATH` 设置为实测的有序 JAR 闭包，而非使用当前 Maven 进程的 classpath。

## 真实 Managed 运行

Managed 配置和 worker home 由部署方拥有，必须与可信 Managed 服务和 worker 使用的值相同；夹具不创建、迁移、推断或修复它们。配置 schema 为 `cfa.product-managed-configuration/1`，包括精确的服务端点、凭据文件、actor、已注册的 `releaseRef`/`executionDomainRef`、目录和工作区根路径、worker JDK/JAR 闭包、模型 Profile、存储身份以及显式命令后端。Host 在每次操作中重新检查私有所有权和文件系统身份。

操作方的 `modelProfile` 对象恰好包含 `provider`、`model`、`reasoningEffort` 和 `maxOutputTokens`。整数 `maxOutputTokens` 在本地资源 Profile 中声明固定预算；后续进程默认值不能将其转换为 Provider 托管 Profile。这个本地注册不配置或覆盖远端服务已注册的 Release 和 Provider。它与 Host 的持久 Profile 格式不同，后者还记录输出预算模式。在普通 Host 执行中，Provider 托管 Profile 省略默认的 wire 限额；其数值上限约束显式请求覆盖值，而不承诺 Provider 实际选择的预算。

```sh
export LONGO_WORKER_HOME=/absolute/path/to/original/worker-home
export LONGO_MANAGED_CONFIGURATION_FILE=/absolute/path/to/product.json
export LONGO_RUNTIME_CLASSPATH="$(cat examples/managed-appserver-standalone/target/runtime-classpath.txt):$(pwd)/examples/managed-appserver-standalone/target/managed-appserver-public-consumer-1.0.0.jar"
java -cp "$LONGO_RUNTIME_CLASSPATH" \
  io.github.ohyusu.longo.examples.ManagedAppServerPublicConsumer
```

Managed Host 要求 Java 21 或以上、当前已注册的 Release、已有 Product 目录、已有工作区和精确的 worker `user.home`。不支持的 JDK 或缺失的部署输入会产生阻断阶段。如果 App Server 异常退出，程序保留最多 8,192 字符的子进程 stderr，并报告阶段诊断。自定义宿主可能记录敏感信息，请妥善保管这些记录；示例不自动清理任意子进程日志或协议失败细节。

本地集成可使用显式的 `INTEGRATION_TEST_ONLY` 装配。生产部署需要独立的 LIVE 批准。
