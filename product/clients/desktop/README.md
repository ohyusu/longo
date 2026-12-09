# Longo Code Desktop

English | [简体中文](README.zh.md)

Longo Code Desktop runs the shared Web interface in Electron. It starts the local Java Host, reads a bounded startup message and connects the renderer to that Host. Electron manages windows, credentials and process lifecycle; Java owns tasks and Agent execution.

## Windows alpha support

Plan mode can read the project and produce a plan on native Windows when no OCI runner is configured. The Host grants read and interaction capabilities, rejects model-requested file edits, and disables command dispatch for these runs.

Coding tasks under the default approval policy require a supported command sandbox. The bundled Java Host checks the command launcher before creating new task state. The local sandbox supports macOS and Linux, and an explicitly configured OCI runner requires a POSIX host filesystem and a valid executable. Launcher availability does not prove that isolation will succeed. See [execution reliability](../../../docs/reference/EXECUTION_RELIABILITY.md).

The packaged smoke checks onboarding, Renderer startup and Java process cleanup,
then verifies the default refusal before any Provider call and that the draft is
retained. Only in its disposable loopback-Provider fixture, it explicitly selects
Full access for a read-only Tool, a workspace patch that remains reviewable after
a Host crash, and cross-project continuation. The Windows recovery action publishes
a recovery branch but refuses its new Run before another Provider call: its default
approval policy still requires an unavailable command sandbox. It does not certify
a Windows command sandbox or approval-gated command execution. macOS and Linux retain the full command/approval recovery
scenarios. For results from a specific build, see the Windows job
in [Desktop platform evidence](https://github.com/ohyusu/longo/actions/workflows/desktop-platform.yml).

## Linux packaged evidence

On Ubuntu runners that restrict unprivileged user namespaces, the Desktop
workflow loads a temporary AppArmor profile for the exact unpacked Electron
executable. Chromium starts with its sandbox enabled. The workflow removes
the profile when the package command exits. This smoke exercises the unpacked
application. Launching an installed DEB or AppImage under a distribution's
default policy requires its own installation test.

## Source quickstart

Use JDK 21+, Bun 1.3.14 and Node.js 22.12.0+ and [build the paired CompileFlow dependencies](../../../integrations/compileflow/README.md). Node runs the pinned Electron installer and command-line tools. The source launcher builds the full product Maven graph for both Local and Managed modes. On macOS or Linux, start from the repository root:

```bash
cd product/clients/web
bun run prepare:client

cd ../desktop
bun run prepare:client
node node_modules/electron/install.js
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

Keep dependency lifecycle scripts disabled. The explicit Node command installs and verifies the pinned Electron runtime for the current platform; its first download needs network access. Web and Desktop use separate lockfiles and installations. Use the pinned Bun version and do not re-resolve dependencies during ordinary builds.

If PATH selects another Bun, invoke the installed 1.3.14 binary directly. An alternative is `npx --yes bun@1.3.14 run smoke:source`. After intentional dependency changes, run `bun run update:lock` in Desktop to resolve the overrides with npm and update the Bun lockfile. Normal installation uses `bun install --frozen-lockfile`.

`bun start` rebuilds the Web renderer and the source launcher rebuilds the Java reactor and refreshes resources before sending its startup message. No separate Maven installation is needed beyond the repository wrapper. A model key is not required to open first-run setup.

## Release boundary

Create a GitHub Release for the matching Maven and Desktop version. To attach signed installers, explicitly dispatch the workflow on the selected tag:

```bash
gh workflow run desktop-platform.yml --ref v0.1.0-alpha.1 -f publish_installers=true
```

The workflow verifies the release tag against the workflow commit before signing and upload. macOS needs signing and notarization credentials; Windows needs signing credentials. Linux builds AppImage and DEB. The workflow attaches installers, blockmaps, update manifests and SHA256SUMS to the existing release. With immutable releases, attach assets while the release is a draft. See [release instructions](../../../docs/RELEASING.md).

Unsigned local builds do not require paid signing credentials. Use `bun run package:local-dir` only for a private, unsigned macOS application. It does not produce an installer and must not be distributed.

The updater follows the installed release channel: prereleases can receive prerelease updates; stable versions do not. **Settings → App updates** displays the installed version offline. A network check requires an explicit user action, and installation requires another confirmation. Running, cancelling, approval-waiting or question-waiting Java tasks block installation. **Help → Check for Updates…** opens the same settings surface and cannot bypass the gate. Downgrades, background downloads and install-on-quit are disabled.

### Selecting a Desktop profile

Packaged apps use `Longo Code`; source development uses `Longo Code Dev`. Directly launching upstream Electron.app may still display Electron in the macOS UI. Pass `--user-data-dir=/absolute/path` to select a different profile. Close the previous application and its Java Host before using another build on the same workspace.

Back up the workspace and profile before switching builds. Finish or recover pending changes using the build that created them. Check project, Session and worktree binding before resuming. A different application identity may require OS authorization or a new key.

The packaged ID is `io.github.ohyusu.longo.code`; Linux installs `io.github.ohyusu.longo.code.desktop` with the matching reverse-DNS window identity and `longo-code` executable. Source development uses a separate .dev identity. Packaging uses the pinned electron-builder 26 configuration.

### Model configuration and credentials

For an OpenAI-compatible gateway, enter its key for the complete HTTPS Base URL, including the path. If an older version stored a provider-only key, enter it once for the intended URL; Desktop leaves the old encrypted file untouched. For an environment override, provide matching OPENAI_COMPATIBLE_API_KEY and LONGO_BASE_URL.

If the active key cannot be decrypted or the OS credential backend is unavailable, startup opens setup with provider, model and endpoint retained. Re-enter the key explicitly. Cancel exits without changing the encrypted value. A successful save permits one restart; a second failure closes with a diagnostic. This is not an automatic Keychain migration.

First-run setup is served from the fixed, secure `longo-onboarding://app/` origin, with only packaged HTML, CSS and two JavaScript assets. There is no general file URL access. Controls remain disabled until local configuration and credential presence are read. On failure, Retry repeats that read; quit and language selection remain available. Late configuration cannot overwrite input. Focus moves to the missing key or Retry only when the user has not taken focus; background launches do not steal OS focus.

The bundled DeepSeek pack offers deepseek-flash (DeepSeek V4.1 Flash), deepseek-v4-flash and deepseek-v4-pro; selection comes from the installed catalog, not arbitrary model IDs. Workbench Settings uses the same controls.

The top-level preload sends a new key to Electron safeStorage, backed by macOS Keychain, Windows DPAPI or Linux libsecret/KWallet. The app rejects Linux basic_text and unknown backends. Only encrypted envelopes are saved below the private userData directory. Keys never enter arguments, logs, product config, App Protocol, renderer storage or Agent history, and existing keys are never returned to the renderer. Displaying settings, checking presence or removing the envelope does not unlock the OS backend. Main uses that backend when saving a new key or assembling the Java environment. Remove a key only after stopping the Host that still holds it.

Ordinary packaged directory and installer builds use release-mode safeStorage. Packaged macOS tests use a mock keychain in a disposable profile, not the login keychain. The owner-private provider-bound mode-0600 envelope is restricted to marked source tests and package:local-dir, since ad-hoc signatures have no stable Keychain identity. It is not shipped in package:dir or installers. Native Node addons are rejected.

### Window security and recovery

The sandboxed renderer uses the same loopback-only Java Product Host as `longo code --web`. IPC accepts only the owned top-level frame at the current 127.0.0.1 random-port origin. A one-shot bootstrap capability in the URL fragment becomes an HttpOnly process session; IPC and App Protocol do not carry it. The Electron partition is non-persistent and follows the Java process lifetime. Chromium permissions default to denied; only a user-initiated sanitized clipboard write from that frame is allowed. Embedded webviews are rejected.

On macOS, closing the final window hides it while retaining the renderer and authenticated connection. Active Java tasks continue. A native notification can restore the exact Session only when all new attention facts belong to one task. Notification text excludes task titles, paths, commands, filenames and prompts. Electron passes one bounded opaque Session ID and the renderer resolves it against current Java facts. Multi-task notifications do not choose a task. Clicking the Dock icon restores the window. Explicit Quit settles the Host before exit. Windows and Linux close and quit normally.

The native Navigate menu uses CommandOrControl+K to open the existing Command Center. Electron sends the typed open-command-center intent; the renderer owns availability, search and dialogs.

A crashed or abnormally exited renderer reloads at most three times in a rolling minute, without restarting Java. The replacement uses App Protocol replay/resync to recover the same task. Deliberate termination, startup or integrity failure, repeated crash and a live but unresponsive renderer require explicit recovery.

Changing the default model or reasoning effort requires a Product restart. The renderer checks the Java projection and permits this only when no task is running or waiting for interaction. Electron saves configuration and starts/stops processes; it does not decide Session or Run state.

### Local and Managed launch

Packaged Desktop directly launches its bundled jlink runtime and Java Host, not Terminal, Bun or a second Agent runtime. Desktop and Browser share Java-owned nonsecret configuration and credential rules.

For source development, LONGO_PRODUCT_LAUNCHER can select a complete longo executable; LONGO_HOST_LAUNCHER selects a direct Java development launcher. Packaged builds ignore both overrides and refuse to start without their own Host:

```bash
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

LONGO_EXECUTION_MODE selects local (default) or managed. For Managed, also set LONGO_MANAGED_CONFIGURATION_FILE to the existing owner-private product configuration. The selected ManagedSessionProductHost connects to the existing service rather than creating a second execution or admission service.

Include Managed support with `LONGO_EXECUTION_MODE=managed bun run package:prepare`. The assembly checks the real JDK 21+ runtime, Managed/Service/Client/PostgreSQL classes and SBOM, and records both modes in EXECUTION_MODES. A local-only bundle rejects Managed. The configured workspace worker uses a separate JDK 17. Configuration paths stay in the Java environment, not renderer configuration or JVM arguments. Prepare the service, Release, catalog and worker configuration using the [Managed installation guide](../../../packaging/managed/README.md); the launcher does not migrate prototype catalogs.

### Verify the desktop application

| Command | Scope |
|---|---|
| bun run verify | Type checks, native-addon checks, tests and shell build |
| bun run smoke:source | First-run setup and source-product coding/recovery suite |
| bun run smoke:onboarding-source | First-run setup only |
| bun run smoke:workflow-source | Coding/recovery suite without rebuilding onboarding distribution |
| bun scripts/smoke-source-app.ts --renderer-crash | One renderer-crash scenario, after building the current renderer and local shell |
| bun run smoke:packaged | Actual packaged lifecycle and bundled Host |

The source gate uses a disposable profile, workspace, Session directory and state file. It builds the current Host once with the packaged runtime/jre, runtime/lib and runtime/bin layout before the workflow and reports build and startup times separately. The optional --source-launcher path builds on startup; do not compare those timings with packaged startup. Source-only management checks allow 60 seconds, packaged checks 20; stdout and stderr are bounded separately. Tests wait for rendered conditions, not fixed IPC delays.

Onboarding tests cover rejected, temporarily unavailable and READY /models responses, explicit offline continuation, failed hydration followed by Retry, and handoff to the Java-backed renderer. No real provider is contacted. Source credential canaries stay in disposable private profiles.

Use --project-task-switch to select the project switching scenario of the workflow script. A single scenario is not the whole suite. LONGO_DESKTOP_SMOKE_KEEP_ROOT=1 retains isolated evidence; LONGO_DESKTOP_SMOKE_TRACE=1 prints fixed progress labels without credentials or raw Host output. Keep the desktop unlocked for visible navigation tests: they check visibility, a frame callback and the exact selection, retaining Chromium's default background throttling.

For visual review, start the shared Vite renderer at http://127.0.0.1:4173 and run `bun start:fixture` or `bun start:fixture approval-long`. This uses the real Electron window and preload with the existing fixture, without a second runtime. The development-only fixture does not modify workspaces or product configuration; packaged apps ignore it.

Packaged smoke verifies cold start, idle/active Host failure, renderer crash during a Run, macOS background retention and reopening an exact task from another project without another model call. Killing Java during streaming must leave RECOVERY_REQUIRED; only an explicit user action may prepare a recovery branch. It also runs the packaged `longo code --web --no-open` entry without a system JDK or Node, verifying the shared renderer, local CSP, one-shot bootstrap and replay rejection. Actual signed OS credential upgrades and installers require their own native-platform evidence; source or unsigned tests do not establish it.

The cold-start clock starts in the Electron main module and stops when the Java-backed product interface has mounted and is visible in the renderer. The coding workbench must also finish its initial attempt to load saved product state before the smoke records readiness or begins a recovery scenario. This signal includes the existing degraded interface after a failed state read; scenarios that require particular restored state must check that state separately.

Each `[desktop-startup]` line gives cumulative milliseconds from that same start for one scenario. The release check requires p95 ≤ 5,000 ms and a maximum ≤ 7,500 ms. The samples include the first launch using saved provider and model settings, labeled `saved-configuration`. With eight launches on Linux and nine on Windows or macOS, the nearest-rank p95 is the slowest launch in that run.
