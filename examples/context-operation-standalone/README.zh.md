# Local Context 应用

[English](README.md) | 简体中文

通过独立应用体验异步生成摘要和经授权的检索。Java 直接访问与 HTTP 访问使用同一公开会话 API。宿主绑定策略、来源、模型及工具；客户端请求准备材料、查询原回执，并为后续轮次明确选择候选材料。

摘要使用原 Run 的逻辑调用与成本预算。摘要完成不代表已采用，也不启动新轮次。示例保留摘要切点之后追加的历史，并核对原工具结果字节。还覆盖同键重放、版本竞争、来源撤权、取消、截止时间、迟到用量，以及通过真实转发代理丢弃一次已受理请求的响应。

基于当前已安装制品运行场景矩阵和两种 OFF/ON 对比。摘要准备自身存在模型开销；输入变小不代表总成本下降。

## 构建与运行

前置条件：在选定 Maven 仓库中安装配套 Longo 模块与 BOM。先从 Longo 仓库根目录运行 `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install`。编译需要 JDK 17+，并准备经过验证的运行 JDK、Maven 和 Python 3.9+。正式验证采用 JDK 25、Java release17；不代表所有 JDK/平台组合均已验证。

在本示例目录中运行，使用对应已安装制品的 Maven settings/repository：

```sh
mvn -B -ntp clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=target/runtime
python3 - <<'PY'
from pathlib import Path
import os
root = Path.cwd()
application = root / 'target/context-operation-application-1.0.0.jar'
jars = [application, *sorted((root / 'target/runtime').glob('*.jar'))]
assert application.is_file() and len(jars) > 1
(root / 'target/runtime-classpath.txt').write_text(os.pathsep.join(str(p.resolve()) for p in jars) + '\n')
PY
python3 run_scenario.py --java /absolute/path/to/jdk/bin/java --classpath-file target/runtime-classpath.txt --output /absolute/path/to/new-direct-run --driver direct --scenario normal
python3 run_scenario.py --java /absolute/path/to/jdk/bin/java --classpath-file target/runtime-classpath.txt --output /absolute/path/to/new-http-run --driver http --scenario normal
```

每次运行使用新输出目录。启动器仅接受精确的绝对 JAR 路径，自行启动 loopback SSE Provider 和 Java 应用，记录实际请求、响应、入口计数、输入哈希及清理情况。`--java` 显式指定运行时。它不执行编译或安装。

场景包括：`normal`、`baseline`、`retrieval`、`retrieval-revoke`、`cas`、`cancel`、`deadline`、`budget`、`revoke-final`、`revoke-tool` 以及仅限 HTTP 的 `ack`。每次运行使用一次原 READ Tool 入口。normal 期望六次 Provider 入口；baseline 五次；retrieval/CAS/cancel/deadline/revoke-final/revoke-tool/ACK 四次；retrieval-revoke/budget 三次。非预期入口会使 oracle 失败。

`normal` 还通过 `LocalSessionAccess.readContent` 或 `SessionClient.material` 读取公开来源 manifest、摘要候选及实际已接纳的模型响应字节，检查摘要值，并验证读取不会推进原 Session/work revision。模型请求引用用于识别具体绑定，并不能作为读取内容的引用。

cancel/deadline 等待真实适配器解析非终态 SSE usage 报告，然后停止 Context work 并释放剩余网络响应。原迟到 usage 必须保持可见，而不产生 completed response。其独立 attempt-observation 指纹发生变化，但 Session/work revision 保持不变。

## 比较实际请求字节

使用同一种访问方式分别运行 `baseline` 和 `normal`（调整 `--scenario`，每次指定不同的新输出目录），再比较保留的原始请求和公开结果：

```sh
python3 compare_off_on.py --off-peer /absolute/off/peer/evidence --on-peer /absolute/on/peer/evidence --off-result /absolute/off/result.json --on-result /absolute/on/result.json --off-canonical-row /absolute/off/evidence/final-canonical-row.json --on-canonical-row /absolute/on/evidence/final-canonical-row.json --output /absolute/new-comparison.json
```

报告分别列出最终规范字节、实际 HTTP UTF-8 字节，以及含摘要开销的全部请求。更小的最终请求不意味着更少的总 token 或更低的总成本。Provider 返回受控响应；这些场景证明传输和运行时行为，而非线上模型效果。

`ContextScenario` 和反例只使用公开 Session API；`ContextHostMain` 包含显式可信装配。`ContextHttpMain` 可通过精确 Session 端点与凭据文件配置消费单独装配的 Host。随附的 Direct/HTTP 场景启动器在同一 JVM 内运行 Host 与客户端，不承诺重启、持久化或 Managed 资格。完整的自动策略、手动编辑及质量分布仍需独立验收。
