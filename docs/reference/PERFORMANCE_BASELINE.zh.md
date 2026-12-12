# Local Runtime 性能与资源基线

[English](PERFORMANCE_BASELINE.md) | 简体中文

> 本文说明本地运行时的模拟负载回归测试及其 v1 报告格式。
> 通过结果仅适用于实际执行的源码、工具链与环境，不等于真实 Provider、数据库或业务端到端 SLO。

## 测试范围

`soak` Maven profile 使用生产代码 `AgentLoopRunner` 运行进程内的文本和工具调用测试。测试核对每次运行的结果、抽样事件流和线程释放，并测量吞吐、P99 延迟、GC 后堆内存增量。在线 Provider、磁盘和数据库的时延需要在各自的部署环境测量。

## 负载与测量方法

- **text**：一次立即完成的模型调用；
- **tool**：模型提出一个 `READ_ONLY` 工具调用，运行时完成参数校验、执行策略、工具执行和会话记录提交，再进行第二次模型调用；
- 默认并发 32；扩展验证并发 64；
- 每种负载先预热，再分批运行；逐个验证 Run 的终止状态和最终文本；
- 每 1,000 个 Run 抽样检查完整回放事件流的标识、格式、顺序及终态；
- 延迟从调用 `runner.start` 前计至结果 Future 完成，包括受理、执行循环、事件生成和结果组装；
- 关闭运行器后最多等待 5 秒，确认它拥有的工作线程全部退出；主动 GC 后记录堆内存增量；
- 报告写入 `testing/longo-soak-tests/target/longo-soak-report.json`。

## 默认阈值

| 指标 | Text | Tool |
|---|---:|---:|
| 最低吞吐 | 1,000 runs/s | 500 runs/s |
| 最大 P99 | 100 ms | 250 ms |
| 失败 | 0 | 0 |

共同资源门禁：

- 默认 120 秒实际运行时间上限；扩展验证为 600 秒；
- GC 后保留的堆内存增量 不超过 256 MiB；
- `AgentRunner.close()` 后 所属 `longo-*` 工作线程 为 0；
- 所有采样事件流完整且连续。

## 运行与报告

从仓库根目录运行较大负载：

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
| `longo.soak.concurrency` | 32 | 每批同时执行的 Run 数，范围 1..1,024 |
| `longo.soak.eventSampleEvery` | 1,000 | 完整事件回放校验间隔 |
| `longo.soak.maxSeconds` | 120 | 整体实际运行时间上限 |
| `longo.soak.maxRetainedBytes` | 268,435,456 | GC 后堆差值上限 |
| `longo.soak.minTextThroughput` | 1,000 | text 最低 runs/s |
| `longo.soak.minToolThroughput` | 500 | tool 最低 runs/s |
| `longo.soak.maxTextP99Millis` | 100 | text P99 上限 |
| `longo.soak.maxToolP99Millis` | 250 | tool P99 上限 |

`.github/workflows/soak.yml` 按需手工运行 100,000 次文本、20,000 次工具负载，并保存 7 天原始
JSON 报告。

## 稳定版的性能验收

支持 1.0 性能声明还需要下列独立证据；本地模拟负载测试 不覆盖这些范围：

1. JDK 17/21/25 和目标 Linux 规格的连续候选趋势；
2. 24 小时稳态与一次 7 天长时间运行测试，包含取消、超时、过载和故障注入；
3. PostgreSQL Session、Durable Worker/Outbox、文件审计和 OTel Collector 的容量、磁盘增长、恢复与
   指标标签基数的联合证据；
4. OpenAI/Anthropic 在线模型服务的限流、断流、长响应和用量缺失分布；
5. 由设计伙伴业务流量定义的端到端 SLI/SLO，而不是套用 本地模拟测试数值。
