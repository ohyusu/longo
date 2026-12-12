# Managed 产品安装（PREVIEW）

[English](README.md) | 简体中文

本包包含一套有序 CF/Longo runtime 闭包和现有 `@ohyusu/longo-app-client` npm tarball。`bin/longo` 在前台启动现有 Managed service 或 Managed App Server。服务仍是唯一 Session authority，CF 拥有执行。不增加 daemon、worker runtime、命令账本或配置生成器。

## 组装与安装

准备一个包含 1–512 个绝对 JAR 路径的有序 JSON 数组，所有生产 JAR 必须来自同一个隔离 Maven 仓库。再选定已验证的 SDK tarball 及其 SHA-256。组装只复制并校验这些输入，不运行 Maven、npm、Java、PostgreSQL 或 OCI。不提供 `--product-classpath` 时，`package_managed.py --output ...` 仍构建 READ/Orders 参考包。

```sh
python3 scripts/package_managed.py \
  --product-classpath "$LONGO_ORDERED_JAR_JSON" \
  --maven-repository "$LONGO_ISOLATED_MAVEN_REPOSITORY" \
  --sdk-package "$LONGO_VERIFIED_SDK_TARBALL" \
  --sdk-sha256 "$LONGO_VERIFIED_SDK_SHA256" \
  --output "$LONGO_FINAL_INSTALL_DIRECTORY"
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" verify
```

安装目录必须尚不存在，父目录须已存在。打包过程独占创建该目录，不覆盖旧安装，保留 classpath 顺序，并拒绝重名 JAR 或同一制品的多个版本。`distribution.json` 记录 Maven 坐标及摘要；`package.sha256.json` 记录包内文件摘要；`SHA256SUMS` 还包含这份摘要清单。除 help 外，启动器每次都检查文件集合及摘要，包括 SDK、脚本、classpath 和元数据。校验和用于检查未签名包的完整性，不证明制品来源，也不授予部署资格。

启动器需要 POSIX shell 及 `sha256sum` 或 `shasum`，运行 Java 进程时不需要 Maven、Node、Bun 或 Python。服务、App Server 和 Web 使用完整 JDK 21+，按 `JAVA_EXECUTABLE`、`JAVA_HOME`、PATH 中的 `java` 顺序选择。原生编译执行需要 Java 编译器。Workspace worker 则需要单独配置 JDK 17。安装包不附带或替换 JDK。

## 配置与启动

配置、访问令牌、密钥、Release 包、部署资格记录、数据库、工作区及 worker home 由部署方维护，保留在安装目录之外。先完成数据库迁移与 Release 准备。启动器只把已有配置文件传给固定 Java 入口，不创建身份或授予资格。`LONGO_WORKER_HOME` 必须指向产品配置中的 `worker.homeDirectory`；服务及客户端宿主进程都使用对应的 `-Duser.home=...` 参数。

```sh
export JAVA_HOME="$LONGO_SERVICE_JDK"
export LONGO_WORKER_HOME="$LONGO_CONFIGURED_WORKER_HOME"

# Terminal 1: READY line on stdout; SIGTERM closes the original service owner.
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" serve /absolute/private/service.json

# Terminal 2: stdin/stdout are the existing App Protocol JSONL connection.
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" app-server /absolute/private/product.json

# Or open the same Managed Session authority through the bundled Web UI.
# The foreground process emits one private JSON startup frame. Open
# http://127.0.0.1:<port>/#token=<capability> using that frame; do not publish it.
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" web /absolute/private/product.json
```

配置文件及 worker home 必须位于安装目录之外，使用已存在的绝对路径，不能是符号链接。启动器使用 `exec`，保留 Java 进程的 PID、信号和退出码。App Server 的标准输出只包含协议帧，完整性及版本检查不会向该流输出内容。Java 启动入口仍检查 Release、运行时、权限和部署资格。

通过以下命令取得安装后的 classpath、JAR 路径和 SDK：

```sh
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" classpath  # one explicit colon-separated JVM classpath
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" jars       # one absolute JAR path per line, in original order
npm install --ignore-scripts "$("$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" sdk)"
```

SDK 保留原包名、导出接口和类型声明，安装 SDK 不要求先启动服务。组装安装包不会执行 npm publish。

## 从用户应用管理同一服务

使用公开 Java `ManagementClient` 连接由 `bin/longo serve` 启动的 HTTP 服务。管理策略和命令回执都由该服务保存，无需另起管理进程。管理凭据独立于业务会话凭据，必须具备当前操作所需的权限。执行域、认证身份及 Release 摘要必须与原请求一致，显示名和当前默认 Release 都不能代替这些标识。

业务应用依赖同一版本的 `longo-client`、API、Protocol 及 Jackson Core。通过公开 API 创建管理客户端：

```java
try (ManagementClient management = ManagementClient.open(new ManagementClient.Options(
        serviceUri, managementCredentials::currentToken, executionDomain,
        new IntentActor(issuer, operatorId, ActorKind.HUMAN),
        Duration.ofSeconds(20), 262_144))) {
    ReleaseAdmissionPolicy policy = management.policy().toCompletableFuture().join();
    ReleaseExecutionEligibility execution = management.executionEligibility(releaseRef)
            .toCompletableFuture().join();
    // Construct an explicit operation only after retaining its original request and key.
}
```

示例使用公开的 `api.management`、`api.wire.CommandIntentInput`、`client` 类型及 `java.time.Duration`。URI、凭据提供函数和身份由部署方提供，最后一个参数为管理响应的字节上限（256 KiB）。

