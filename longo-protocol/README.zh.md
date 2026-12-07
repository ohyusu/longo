# Longo Protocol

[English](README.md) | 简体中文

第一方读取器：Core 用于严格 Tool 结果 JSON 语法，Session HTTP 适配器用于类型化命令解码，Java 客户端用于严格的回执、观察和错误读取。模块依赖 JDK、`longo-api` 和 Jackson Core。API 值与唯一规范字节写入器仍位于 API；本模块既不拥有执行，也不拥有命令接纳。

`io.github.ohyusu.longo.protocol.json` 包将有界、已分帧的正文读取为不可变原始 JSON 文档，保留原始字节、数值词素、解码字符串、成员顺序以及字段缺失和 JSON null 的区别。版本相关解释发生在这个语法阶段之后。

`StrictJsonReader.read(bytes, maxBytes)` 和 `read(stream, maxBytes)` 要求显式字节上限，范围为 1 byte 至 16 MiB。stream 为借用资源，读取至 EOF 或最多 `maxBytes + 1` 字节，永不关闭。它必须包含一个对象；读取器不是多文档流分帧器。字节上限不等于堆内存或并发请求预算。

该包是协同演进的第一方实现面，并非稳定的通用 JSON API。其 automatic module name 为 `io.github.ohyusu.longo.protocol`。

它是与 API 及其第一方消费者同发行版本的必需发布制品。BOM 管理该版本，不承诺读取器的独立兼容性或任意混合版本组合。即使读取器类型不属于受支持的应用 API，仍发布 binary、source、Javadoc 和 POM。发行候选必须满足[发布标准](../docs/reference/RELEASE_CRITERIA.zh.md)中的制品、公开 API 和下游消费者门禁。

`SelectedCommandReader.forVersion(exactVersion)` 按显式选定的 `cfa.command-intent/1` 合同解释命令正文。它的 `read(document, context)` 返回不可变类型化输入，以及一次调用已有 API 写入器所得的规范材料。context 提供目标祖先关系、actor 及可选委派；构建 context 不等于认证这些信息。

读取器先验证完整请求，再检查当前载体容量。合法 wire value 若无法由当前载体表达，则产生 `CONTENT_REPRESENTATION_UNAVAILABLE`。读取失败永远不能证明已接纳或未接纳。完整原始请求和生成的规范 intent 各有独立的 1 MiB 上限。读取器不提供默认版本或版本回退，不执行当前 Profile 采纳或 authority 查找，传输集成交给消费者。

`StrictJsonReader.validateValue(text, maxBytes)` 验证任意根类型的单个严格 JSON 值，不改变原始文本或转换数值词素。它与对象读取器共享 Unicode、重复键及深度规则。Core 在应用 Tool 的可选输出 schema 前执行语法检查；schema 求值上限是另一项独立约束。

`ContentMaterials` 对称地验证生产者并读取规范的 message-payload/v1、tool-result-payload/v1、output-artifact/v1 和 prepared-call-view/v1 材料。读取时校验原始字节长度及摘要、完整结构和嵌套 JSON 语法，以及与唯一 API 写入器的精确字节相等性。材料有效不授予执行成功、业务授权或引用资源的访问权。这些 helper 是不稳定的第一方实现面，而非通用内容 API。

Artifact 描述符将被引用 artifact 自身的摘要、字节长度与描述符材料身份分开保留。Prepared-call view 保留完整 Interaction 祖先关系和原 PreparedCall 摘要，并检查声明的退款目标、业务身份与期限。其验证不认证真实 PreparedCall、Interaction 或 Release，也不授予审批权。两种材料的读取均不执行资源 I/O。

`ProfileReaderV1` 读取完整 effective profile 及已公告 offer。effective profile 保留原 limits、execution/retention 分支、format 列表和值摘要。读取验证三个已选择的合同；不验证部署资格、预留容量或代入当前默认值。offer 可以保留未知标识供展示。

`ErrorEnvelopeReader` 将有界 error envelope 作为未经验证的声明读取。它按选定矩阵检查已知 code，并保留未知 code 作为诊断数据。未知的必需枚举值会显式失败。读取成功或失败均不证明命令被拒绝，不授予重试权，也不改变此前已验证的回执。传输客户端必须独立验证来源、状态及请求上下文后，才能分类命令响应。

Profile 能力组合由[能力合同](../docs/reference/CAPABILITY_COMPOSITION.zh.md)规定。
