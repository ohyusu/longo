# File SessionStore

English | [简体中文](README.zh.md)

This adapter reads and writes only `compileflow-agent-session-entry/5` through the shared SessionEntryCodec. Each record is strict UTF-8 JSON terminated by one LF. Unknown and older schemas are rejected without rewriting the journal. There is no migration reader or alternate writer.

SessionStorageKey.of keeps the exact `compileflow.session-storage-key/2` mapping: well-formed text uses UTF-8 SHA-256; text with an unpaired surrogate uses a distinct u16- domain over its original UTF-16 units. One session acquires only its own stable lock file. Another identity's data or lock file cannot authorize or block its access.

Cooperating processes serialize append operations using a JVM lock and an operating-system file lock. An append checks the expected version, contiguous sequence, exact message-identity uniqueness, and byte and entry limits before replacing the snapshot.

Publication forces the temporary file, performs an atomic replacement, then forces the parent directory where supported. The default Windows file provider does not promise power-loss durability of the directory entry. An uncertain replacement or directory force remains an uncertain result; callers must inspect committed facts before retrying. Cleanup failures cannot rewrite confirmed commits, and unconfirmed lock retirement blocks reuse of that lock entry.

The contract tests cover exact identities, malformed input, bounded reads, append conflicts, publication and cleanup faults, two JVM writers, and termination around the actual atomic move. They do not simulate loss of power or claim a distributed database.
