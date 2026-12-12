# File SessionStore

English | [简体中文](README.zh.md)

The file session store reads and writes `compileflow-agent-session-entry/5` using the shared `SessionEntryCodec`. Each record is strict UTF-8 JSON terminated by one LF. Unknown and older schemas are rejected without rewriting the journal. Migration from older formats is not supported.

`SessionStorageKey.of` keeps the exact `compileflow.session-storage-key/2` mapping: well-formed text uses UTF-8 SHA-256; text with an unpaired surrogate uses a distinct `u16-` domain over its original UTF-16 units. One session acquires only its own stable lock file. Another identity's data or lock file cannot authorize or block its access.

The default store limits each Session to 64 MiB of encoded journal data and 100,000 entries. The byte and entry limits apply to the complete retained journal, not the number of messages selected for a model request. The byte limit can be reduced to as little as 1 KiB. Each page requests at most 100,000 entries from a fixed snapshot. Capacity exhaustion rejects the append atomically.

Cooperating processes serialize append operations using a JVM lock and an operating-system file lock. An append checks the expected version, contiguous sequence, exact message-identity uniqueness, and byte and entry limits before replacing the snapshot.

A successful append returns `SessionCommit`, not the preceding history. Duplicate message IDs reject the entire append even when the contents match; an empty append still compares the expected version.

A commit flushes the temporary file to storage, atomically replaces the target file, and then flushes the parent directory where supported. The default Windows file provider does not promise power-loss durability of the directory entry. If the replacement or directory flush has an uncertain result, read the committed records before deciding whether to retry. Cleanup failures cannot rewrite confirmed commits, and unconfirmed lock retirement blocks reuse of that lock entry.

The contract tests cover storage identities, malformed input, read limits, append conflicts, commit and cleanup failures, concurrent writers in two JVMs, and process termination before and after the atomic move. They do not simulate power loss. This adapter is a file store, not a distributed database. It does not encrypt the journal at rest; protect its directory and backups with deployment-level access controls and encryption when needed. See the [security policy](../../SECURITY.md).
