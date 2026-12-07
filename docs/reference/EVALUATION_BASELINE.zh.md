# Coding + Cost + Causal + Chaos Evaluation Baseline

[English](EVALUATION_BASELINE.md) | 简体中文

> 状态：确定性离线门禁已实现；真实模型、远端 Provider、外部事务与多平台 Sandbox 仍按各自 EXTERNAL gate 晋级。

## 1. 一个入口，四条独立 Lane

准备 JDK 21 和配套的 CompileFlow Maven 制品，在仓库根目录执行完整评估。

```bash
python3 evals/evaluation_baseline.py
```

该命令读取冻结的 `evals/baseline-v1.json`，顺序执行现有权威 oracle，而不是复制第二套判断逻辑：

| Lane | 当前确定性检查 | 不替代的外部证据 |
|---|---|---|
| Coding | HarnessBench paired smoke、路径边界、终态与 usage 完整性 | 冻结真实 JVM repo 的 development + private held-out 模型结果 |
| Cost | Provider boundary meter、cache split、reasoning 与十进制 cost | Provider 实际账单、同币种同费率、冷/热缓存反平衡实验 |
| Causal | exact ToolCall、UNKNOWN、Session、Step binding、continuation oracle | 远端调用丢失响应后的外部效果 |
| Chaos | Provider possible-dispatch、进程树、crash-visible mutation 等故障路径 | PostgreSQL/外部 WRITE/多平台 OCI crash matrix 与长期 soak |

`target/evaluation-baseline-report.json` 记录：

- Git revision 与 dirty 状态；
- baseline manifest、Coding corpus、Reliability manifest 的 SHA-256；
- 每个检查的 exact argv 摘要、timeout、exit、耗时、stdout/stderr 摘要；
- 四条 Lane 的独立通过状态和总裁决。

CI 保存该报告作为候选证据。任一冻结 artifact、场景数量或 Lane 覆盖发生未声明漂移，检查会在执行测试前失败。

`provider-occurrence-evidence` 要求当前这次 Maven 运行生成的 Surefire 报告覆盖清单指定的 14 个测试方法。缺少报告、报告过期、测试跳过或漏跑方法都会使该检查失败。通过时，`surefireReports` 记录类名、方法和原始 XML 的 SHA-256。

完整报告的 `failedChecks` 列出需要复跑的检查 ID。可靠性清单的 `openExternalScenarios` 列出仍需外部实证的场景。修改后可以指定单项复验，例如

```bash
python3 evals/evaluation_baseline.py --check provider-occurrence-evidence
```

单项检查失败时进程返回非零。结果默认写入 `target/evaluation-baseline-check-report.json`，并将 `overallPassed` 和各 Lane 的判定保留为 `null`。只检查清单可使用 `--validate-only`，默认写入 `target/evaluation-baseline-validate-only-report.json`。完整验收继续使用不带模式参数的入口。

## 2. Promotion 规则

离线 baseline 通过只证明当前确定性机制没有回归，不能宣称模型质量或生产可靠性已经晋级。任何 Prompt、Context、
工具披露、retry 或 Subagent 优化仍需满足：

1. 单一变量、同任务/模型/Provider/预算/执行环境；
2. 执行顺序反平衡，冷缓存和热缓存分开；
3. Coding 质量不退化且 UNKNOWN 不增加；
4. token/cache/cost 的对应字段完整上报；
5. development 与 private held-out 均达到既定样本门槛；
6. 失败、缺数或不平衡结果保留为拒绝证据，不能包装为收益。

默认请求配置为 `canonical-v1`，上下文配置为 `capacity-v1`。可选配置见 [Product Host](PRODUCT_HOST.zh.md)。
