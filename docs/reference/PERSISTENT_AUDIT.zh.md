# 持久审计运行契约

`FileStepAttestor` 是 Longo 的第一个具体持久审计后端。它验证的
不是“日志能写出来”，而是 Harness 在每个 Provider dispatch 前，已经对唯一的
`HarnessStepSnapshot` 完成一条可恢复校验的审计提交。Governance 不再维护平行的
Run/Turn snapshot，也不创建第二种 Runner。

## 使用方式

```java
Path auditFile = Path.of("/var/lib/my-agent/governance.cfaudit");
try (FileStepAttestor attestor = new FileStepAttestor(auditFile, manifest)) {
    AgentHarness harness = AgentHarness.builder()
            .stepAdmissionGate(new StepAttestationAdmissionGate(
                    attestor,
                    grantedCapabilities,
                    Clock.systemUTC(),
                    ContributionIdentity.of("production-attestation", "2026-08")))
            .build();
    try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, options)) {
        AgentResult result = runner.run(agent, request);
    }
}
```

宿主必须预先创建父目录并负责目录权限、磁盘配额、备份与静态加密。审计文件在
attestor 生命周期内由一个 writer 独占；第二个进程或 attestor 打开同一路径会失败，
不会形成两个互相覆盖的 hash chain。

## 提交与失败语义

- 每个精确 Step 的 attestation 在模型调用前同步 append；只有写入完成并执行
  `FileChannel.force(true)` 后，attestation future 才成功。
- 同步持久化就是 backpressure policy；实现中没有后台队列、丢弃策略或无界缓存。
- 文件有显式容量上限，默认 1 GiB，可配置上限不超过 1 TiB。已知容量不足会在
  写入该 record 的任何字节前拒绝。
- append 中出现 I/O failure 后 writer 进入 poisoned 状态，后续写入全部 fail
  closed。运行结果不能绕过这条失败继续 dispatch Provider。
- writer 保存打开文件的 filesystem identity，并在每次 append 前及 fsync 后重新检查；
  POSIX 路径被 rename/替换、删除或变成非普通文件时立即 fail closed，避免继续向运维已经
  看不到的旧 inode 写入。文件系统不提供 `fileKey` 时仍检查路径存在性与文件类型，但宿主
  不能据此省略目录权限和变更控制。
- writer 同时保存最后一次成功提交的精确字节长度；同 inode 被外部 truncate 或追加、校验
  期间大小变化、append 后大小不等于预期都会 poison writer。文件锁不是权限边界，拥有文件
  写权限的进程仍能破坏内容，因此部署必须限制目录与文件 owner/ACL。
- 打开已有文件时会从 header 到尾部验证版本、连续 sequence、字段、canonical base64url、
  完整 UTF-16 code unit、时间戳、SHA-256 和完整 hash chain。损坏、篡改或半条尾记录
  都会拒绝启动，不会截断修复。

底层 `write` 可能只写一部分，`force` 也可能在延迟写回时才报告 ENOSPC/EIO。因此失败
future 只证明“不能继续 dispatch”，不能证明该 record 在文件中一定是零字节或完整提交。
释放空间后重开只接受完整可校验链；半条尾记录继续 fail closed。运维应保留故障文件用于
取证并按轮转步骤建立新链，不能让应用自动 truncate 或把 I/O exception 当作成功。

