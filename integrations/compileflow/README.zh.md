# 构建配套的 CompileFlow 依赖

[English](README.md) | 简体中文

Longo 的 Process 集成、Managed 服务及 Longo Code 源码启动器需要 CompileFlow
`2.0.0-SNAPSHOT` 制品。[upstream.ref](upstream.ref) 记录了当前 Longo 版本所使用的完整
CompileFlow 提交 SHA。嵌入式 SDK 不需要 CompileFlow，可以独立构建。

在 Longo 仓库根目录执行以下命令。选择 JDK 21，将 JAVA_HOME 和 PATH 指向同一 JDK（包括 java 和 javac）。
这里使用独立的源码目录和 Maven 仓库，避免误用其他项目已安装的 SNAPSHOT 版本。

```sh
pair_dir=$(mktemp -d /tmp/longo-pair.XXXXXXXX)
ref=$(cat integrations/compileflow/upstream.ref)
export MAVEN_ARGS="-Dmaven.repo.local=$pair_dir/repository"
(
  set -e
  git init -q "$pair_dir/compileflow"
  cd "$pair_dir/compileflow"
  git fetch --depth=1 https://github.com/alibaba/compileflow.git "$ref"
  git checkout -q --detach "$ref"
  ./mvnw -B -ntp -Dmaven.repo.local="$pair_dir/repository" \
    -pl :compileflow-bom,:compileflow-tbbpm,:compileflow-bpmn,:compileflow-durable-runtime,:compileflow-durable-postgresql \
    -am -DskipTests install
)
```

后续直接使用 Maven 构建 Longo 或独立应用时，在同一终端保留 `MAVEN_ARGS`。验证脚本如果提供 `--maven-repository` 参数，应显式传入 `$pair_dir/repository`；采用受限环境启动 Maven 的脚本不会继承 MAVEN_ARGS。编译 Managed 服务并运行其单元测试：

```sh
./mvnw -B -ntp -Pcompileflow-durable -pl :longo-service -am test
```

如果想运行一个完整应用，请参照 [Managed 应用示例](../../examples/managed-application-standalone/README.zh.md#需要恢复能力时增加-managed)
或 [Desktop 源码快速入门](../../product/clients/desktop/README.zh.md#源码快速入门)。
数据库恢复测试所需的 PostgreSQL 配置见 [配对构建与验证工作流](../../.github/workflows/compileflow-upstream.yml)。
维护者可在更新 `upstream.ref` 前，手动指定候选 SHA 运行该工作流。评测、打包和发布检查均使用已提交的固定版本。
