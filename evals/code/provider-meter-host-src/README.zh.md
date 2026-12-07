# Provider meter 请求接纳

[English](README.md) | 简体中文

此可选评估控制计数实际上游 opener 接纳，不建立货币费用上限或具备资格的五对结果。

## 配置与所有权

使用 `--provider-meter --model deepseek-flash`，同时显式提供 `--provider-max-requests-per-arm` 与 `--provider-max-requests-total`。没有默认请求配额或金额。相同逐 arm 配额独立适用于每个声明任务/arm，共享 owner 强制执行整个评估的总量。保留现有任务集合及执行顺序。严格请求预算 Profile 当前仅接纳规范 `deepseek-flash`；其他模型 Profile 可使用现有 diagnostic meter，保持未验证。

请求在上游派发前，在同一 lock 下预留两个计数器。接纳前检查固定模型、精确 Chat Completions 路径、上游及 text/function-tool Profile。预留永不返还，即使已观察 usage。传输错误、不完整观察和 arm shutdown 保留 UNKNOWN 计数。关闭 arm 在同一 owner 下不可重开。迟到完成不能抹除已保留 UNKNOWN。最终 `provider-budget.json` 记录整个 owner，包括中止的评估。不支持 restart/resume；新 process/output 不是旧预算的 continuation。

meter 不跟随 redirect。预算模式也将上游 3xx 转为固定 502，不转发 Location 或 Refresh，阻止下游 baseline fetch 跟随至 meter 外部。仅诊断 meter 行为不变。

## 仅用于评估的 Product 装配

`provider-meter-host-src/ProviderMeterProductHost.java` 通过受保护 model/capability supplier seam 扩展现有 Product Host。它在第一方 adapter bundling 时编译，经现有 AppServer Host property 选择；不安装为生产 ServiceLoader 实现。

逻辑配置保留原显式 endpoint，或在选择 native default 时保留 endpoint 缺省状态。只有 native transport URI 使用 evaluator 自有 loopback 地址。Capability、定价及 usage dialect 来自原 Product factory。任意 loopback 及 custom endpoint 保留原 unknown capability/pricing 行为。

主调用与原 title supplier 使用此 transport。title model 仍由 ProductModelCatalog 选择（官方 DeepSeek title 使用 Flash/off/64）。既有 Product compaction 路径使用主模型；逻辑调用限制和策略不变。到达 meter 的 physical retry、title 和 compaction 派发消耗同一 task/arm 配额。这些是源码接线事实，不证明离线 fixture 自动触发每种 Product 行为。

bundling 针对已构建 Product runtime 重新编译薄 Host，记录每个 classpath 条目、Java argument file、Host JAR 及 Java executable。controller 在每个 arm 前重新检查这些输入。用于获得公开 dialect/Profile 的原 Product client 从未调用；它与经路由的 native client 均由返回的 handle 拥有并关闭。

classpath 接纳拒绝空组件、重复规范条目、解析条目中出现 platform delimiter、以及最终组件为 `*`。在 build setup 前检查生成的 Host JAR 路径；显式提供的 classpath 也在创建目录前检查。默认依赖 classpath 只能在 Maven 生成后检查，若非法则在编译前拒绝。Argument-file quoting 不转义 Java classpath separator。仍要求最终输入 hash 与逐 arm 身份检查。

meter 仍是诊断 transport（urllib HTTP/1.1，无连接复用）。保留 capabilities 并不会让绝对延迟测量等同于未计量的 native HTTP/2。

## 费用证据与比较

meter schema version 4 区分已观察 usage 和已确认最终 usage。部分响应值保留在诊断 token 总数中，每个已接纳请求仍计入分母。`responsesWithFinalUsage` 只计入已观察 SSE terminal 或完整 JSON body、且响应成功关闭的成功 HTTP 响应。`usageComplete` 要求非空请求集合且每个请求都有最终 usage。Cache、reasoning 及计算费用完整性，以及配对 token/cache/cost 接纳均要求同样证据。当前 comparison loader 拒绝 version 3 及缺失 finality 字段；不升级保留的历史文件。

`calculatedFromUsage` 和 `priceSource` 标识完整 usage 乘以所提供价格；`providerDebitVerified` 和 `feeBoundTrusted` 保持 false。不完整 usage 保持 `cost.reported=false` 与 `cost.value=null`。这不是 Provider 扣费证据，永不返回可信货币剩余额度。

每份当前 meter record 都必须匹配显式冻结 plan 的 currency、price source、schedule 及全部三个有限非负 decimal rate。直接聚合也拒绝混合 rate identity，包括 label 相同而实际单价不同。显式 unpriced plan 只接纳 unpriced record。缺失 plan 或身份不一致在发布金额差异或费用证据前拒绝；不改写历史文件。

原质量门禁继续返回 `UNVERIFIED` 和 `quality.passed=false`。任何调用方 flag、所供价格或近似 token 估计都不能晋级它。请求数量上限不证明 token 或费用上限，也不为获得通过而削减固定五个任务/十个 arm。

主要参考：

- https://api-docs.deepseek.com/api/list-models/ 定义整数 metadata 字段，但示例不是经认证的账户观察。
- https://api-docs.deepseek.com/api/create-chat-completion/ 显式规定 Chat max_tokens 整数范围 1..393216，并以 context window 约束输入加生成 token。该文档参数上限本身不证明当前账户 metadata、实际扣费或可信金额上限。不同的 Responses API 措辞不静默引入此 Chat Profile。
- https://api-docs.deepseek.com/quick_start/pricing/ 提供 token 价格和另收费 server tool。此严格请求 Profile 仅接纳 client function tool。

## 离线验证

在此仓库中，使用 Python 3.10 或更高版本：

```sh
cd evals/code
python3 -m unittest provider_meter_finality_test provider_meter_rate_test \
  provider_meter_host_classpath_test \
  provider_meter_request_budget_test \
  provider_meter_test provider_meter_header_ownership_test \
  deepseek_pair_physical_budget_test deepseek_pair_test
```

测试使用可复现合成输入、内存响应或本地 fake HTTP server。公开门禁不依赖归档的私有 trial report，也不调用 Provider。合同测试验证接纳和计量；不认证历史 score 或当前模型质量。

Java `ProviderMeterHostOracle` 可与薄 Host 一起针对实际 ProductHost runtime classpath 重新编译。无参数时执行 Profile/compaction 构建检查，不发送请求。其可选参数专用于自有 loopback fixture；它执行三次显式 native 调用，不声称自动 title/summary 执行。资格验证也在隔离工作目录中使用真实 AppServer main 与该 Host 执行 initialize/shutdown。离线检查不要求模型账户、PostgreSQL service、OCI container 或 VM。
