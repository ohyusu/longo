# Kernel artifact footprint budget

English | [简体中文](KERNEL_FOOTPRINT_BUDGET.zh.md)

Build the API, Core and Protocol JARs with JDK 17 and generate the project's CycloneDX SBOM. From the repository root, run `sh scripts/verify-kernel-footprint.sh`. The gate measures each complete JAR, including licenses, notices, Maven metadata and ZIP entries.

| Input | JDK 17 baseline | Fixed allowance | Maximum bytes |
| --- | ---: | ---: | ---: |
| `longo-api` | 728,531 | 8,192 | 736,723 |
| `longo-core` | 261,943 | 8,192 | 270,135 |
| `longo-protocol` | 207,767 | 8,192 | 215,959 |
| Core's five approved third-party runtime JARs combined | — | — | 4,194,304 |

The gate reports the total runtime size as the sum of the three first-party JARs and their third-party dependencies. It checks that the SBOM identifies the same three first-party artifacts at the candidate version.

Use a clean `-Prelease-artifacts` build for measurements. The Core release JAR keeps source file names, line numbers and method parameter names. It omits local variable tables. Use the default development build to inspect local variables in a debugger.

The gate reads Core's transitive dependencies from the SBOM and counts the JARs in the Maven local repository. It requires the following five coordinates.

- `com.networknt:json-schema-validator`
- `tools.jackson.core:jackson-databind`
- `com.fasterxml.jackson.core:jackson-annotations`
- `org.slf4j:slf4j-api`
- `tools.jackson.core:jackson-core`

The limits are fixed independently of the candidate. Changes to the budgets require review of the source and resulting artifacts. The release gate and its numeric constants are in [verify-kernel-footprint.sh](../../scripts/verify-kernel-footprint.sh).
