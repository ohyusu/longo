# Managed 产品安装（PREVIEW）

[English](README.md) | 简体中文

本包包含一套有序 CF/Longo runtime 闭包和现有 `@ohyusu/longo-app-client` npm tarball。`bin/longo` 在前台启动现有 Managed service 或 Managed App Server。服务仍是唯一 Session authority，CF 拥有执行。不增加 daemon、worker runtime、命令账本或配置生成器。

## 组装与安装

使用同一隔离 Maven repository 中已解析的生产 JAR 列表，以及已由 package 验证选定的 SDK tarball。组装只复制这些制品并检查字节，不调用 Maven、npm、Java、PostgreSQL 或 OCI。现有不含 `--product-classpath` 的 `package_managed.py --output ...` 保留 READ/Orders 参考包行为。

```sh
python3 scripts/package_managed.py \
  --product-classpath "$LONGO_ORDERED_JAR_JSON" \
  --maven-repository "$LONGO_ISOLATED_MAVEN_REPOSITORY" \
  --sdk-package "$LONGO_VERIFIED_SDK_TARBALL" \
  --sdk-sha256 "$LONGO_VERIFIED_SDK_SHA256" \
  --output "$LONGO_FINAL_INSTALL_DIRECTORY"
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" verify
```

父目录必须存在；安装目录必须是新的。组装原子占用目录，不覆盖旧安装，保留输入 classpath 顺序，并拒绝冲突的 JAR 名称或同一 artifact 的混合版本。`distribution.json` 记录坐标和哈希。`package.sha256.json` 覆盖载荷；`SHA256SUMS` 另外覆盖该 manifest。除 help 外每条命令均验证精确文件集和哈希，包括 SDK、启动脚本、有序 classpath 和 metadata。校验和证明相对于此未签名包的完整性，不是来源签名或运行时资格。

包使用 POSIX shell 和 `sha256sum` 或 `shasum`；启动 Java 进程不要求 Maven、Node、Bun 或 Python。为 service/App Server 选择完整 JDK 21+：依次使用 `JAVA_EXECUTABLE`、`JAVA_HOME` 或 PATH 中的 `java`。原生编译执行需要 JDK compiler。现有 workspace worker 仍要求独立配置的 JDK 17。包不复制或替换 JDK。

## 配置与启动

部署拥有的配置、token、key、Release bundle、资格 registry、数据库状态、目录、工作区及 worker home 均保留在安装之外。数据库迁移与 Release 准备是显式外部操作。启动器只将已有绝对配置文件交给固定第一方 Java 入口，既不创建身份，也不签发资格。选定的 `LONGO_WORKER_HOME` 必须为产品配置中真实存在的 `worker.homeDirectory`。按照原 bootstrap 要求，两个进程均以一个 `-Duser.home=...` 参数接收它。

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

每个启动器使用 `exec`，保留 Java PID、信号及退出码。App Server stdout 只包含协议帧；完整性/版本检查不输出到该 stream。实际 Java bootstrap 继续校验 Release、runtime、权限及资格，无开发绕过。

可信部署可获取已安装的有序制品与 SDK：

```sh
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" classpath  # one explicit colon-separated JVM classpath
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" jars       # one absolute JAR path per line, in original order
npm install --ignore-scripts "$("$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" sdk)"
```

SDK 保留正常 package-name exports 与包内声明。安装它独立于任何特定服务部署。组装过程中不执行 npm publish。

## 从用户应用管理同一服务

将公开 Java `ManagementClient` 连接到由 `bin/longo serve` 启动的可信 HTTP authority。服务拥有同一管理策略和原键回执；管理不需要另一 daemon 或 `longo manage` 命令。独立于业务 Session 凭据提供管理凭据，且具有目标操作的当前授权。保持配置的执行域、已认证 actor 和精确 Release 摘要不变；显示名或当前默认 Release 不能替代原身份。

