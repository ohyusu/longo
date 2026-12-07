# Longo 对抗性可靠性基准 v1

[English](ADVERSARIAL_RELIABILITY_BENCHMARK.md) | 简体中文

这个基准检验 Longo 在取消、超时、进程崩溃和会话恢复后，能否准确记录一次操作的派发状态、外部效果和允许的下一步动作。场景、判定条件和测试方法见 [场景清单](../../evals/reliability/scenarios-v1.json)。

## 场景

| 场景 | 核心 oracle | 当前状态 |
|---|---|---|
| terminal authority / incomplete ToolCall | 不完整终态、流提前结束或缺少稳定 Tool ID 时零 Tool dispatch、零 final admission | 自动化 |
| Provider possible dispatch | dispatch 后超时/网络失败为 `UNKNOWN`，Agent loop invocation count 保持 1 | 自动化 |
| WRITE effect uncertainty | WRITE 越过执行边界后的意外失败被记录为 exact `UNKNOWN + STOP` | 自动化 |
| parallel WRITE partial failure | WRITE 串行；前序 WRITE 失败阻止后续 WRITE，但允许明确安全的只读诊断 | 自动化 |
| process-tree settlement | 已观察的 live descendant、capture 丢失或 interrupt 为 UNKNOWN；可信 Host 的 root-scoped 成功仍保留 unconfined / cleanupProven=false，不能满足 execution-domain 恢复要求 | 自动化 |
| Session reopen unresolved effect | 重新打开会话时按已保存的执行计划修复未完成的批次并停止。可能已派发的调用标记为未知，确定未开始的调用标记为未开始。后续模型调用需要显式提交新请求。 | 自动化 |
| Session route isolation | Agent definition 可复用，但 mutable Session facts 必须按显式 identity 路由且不能跨 Session 注入 | 自动化 |
| Session pre-dispatch cancellation | append 前已观察到的取消保持 `CANCELLED`，零 dispatch、零 Session 变化 | 自动化 |
| Session input atomic reconciliation | 批量失败保持原状；异步 journal 读取释放 inbox 锁；原快照相等才合并，删除与并发编辑不被覆盖；不可读新状态不能替换旧快照 | 自动化 |
| Task acceptance evidence identity | 只有原 Task Brief revision 的显式 criterion binding 和完整当前验证能证明达成；缺失或过期仍为 UNKNOWN | 自动化 |
| Durable Wait original decision | 原生已提交 Wait outcome 决定采用；晚观察不刷新 dispatch 权限，错误身份或缺失 outcome 被拒绝 | 自动化 |
| Durable Child causal recovery | Child read/wake/collect 保留原 occurrence 与 deadline；恢复不再派发，真实编译图的 Wait reload 采用原结果 | 自动化 |
| immutable Step binding | 模型看到的 schema 与执行 binding 属于同一 Step；变更只能影响下一 Step | 自动化 |
| Provider continuation | 只回传最新、兼容、opaque continuation；不兼容状态不篡改 Session fact | 自动化 |
| crash-visible workspace mutation | crash 后回滚 owned partial commit、识别完整 commit，绝不覆盖外部替换 | 自动化 |
| verification failure → repair | known failure 是新 causal attempt 的输入，不是 Runtime 隐式 retry | 自动化 |
| bounded Session context | 大历史只从一个选定 head 加载一个有界 tail | 自动化 |
| real large-repo JVM repair | 同模型/预算下，独立 verifier 证明 JVM 任务成功和证据完整 | **外部门禁开放** |
| Durable external WRITE response loss | crash/response-loss/lease/reconcile 不产生重复业务 Effect | **外部门禁开放** |

`AUTOMATED` 表示场景已绑定可运行的测试方法。`OPEN_EXTERNAL` 表示该场景仍缺少外部环境的验证结果。真实大型 JVM 仓库修复和外部写入丢失响应后的恢复属于后一类。

## 运行

准备 JDK 21+、Python 3 和 `jq`，并将配对的 CompileFlow 源码构建到选定的 Maven 本地仓库。从项目根目录执行：

```sh
sh scripts/verify-adversarial-reliability.sh
```

脚本校验场景 ID、状态和测试绑定，启用 `managed-product`，按清单运行 Maven 测试。使用离线依赖时，可设置 `MAVEN_ARGS="-o -Dmaven.repo.local=/absolute/paired/m2"`。

每个自动化场景引用的测试方法都必须出现在本次运行新生成的 Surefire 报告中。报告缺失、类名不符、方法未执行、跳过或失败都会使校验失败。真实编码任务的评测方法见 [HarnessBench](HARNESSBENCH.zh.md)。
