# Longo App Server

[English](README.md) | 简体中文

`LongoAppServerMain` 是供外部 App Protocol 消费者使用的公开 stdio 入口。它拥有 App Server 生命周期和唯一的 `CodeProductHost`；客户端仅读写协议帧，从不启动第二个 runtime。

最小真实 Java/TypeScript 消费者检查如下：

```sh
sh scripts/verify-app-protocol-cross-language.sh
```

该命令安装当前 reactor 制品，解析测试运行 classpath，在独立 Java 子进程中启动 `io.github.ohyusu.longo.appserver.LongoAppServerMain`，并由 `product/clients/typescript/test/cross-language.test.ts` 的独立 TypeScript 客户端驱动。测试验证跨进程边界的初始化、一次真实 run、终态输出、usage 语义和有序关闭。

设置 `MAVEN_REPO_LOCAL` 可为构建和 classpath 解析使用隔离的 Maven repository。Java 子进程按 `JAVA_EXECUTABLE`、`JAVA_HOME/bin/java`、`PATH` 中的 `java` 的顺序选择。直接运行已启用的 TypeScript 测试要求 `LONGO_APP_SERVER_CLASSPATH`，不回退到 Maven 进程。确定性测试 Host 只验证此协议接缝，不验证 Managed Coding 或生产资格。额外参数传递给 Bun，例如 `--reporter=junit --reporter-outfile=/absolute/path/junit.xml`。

直接开发启动时，入口不接受位置参数；确定性测试 Host 还要求工作区目录。先构建模块并解析其测试依赖闭包：

```sh
workspace=$(mktemp -d)
./mvnw -q -pl :longo-app-server -am \
  -DskipTests -Dspotless.check.skip=true install
cp_file=$(mktemp)
./mvnw -q -pl :longo-app-server \
  -DincludeScope=test -Dmdep.outputFile="$cp_file" \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath
classpath="$PWD/product/longo-app-server/target/test-classes:$PWD/product/longo-app-server/target/classes:$(cat "$cp_file")"
java -cp "$classpath" \
  -Dlongo.runtime.version=development \
  -Dlongo.golden.workspace="$workspace" \
  io.github.ohyusu.longo.appserver.LongoAppServerMain
```

stdout 专用于 App Protocol 帧；诊断输出至 stderr。消费者应使用 `@ohyusu/longo-app-client`（或其他分帧客户端），并将 Java 进程视为唯一执行 authority。

## 请求接纳与关闭

初始化之后，普通 Host 请求使用有界调用通道。取消与交互响应有独立通道，避免慢读取阻塞 JSONL 读取器或消耗控制额度。当前每连接上限为 32 个普通请求和 8 个控制请求。排队调用、获取 stage 的同步调用、未完成的 stage 以及等待 Writer 接纳的响应均计入上限。容量拒绝发生在新的 authority 调用前。响应入队后，其帧和字节约束由已有 Writer 拥有。

并发未完成请求使用不同 RPC id，并按 id 关联各响应；响应可以乱序完成。发送依赖前一命令的命令之前，应等待前一命令回执。后续 cancel 或 response 可以超过尚未完成的普通请求。对原 Session RPC，收到响应后复用 id 会触发新的 authority 检查。原 CommandKey 和精确 intent 保留业务操作身份，传输 id 不能替代。

原 RPC 等待 Writer 接纳时，规范等价的重传共享该调用和响应；同 id 的不同内容被拒绝。临时预留在 Writer 接纳帧时原子释放，先于输出可见。这是接纳规则，不是持久业务回执或当前 Session 授权缓存。

authority 完成无需等待输出背压，发布移交给同样有界的调用通道。初始化与关闭保留原协议 barrier 和写后动作。这属于传输调度；执行、授权、审批及 effect 结算仍由 Host、Session authority 和原 Run 负责。

输入 EOF 为已接纳的响应提供有界排空机会。传输关闭会丢弃未领取请求并解除私有响应 stage；它不打断已进入的 Host 调用，也不取消 authority 的原 Future。若 legacy task 在关闭后返回，则在关闭确认或传输终止允许清理后，交给原 Run 上下文进行 detach/cancel 和一次性资源关闭。已进入的调用可能在传输关闭后继续存在。

独立额度不是硬延迟保证。共享 authority/store 锁、已占用通道的同步调用以及停止读取输出的客户端仍可能延迟进展。取消回执描述原 authority 接纳的动作；它本身不证明外部 effect 已物理停止。
