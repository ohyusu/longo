# 连续子会话

[English](README.md) | 简体中文

这个独立应用通过统一的会话接口，将协调 Agent 与由独立宿主管理的研究 Agent 连接起来。通过 Java 直接调用和 Local HTTP 客户端分别运行相同场景。两个 Agent 都使用真实 DeepSeek 适配器连接本地 SSE 测试服务，不需要模型密钥，也不评估线上模型质量。

在 Longo 仓库根目录运行 `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install` 安装配套制品及 BOM。需要 JDK 17+、Maven 和 Python 3.9+，从仓库根目录执行验证器：

```sh
python3 scripts/verify_child_session.py \
  --output /tmp/longo-child-session-consumption \
  --maven /path/to/mvn \
  --maven-repository /path/to/maven-repository \
  --java /path/to/jdk/bin/java
```

输出必须是仓库外的新目录。验证器构建独立 Maven 工程，记录运行时 JAR 哈希，执行两种入口，保留原请求、回执、公开观察结果、输出及清理记录。应用以 Java 17 为编译目标；验证结论仅适用于本次实际运行的 JDK。

每种入口均验证 13 次实际模型请求和两次应用 READ 工具调用：

- 父会话第一轮启动必要的子目标，在完成前将子目标的原始来源纳入工具结果和后续模型请求。
- 父会话第二轮沿同一关联继续使用子会话。子模型请求包含第一个目标的历史，读取旧结果无法满足仍未完成的第二个目标。
- 撤销当前父权限及未注册目标均阻止子 CREATE 派发。
- 子 CREATE 已受理但响应尚未返回，原父任务不能发布成功。明确以 NOT_ADOPTED 结算后，保留原失败并允许下一父轮次。迟到的 CREATE 响应不会启动子 SUBMIT 或改写原父结果。
- 关闭父会话宿主后，借用的子会话宿主仍可用。应用分别负责关闭二者。

宿主显式绑定子目标，绑定不可变，子会话权限独立。示例通过现有子会话配置选择并检查 `RunLimits.defaults()`；每个父会话生命周期最多有 4 个子会话和 16 个子目标。这不是父子共享费用预算。Child API 需要服务声明 Local child-work 能力；不支持时在业务派发前拒绝。

示例不涉及 PostgreSQL、Managed 恢复、父子共享预算、跨主体委派或跨 JVM 继续执行。不需要 CompileFlow Durable、Node、testkit 或测试类。独立应用的 JSON 验证结果与 JUnit 组件测试分别记录。

本消费者仅执行上述 Local 场景，不证明 Managed 子执行或生产部署资格。