Oracle 的 [`FileChannel.force`](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/nio/channels/FileChannel.html#force(boolean))
只对 local storage 给出保证；网络文件系统行为未定义。Linux
[`write(2)`](https://www.man7.org/linux/man-pages/man2/write.2.html) 允许 partial write，且
[`fsync(2)`](https://www.man7.org/linux/man-pages/man2/fsync.2.html) 仍可能报告 ENOSPC/EIO。
`force(true)` 因此是 JVM 能表达的同步提交边界，但不能替代设备掉电语义、文件系统配置、
父目录持久性、备份或跨机器复制。

## 数据边界与默认脱敏

文件只保存：sequence、实体类型、Run/Turn ID、attestation kind、Agent contract digest、
唯一 Harness step digest、
创建时间、有界 canonical metadata、前序 digest 和本记录 digest。

原始 prompt、message text、Tool arguments、Tool results 与 structured output 不写入
审计文件；它们只参与 snapshot digest。Run/Turn ID 是可逆 base64url 编码的运维标识，
不是匿名化或加密。业务如果把个人数据放进 ID，仍会被持久化，因此 ID 必须使用不含
业务秘密的随机/代理标识。

审计文件本身不加密，也不替代密钥管理、数据分级、保留期和删除策略。自定义
`StepAttestor` 的 metadata 也不自动获得此实现的内容最小化保证。

## 格式、轮转与恢复

首行是 `longo-audit<TAB>3`。后续每行是一条 canonical、LF 结尾、
tab-separated 的 v3 record。文本字段逐个保存原始 Java UTF-16 code unit：每个 code unit
按 big-endian 顺序写入两个字节，再编码为无 padding 的 canonical base64url。重开时
拒绝奇数字节长度、不合法字符、padding 或非 canonical 编码；不做 charset replacement
或 Unicode normalization。因此中文、emoji、分隔符和公开身份类型允许的孤立 surrogate
都能保留精确身份，不会因编码替换而合并。

仅接受 v3 header；v1、v2 和未知版本均 fail closed，不提供旧格式兼容或自动迁移。
已有文件不会被覆盖或改写；需要启用新格式时，应先按下述步骤归档旧链，再使用新路径。

当前版本刻意不实现在线 rotation，也没有为单后端提前增加通用 Sink/Manager SPI。
安全轮转步骤是：

1. 停止接收新 Run，先关闭 runner，再关闭 attestor；
2. 复制并校验关闭后的完整文件，将其交给受控归档；
3. 使用一个不存在的新路径启动新 runner；
4. 在外部资产清单中记录旧文件末尾 digest 与新文件的关联。

禁止在 writer 运行时 rename、truncate、覆盖或删除文件。v3 文件内部的 hash chain
能发现内容篡改和截断记录，但没有跨文件签名，因此归档系统应保存候选发布 provenance、
末尾 digest 或额外签名。

磁盘故障门禁必须显式运行，默认构建不会写满任何文件系统：

```bash
LONGO_AUDIT_FILESYSTEM=1 \
  sh scripts/run-persistent-audit-conformance.sh
```

macOS 脚本只创建并挂载一个临时 16 MiB HFS+ image；Linux/CI 必须通过
`LONGO_AUDIT_VOLUME` 提供独立且不超过 128 MiB 的受限 mount。探针拒绝在
更大的 volume 上执行，结束时不会删除宿主目录。每周/手工 workflow 使用独立 16 MiB
tmpfs，并保存 JSON 与归档样本，不使用 `--privileged` container。

## 明确不提供

- 它不是外部 Effect journal，不证明 WRITE exactly-once；
- 它不能恢复未完成的 Provider stream、审批或 Tool 执行；
- 它不是多节点共识日志，也不支持并发 writer；
- 它不替代生产 Session store 或 OpenTelemetry 观察 adapter。

这些边界避免把可审计性、对话状态、分布式恢复和业务副作用错误合并为一套状态。

## 自动化验证范围

- Step 追加、同一步幂等提交、重开校验与继续追加；
- 原始请求和 Tool 参数默认不落盘；
- 损坏/部分尾记录启动失败；
- 容量耗尽零 record 字节写入；
- writer 生命周期独占锁；
- 运行中路径替换会在写入前拒绝、poison writer，内存 snapshot 不提交；
- 同 inode truncate/外部追加会因已提交字节长度不一致而在下一条写入前拒绝；
- 关闭后的旧 inode 作为归档副本可重新全链校验；
- close 后拒绝且不先修改内存 snapshot；
- Harness admission gate 在每个模型 dispatch 前提交一条精确 Step 记录。
- 受限文件系统验证：`Runtime.halt` 后 forced record 可全链重开；关闭文件后跨文件系统
  复制的 SHA-256 与完整链保持一致；真实 ENOSPC 应使当前 snapshot 零提交、writer 持续
  poisoned，释放空间后半条尾记录仍被拒绝；连续 `force(true)` 写入后须验证关闭和全链重开。
- Linux workflow 包含 tmpfs ENOSPC、跨文件系统恢复和长序列写入 gate；结果必须来自实际
  runner 的本次候选运行。代码与 workflow 存在不代表它们已在所有目标环境通过。

仍需在 RC 阶段补充真实硬件/云盘掉电语义、immutable object storage 归档/回取、小时级与
24h/7d 写入 soak。进程 `halt`、HFS+/tmpfs ENOSPC 和跨本机文件系统复制不能替代这些生产证据。
