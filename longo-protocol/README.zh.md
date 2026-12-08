# Longo Protocol

[English](README.md) | 简体中文

Protocol 模块读取并校验运行时、HTTP 服务和 Java 客户端共用的数据，只依赖 JDK、longo-api 及 Jackson Core。API 定义数据类型和规范字节写入器，Protocol 负责读取；它不管理连接、不执行工具，也不受理命令。

Core 用它检查工具结果 JSON 语法，HTTP 服务用它解码命令，客户端用它读取回执、观察结果及错误。

| 接口 | 用途 |
|---|---|
| StrictJsonReader | 有上限的 JSON 语法检查，保留原始表示 |
| SelectedCommandReader | 版本化命令意图及规范字节 |
| ContentMaterials | 精确公开材料字节及类型化内容 |
| ProfileReaderV1 | 生效配置及可选能力 |
| ErrorEnvelopeReader | 未经认证的错误声明 |
| AgentObservationCodec / AgentRunLimitsCodec | 运行观察及执行限制 |
| ManagementCodec | 版本化管理数据及回执 |

io.github.ohyusu.longo.protocol.json 中的读取器保留原字节、数值字面量、解码字符串、成员顺序，以及属性缺失与 JSON null 的区别。版本相关解释在语法检查后进行。

`StrictJsonReader.read(bytes, maxBytes)` 和 `read(stream, maxBytes)` 要求显式上限，范围为 1 字节至 16 MiB；容器最大嵌套深度为 64。借用的输入流读取至 EOF 或最多 maxBytes + 1 字节，不负责关闭。一次读取一个对象，不用于多文档流分帧。字节上限不等于总堆内存或并发上限。

`StrictJsonReader.validateValue(text, maxBytes)` 支持任意 JSON 根类型，检查严格 UTF-8 字节长度及语法，不规范化文本、不转换数值，遵循相同的 Unicode、重复键和深度规则。Core 在执行可选工具输出 schema 校验前调用它；schema 求值另有上限。

`SelectedCommandReader.forVersion(exactVersion)` 显式选择 cfa.command-intent/1。read(document, context) 返回不可变类型化命令和 API 写入器产生的规范材料。context 提供目标归属、操作者及可选委派；构造它不等于认证。先验证完整协议请求，再判断当前 Java 类型能否表达其中内容。合法但超出当前类型表达能力的值返回 CONTENT_REPRESENTATION_UNAVAILABLE。原请求与规范意图分别受 1 MiB 上限约束。不回退协议版本、不自动接纳默认配置，也不查询权限服务。解码失败不能说明命令是否已受理。

ContentMaterials 核对原字节、预期长度及摘要、完整结构、嵌套 JSON，以及与规范写入器输出逐字节一致。当前支持：

- 消息载荷、工具结果载荷及制品描述符。
- 通过 readPreparedCallView 读取 PG_REFUND_EXACT 退款、Workspace 修改/命令及通用业务操作的公开审批视图。
- 通过 readEffectEvidence 读取公开 Effect 证据。

制品描述符将被引用制品的摘要和长度与描述符本身的标识分开。审批视图校验原 Interaction、准备调用、实现、目标、输入及对应期限等关联；Effect 证据检查声明的业务结果和证据关联。解码成功或摘要匹配，不能认证实际目标回执、授予审批权或证明操作成功。读取器不获取引用资源，也不执行外部 I/O。详见 [ContentMaterials](src/main/java/io/github/ohyusu/longo/protocol/decode/ContentMaterials.java) 与[业务恢复](../integrations/compileflow/longo-durable/BUSINESS_RECOVERY.zh.md)。

ProfileReaderV1 保留生效配置中的原限制、执行和保留方式、材料格式及摘要，校验对应契约，不验证部署资格或预留容量。可选能力声明可以保留未知标识供展示。见[能力组合](../docs/reference/CAPABILITY_COMPOSITION.zh.md)。

ErrorEnvelopeReader 根据所选矩阵检查已知错误码，保留未知错误码用于诊断，拒绝未知的必需枚举值。它读取的是未经认证的声明。传输客户端还需核对来源、状态及请求上下文，才能判断本次命令是明确拒绝还是无法确认。

Protocol 是 SDK 发布清单中的必需制品，自动模块名称为 io.github.ohyusu.longo.protocol，属于项目内部协调演进的实现接口，不是稳定通用 JSON 或内容 API。BOM 将它与 API 及项目内消费者固定为同一版本，不承诺任意混合版本兼容。二进制、源码、Javadoc 和 POM 均属于 SDK 发布清单，须满足[发布标准](../docs/reference/RELEASE_CRITERIA.zh.md)，包括独立消费者检查。