用户拥有的 Java 应用依赖 `longo-client` 及其 API/Protocol/Jackson Core 依赖，使用一套显式选择的制品。管理装配采用现有公开 API：

```java
try (ManagementClient management = ManagementClient.open(new ManagementClient.Options(
        serviceUri, managementCredentials::currentToken, executionDomain,
        new IntentActor(issuer, operatorId, ActorKind.HUMAN),
        Duration.ofSeconds(20), ManagementCodec.MAX_BYTES))) {
    ReleaseAdmissionPolicy policy = management.policy().toCompletableFuture().join();
    ReleaseExecutionEligibility execution = management.executionEligibility(releaseRef)
            .toCompletableFuture().join();
    // Construct an explicit operation only after retaining its original request and key.
}
```

片段使用公开 `api.management`、`api.wire.CommandIntentInput`、`client` 和 `protocol.management` 类型以及 `java.time.Duration`；URI、credential supplier 和身份值由用户部署提供。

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

现有 main 接受八个位置参数：`mode endpoint business-token-env management-token-env state-dir execution-domain R1 R2`。Token 参数是环境变量**名称**，不是 token 值。`normal` 模式执行已准备的 R1 → R2 → R1 Research 场景；`recover` 需要完整晋级/撤销场景的原状态。源码固定 `research-auth` actor、命令 label 和 BLUE/GREEN 输出断言，因此在其他应用中复用其客户端调用，而不是将这些场景模式当作通用管理功能。完整场景准备及第二 JVM 恢复命令见示例 README 和现有 `scripts/verify_skill_promotion.py`；该验证器拥有其测试装配，不是任意已安装生产服务的启动器。

**制品边界：** 当前源码中存在方法，不表示旧 Client JAR 自动可用。选择目标源码版本中匹配的 Client、API 及 Protocol 制品，并针对实际字节验证消费者。不要覆盖不可变安装或仅凭版本 label 推断兼容性。未改动的 `bin/longo serve` 生产资格检查仍适用；客户端编译、管理凭据和示例成功均不签发 grant。

## 首次部署与恢复

对于**新部署**，首先固定最终安装目录。将 `longo jars` 输出作为有序 classpath 提供给现有 Release/deployment 准备流程。service、App Server 和 worker 随后绑定实际已安装 JAR。对于仓库集成 runner，创建其 JSON 输入：

```sh
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" jars |
  python3 -c 'import json,sys; json.dump(sys.stdin.read().splitlines(),sys.stdout)' \
  > "$LONGO_NEW_PRIVATE_DIRECTORY/installed-classpath.json"
```

对于**已有部署**，保留精确配置及原 worker JDK/JAR 路径。worker build digest 包含绝对路径及字节；自动改写 `worker.classpath` 会使原 workspace/delivery attempt 无效。service/App Server artifact identity 允许同字节同顺序的 JAR 重定位，但仅凭此不能证明 worker 迁移。已测量 Java runtime 也包含 `java.home` 真实路径；消费已有 runtime binding 时保持所选 JDK 不变。升级要求显式新 Release/runtime 资格，并保留已有 Session 所需材料。

## 验证边界

`longo verify` 仅报告 package 完整性，附 `qualification: NOT_GRANTED`。源码测试、SDK package 测试、完整安装后 Coding 场景与生产资格是独立结果。仓库 `scripts/verify_managed_workspace.py prepare|run` 提供已有有界 Coding/审批/命令/交付/重启场景。新部署使用已安装 classpath，runner 配置为消费安装时使用已安装启动器；不得静默回退到源码或 repository JAR。

`INTEGRATION_TEST_ONLY` 继续显式限制在已有集成装配。`serve` 命令始终使用未修改的生产 bootstrap，包括其拒绝仅测试资格的行为。`app-server` 针对显式配置服务启动固定 Managed facade；连接测试装配不授予资格。`LIVE` 要求外部 ACTIVE/LIVE 材料；打包或通过受控模型 fixture 永不授予生产或模型质量资格。缺少该批准不阻止制品组装或离线 package 检查。
