# 模型请求计数与费用评估

[English](README.md) | 简体中文

Provider meter 是可选评测代理。它在真正向上游发起请求前计数，适合限制试验的请求总数及记录实际用量。它不能保证货币费用上限，也不能仅凭请求计数证明五组配对实验满足质量准入条件。

## 配置与所有权

使用 `--provider-meter --model deepseek-flash`，并显式指定 `--provider-max-requests-per-arm`（每个任务的单组配额）和 `--provider-max-requests-total`（整个评测的总配额）。没有默认请求配额或金额。每个任务的每个实验组独立使用相同的单组配额，所有组共用一个总计数器。任务集合及执行顺序保持不变。严格请求预算目前只接受规范模型 ID `deepseek-flash`；其他模型仍可使用诊断代理，但预算可比性未经验证。

向上游发送前，在同一个锁内预留两个计数器，并核对固定模型、Chat Completions 路径、上游端点，以及文本与客户端函数工具的请求形态。即使已取得用量也不返还预留。传输错误、观察不完整或实验组关闭时保留 UNKNOWN 计数；关闭的实验组不能在原计数器下重开，迟到结果也不能抹去已记录的 UNKNOWN。`provider-budget.json` 保存本次完整评测的计数，包括中止的部分。不支持跨进程恢复预算；新进程或新输出目录不是原试验的继续。

代理不跟随重定向。预算模式还将上游 3xx 转换为固定的 502，不转发 Location 或 Refresh，避免最小基线绕过代理另发请求。仅诊断模式维持原有行为。

## 仅用于评估的 Product 装配

[ProviderMeterProductHost.java](ProviderMeterProductHost.java) 使用 Product Host 的受保护模型/能力供应接口，在构建自带评测适配器时编译，通过 AppServer 宿主属性选中，不作为生产 ServiceLoader 实现安装。

原模型配置继续保留显式端点，或者原生默认端点的缺省状态。只将实际传输地址改为评测器拥有的回环地址。模型能力、定价和用量格式仍由原 Product factory 决定；原本使用自定义端点或回环地址时，不因此取得官方模型能力及定价。

主模型和原会话标题生成器使用计数代理。标题模型仍由 ProductModelCatalog 选择（官方 DeepSeek 标题采用 Flash、推理关闭、64 token 上限）；原压缩路径使用主模型，逻辑调用限制与策略不变。经过代理的实际重试、标题及压缩请求都消耗本任务本实验组的配额。这是实际接线方式，不表示每个离线测试都会触发这些行为。

构建时针对当前 Product 运行时编译该 Host，记录每个 classpath 条目、Java 参数文件、Host JAR 及 Java 可执行文件。每组运行前重新核对这些输入。用于读取原模型配置及用量格式的 Product 客户端不发请求；它和实际通过代理调用的客户端均由返回的 handle 管理并关闭。

Classpath 拒绝空条目、重复规范路径、解析路径中包含平台分隔符，以及末尾路径部分为 `*` 的条目。生成的 Host JAR 路径在构建准备前检查，显式 classpath 在创建目录前检查。Maven 生成的依赖列表在得到后检查，非法时不进入编译。Java 参数文件的引号不能转义 classpath 分隔符。仍须记录最终输入摘要并在每组运行前核对标识。

该代理使用 urllib HTTP/1.1，无连接复用。测得的是经过代理的耗时，不能与不经过代理的原生 HTTP/2 绝对延迟直接比较。

## 费用证据与比较

计量文件使用 schema version 4，区分已观察到的用量与最终确认用量。部分响应的 token 计入诊断统计，所有已接纳请求均计入分母。`responsesWithFinalUsage` 只统计成功 HTTP 响应中已收到 SSE 终止事件或完整 JSON 正文、且成功关闭响应的请求。`usageComplete` 要求至少一个请求，且每个请求都有最终用量。缓存、推理及计算费用的完整性，以及 token/缓存/费用的配对准入都依赖这些事实。当前比较器拒绝 version 3 或缺少终态字段的记录，不自动升级旧文件。

`calculatedFromUsage` 与 `priceSource` 表示使用完整用量乘以提供的价格，并记录价格来源。`providerDebitVerified` 和 `feeBoundTrusted` 始终为 false；用量不完整时 `cost.reported=false`、`cost.value=null`。估算金额不是服务端扣费记录，也不能据此计算可信的剩余金额。

每份计量记录必须与执行前冻结的计划一致，包括币种、价格来源、计价时段及三个有限非负十进制费率。即使价格标签相同，实际费率不同也不能直接聚合。明确不计价的计划只接受不计价的记录。计划缺失或标识不一致时，不发布金额差异或费用结论，也不改写历史文件。

原质量门禁仍返回 `UNVERIFIED` 和 `quality.passed=false`。调用方标志、提供的价格或近似 token 估计都不能改变这一点。请求次数上限不能证明 token 或费用上限；不能为了通过门禁减少固定的五个任务、十个实验组。

此请求预算设计所依据的协议及定价文档：

- https://api-docs.deepseek.com/api/list-models/ 定义整数模型元数据字段；示例不能当作当前账户的实际观察。
- https://api-docs.deepseek.com/api/create-chat-completion/ 在当前采用的 Chat 契约中描述 max_tokens 为 1..393216 的整数，并限制输入与生成 token 之和不超过上下文窗口。协议参数上限不能证明当前账户配置、实际扣费或可信金额上限；不将另一 Responses API 的规则套用到 Chat。
- https://api-docs.deepseek.com/quick_start/pricing/ 描述 token 价格和额外计费的服务端工具。本严格请求形态只接受客户端函数工具。

## 离线验证

在仓库根目录使用 Python 3.10 或以上版本执行：

```sh
cd evals/code
python3 -m unittest provider_meter_finality_test provider_meter_rate_test \
  provider_meter_host_classpath_test \
  provider_meter_request_budget_test \
  provider_meter_test provider_meter_header_ownership_test \
  deepseek_pair_physical_budget_test deepseek_pair_test
```

测试使用固定输入、内存响应或本地 HTTP 测试服务，不依赖旧的私有试验报告，也不调用真实模型服务。通过仅表示请求接纳及计量契约符合预期，不代表实际模型得分。

[ProviderMeterHostOracle.java](ProviderMeterHostOracle.java) 可与评测 Host 一起针对实际 ProductHost classpath 重新编译。无参数时检查模型配置及压缩装配，不发送请求。可选参数仅用于自有回环测试服务，执行三次显式原生调用，不声称自动执行了标题生成或摘要。另一项验证在隔离工作目录通过正式 AppServer main 和该 Host 完成 initialize/shutdown。离线检查不需要模型账户、PostgreSQL、OCI 或虚拟机。
