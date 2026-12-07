# Local Runtime 性能与资源基线

[English](PERFORMANCE_BASELINE.md) | 简体中文

> 本文说明 Local Runtime 的 synthetic regression gate 与报告 schema v1。
> 通过结果仅适用于实际执行的源码、工具链与环境，不等于真实 Provider、数据库或业务端到端 SLO。

## 测试范围

`soak` Maven profile 使用生产代码 `AgentLoopRunner` 运行进程内的文本和工具调用测试。测试核对每次运行的结果、抽样事件流和线程释放，并测量吞吐、P99 延迟、GC 后堆内存增量。在线 Provider、磁盘和数据库的时延需要在各自的部署环境测量。

## 负载与测量方法

- **text**：一次立即完成的 Provider turn；
- **tool**：Provider 提议一个 PURE Tool、Runtime 完成 schema/policy/tool/transcript 边界、第二次
  Provider turn 完成；
- 默认并发 32；周门禁并发 64；
- 每种 workload 先 warm up，再分批运行；每个 Run 都验证 termination 与最终文本；
- 每 1,000 个 Run 对完整 replay stream 做 identity/schema/sequence/terminal 验证；
- latency 从 `runner.start` 前计到 result future 完成，包含 admission、loop、事件生成和结果装配；
- runner 关闭后最多等 5 秒验证 owned worker 为 0；显式 GC 后记录 heap 差值；
- 报告写入 `testing/longo-soak-tests/target/longo-soak-report.json`。

## 默认阈值

| 指标 | Text | Tool |
|---|---:|---:|
| 最低吞吐 | 1,000 runs/s | 500 runs/s |
| 最大 P99 | 100 ms | 250 ms |
| 失败 | 0 | 0 |

共同资源门禁：

- 默认 120 秒 wall-clock ceiling；周门禁为 600 秒；
- GC 后 retained heap delta 不超过 256 MiB；
- `AgentRunner.close()` 后 owned `longo-*` worker 为 0；
- 所有采样 event stream 完整且连续。

## 运行与报告

从仓库根目录运行较大 workload：

```bash
./mvnw -B -ntp -Psoak -pl :longo-soak-tests -am verify \
  -Dlongo.soak.textRuns=100000 \
  -Dlongo.soak.toolRuns=20000 \
  -Dlongo.soak.concurrency=64 \
  -Dlongo.soak.maxSeconds=600
```

比较两次运行时，使用相同负载、采样间隔和工具链，并随 JSON 保存提交号、JVM 参数和机器规格。

## 可配置项

| Maven property | 默认值 | 含义 |
|---|---:|---|
| `longo.soak.textRuns` | 5,000 | text Run 数 |
| `longo.soak.toolRuns` | 1,000 | tool Run 数 |
| `longo.soak.concurrency` | 32 | 同批 in-flight Run，范围 1..1,024 |
| `longo.soak.eventSampleEvery` | 1,000 | 完整 replay 校验间隔 |
| `longo.soak.maxSeconds` | 120 | 整体 wall-clock ceiling |
| `longo.soak.maxRetainedBytes` | 268,435,456 | GC 后堆差值上限 |
| `longo.soak.minTextThroughput` | 1,000 | text 最低 runs/s |
| `longo.soak.minToolThroughput` | 500 | tool 最低 runs/s |
| `longo.soak.maxTextP99Millis` | 100 | text P99 上限 |
| `longo.soak.maxToolP99Millis` | 250 | tool P99 上限 |

`.github/workflows/soak.yml` 每周和手工运行 100,000/20,000 workload，并保存 30 天原始
JSON 报告。

## 稳定版的性能验收

支持 1.0 性能声明还需要下列独立证据；本地 synthetic gate 不覆盖这些范围：

1. JDK 17/21/25 和目标 Linux 规格的连续候选趋势；
2. 24 小时稳态与一次 7 天 soak，包含 cancellation、deadline、过载和失败注入；
3. PostgreSQL Session、Durable Worker/Outbox、文件审计和 OTel Collector 的容量、磁盘增长、恢复与
   cardinality 联合证据；
4. OpenAI/Anthropic live Provider 的限流、断流、长响应和 usage 缺失分布；
5. 由设计伙伴业务流量定义的端到端 SLI/SLO，而不是套用 synthetic Runtime 数值。
