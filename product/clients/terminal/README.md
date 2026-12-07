# Longo first-party terminal

English | [简体中文](README.zh.md)

This is the Developer Preview terminal client for Longo Code. It uses OpenTUI React only as a renderer and consumes the versioned App Protocol through `@ohyusu/longo-app-client`; Java alone owns Agent/runtime validation and writes.

The interactive terminal currently supports the local Run entry. For a Managed or ephemeral original Session authority, use `longo --web` with the same deployment configuration. The terminal checks the runtime authority before entering READY and rejects an unsupported combination without submitting a Run or changing execution mode.

Current product capabilities:

- bounded session/run/event projection with no second Agent state machine;
- streaming Markdown clearly labelled as non-final;
- integrity-checked authoritative final output only after the client validates terminal chunks;
- continuous same-process task entry after every verified outcome, while each task receives fresh
  Java Runner/Workspace/Provider resources; the rendered transcript is bounded and persisted
  Session history remains Java-managed and replayable;
- Tool/event timeline and Runtime terminal outcome;
- a Runtime delivery-evidence card that is populated before READY from the Java Coding outcome and
  one snapshot-stable `workspace/diff` page. It cross-checks status/count/truncation/path ordering,
  renders every returned SHA-256/deletion fact, and exposes verification relation/admission,
  scope/evidence completeness, execution isolation and retained artifacts. A model final never
  substitutes for these product facts;
- `/artifact N` opens only a stdout/stderr artifact advertised by that delivery card. It fetches
  one digest/size/offset-checked App Protocol page at a time, caches already viewed pages, preserves
  UTF-8 split across ranges, escapes terminal controls and uses an exact offset hex view for binary
  output; it never reads an arbitrary path or reruns a command;
- exact-call approval modal that cannot approve truncated arguments;
- capability-gated Enter steering and Alt/Option+Enter follow-up, with accepted intent visibly
  distinguished from authoritative Runtime consumption;
- one bounded multiline composer for initial task, steering, follow-up and recovery drafts. Enter
  submits, Shift+Enter/Ctrl+J inserts a newline, and bracketed text paste preserves line structure
  after tmux-control recovery, ANSI/control removal, CRLF/NFC normalization and selection-aware
  enforcement of the 262,144-character App Protocol ceiling. Explicitly binary and invalid
  UTF-8 paste are rejected before insertion; user leading/trailing whitespace is preserved through
  the controller and TypeScript wire boundary; only an entire single line can execute a slash command;
- in the ready terminal composer, `/implement <task>` asks for a workspace change for that turn.
  If the host observes no file change, the delivery card shows that alongside the model's answer.
  Recorded verification attempts show their command, outcome and observed exit code. A following
  ordinary prompt can ask for an explanation. Existing approval rules apply to both;
- default persistent session identities, explicit-ID cross-process resume, `--continue`, startup
  `--resume`, and a searchable `/resume` project-session picker; session facts and selection come
  from the Java host rather than a terminal-owned breadcrumb;
- in projects with multiple pages of sessions, PgDn loads the next older page and PgUp returns
  to a newer page. Typing filters the current page by words. On Hosts with a searchable task
  catalog, `/resume <phrase>` also finds matches beyond that page. Use Ctrl+F after editing
  the filter to search for a title, exact or partial ID, provider, model or reasoning effort.
  The Host searches the exact current workspace before applying its result limit. Older Hosts
  search across workspaces and the picker filters their results locally. If either search is
  capped, the picker reports the count and scope and invites a narrower search;
- a `/branches [query]` family picker backed by the separate Java `session/lineage` capability;
  every visible child has a visible parent, the current ancestry is retained when a 512-entry
  result is bounded, search preserves matched ancestry, and a missing read creates no state;
- recent/family picker rows always show a head-and-tail form of the exact protocol Session ID;
  compact collisions fall back to full ID text. The selected footer includes the exact ID,
  profile, recency, message count and parent version, with display bounded by terminal width.
  No-wrap rows prevent long titles from overwriting picker chrome. Case/whitespace-normalized
  AND-word search spans title, full ID, Provider/model, reasoning mode, completion and parent identity
  while selection still passes the original Host-validated object;
- automatic display-safe restoration after startup/session selection: Java projects one immutable
  snapshot with USER/ASSISTANT text and restricted Tool status metadata. Terminal labels restored
  text `COMMITTED`, including assistant text accompanying Tool calls, while current digest-verified
  output remains a distinct `FINAL RESPONSE`. System/context messages, private continuation and
  raw Tool output never enter the renderer;
- `COMPLETED/INCOMPLETE` committed-tail facts remain separate from Coding task success. An incomplete
  Session cannot accept an ordinary prompt at either Terminal or Java Host; `/recover` or
  `/recover --current-model-profile` calls dedicated `session/recover`, atomically preserves it in a
  Host-issued latest-tip recovery branch and places a fixed workspace-reconciliation draft in the
  editor without submitting it. The user must confirm the draft, unrecorded effects remain unknown,
  and a missing result is never treated as permission to repeat a write. The confirmed start carries
  `RECOVERY`; its first new USER commit consumes that branch, so another interruption requires another
  `/recover` instead of blind retry;
- READY-state `/fork` preserves the source's immutable model profile, while explicit
  `/fork --current-model-profile` atomically creates a new branch using the Host's current
  provider/model/reasoning/output settings; the source stays unchanged and the completion message
  shows the actual bound profile;
- exact-argv process supervision, stderr draining, graceful shutdown and forced orphan prevention;
- first-run provider/model setup before the renderer is loaded, with an owner-only, strict,
  atomically replaced configuration file that never contains credentials;
