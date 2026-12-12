# Longo first-party terminal

English | [简体中文](README.zh.md)

The Developer Preview terminal for Longo Code uses OpenTUI React for display and the shared TypeScript App Protocol client for Java communication. Java owns validation, Agent execution and workspace writes. The terminal does not maintain a second Agent runtime.

The interactive terminal supports the local Run entry. Use `longo --web` for a Managed or ephemeral original Session authority with the same deployment configuration. The terminal checks the authority before READY; it does not submit a Run or switch modes on an unsupported authority.

## Start a session and configure a model

Build a local distribution using the commands in [Verify and build a distribution](#verify-and-build-a-distribution). Add the resulting distribution directory to PATH or invoke its root-level `longo` executable directly. This private package is not installed from npm. An assembled product places runtime/bin/longo-app-server beside the standalone terminal, so the installed terminal does not need system Java, Node or Bun. Development launches use exact argv without a shell.

First launch runs the same setup as `longo configure`. The installed DeepSeek pack offers deepseek-flash (DeepSeek V4.1 Flash), deepseek-v4-flash and deepseek-v4-pro; saved preferences and the installed catalog determine the default. Other providers require their installed pack and a supported model. Both terminal and Host reject missing packs.

```bash
longo code                    # first launch configures, authenticates, then opens the product
longo configure               # rerun the interactive provider/model wizard
longo config show             # shows preferences, never a credential
longo auth login deepseek     # macOS Keychain prompt; secret is not present in argv
longo auth status deepseek
longo auth logout deepseek
longo --continue              # newest session in the canonical project
longo --resume                # searchable startup picker
# In the ready multiline composer: Enter submits, Shift+Enter/Ctrl+J inserts a line;
# submit the next task, /new, /resume [query], /branches [query],
# /history, /fork [--at N] [--current-model-profile], /recover [--current-model-profile],
# /artifact N, or /exit
```

Java stores preferences in config.json under the configured directory (directory mode 0700, file mode 0600). An absolute LONGO_CONFIG_DIRECTORY overrides XDG_CONFIG_HOME/longo or ~/.config/longo. Unknown fields, symlinks, unsafe permissions, oversized values and incomplete environment selection are rejected. The key is not a CLI argument or a config field.

macOS uses Keychain with service longo-${provider}. Login/status/logout use exact argv without a shell. For CI or non-macOS development, provide the complete provider/model pair and matching API-key environment variable. Environment selection is atomic and takes precedence over saved preferences. Only the selected credential enters the Java child process. Current native terminal credential storage is macOS Keychain only.

For an OpenAI-compatible gateway, configure its complete URL (including the path) first, or provide LONGO_BASE_URL for the auth command. Each gateway has a separate Keychain entry. Pair OPENAI_COMPATIBLE_API_KEY with the same LONGO_BASE_URL in automation. Older provider-only entries remain; bind a new entry by running `longo auth login openai-compatible` once for the intended gateway. Overriding another provider's default URL requires its matching environment key. Ordinary interactive use does not require a VM or container. An existing OCI engine is optional for unattended isolation and evaluation; the terminal does not provision or manage VMs.

## Work on a task

The same multiline composer handles initial prompts, steering, follow-up and recovery drafts. Enter submits; Shift+Enter or Ctrl+J inserts a newline. Alt/Option+Enter requests follow-up when the Host advertises it. Steering and follow-up acknowledgments indicate acceptance, not consumption by the model loop. If you edit the composer while a submission is being acknowledged, the acknowledgment does not clear the changed text.

Paste retains line structure and the user's leading/trailing whitespace after tmux-control recovery, ANSI/control removal and CRLF/NFC normalization. The limit is 262,144 UTF-16 code units after accounting for the selected text being replaced. Explicit binary and invalid UTF-8 paste are rejected before insertion. Slash commands must occupy a complete single line.

Use `/implement <task>` to request a workspace change. If Java observes none, the delivery card reports that fact next to the answer. A normal follow-up may ask for explanation. Approvals display exact arguments; a truncated call cannot be approved.

Streaming Markdown is provisional. The terminal displays verified final output after validating terminal chunks and keeps a bounded transcript, tool timeline and Runtime status. Multiple tasks in one process use fresh Java Runner, Workspace and Provider resources; committed Session history remains Java-managed.

Before READY, the delivery card combines the Java Coding outcome with one stable workspace/diff page. It checks status, counts, truncation and path order, and displays each returned SHA-256/deletion fact, verification relation/admission, scope and evidence completeness, isolation and retained artifacts. A model answer is not evidence of a successful edit or check. A recorded check displays the command, outcome and observed exit code.

Use `/artifact N` to open a retained stdout/stderr artifact advertised by the card. Each page is verified by digest, size and offset; viewed pages are cached, UTF-8 split across ranges is preserved, control characters are escaped, and binary output uses an offset hex view. This is not arbitrary file access or another command execution.

## Resume, fork and recover

The Host manages persistent Session IDs and selection. Use --continue for the newest project Session, --resume for the startup picker, or /resume in READY. PgDn/PgUp select older/newer pages. Typing filters the current page; /resume phrase searches beyond that page on Hosts with a searchable catalog. Ctrl+F searches title, full/partial ID, provider/model and reasoning effort. Current Hosts search the exact workspace before limiting results; older Hosts return cross-workspace results that the terminal filters. A capped search reports its scope and count.

The /branches picker uses session/lineage. At its 512-entry bound, it preserves current ancestry; search preserves matching ancestry and every visible child has its visible parent. Missing reads create no state. Recent and family rows show the exact ID's head/tail, falling back to full ID on collision. The footer shows full ID, model profile, recency, message count and parent version. No-wrap rows and width bounds keep long titles within the picker.

Java projects a fixed transcript containing USER/ASSISTANT text and restricted tool status, not system/context messages, private continuation or raw tool output. Restored text is labelled COMMITTED, including assistant text accompanying calls; only the current digest-verified output is labelled FINAL RESPONSE.

The Host classifies each committed Session version for continuation. Use `/recover` on an interrupted Session to preserve its history in a new recovery branch. Use `/recover --current-model-profile` when that branch should use the current model settings. Recovery preserves the visible title of the original Session. Review the recovery draft before submitting it; instructions typed while the recovery branch is being prepared are preserved. Reconcile uncertain workspace effects before repeating a write. If you reopen an unused recovery branch with `--session-id` or `/resume`, submit your own instructions or use `/recover` to load the suggested draft in that branch. The first new USER commit consumes the recovery start. A further interruption requires a new recovery branch.

Refreshing with `/history` preserves a prepared `/verify` submission while the same Session version is selected. If another turn advances the journal, review the new history before preparing verification again.

In READY, /fork preserves the source model profile. A historical cut must end at an accepted final assistant response to be a completed continuation; a discarded finalization candidate is not a completed answer. /fork --current-model-profile explicitly uses current provider/model/reasoning/output settings in the new branch. The source remains unchanged; completion displays the actual bound profile. The terminal reads the history of the newly created branch, not a cached copy of the source. If that read fails after creation, retry `/history` in the new branch rather than creating another one.

## Verify and build a distribution

From the repository root, use the pinned Bun version and the JDK required by the selected assembly:

```bash
sh scripts/verify-first-party-terminal.sh
```

The cross-language checks start production LongoAppServerMain with a deterministic test-only CodeProductHost. They verify that steering and follow-up submitted during a real Java model turn are consumed in subsequent turns; a receipt alone is not enough. Separate cases reopen the original Session in a fresh JVM and verify its USER/ASSISTANT history before the next model request, run two sequential tasks in one JVM, and execute a Java patch, exact approval, javac verification and retained artifact read.

Default Local distribution uses Bun 1.3.14, JDK 17 and [paired CompileFlow artifacts](../../../integrations/compileflow/README.md). Managed bundles need JDK 21+. Both select the product Maven profile. When using an isolated Maven repository, set LONGO_SMOKE_MAVEN_REPOSITORY to the same absolute path so the packaged workspace checks resolve their offline dependencies.

```bash
scripts/verify-terminal-product-distribution.sh
# Optional: promote only after every gate passes; the parent must exist and output must not.
scripts/verify-terminal-product-distribution.sh /absolute/new/longo-code
```

The distribution gate runs the selected Java, TypeScript and terminal checks and real cross-language cases, then builds the standalone executable, jlink runtime and checksummed dependency closure. It checks required provider factories, configuration permissions, credential non-persistence, help, initialization and bounded resources. The packaged smoke uses a disposable workspace and loopback test provider, covering history, approvals, verified modifications, branch recovery and no automatic redispatch of uncertain calls. It also checks execution without system Java, Node or Bun. No live provider requests are needed.

The narrower `scripts/verify-terminal-distribution.sh` tests the deterministic protocol fixture. For public delivery, verify the actual platform, interactive input, install/upgrade and applicable signing separately. A local unsigned package does not establish public installer qualification.

Renderer-only skipLibCheck works around the OpenTUI 0.5.1 InternalKeyHandler.emit conflict with the newer Node EventEmitter.emit declaration under TypeScript 7. The shared protocol client retains full declaration checks.
