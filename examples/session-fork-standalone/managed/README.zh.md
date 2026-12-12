# Managed Session 分支：复用真实 Child 历史

[English](README.md) | 简体中文

这个独立 POM 只依赖 Client/Jackson，通过公开 AgentClient 访问既有 Managed Service。Host、应用作者、Child 初始场景继续使用 `../../managed-child-standalone`；本目录增加 BranchClient、支持七次真实请求的受控 peer，以及显式声明 Fork 的当前 Host 配置模板。

## 构建与固定制品

先把同一次变更的 CF/Longo 制品安装到指定 Maven 仓库，在本目录以及原 Child Client、Child Host 目录分别构建：

```sh
mvn -Dmaven.repo.local="$LONGO_BRANCH_M2" package dependency:copy-dependencies
mvn -f ../../managed-child-standalone/pom.xml -Dmaven.repo.local="$LONGO_BRANCH_M2" package dependency:copy-dependencies
mvn -f ../../managed-child-standalone/host/pom.xml -Dmaven.repo.local="$LONGO_BRANCH_M2" package dependency:copy-dependencies
```

分别保存 `$LONGO_BRANCH_CP`、`$LONGO_CHILD_CLIENT_CP`、`$LONGO_CHILD_HOST_CP`：对应应用 JAR 在首位，之后是该独立 POM 解析的有序依赖 JAR；不要重复依赖或用 workspace classes。准备 Release、首次启动和 RESTORE 必须使用相同的 Host JAR 字节。

按[原 Child 示例](../../managed-child-standalone/README.zh.md)准备 control 目录、私有凭据、模型定义、parent/target Release 和 source 数据库。本场景使用本目录 peer，替换原五请求 peer：

```sh
python3 tools/child_model_peer.py /absolute/peer.json
```

peer.json 的字段与原 Child 示例一致：schema 为 `example.child-model-peer/1`，提供 port、credentialFile、evidenceDirectory、controlDirectory。读取其 ready.json 得到实际 endpoint，供 parent/target 模型定义使用。peer 固定验证原五次 Child 请求，再验证 source-suffix、branch 两次请求；它检查分支使用两份原 Child delivery，且不包含 source 后续追加的内容。

## 显式 Fork 配置

使用 `config/initialize.template.json` 填写原数据库、凭据、Release digest、bundle、目标状态路径。模板没有真实凭据；所有路径与 digest 占位符必须替换为本次实际值。执行入口继续是 `serve-children`：

```sh
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor \
  /absolute/control serve-children /absolute/host-initialize.json
```

当前 `cfa.managed-read-host/v1` 通过 `sessionForks` 显式声明 Fork。Fork 不要求 `sessionControls`；本例同时声明 `children`，使用 `serve-children`。可选 controls 只作用于父 Session，目标的首次配置额度由 Child 协议独立声明。Fork 的四项均为规范正整数字符串：

```json
"sessionForks": {
  "maxDepth": "3",
  "maxSourceFacts": "4096",
  "maxSourceMessages": "4096",
  "maxSourceBytes": "4194304"
}
```

最大值分别为 16、65536、65536、67108864。没有隐式默认值或数值类型强制转换。当前业务 actor 需要显式 FORK_SESSION、CREATE_SESSION、READ 权限，以及原 Child 场景的既有权限。配置能力不会授予权限。

Host 按公开入口选择 READ、Memory 或 Child 能力，再按显式声明添加 Fork。此例父 Session 具备 `CHILD_SESSIONS`、`SESSION_FORKS` 以及模板显式声明的 `SESSION_UPDATES`、`TURN_PAUSE`；Child target 只具备 `SESSION_UPDATES`（首次配置额度为 1）和 `TURN_PUBLICATION`，不继承父 Session 的控制额度或 Fork 能力。普通 READ/Memory 配置可省略 `children`，通过 `serve`/`serve-memory` 独立启用 Fork。

## 消费与恢复

client.json 沿用原 Child 示例，包含 sessionBaseUri、credentialFile、issuerId、subjectId、commandPrefix、controlDirectory、targetStateFile 和 targetId。BranchClient 使用前四项；actor kind 固定 SERVICE。端口变化后只更新 sessionBaseUri，身份、原 key、状态文件和 Release 字节保持原值。

先运行原 Child 消费者，它产生含原父 Session、Run 和 Child command 身份的 original.json；然后执行 Branch：

```sh
java -cp "$LONGO_CHILD_CLIENT_CP" example.managedchild.ManagedChildClient \
  exercise /absolute/client.json /absolute/new/child-evidence
java -cp "$LONGO_BRANCH_CP" example.managedchild.BranchClient \
  exercise /absolute/client.json /absolute/new/child-evidence /absolute/new/branch-evidence
```

Branch exercise 启动八个同键请求并要求同一回执/目标；验证 PG 目标初始 head 为真实 genesis 1；再次分支；向源追加后缀；确认原 key 重放不改变来源；目标提交新 Turn 并完成独立 Run。原受控 peer 同时检查完整有效输入，阻止源后缀泄漏。

有序停止 Host，把原 children.state.mode 改为 RESTORE，并保留同一 state.path、完整 domain、secret、Release 和 Host JAR；使用原入口启动。更新 client.json 的实际新端口后执行：

```sh
java -cp "$LONGO_BRANCH_CP" example.managedchild.BranchClient \
  verify /absolute/client-after-restart.json /absolute/new/child-evidence \
  /absolute/new/branch-evidence /absolute/new/restart-result.json
```

verify 要求原 Fork receipt 字节、原父 scope/key 回查、目标 Run、SUBMIT receipt 和原 Child adoption Run 身份全部保留；不会创建替代目标。成功后有序停止 Host 与 peer，检查两者输出的 result.json。全部输出目录/结果文件应为新的路径，失败以非零退出保留原证据。

## 验证范围

本包不授生产、完整 Branch/Child、工作区隔离、强写或 GC 删除资格；受控 peer 不代表真实模型质量评测。本目录不创建或控制数据库生命周期。
