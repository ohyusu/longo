# Longo Code Desktop

Desktop-first Electron host for the shared `product/clients/web` renderer. It starts the
Java local host and consumes exactly one bounded startup frame; it does not poll
health and does not proxy Agent state through Electron main.

## Windows alpha support

The default approval policy cannot start a task on native Windows. Before making
the first model call, the bundled Java Host opens a command sandbox. The local
sandbox supports macOS and Linux, and the optional OCI runner requires a POSIX
host filesystem.

The packaged smoke checks onboarding, Renderer startup and Java process cleanup
before it submits a task. For results from a specific build, see the Windows job
in [Desktop platform evidence](https://github.com/ohyusu/longo/actions/workflows/desktop-platform.yml).

## Linux packaged evidence

On Ubuntu runners that restrict unprivileged user namespaces, the Desktop
workflow loads a temporary AppArmor profile for the exact unpacked Electron
executable. Chromium starts with its sandbox enabled. The workflow removes
the profile when the package command exits. This smoke exercises the unpacked
application. Launching an installed DEB or AppImage under a distribution's
default policy requires its own installation test.

## Source quickstart

Install JDK 21+, Bun 1.3.14 and Node.js 22.12.0+, and [build the paired CompileFlow dependencies](../../../integrations/compileflow/README.md).
Node.js runs the pinned Electron package's installer and CLI.
The current source launcher uses the full product Maven graph in both Local and
Managed modes. Run from a fresh repository checkout on macOS or Linux:

```bash
cd product/clients/web
bun run prepare:client

cd ../desktop
bun run prepare:client
node node_modules/electron/install.js
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

Keep dependency lifecycle scripts disabled. The explicit `node` command runs only
the locked Electron package's installer, which downloads and verifies the runtime
for the current platform. The initial setup requires access to that download service.

High-cost Desktop entry points fail before building when the active Bun does not
match 1.3.14. If another Bun is first on `PATH`, run the same command through a
locally installed 1.3.14 binary; `npx --yes bun@1.3.14 run smoke:source` is the
explicit fallback for source evidence.

The two client directories intentionally have separate lockfiles and install
boundaries. Do not use an implicit dependency resolution or regenerate either
lockfile with another Bun version. The source launcher rebuilds the current
Java Product Host; no separately installed Maven or Provider credential is
required for the initial local-first surface.

The workflow smoke builds the current Java Host once with the existing
`--host-only` assembly gate before launching Electron. All lifecycle scenarios
then use that fixed runtime, including its jlink JRE and resolved Provider graph;
build time is reported separately from startup time. No installer is built.
After building the current renderer and local-directory shell, isolate Renderer
crash recovery with `bun scripts/smoke-source-app.ts --renderer-crash`. It shares
the full workflow's assertions but is not full acceptance. Add `--source-launcher`
to explicitly test the Maven-on-launch development path instead; those startup
timings include Maven and are not comparable to bundled Host startup timings.
Set `LONGO_DESKTOP_SMOKE_KEEP_ROOT=1` to retain the isolated workspace and
Host assembly for diagnosis.

Run `bun run update:lock` from this directory after dependency changes. It uses npm to resolve overrides by major version and imports the result into the Bun lockfile. Install the committed graph with `bun install --frozen-lockfile`.

## Release boundary

Create the GitHub Release for the matching Maven and Desktop version. To attach
signed installers, select its tag explicitly:

```bash
gh workflow run desktop-platform.yml --ref v0.1.0-alpha.1 -f publish_installers=true
```

The workflow checks the tag against the workflow commit before signing and
uploading. macOS requires signing and notarization credentials, and Windows
requires its signing certificate. Linux builds AppImage and DEB packages.
The workflow adds installers, blockmaps, updater manifests and `SHA256SUMS`
to the existing release. With immutable releases enabled, upload these assets
while the release is a draft, then publish it.

The updater follows the current application's channel: an alpha/RC build may
receive another prerelease, while a stable build never opts into prereleases.
The Desktop-only **Settings → App updates** surface shows the installed version
without contacting the network and checks the release feed only after an explicit
user action. Applying an available update requires a second confirmation and is
disabled while the Java projection reports running, cancelling, approval-waiting
or question-waiting Product work. Release mechanics and Electron do not own or
copy Session, Run or Agent state. The native **Help → Check for Updates…** item
opens or retargets this same surface, including when Settings is already open;
it does not implement a second updater or bypass its admission checks.

Source dogfood uses `Longo Code Dev` as Electron's internal name so its
default profile remains isolated from the packaged `Longo Code`
application. The raw upstream `Electron.app` bundle can still appear as
`Electron` to macOS; only the packaged product is OS-identity evidence.

### Selecting a Desktop profile

A packaged launch uses the `Longo Code` profile. A development launch uses
`Longo Code Dev`. To select another profile, pass
`--user-data-dir=/absolute/path` at startup. Close the previous application
and its Product Host before opening the same workspace with another build.

Back up the workspace and profile before switching builds. Finish or recover
pending file changes with the build that created them. On the first launch,
check the project, session and worktree binding before resuming a task.
The operating system may require authorization or a fresh provider key to
use its credential store with a different application identity.

For an OpenAI-compatible gateway, open **Settings → Model provider** and enter
its key for the complete HTTPS Base URL, including its path. Older Desktop
versions saved a key for the provider without recording its endpoint. Enter
that key once for the intended URL. Desktop keeps the old file untouched.
To use an environment key, set both `OPENAI_COMPATIBLE_API_KEY` and its
matching `LONGO_BASE_URL` when starting Desktop.

If startup identifies an active Provider credential that cannot be decrypted or
an unavailable OS credential backend, it opens the existing setup flow with the
Provider, model and endpoint preserved. The user must explicitly enter the key
again. Cancelling exits without changing the stored encrypted value; a successful
save permits one restart attempt, and a second failure closes with a clear error.
This is a recovery prompt, not automatic migration or copying of Keychain items.
Mocked boundary tests cover the handoff; actual OS storage and signed-app upgrade
behavior still require platform validation.

The packaged application ID is `io.github.ohyusu.longo.code`. Linux installs
`io.github.ohyusu.longo.code.desktop`, with the same reverse-DNS window identity
and `longo-code` executable. Source development uses a separate `.dev` window
identity. This uses the pinned electron-builder 26 configuration.

The renderer is sandboxed and is served by the same loopback-only Java Product
Host used by `longo code --web`. Desktop IPC accepts only the owned
top-level frame on the exact current `127.0.0.1:<random-port>` origin. The
one-time bootstrap capability remains in the URL fragment, becomes an HttpOnly
process session, and is never forwarded through Electron IPC or App Protocol.
That session uses a non-persistent Electron partition matching the Java
process lifetime. Chromium permissions are default-denied; only a user-initiated
sanitized clipboard write from the exact current top-level Renderer is allowed,
and embedded webviews are rejected before attachment. Packaged directory and
installer builds always use the release-mode `safeStorage` path. Packaged smoke
tests use Chromium's macOS mock keychain only inside their disposable profile,
so repeated ad-hoc builds never prompt for or modify the developer's login
keychain. The owner-private local credential envelope is confined to explicitly
marked source or `package:local-dir` dogfood execution and never enters
`package:dir` or an installer. `package:local-dir` is the supported unsigned
macOS `.app` path: it writes one provider-bound mode-`0600` credential envelope
under that app's user-data directory because an ad-hoc signature has no stable
Keychain identity. It produces no installer and must not be distributed.
Native Node addons are rejected by the verification gate. Capabilities already
owned by Java must stay in Java.

On macOS, closing the last product window hides it without destroying the
Renderer or its authenticated connection. An in-flight Java-owned task can
therefore continue and surface a native attention notification; activating the
notification restores the same window and, when every new attention fact belongs
to one task, returns to that exact Java-projected Session. The native copy never
contains a task title, workspace path, command, file name or prompt. Electron
only round-trips one bounded opaque Session ID; the shared Renderer re-resolves
it against the current Java projection before using the existing task/project
navigation path. Aggregate multi-task notifications remain navigation-neutral.
Activating the Dock icon restores the same window. Explicit Quit still settles the Java Host
before exiting. Windows and Linux retain their native close-and-quit behavior
until the product has a first-class, discoverable background host surface.

The native Navigate menu exposes the existing global Command Center with the
standard `CommandOrControl+K` accelerator. Electron sends only the typed
`open-command-center` intent; the shared Renderer command registry remains the
single owner of availability, search, task/file results and dialog state.

A crashed, out-of-memory, or abnormally exited Chromium Renderer is reloaded
automatically at most three times per rolling minute. The Java Host is not
restarted: it remains authoritative and the replacement Renderer rehydrates the
same task through App Protocol replay/resync. Deliberate termination, launch or
integrity failures, repeated crashes, and an unresponsive-but-live Renderer keep
an explicit native recovery choice instead of entering a reload loop.

Packaged builds launch the bundled jlink Java runtime and Java Product Host
entrypoints directly. They do not contain or invoke the standalone terminal,
Bun, or a second Agent runtime. Desktop and Browser Host therefore resolve the
same Java-owned non-secret configuration and system credential boundary.
Missing configuration opens a sandboxed first-run window;
that window is served from the fixed, standard-and-secure
`longo-onboarding://app/` origin. Electron Main admits only the packaged
HTML, CSS and two JavaScript assets, so the hardened product does not need to
restore broad `file://` privileges or expose an arbitrary filesystem protocol.
Until the local configuration and secure credential-presence check settles, the
form reports a loading state and keeps every configuration control disabled;
late hydration therefore cannot overwrite a provider choice or key the user has
already started entering. A failed local read keeps those controls locked and
offers an explicit Retry through the same single-flight hydration path; quit and
language switching remain available. When no keyboard or pointer input has
claimed the page, successful hydration gives focus to the missing API-key field
and a failed hydration gives focus to Retry. A background launch retains that
focus intent until the window becomes active instead of stealing OS focus.
The packaged lifecycle gate boots this exact first-run surface instead of only
checking that its files exist in `app.asar`. The same controls are available
from Workbench Settings. The bundled DeepSeek
pack exposes current `deepseek-flash` (DeepSeek V4.1 Flash), retained `deepseek-v4-flash`, and `deepseek-v4-pro` as explicit model choices
rather than accepting an arbitrary renderer-supplied model ID. A new credential moves
through a top-level-frame-fenced preload call into Electron `safeStorage`: macOS
Keychain, Windows DPAPI, or Linux libsecret/KWallet. Only the encrypted envelope
is written below Electron's private `userData` directory. Linux `basic_text` and
unknown backends fail closed. The key is never placed in argv, logs, product
config, App Protocol, renderer persistence or Agent Session state, and existing
values are never read back into the renderer. Merely showing configuration or
checking/removing the encrypted envelope does not initialize or unlock the OS
credential backend. Electron Main touches it only when the user saves a new key
or while constructing the Java Host environment. Removing a credential terminates the
Java Host that still holds the old process environment before setup is shown
again.

Changing the default model or reasoning effort is an explicit Product restart,
not a workspace switch. The shared Renderer admits that restart only when no
Java-owned task is running or waiting for interaction; active work is never
silently interrupted to apply a future-task default. Electron persists the
configuration and credential but does not inspect Session or Run state. The
Renderer makes the Product-level admission decision from the Java projection,
then invokes the existing thin-shell restart bridge.

For source-only local testing, set `LONGO_PRODUCT_LAUNCHER` to a complete
`longo` product executable. `LONGO_HOST_LAUNCHER` remains a direct
Java Host development fallback; then run `bun start`. Packaged builds ignore
both development overrides and fail closed if their bundled Java Product Host
is absent. The repository-owned
source launcher rebuilds the current reactor before starting Java, keeping this
path deterministic without assembling a release bundle. The current Renderer cannot
silently run against stale App Protocol bytecode in the local Maven repository:

```bash
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

`LONGO_EXECUTION_MODE` selects `local` (the default) or `managed`.
For a Managed source launch, set it before the command above and set
`LONGO_MANAGED_CONFIGURATION_FILE` to the existing owner-private
product configuration. The source launcher selects `ManagedSessionProductHost`;
that Host connects to the existing Managed Session service. It does not create
a second database admission or execution authority.

To include Managed selection in a Desktop distribution, build with
`LONGO_EXECUTION_MODE=managed bun run package:prepare`. Assembly
checks the actual JDK 21+ runtime, Managed/Service/Client/PostgreSQL classes and
SBOM entries, then records `local` plus `managed` in `EXECUTION_MODES`. A local-only
bundle rejects Managed selection. The configured workspace worker uses its
separate JDK 17. Configuration paths stay in the Java process environment and
are never placed in Renderer configuration or JVM arguments.

Prepare the original service, Release, catalog and worker configuration through
the existing Managed deployment flow before launch. Browser access reuses the
Desktop Java Web Host. The [Managed installation guide](../../../packaging/managed/README.md)
documents the fixed package entries and explicit preparation/qualification
boundary. No migration of an unpublished prototype catalog is performed.

Source-only product management checks allow up to 60 seconds because this
launcher first rebuilds the authoritative upstream Java reactor; packaged
checks retain the 20-second product bound. Both stdout and stderr remain
independently bounded. Source lifecycle acceptance waits for the rendered
onboarding condition instead of assuming a fixed IPC-to-DOM delay.

`bun start` rebuilds the shared Web renderer before Electron starts. The source
Java launcher rebuilds the upstream reactor and refreshes Maven resources before
emitting its startup frame, so neither stale dependency bytecode nor stale
Renderer assets can enter the Desktop process.

Run `bun run smoke:source` for a disposable, non-packaged Desktop lifecycle
gate. It starts the current Electron Main, the current shared Renderer and the
current Java source Host with an isolated Electron profile, workspace, Session
directory and Product state file. Before the daily coding loop it also assembles
the real product launcher with the same complete `runtime/jre`, `runtime/lib`,
and `runtime/bin` layout used by Desktop packaging, then drives first-run Onboarding through rejected,
temporarily unavailable, and READY `/models` responses. This proves that
deterministic failures retain retry state, transient failures expose an explicit
offline continuation, and READY hands off to the Java Host-backed shared Renderer. It never contacts a real
Provider. Source-only credential canaries live in an owner-private disposable
profile; release packages retain the encrypted operating-system credential
boundary. Packaged lifecycle evidence remains a separate later gate and cannot
substitute a stale release for current-source product evidence. Run
`bun run smoke:onboarding-source` when only this first-run boundary changed. Its
deterministic hydration barrier proves the controls are locked before the local
read settles, forces the first read to fail, exercises the visible Retry, and
proves controls are enabled only after the second read succeeds. It does not
depend on an arbitrary IPC delay.

Use `bun run smoke:workflow-source` for the coding/recovery suite without rebuilding
the onboarding distribution, or append `--project-task-switch` to isolate that
scenario. Both entries type-check scripts and rebuild Renderer/Main before launch;
the isolated scenario is not full acceptance. `LONGO_DESKTOP_SMOKE_TRACE=1`
streams fixed progress labels without forwarding Host credentials or raw output.
The daily workflow opens a foreground window; keep the desktop unlocked during
visual acceptance. Navigation sampling checks page visibility before starting its
clock. All launches retain Chromium's default background throttling.
Navigation timing requires a frame callback and a following
task with the exact selection. A deadline cannot substitute for a paint sample.

For product-state visual review, start the shared Vite Renderer on
`http://127.0.0.1:4173`, then run `bun start:fixture` or
`bun start:fixture approval-long`. This opens the existing Web fixture inside
the real Electron window and preload bridge without launching a second Agent
runtime. The seam is read-only for workspace and product-configuration
mutations. It is available only to an unpackaged app, accepts only an exact
`127.0.0.1` HTTP origin and a bounded fixture name, and is ignored completely by
packaged products.

The packaged smoke uses the bundled launcher and jlink runtime for cold start,
idle and active Java Host failure, Renderer failure during an active Run, and
macOS close-to-background retention. It also creates a settled task in one
project, switches to a second project, opens that exact task from the inactive
Java-owned project catalog, and proves that the same Session is restored without
redispatching the Provider turn. Killing Java during a Provider stream must
restore the persisted task as `RECOVERY_REQUIRED`; the product must not
redispatch that uncertain Provider call, and only a user action may prepare the
safe-resume branch. The same gate also launches the packaged `longo code
--web --no-open` entry directly with no system JDK or Node, then verifies the
shared Renderer, local CSP, one-shot bootstrap session and replay rejection.
