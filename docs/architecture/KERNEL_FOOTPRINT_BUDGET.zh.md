# 内核制品体积预算

[English](KERNEL_FOOTPRINT_BUDGET.md) | 简体中文

使用 JDK 17 构建 API、Core 和 Protocol JAR，并生成项目的 CycloneDX SBOM。在仓库根目录执行 `sh scripts/verify-kernel-footprint.sh`。脚本统计整个 JAR 的大小，包括许可证、归属声明、Maven 元数据和 ZIP 条目。

| 输入 | JDK 17 基线 | 固定余量 | 最大字节数 |
| --- | ---: | ---: | ---: |
| `longo-api` | 728,531 | 8,192 | 736,723 |
| `longo-core` | 261,943 | 8,192 | 270,135 |
| `longo-protocol` | 207,767 | 8,192 | 215,959 |
| Core 的五个获准第三方运行时 JAR 合计 | — | — | 4,194,304 |

脚本将三个 Longo JAR 与第三方依赖的大小相加，报告运行时总大小，并检查 SBOM 中这三个制品的版本是否与当前构建版本一致。

测量时请先清理构建目录，再使用 `-Prelease-artifacts` 构建。Core 发布 JAR 保留源文件名、行号和方法参数名，省略局部变量表。需要在调试器中查看局部变量时，请使用默认开发构建。

脚本从 SBOM 读取 Core 的传递依赖，再统计本地 Maven 仓库中的 JAR。只允许以下五个依赖：

- `com.networknt:json-schema-validator`
- `tools.jackson.core:jackson-databind`
- `com.fasterxml.jackson.core:jackson-annotations`
- `org.slf4j:slf4j-api`
- `tools.jackson.core:jackson-core`

上限不随构建结果自动变化。调整上限前需检查源码和实际制品大小。检查逻辑和数值见 [verify-kernel-footprint.sh](../../scripts/verify-kernel-footprint.sh)。
