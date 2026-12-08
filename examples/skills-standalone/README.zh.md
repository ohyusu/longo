# Local Skills 独立消费示例

[English](README.md) | 简体中文

此应用把已有 `SkillLoader`、`SkillCatalog`、Harness 和共同 Session API 连成可复现的消费链路。一个 `HarnessAgent` 同时承载两个 Session；每次原始 SUBMIT 显式选择本 Run 的 Skills。未选择时只有 catalog metadata，前一个 Turn 的选择不会成为下一个 Turn 的默认值。

`SelectionContributor` 是应用自身的选择策略。Host 启动时固定允许的 package root、name 和 digest，加载后持有不可变 catalog。`example.skills.selection.v1` 请求 metadata 仅表达有界选择意图，格式为最多 8 项 `{ "name": "…", "packageDigest": "…" }`；它不是授权。未知字段、重复项、未知 name、错误 digest、任意 root/body 均被拒绝。Contributor 身份绑定 catalog digest 和策略版本 `1`。这个 metadata 键属于示例应用，不是 Longo 新增的公共协议字段。

Skills 正文始终是 CONTEXT。`allowed-tools`、正文和包内脚本不会创建工具或赋予权限。应用只有 Host 注册的 READ 工具 `read_policy`，返回固定发布来源的 policy。更换 Host 策略或 catalog 需要新的显式配置；本示例没有隐式 latest 查询、文件热更新或可变的共享激活名单。

## 一条完整验证命令

准备 JDK 17+、Maven 和 Python 3.9+。从 Longo 仓库根目录运行 `./mvnw -B -ntp -pl :longo-bom,:longo-skills,:longo-deepseek -am install` 安装配套源码制品。示例 POM 导入 BOM，不继承仓库父 POM。然后在仓库根目录运行验证器，它只构建独立示例，不安装 Longo，也不启动数据库：

```sh
python3 scripts/verify_local_skills.py \
  --output /tmp/longo-local-skills-new-run \
  --maven mvn \
  --java java
```

`--output` 必须是仓库外尚不存在的目录。可加 `--maven-repository /absolute/m2` 使用指定的已准备 Maven 仓库。Java 17 或以上；构建及执行命令、源副本、依赖 JAR 指纹和实际请求均保存在输出目录。随机模型凭据保存在该目录的 `0600` 文件中，不进入 `evidence/`。归档时只选结果和非敏感证据，不复制凭据或整个运行目录。

验证器复制原示例到输出目录，用独立 POM 打包并枚举真实依赖。它拒绝 Durable、CF Core、数据库、Service、Product、testkit 和 conformance 进入运行 classpath。实际 `DeepSeekChatCompletionsModel` 连接本机受控 SSE provider；没有调用线上模型，也没有测量模型回答质量。

## 具体通过条件

1. 同一个 owner 的两个原 Session 首先各提交 metadata-only Turn，然后同时分别激活 alpha/beta。受控 provider 在两个请求都进入后才返回，检查实际正文及准确原 package digest，不以顺序执行冒充并发隔离。
2. 两个激活 Turn 各执行一次真实 READ，provider 检查真实 tool result 后才输出引用答案；随后同 Session 不带选择的 Turn 只披露 metadata。总计 8 次 provider 请求、2 次工具调用。
3. 每个 SUBMIT 使用原 key 查回相同原回执；6 个成功 Turn 加 8 个非法选择 Turn 都保留原 Turn/Run 身份。非法选择是已接纳 Turn 在 REQUIRED contributor 处失败，模型和工具不被调用，不伪称 SUBMIT 未接纳。
4. 验证器只修改自己的 Skill 副本：加载后改文件，原 catalog 的后续模型步骤仍使用原正文；新进程沿用旧 digest 启动时必须拒绝变更包和缺失包，额外 provider 请求为零。请求中选择新文件 digest 也不能冒用原 catalog。
5. 系统指令、工具目录保持 Host 原定义；包内脚本没有执行痕迹。step manifest 记录贡献者身份、原 package/body digest、原 request/step digest；全部 context 必须原样保留。

`result.json` 的 `passed: true` 只表示该次精确运行闭环成立；`evidence/provider-oracle.json`、原 provider 请求、`consumer-result.json` 和依赖指纹提供支撑。工具调用对应的 assistant 消息可以是空文本，验证器保留并精确核对这一公开输出形态。失败运行会保留 `passed: false`；意外终止另存原 Turn 的终止原因和诊断 code。

## CLI 与责任范围

`SkillsMain inspect OUTPUT ROOT...` 用现有 loader 输出 catalog/package/body digest。`SkillsMain run CONFIG RESULT` 接受版本为 `example.skills-consumer/v1` 的应用配置；验证器生成完整、可检查的 `consumer.json`，其中 `packages` 固定 Host catalog，`waves` 表达测试请求及预期终止结果，凭据只通过本地文件传入。

此包验证 Local 显式按 Run 激活与材料消费，不授予 Managed Release 闭包、跨 JVM 恢复、持久 Session 默认 Skill、promotion/撤权、Memory authority 或安全沙箱资格。Managed 部署、持久生命周期及安全边界需要各自的验证。


## 固定完整包材料

`longo-skills` 提供 `SkillSnapshot` 和 `SkillReview`。快照保存整个包的原始字节。调用方可通过保存的清单和分块重建并校验包内容。

```java
var origin = new SkillSnapshot.Origin(
    SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED,
    new CommandIntentInput.IntentActor("host", "publisher", CommandIntentInput.ActorKind.SERVICE),
    "publication-1");
var snapshot = SkillSnapshot.capture(List.of(skillDirectory), Set.of("research"), origin);
byte[] manifest = snapshot.manifest().bytes();
Map<String, byte[]> chunks = snapshot.content();
var restored = SkillSnapshotCodec.read(manifest, chunks);
```

类位于`io.github.ohyusu.longo.skill`；`CommandIntentInput`位于`io.github.ohyusu.longo.api.wire`。示例中的`research`应与包的实际name一致。总文件原文上限64MiB/512文件、每chunk≤16MiB、最多256包；manifest实际编码上限256KiB。缺块、多块、摘要错、路径冲突及不规范编码拒绝。manifest和chunks需一起保留；此API不自动保存文件，也不执行包中脚本。

`SkillReview`/`SkillReviewCodec`固定审查subject、reviewer声明、policy、各检查结论和有效区间。结构合法或PASS不代表reviewer已认证、来源仍有效或当前有执行权限；Typed Session/Memory派生来源目前明确拒绝。Managed 已审查技能发布、准入策略的推广/回退和永久撤销 Release 执行资格是不同操作。相关接口及原回执恢复规则见[Managed 应用示例](../managed-application-standalone/README.zh.md)。材料读回不授予执行权限。
