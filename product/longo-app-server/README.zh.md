# Longo App Server

[English](README.md) | 简体中文

通过 `LongoAppServerMain`，客户端可以使用标准输入输出连接 Longo，并按 App Protocol 发送请求、接收响应和事件。服务端管理一个 `CodeProductHost`，实际执行始终在 Java 进程内完成。

使用 JDK 17+ 及 Node.js/npm（脚本通过 npx 调用固定版本 Bun 1.3.14），在仓库根目录运行以下命令，验证 Java 服务端与 TypeScript 客户端通信：

```sh
sh scripts/verify-app-protocol-cross-language.sh
```

脚本构建并安装当前 Maven 模块，解析测试所需的 classpath，在独立 Java 子进程中启动 `io.github.ohyusu.longo.appserver.LongoAppServerMain`，再运行 `product/clients/typescript/test/cross-language.test.ts`。测试覆盖跨进程初始化、实际任务执行、最终输出、用量记录及正常关闭。

设置 `MAVEN_REPO_LOCAL` 可以让构建和 classpath 解析使用独立的 Maven 本地仓库。Java 子进程优先使用 `JAVA_EXECUTABLE`，其次是 `JAVA_HOME/bin/java`，最后使用 `PATH` 中的 `java`。直接运行 TypeScript 测试时，必须设置 `LONGO_APP_SERVER_CLASSPATH`，不会改用 Maven 进程。这项测试验证协议通信；Managed Coding 及生产部署需要另外测试。可以向 Bun 传递额外参数，例如 `--reporter=junit --reporter-outfile=/absolute/path/junit.xml`。

如果要直接启动服务端进行开发调试，入口不接受位置参数，测试用 Host 还需要指定工作区目录。先构建模块并解析测试依赖：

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

标准输出只传输 App Protocol 帧，诊断信息写入标准错误。App Server 在 process-classes 阶段根据已编译的记录生成协议指纹。打包启动时从定义该类的 JAR 读取指纹，不从无关 classpath 资源查找；直接运行开发类时则根据 schema 计算。服务端及生成的客户端声明必须来自同一版本。见[协议契约](../../docs/reference/APP_SERVER_PROTOCOL.zh.md)。客户端应使用 `@ohyusu/longo-app-client` 或其他支持协议分帧的实现，任务执行状态以 Java 进程为准。

## 请求接纳与关闭

初始化后，普通请求与取消、交互应答分开处理。耗时的普通请求不会占用控制请求名额或阻塞 JSONL 读取器。每个连接最多容纳 32 个普通请求和 8 个控制请求，包括排队的调用、等待 CompletionStage 的同步调用、尚未完成的异步调用，以及等待进入输出队列的响应。达到上限时，在调用 Host 前拒绝新请求。响应入队后，由 Writer 检查自身的帧数和字节上限。

并发请求必须使用不同的 RPC id，客户端按 id 匹配响应，不能假定响应按请求顺序到达。如果后一条命令依赖前一条，应先等待前一条的回执。取消和交互应答可能先于普通请求完成。对于原会话 RPC，收到响应后再次使用相同 id，服务端会重新检查权限。重试业务操作时，应保留原 CommandKey 和完整意图，传输 id 不能代替业务操作标识。

原 RPC 的响应尚未进入输出队列时，规范化内容相同的重传共享同一次调用和响应；id 相同但内容不同的请求被拒绝。Writer 接收响应帧时原子释放临时名额，此时响应尚未对客户端可见。这个规则只用于限制传输中的并发请求，不保存持久业务回执，也不缓存当前会话授权。

业务操作完成时无需等待客户端读取输出，响应交给有界调用通道发布。初始化和关闭仍遵守协议规定的先后顺序及写入后的动作。实际执行、授权检查、审批及外部操作结算仍由 Host、会话服务和原 Run 负责。

输入到达 EOF 后，服务端允许已接纳的响应在有限范围内发送完毕。传输关闭时，丢弃尚未领取的请求，并解除对响应异步阶段的等待，但不会打断已进入 Host 的调用，也不会取消原业务 Future。如果旧式任务在关闭后才返回，则等关闭确认或传输终止允许清理后，由原 Run 上下文解除关联或取消任务，并且只关闭一次资源。因此，连接已关闭不代表正在执行的调用已经停止。

独立的控制名额并不保证响应延迟。共享服务或存储锁、已经占用通道的同步调用，以及不再读取输出的客户端，都可能导致延迟。取消回执只表示原业务服务接纳了取消动作，不能据此认定外部操作已经停止。
