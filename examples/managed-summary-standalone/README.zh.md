# Managed Summary：独立 HTTP 摘要示例

[English](README.md) | 简体中文

独立客户端通过受支持的 Client 与 Session 接口发起摘要准备并读取结果。宿主是单独的 Java 应用，使用公开的服务装配接口、原 PostgreSQL 会话服务、CompileFlow 原生 worker 及最终带计量的模型绑定。两个 Maven 工程均不依赖仓库父 POM。

Host 与验证驱动使用同版本内部 codec 精确核查材料和证据。这些实现类型不是受支持的应用 API。

受控 HTTP 模型 peer 验证四次实际请求：原前台执行、同一 Run 中的 Summary、Summary 待处理时的后继 Turn，以及后续采用。它核对精确摘要前缀和完整未摘要后缀。正常停止并重启 Host 使用同一数据库、bundle、key 和原命令身份；第二个 Client JVM 读取原结果，不产生另一模型调用。

Summary 和前台执行共享原 Run 预算。只读 SQL observer 将实际 provider entry 文件与原 attempt、usage 和 logical-result 行关联；仅有 reservation 不计为 provider 调用。本示例不证明线上模型质量、经济性、生产就绪或崩溃窗口。

准备 JDK 21+、Maven 和 Python 3.9+，按[宿主配置指南](host/README.zh.md)将配套产品和 CompileFlow 制品安装到同一 Maven 仓库。在本示例目录构建独立客户端和宿主：

```sh
mvn -f pom.xml package dependency:build-classpath -Dmdep.outputFile=dependencies.txt
mvn -f host/pom.xml package dependency:build-classpath -Dmdep.outputFile=dependencies.txt
```

为客户端和宿主分别提供确切的 JAR classpath，由应用 JAR 及其已解析依赖组成。客户端不能包含服务或 CompileFlow 运行时制品。classpath 构造、专用数据库及运行脚本见[宿主配置指南](host/README.zh.md)。
