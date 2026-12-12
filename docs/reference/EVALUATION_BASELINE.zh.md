# 统一评测基线：编码、费用、执行正确性和故障恢复

[English](EVALUATION_BASELINE.md) | 简体中文

这套离线检查用于验证确定性行为是否回归，不需要真实模型调用。实际模型效果、远端服务、外部事务和不同平台的隔离能力需要各自的真实测试。

## 1. 一个入口，四类独立检查

准备 Python 3.10+、JDK 21 和[配套的 CompileFlow 依赖](../../integrations/compileflow/README.zh.md)，在仓库根目录运行：

```bash
python3 evals/evaluation_baseline.py
```

脚本读取固定的 `evals/baseline-v1.json`，顺序调用各领域现有验证器，不另行定义评分规则。

| 类别 | 离线检查 | 仍需实际验证 |
|---|---|---|
| Coding | HarnessBench 配对冒烟测试、修改范围、终态及用量完整性 | 固定真实 JVM 仓库上的开发集与独立私有留出集 |
| Cost | 模型调用计量、缓存拆分、推理 token 及十进制费用 | 实际服务账单，同币种同费率及顺序平衡的冷/热缓存实验 |
| Causal | 工具调用标识、UNKNOWN、会话、步骤绑定及续接 | 远端请求响应丢失时的实际外部操作 |
| Chaos | 请求可能已派发、进程树及崩溃时可见修改等故障 | PostgreSQL、真实外部写入、不同 OCI 平台的故障及长期运行 |

`target/evaluation-baseline-report.json` 保存 Git 版本及工作区状态、基线/编码语料/可靠性清单的 SHA-256，以及各检查命令参数、超时、退出码、耗时和有限日志摘要。报告分别给出四类结果及总体判定。CI 保留当次报告。固定材料、场景数或类别覆盖未经声明发生变化时，在测试前拒绝。

`provider-occurrence-evidence` 要求本次 Maven 生成的 Surefire 报告覆盖清单中的 14 个测试方法。报告缺失、过期、测试跳过或方法漏跑均不能通过。通过时 `surefireReports` 记录类、方法及原 XML 的 SHA-256。

完整报告的 `failedChecks` 指明失败的检查 ID；报告中可靠性材料的 `openExternalScenarios` 列出需要外部验证的场景。修改后可单独重跑：

```bash
python3 evals/evaluation_baseline.py --check provider-occurrence-evidence
```

单项失败返回非零退出码，结果默认写入 `target/evaluation-baseline-check-report.json`。它不提供全量结果，`overallPassed` 及各类别判定保持 `null`。仅检查清单时使用 `--validate-only`，默认写入 `target/evaluation-baseline-validate-only-report.json`。完整检查使用无模式参数的入口。

## 2. 优化方案的验收规则

离线基线通过说明确定性测试未发现回归，不代表模型质量提高或生产可靠性已达标。调整提示词、上下文、工具可见性、重试或子 Agent 策略时，还需：

1. 只改变一个变量，固定任务、模型服务、预算及执行环境。
2. 平衡两组执行顺序，分别统计冷缓存及热缓存。
3. 编码质量不退化，UNKNOWN 不增加。
4. 对应 token、缓存及费用字段完整上报。
5. 开发集与私有留出集均满足既定样本和准入条件。
6. 保留全部失败、数据缺失及不平衡结果，不以部分成功样本证明收益。

默认请求配置为 `canonical-v1`，上下文配置为 `capacity-v1`。其他配置见 [Product Host](PRODUCT_HOST.zh.md)。
