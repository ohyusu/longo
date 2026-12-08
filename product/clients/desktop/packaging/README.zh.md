# Desktop 打包边界

[English](README.md) | 简体中文

Electron 外壳通过内置 Java Host 加载同一套 Web Renderer：

- Java 打包之前，`product/clients/web/dist` 被复制到 Java Web 模块的静态资源中；不存在 `desktop/ui`。
- 由 jlink 构建的 Java Host 安装在 `resources/product/runtime` 下。

产品资源根目录同时包含 `LICENSE`、`NOTICE`、对应精确默认 Java 运行时依赖闭包且带校验和的 `JAVA-SBOM.cdx.json`，以及 `SHA256SUMS`。打包拒绝缺失许可证、未审查的依赖许可证、可选 Provider 泄漏和不完整的校验和覆盖。

Electron 打包另行生成 `desktop-supply-chain/DESKTOP-SBOM.cdx.json`，并与最终 `app.asar` 核对精确 Node package 身份。同一目录包含 Electron 许可证及 Chromium 生成的第三方许可证清单；发布安装包的平台签名覆盖这些资源。

Electron 只负责窗口、原生对话框、通知、深度链接、更新与 Java 进程生命周期。Session、队列、Tool、Approval、Diff 的权威事实及所有 Agent 语义仍由 Java Host 掌握，直接通过 App Protocol 传递。
