# 连续子会话

[English](README.md) | 简体中文

这个独立应用通过共同 Session 契约，将协调者与独立拥有的研究 Agent 连接起来。通过直接 Java 访问及第一方 Client 的 Local HTTP 分别运行相同场景。两个 Agent 均使用真实 DeepSeek adapter 对接确定性的本地 SSE peer；fixture 不测量线上模型质量。

安装配套的公开 Longo artifacts 与 BOM 后运行：

```sh
python3 scripts/verify_child_session.py \
  --output /tmp/longo-child-session-consumption \
  --maven /path/to/mvn \
  --maven-repository /path/to/maven-repository \
  --java /path/to/jdk/bin/java
```

输出必须是仓库外的新目录。验证器构建独立 POM，记录精确 runtime JAR 哈希，运行两个入口，并保留原请求、回执、公开观察、输出材料与清理结果。应用按 release 17 编译；资格仅适用于本次实际使用的 JDK。

每个入口均执行 13 次真实 adapter 请求与两次应用 READ tool 调用：

- 父 Turn 1 启动必要的子 goal，完成前将其精确来源采集到原 tool result 及随后模型请求中。
- 父 Turn 2 沿同一 link 与子 Session 继续。子模型请求包含原第一 goal 历史。读取旧 delivery 无法满足被阻塞的第二 goal。
- 撤销当前父权限及未注册目标均阻止子 CREATE 派发。
- 一个真实子 CREATE 已被接纳，但原响应被阻塞。原父不能发布成功；显式 NOT_ADOPTED settlement 保留其失败并释放下一父 Turn。释放旧 CREATE 响应不会启动子 SUBMIT 或改写原父结果。
- 关闭父 owner 后，借用的子 owner 仍可用。应用分别关闭两者。

Host target binding 显式且不可变。子权限保持独立。示例通过现有子 Session 配置选择并检查 `RunLimits.defaults()`；每个父 Session 的生命周期槽位为 4 个子 Session、16 个 goal。这些限制不是共享家族费用预算。Child API 要求已声明的 Local child-work profile；不支持的 profile 必须在业务派发前拒绝。

PostgreSQL、Managed 恢复、共享家族预算、跨 principal 委派及跨 JVM continuation 不在示例范围内。不需要 CF Durable runtime、Node、testkit 或测试类。JSON 支撑检查不替代 JUnit 组件证据。

本消费者仅执行上述 Local 场景，不证明 Managed 子执行或生产部署资格。
