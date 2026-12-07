# 文件 SessionStore

[English](README.md) | 简体中文

此适配器仅通过共享 SessionEntryCodec 读写 `compileflow-agent-session-entry/5`。每条记录采用严格 UTF-8 JSON 并以一个 LF 结尾。未知或旧 schema 直接拒绝，不改写 journal；不存在迁移 reader 或替代 writer。

SessionStorageKey.of 保留精确的 `compileflow.session-storage-key/2` 映射：合法文本使用 UTF-8 SHA-256；存在未配对 surrogate 的文本采用独立的 u16- 域，对原始 UTF-16 code unit 编码。一个 session 只取得自己稳定的锁文件。其他身份的数据或锁文件不能授权或阻塞其访问。

协作进程通过 JVM 锁与操作系统文件锁串行化 append。替换 snapshot 前，append 检查 expected version、sequence 连续性、精确 message identity 唯一性以及字节与记录条数上限。

发布先 force 临时文件，再执行原子替换，然后在支持的平台上 force 父目录。Windows 默认文件 provider 不承诺目录项的断电持久性。无法确认替换或目录 force 结果时，结果仍为不确定；调用者必须先核查已提交事实再重试。清理失败不能改写已确认提交；未确认的锁退役阻止该锁条目的复用。

契约测试覆盖精确身份、非法输入、有界读取、append 冲突、发布及清理故障、两个 JVM writer 以及真实原子 move 前后的进程终止。测试不模拟断电，也不声称实现分布式数据库。
