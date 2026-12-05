# 文件 Session 存储的外部消费者

默认 `pom.xml` 仅声明一个直接 Maven 依赖：`io.github.ohyusu.longo:longo-session-file:${candidateVersion}`。没有 parent/BOM、本地 source module、显式 codec/API/Harness 依赖或手工 classpath 补丁。API/Harness/codec/Core/Jackson 必须由候选发布 POM 的真实传递闭包获得。编译插件版本取冻结仓库已有配置；不把构建插件算作业务依赖。

业务源码仅引用 FileSessionStore 与现有公开 Session/API 类型，不访问 SessionStorageKey、内部 codec、包内 seam 或反射。固定预期独立写在源码：两条entry的完整值、精确MessageId（含malformed原值）、sequence、时间与metadata、commit receipt、head和分页cursor；此外检查合法问号与malformed SessionId在两个独立journal中保真共存。stale CAS必须拒绝，empty append不得增加事实。

FileSessionStore **没有 close() / AutoCloseable 公共接口**。因此采用两个独立进程：`write`完成操作后退出，`verify`在另一个JVM创建新实例；verify分页和最终检查再各新建实例。不能为了“关闭”调用不存在的API或反射内部资源。这证明真实制品/文件读写与fresh reopen，非断电、故障恢复全域或Product资格。

## 执行前条件

将同一候选构建生成的制品和 POM 安装到专用 Maven 本地仓库。记录候选版本、JAR 和 POM 的 SHA-256，以及 JDK 和 Maven 版本。使用发布 POM 解析传递依赖，避免共享仓库中的同名制品影响结果。

在本项目的独立工作目录中执行以下命令。将 `LONGO_CONSUMER_REPOSITORY` 设为专用仓库路径，`LONGO_CANDIDATE_VERSION` 设为候选版本，为 `LONGO_CLASSPATH_JOURNAL` 和 `LONGO_JPMS_JOURNAL` 指定不同的新目录。以下命令使用 POSIX classpath 分隔符。

```sh
mvn -Dmaven.repo.local="$LONGO_CONSUMER_REPOSITORY" -DcandidateVersion="$LONGO_CANDIDATE_VERSION" compile dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/runtime-classpath.txt
LONGO_CONSUMER_CP="$(cat target/runtime-classpath.txt)"
java -cp "target/classes:$LONGO_CONSUMER_CP" example.fileconsumer.FileConsumer write "$LONGO_CLASSPATH_JOURNAL"
java -cp "target/classes:$LONGO_CONSUMER_CP" example.fileconsumer.FileConsumer verify "$LONGO_CLASSPATH_JOURNAL"
```

两个阶段均exit0，分别输出 `FILE_CONSUMER_WRITE_OK version=2`、`FILE_CONSUMER_VERIFY_OK version=2`，才能记录该classpath消费执行成功。每轮write用全新journal目录；verify可以重复，不产生新entry。不要仅按文件存在或打印语句存在记通过。

## JPMS入口

`jpms/module-info.java`是唯一descriptor，与classpath复用同一`FileConsumer.java`。descriptor明确requires实际进口的File/Harness/API三个模块；`java.base`隐含。没有requires codec，因为消费者不直接引用它；自动模块标签和运行时依赖能否闭合由真实执行判断。

```sh
mkdir -p target/module-classes
javac --release 17 --module-path "$LONGO_CONSUMER_CP" -d target/module-classes jpms/module-info.java src/main/java/example/fileconsumer/FileConsumer.java
java --module-path "target/module-classes:$LONGO_CONSUMER_CP" --module cfa.file.consumer/example.fileconsumer.FileConsumer write "$LONGO_JPMS_JOURNAL"
java --module-path "target/module-classes:$LONGO_CONSUMER_CP" --module cfa.file.consumer/example.fileconsumer.FileConsumer verify "$LONGO_JPMS_JOURNAL"
```

classpath与JPMS使用各自全新journal，保留双方输出与退出码。上述源码没有直接读取或拼接内部journal文件格式，也没有调用隐藏key/codec；若传递依赖缺失或模块解析失败，应保留真实失败，不修改消费者增加隐藏直接依赖来掩盖它。
