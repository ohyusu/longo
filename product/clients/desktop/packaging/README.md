# Desktop packaging boundary

English | [简体中文](README.zh.md)

The Electron shell loads one shared Web renderer through its bundled Java Host:

- `product/clients/web/dist` is copied into the Java Web module's static resources before Java packaging; there is no `desktop/ui`.
- The jlink-backed Java Host is installed under `resources/product/runtime`.

The product resource root also carries `LICENSE`, `NOTICE`, a checksummed `JAVA-SBOM.cdx.json` for the selected Java runtime closure, `EXECUTION_MODES` and `SHA256SUMS`. Local-only and Managed-capable assemblies declare their execution modes explicitly; the latter must include the required Managed SBOM components. Packaging checks licenses, the selected provider/runtime closure and checksum coverage. See [Desktop verification and launch](../README.md).

Electron packaging separately emits `desktop-supply-chain/DESKTOP-SBOM.cdx.json`
and verifies its exact Node package identities against the finished `app.asar`.
The same directory carries Electron's license and Chromium's generated
third-party license inventory; these assets are covered by platform signing in
release installers.

Electron owns windowing, native dialogs, notifications, deep links, updates and
the Java process lifecycle only. Session, queue, Tool, Approval, Diff truth and
all Agent semantics remain in the Java host and cross the App Protocol directly.
