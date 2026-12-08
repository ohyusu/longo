# Desktop packaging boundary

English | [简体中文](README.zh.md)

The Electron shell loads one shared Web renderer through its bundled Java Host:

- `product/clients/web/dist` is copied into the Java Web module's static resources before Java packaging; there is no `desktop/ui`.
- The jlink-backed Java Host is installed under `resources/product/runtime`.

The product resource root also carries `LICENSE`, `NOTICE`, a checksummed
`JAVA-SBOM.cdx.json` for the exact default Java runtime closure, and
`SHA256SUMS`. Packaging rejects missing licenses, unreviewed dependency
licenses, optional provider leakage, and incomplete checksum coverage.

Electron packaging separately emits `desktop-supply-chain/DESKTOP-SBOM.cdx.json`
and verifies its exact Node package identities against the finished `app.asar`.
The same directory carries Electron's license and Chromium's generated
third-party license inventory; these assets are covered by platform signing in
release installers.

Electron owns windowing, native dialogs, notifications, deep links, updates and
the Java process lifecycle only. Session, queue, Tool, Approval, Diff truth and
all Agent semantics remain in the Java host and cross the App Protocol directly.