- macOS Keychain login/status/logout using exact no-shell argv; environment credentials remain the
  explicit automation override and only the selected credential enters the Runtime child;
- headless renderer tests plus standalone Bun executable generation.

Development runs inject the Java command as an exact argv vector. An assembled
product places `runtime/bin/longo-app-server` beside the standalone terminal,
so the installed terminal does not discover a user JDK, Node or Bun. Installed
Providers come from that product's manifest and factory set; Terminal and Host
reject a missing pack. Source presence does not establish that an older bundle
contains the same Provider or API.

This package remains private and has no npm installation entry. Build and verify
a source distribution using the commands below. A local bundle, unsigned build or
offline smoke does not establish signed/notarized public release qualification.

Ordinary interactive use does not require a VM or container. An external OCI engine is an optional
Product Host command boundary for unattended isolation/evaluation; the terminal does not install,
create or manage a VM.

After assembling the product, the first interactive `longo code` launch opens the
same setup flow as `longo configure`. The current DeepSeek pack offers
`deepseek-flash` (DeepSeek V4.1 Flash), retained `deepseek-v4-flash`, and `deepseek-v4-pro`.
The installed catalog and saved configuration determine the effective default;
use `longo config show` to inspect it. Other Providers require their actual pack
and a model accepted by that pack. The Java configuration owner stores preferences in
`<configuration-directory>/config.json`, with directory mode 0700 and file mode 0600. Unknown fields,
symlinks, unsafe permissions, partial environment selection and oversized values fail closed. The
API key is entered by the operating-system prompt and is not accepted as a CLI argument or config field.

An explicit absolute `LONGO_CONFIG_DIRECTORY` takes precedence. Otherwise use
`$XDG_CONFIG_HOME/longo`, or `~/.config/longo` when XDG is unset.
macOS Keychain services use `longo-${provider}`. The terminal uses the Java configuration
owner rather than a separate preference store.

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

CI and secret-manager integrations may instead provide the provider/model pair and matching API-key
environment variable. Environment selection is atomic and takes precedence over preferences; a
half-specified provider/model pair is rejected. Current native credential-store support is macOS
Keychain only, so non-macOS development packages must use the corresponding API-key environment
variable until their signed platform packages add an OS-native store.

For `openai-compatible`, configure the gateway first or supply `LONGO_BASE_URL` when
using `longo auth` commands for this provider. Each gateway URL, including
its path, has its own Keychain entry. Pair `OPENAI_COMPATIBLE_API_KEY` with the same
`LONGO_BASE_URL` in automated launches. An older provider-only entry stays in Keychain;
run `longo auth login openai-compatible` once for the intended gateway to bind a credential to it.
For other providers, an explicit `LONGO_BASE_URL` override requires its matching API key
in the environment. The default Keychain entry is reserved for the standard provider configuration.

From the repository root, run the source client and process-boundary gate with
the pinned Bun version and the JDK required by the selected Java assembly:

```bash
sh scripts/verify-first-party-terminal.sh
```

The real cross-language gate starts the
production `LongoAppServerMain`, which discovers a deterministic test-only
`CodeProductHost` service. While the first Java model turn is active it sends steering and follow-up,
then proves both were consumed through subsequent Runtime turns and the verified terminal output.
It does not bypass the production launcher with a fixture main or infer consumption from an ACK.
A second gate starts and closes two separate Java App Server processes. The second process begins
with an unrelated ID, discovers the newest project session through `session/list`, selects it, and
only succeeds when `session/transcript` displays the first process's exact committed USER/ASSISTANT
pair before the new task; the model must then receive that pair before the new USER message.
A third gate keeps one real Java process alive for two repeated tasks and only passes when the
second fresh task receives the first task's committed Session history while the terminal has
returned to `READY` without losing the verified transcript.
A fourth gate executes a real Java patch, exact approval and `javac` verification, then opens one
Runtime-advertised command artifact through the same controller and App Protocol viewer path.

The default Local Terminal distribution uses Bun 1.3.14, JDK 17 and paired CompileFlow Maven artifacts.
The Managed bundle uses JDK 21 or later. Both builds select the product Maven profile.
If Maven uses an isolated repository, set `LONGO_SMOKE_MAVEN_REPOSITORY` to the same absolute directory
so the packaged smoke's offline workspace commands can resolve the build dependencies.

From the repository root, the production distribution gate is:

```bash
scripts/verify-terminal-product-distribution.sh
# Optional: promote only after every gate passes; the parent must exist and output must not.
scripts/verify-terminal-product-distribution.sh /absolute/new/longo-code
```

The promotion gate runs the selected Java reactor, TypeScript and Terminal
checks, and the real JVM cross-language cases before building a fresh standalone
terminal, jlink runtime and checksummed dependency closure. It verifies the current
manifest's required factories, configuration permissions, credential non-persistence,
standalone help, packaged initialization and bounded resource trials. Exact modules,
cases and thresholds belong to that executable gate, not a historical count in
this guide.

The packaged smoke uses a disposable workspace and loopback Provider fixture to
exercise original Session discovery, committed history, approvals, tools, verified
changes, explicit branch recovery and no automatic replay after an uncertain
Provider dispatch. It also checks that installed execution succeeds without a
system Java, Node or Bun. The fixture sends no live Provider requests.

Release engineering still needs the declared platform, signing/notarization,
interactive input and installation/upgrade matrix for the actual candidate.
The deterministic test-service distribution remains available through
`scripts/verify-terminal-distribution.sh` for its narrower protocol-fixture scope.

`skipLibCheck` is renderer-scoped because OpenTUI 0.5.1's published `InternalKeyHandler.emit` declaration conflicts with the newer Node `EventEmitter.emit` declaration under TypeScript 7. The protocol client package retains full declaration checking.
