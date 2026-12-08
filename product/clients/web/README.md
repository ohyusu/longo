# Longo Code Web

English | [简体中文](README.zh.md)

Local-first React workbench bundled into `longo-web`. To use the installed product, run `longo code --web` in the authorized workspace. To build from source, use JDK 21+, Bun 1.3.14, Node.js 22.12.0+ and the [paired CompileFlow dependencies](../../../integrations/compileflow/README.md); see the [shared renderer and source launcher setup](../desktop/README.md#source-quickstart).

The Product layer owns Session, Timeline, Composer and Review/Evidence. Third-party
libraries are isolated behind `src/foundation`: Base UI, TanStack Virtual,
Lexical, Streamdown and Pierre Diffs. `src/product` must not import those engines
directly; `bun run verify:dependencies` enforces the boundary.

Domain state comes only from `@ohyusu/longo-app-client/projection` through
`useSyncExternalStore`. React state is limited to transient presentation state.

The Java launcher accepts `LONGO_EXECUTION_MODE=local` (default) or
`managed`. Managed mode selects `ManagedSessionProductHost` and connects to the
existing Managed Session service. Source and packaged launchers use the same
`managed-product,desktop-product-providers` Maven graph; a packaged Managed
launch additionally requires its `EXECUTION_MODES` capability entry.

Set `LONGO_MANAGED_CONFIGURATION_FILE` to the existing private
product configuration before a source launch. The service owns database state,
Session admission and execution; the Web Host is its client. The Renderer does
not receive execution mode, database configuration or credentials. Browser
access to a Desktop session uses that Desktop's existing Java Web Host. See the
[Managed installation guide](../../../packaging/managed/README.md) for the
fixed installed `longo serve`, `longo app-server` and `longo web` entries and the
explicit external preparation requirements.

Each Renderer startup calls the SDK's `initializeOrAttach()` against that same
Java Host. The read-only `runtime/attach` response supplies the original negotiated
capabilities, and current Run membership comes from the Host's catalog and
snapshots. Only an explicit `NOT_INITIALIZED` permits fresh initialization.
Renderer recovery therefore remains available when local initialization metadata
was never saved or browser storage is unavailable. The first-party Java Host and
SDK/Web are updated together: this handshake requires `runtime/attach` and stops
on an older Host's `METHOD_NOT_FOUND`.

## Session commands and portable task references

The browser retains original Session commands and Git delivery intents in two separate, scope-bound journals. When multiple tabs use the same origin, Web Locks serialize each journal's read–modify–write operation. Authority requests run after releasing the lock. The Java Host still decides admission and execution; browser storage is not a Session store or proof of success.

A browser without Web Locks cannot save new shared journal entries. It can still read existing records and open a task reference if that requires no storage change. Copying or saving a reference rereads the delivery journal first. A version-1 reference contains the exact Session or Turn target and that Session's retained original delivery requests, not a new command. Import checks the target and rejects conflicting operation IDs or review identities; any required write is serialized under the delivery lock. It does not submit the imported delivery. Keep references private if their commit messages contain business information.

See [session-journal-storage.ts](src/product/session/session-journal-storage.ts), [session-task-reference.ts](src/product/session/session-task-reference.ts) and [session-control-store.ts](src/product/session/session-control-store.ts). These browser records help recover lost responses; use the original Host's receipts for the outcome. A receipt says an input was accepted, not that it remains queued. After acceptance the renderer refreshes the original Session inbox; a failed read preserves existing event-derived facts. Navigation to an uncached Session keeps the old task visible until the target transcript can be applied. A newer navigation supersedes a pending read; an older aggregate cannot replace newer input observations. Recovery reads the requested Session and verifies the returned target's lineage even when the catalog page does not contain it.

## Unit tests

From this directory, run `bun run check` and `bun run test`. The test script uses Vitest and its jsdom configuration, not Bun's built-in test runner. On Node versions with a native Web Storage API, the Vitest workers disable that API so storage tests exercise jsdom's browser Storage and StorageEvent objects.

## Real source-product smoke

With the repository-pinned Bun version, the three smoke commands launch the current
Java source Host by default, not an older packaged release:

```bash
bun run smoke:daily-workflow
bun run smoke:active-recovery
bun run smoke:response-loss-recovery
```

The tests use a disposable workspace and a local test provider without API charges:

- `smoke:daily-workflow` checks the full path from creating a task and approving changes through reviewing the patch, running checks, and delivering it with Git.
- `smoke:active-recovery` restarts the browser UI during streaming, approval, and tool execution, then checks that it reconnects to the original work.
- `smoke:response-loss-recovery` drops the browser connection after Java accepts a task, waits for the first model call to start, and restarts the Java host. It checks that the saved draft is recognized as `ALREADY_COMMITTED` and that the model call is not repeated. `LONGO_HOST_LAUNCHER` may select another direct source Host;
`LONGO_PRODUCT_LAUNCHER` explicitly selects a product executable. For tests of packaged Desktop builds, see [Longo Code Desktop](../desktop/README.md).
