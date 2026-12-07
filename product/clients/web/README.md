# Longo Code Web

English | [简体中文](README.zh.md)

Local-first React workbench bundled into `longo-web`.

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

## Real source-product smoke

With the repository-pinned Bun version, the two smoke commands launch the current
Java source Host by default, not an older packaged release:

```bash
bun run smoke:daily-workflow
bun run smoke:active-recovery
bun run smoke:response-loss-recovery
```

The first proves the complete task → approval → patch → live Review → check →
terminal Review → Git delivery loop against a disposable workspace and a local no-cost Provider. The
second crashes and restores the Renderer during streaming, approval and governed
tool execution. The third drops the Browser transport after Java acknowledges a
new task, waits until the first Provider turn starts, kills and restarts the Java
Host with a new WebSocket epoch, then proves that the retained structured draft
reconciles as `ALREADY_COMMITTED` with one Session occurrence and no second
Provider dispatch. `LONGO_HOST_LAUNCHER` may select another direct source Host;
`LONGO_PRODUCT_LAUNCHER` explicitly selects a product executable. Packaged
Desktop evidence remains owned by `product/clients/desktop` and never reuses a
possibly stale release as source-product evidence.