| 意图 | 现有公开操作与恢复边界 |
| --- | --- |
| 晋级默认版本或回滚 | 读取 `policy()`，再调用 `replacePolicy(new ReleaseAdmissionPolicyUpdate(expectedRevision, targetRelease, admittedReleases), originalKey)`。两者都是 policy CAS；已有 Session 保留原 Release。 |
| 撤销精确 Release 的执行资格 | 读取 `executionEligibility(releaseRef)`，再调用 `revokeExecution(new ReleaseExecutionRevocationRequest(expectedExecutionRevision, releaseRef), originalKey)`。此独立 revision 和权限不由发布更新 authority 授予；撤销为永久。 |
| 恢复不确定的原命令（包括另一个 JVM） | 发送前持久化 authority/domain/actor、精确请求及 key。以该身份重新打开客户端并使用 `command(originalKey)` 或 `command(originalLookup)`，保留发送前由 `policyLookup`/`revocationLookup` 生成的 lookup。显式 replay 保留相同请求和 key。`NotObserved` 不证明永久未接纳。 |
| 观察依赖计数 | `dependencies(releaseRef)` 使用现有读端点并检查精确 domain/Release。`SOURCE_DATABASE_ONLY`、零计数及 `NOT_EVALUATED` 均不授予 retirement/deletion 权限或资格；源与本地样本不原子。 |

已知 CAS 冲突要求读取新 revision 后有意形成新 intent 和 key。不确定 outcome 不需要这样做。修改发布策略不能恢复已撤销的 Release，也不能证明先前外部工作已停止。

`examples/managed-application-standalone/src/main/java/example/research/SkillPromotionClient.java` 是这些管理和业务 API 的现有用户侧消费者。其 class **不包含**在 package 的 runtime classpath 中。单独编译消费者时，提供四个精确匹配的 API/Protocol/Client/Jackson Core JAR，以及父目录已存在的全新私有输出目录：

```sh
LONGO_CLIENT_CLASSPATH="$LONGO_API_JAR:$LONGO_PROTOCOL_JAR:$LONGO_CLIENT_JAR:$LONGO_JACKSON_CORE_JAR"
mkdir "$LONGO_CONSUMER_OUTPUT" "$LONGO_CONSUMER_OUTPUT/classes"
"$JAVA_HOME/bin/javac" --release 17 -cp "$LONGO_CLIENT_CLASSPATH" \
  -d "$LONGO_CONSUMER_OUTPUT/classes" \
  "$LONGO_CHECKOUT/examples/managed-application-standalone/src/main/java/example/research/SkillPromotionClient.java"
"$JAVA_HOME/bin/jar" --create --file "$LONGO_CONSUMER_OUTPUT/skill-promotion-client.jar" \
  -C "$LONGO_CONSUMER_OUTPUT/classes" .
```

现有 main 接受八个位置参数：`mode endpoint business-token-env management-token-env state-dir execution-domain R1 R2`。Token 参数是环境变量**名称**，不是 token 值。`normal` 模式执行已准备的 R1 → R2 → R1 Research 场景；`recover` 需要完整晋级/撤销场景的原状态。源码固定 `research-auth` actor、命令 label 和 BLUE/GREEN 输出断言，因此在其他应用中复用其客户端调用，而不是将这些场景模式当作通用管理功能。完整场景准备及第二 JVM 恢复命令见 [Research 应用示例](https://github.com/ohyusu/longo/blob/main/examples/managed-application-standalone/README.zh.md) 和 `scripts/verify_skill_promotion.py`；该验证器拥有其测试装配，不是任意已安装生产服务的启动器。

使用目标版本中配套的 Client、API 和 Protocol 制品编译客户端。当前源码中的方法不一定存在于旧版 JAR 中，不要通过覆盖已有安装来使示例通过编译。`bin/longo serve` 仍检查生产部署资格；客户端编译通过或管理请求成功都不能代替这项检查。

## 首次部署与恢复

对于**新部署**，首先固定最终安装目录。将 `longo jars` 输出作为有序 classpath 提供给现有 Release/deployment 准备流程。service、App Server 和 worker 随后绑定实际已安装 JAR。对于仓库集成 runner，创建其 JSON 输入：

```sh
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" jars |
  python3 -c 'import json,sys; json.dump(sys.stdin.read().splitlines(),sys.stdout)' \
  > "$LONGO_NEW_PRIVATE_DIRECTORY/installed-classpath.json"
```

已有部署应保留原配置、worker JDK 和 JAR 路径。worker 构建摘要同时绑定文件字节及绝对路径，自动改写 `worker.classpath` 会使原工作区操作及交付尝试失去有效绑定。Service/App Server 制品标识允许将相同顺序和字节的 JAR 移到新位置，但这并不能证明 worker 可以迁移。实测 Java 运行时也绑定 `java.home` 的真实路径，恢复已有绑定时不要更换 JDK。升级需要新的 Release 及运行时资格，并保留原会话仍需使用的材料。

## 验证边界

`longo verify` 仅检查安装包完整性，报告 `qualification: NOT_GRANTED`。源码测试、SDK 安装测试、使用实际安装包的 Coding 场景和生产部署资格分别验证。使用 `scripts/verify_managed_workspace.py prepare|run` 检查编码、审批、命令、交付及重启。准备新部署时使用安装后的 classpath；验证安装包时使用包内启动器，不回退到源码或本地 Maven 仓库的其他 JAR。

`INTEGRATION_TEST_ONLY` 继续显式限制在已有集成装配。`serve` 命令始终使用未修改的生产 bootstrap，包括其拒绝仅测试资格的行为。`app-server` 针对显式配置服务启动固定 Managed facade；连接测试装配不授予资格。`LIVE` 要求外部 ACTIVE/LIVE 材料；打包或通过受控模型 fixture 永不授予生产或模型质量资格。缺少该批准不阻止制品组装或离线 package 检查。
