# Managed Summary 独立应用

[English](README.md) | 简体中文

此独立 Client 使用受支持的 Client 与 Session 入口。Host 是单独的 Java 应用，使用公开的服务作者入口、原 PostgreSQL Session authority、CF 原生 worker 以及最终计量过的模型绑定。两个 POM 均独立于仓库 parent/reactor。

Host 与验证驱动使用同版本内部 codec 精确核查材料和证据。这些实现类型不是受支持的应用 API。

受控 HTTP 模型 peer 验证四次实际请求：原前台执行、同一 Run 中的 Summary、Summary 待处理时的后继 Turn，以及后续采用。它核对精确摘要前缀和完整未摘要后缀。正常停止并重启 Host 使用同一数据库、bundle、key 和原命令身份；第二个 Client JVM 读取原结果，不产生另一模型调用。

Summary 和前台执行共享原 Run 预算。只读 SQL observer 将实际 provider entry 文件与原 attempt、usage 和 logical-result 行关联；仅有 reservation 不计为 provider 调用。本示例不证明线上模型质量、经济性、生产就绪或崩溃窗口。

先构建并安装对应产品版本，再构建独立制品：

```sh
mvn -f pom.xml package dependency:build-classpath -Dmdep.outputFile=dependencies.txt
mvn -f host/pom.xml package dependency:build-classpath -Dmdep.outputFile=dependencies.txt
```

提供明确的纯 JAR classpath，由各应用 JAR 及其已解析依赖组成。Client 依赖闭包不得包含 service 或 CF runtime 制品。运行配置和职责边界见 `host/README.md`。
