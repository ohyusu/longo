# Managed 参考运行包

[English](README.md) | 简体中文

这是可独立运行的 CF/Longo **PREVIEW** 参考包。默认 `read` 应用使用真实 `OpenAiResponsesModel`、官方 Java SDK 和持久 Session 服务，通过 `lookup_document` 读取原 Release 内的非秘密文档目录。SDK 重试关闭；执行与恢复仍由 CF/Longo 管理。`orders` 是另一个固定应用，复用现有目标数据库、原生审批和退款回执合同。

本包是与 Longo 制品同版本交付的第一方参考实现。Release 编制、Profile 预览和证据输出使用的内部编码与校验类型不是应用扩展 API；独立业务应用请以公开的 `ManagedApplicationFactory` 等受支持契约为准。

本入口只接受 `mode: "PREVIEW"`，不代表生产资格已通过。普通 READ 不要求退款数据库、RESPOND 或退款 RuntimeCompatibility。文档目录的全部内容由当前 Session owner 的 READ 权限授予；不适合放入需要独立目标权限判断的数据。不会按模型输入打开文件路径或访问 URL。

## 1. 生成独立运行包

已有运行包可直接从第 2 节开始，运行不需要 Maven 或仓库源码。从源码构建时，先按[配套依赖构建指南](https://github.com/ohyusu/longo/blob/main/integrations/compileflow/README.zh.md)安装固定版本的 CompileFlow 制品（TBBPM、Durable runtime、PostgreSQL 及其构建依赖）。不要假定这些 SNAPSHOT 制品已在公共仓库发布。

需要 JDK 21+、Maven 3.9+、Python 3、POSIX shell 和 `unzip`。下面命令在仓库根目录运行；输出目录必须尚不存在。源码可按 Java 17 编译，但发布和运行检查要求实际 JDK 至少 21。

```sh
export LONGO_HOME="$HOME/cfa-managed-preview"
python3 scripts/package_managed.py --output "$LONGO_HOME"
```

该脚本运行 `compileflow-durable` reactor 的 Maven `package`，默认不跳过测试。需要指定 Maven settings 或配套制品所在仓库时，可追加 `-- -s /absolute/path/settings.xml -Dmaven.repo.local=/absolute/path/to/maven-repository`。成功后运行包包含 `bin/longo`、`classpath.list`、`lib/` 和 `package.sha256.json`，不依赖工作区的 `target/classes`。

`classpath.list` 是真实有序 JAR 集合。准备 Release 和服务启动都使用该集合，拒绝额外、缺失或改动的发布字节；不要改用 `lib/*` 准备或启动 Release。升级时生成新的包与 Release，保留恢复旧 Session 所需的原注册和材料。

## 2. 准备 READ Release

先填写实际可用的模型 ID，并提供有对应权限的 API 密钥。`LONGO_MODEL_ENDPOINT` 可为 HTTPS；普通 HTTP 仅允许 loopback，用于明确的本机协议测试。发布文件只记录逻辑凭据引用，不包含 key。

```sh
export LONGO_WORK="$HOME/cfa-read-demo"
mkdir -p "$LONGO_WORK/releases" "$LONGO_WORK/state"
export LONGO_MODEL_ENDPOINT='https://api.openai.com/v1'
export LONGO_MODEL_ID='REPLACE_WITH_YOUR_ENABLED_MODEL_ID'
# Set LONGO_MODEL_API_KEY using your credential manager; never include the key in release files.
unzip -p "$LONGO_HOME/lib/io.github.ohyusu.longo.longo-example-managed-0.1.0-alpha.1.jar" \
  managed-starter/read-release.example.json > "$LONGO_WORK/read.json"

python3 - <<'PY'
import json, os
from pathlib import Path
p = Path(os.environ['LONGO_WORK']) / 'read.json'
s = json.loads(p.read_bytes())
assert os.environ['LONGO_MODEL_ID'] != 'REPLACE_WITH_YOUR_ENABLED_MODEL_ID'
s['model']['endpointUri'] = os.environ['LONGO_MODEL_ENDPOINT']
s['model']['modelId'] = os.environ['LONGO_MODEL_ID']
# This spec contains strings, objects and ASCII field/document IDs, with no JSON numbers.
p.write_bytes(json.dumps(s, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode('utf-8'))
PY

"$LONGO_HOME/bin/longo" prepare read "$LONGO_WORK/read.json" "$LONGO_WORK/releases/r1" \
  > "$LONGO_WORK/release-summary.json"
"$LONGO_HOME/bin/longo" inspect "$LONGO_WORK/releases/r1"
```

Spec 要求精确规范字节，无尾换行；时间窗口也是十进制字符串。更改文档、模型配置或代码会形成新的 Release。准备命令不调用模型、不迁移数据库、不授予资格，也不修改在线默认版本。输出的 `releaseRef` 必须用于后续配置；bundle 由 `release.json` 和 `content/<bare SHA-256>` 构成。

## 3. 配置凭据、数据库和身份

先由数据库管理员提供一个独立、空的 PostgreSQL 数据库，例如 `cfa_read`，以及有该源库迁移和运行权限的 LOGIN 用户。参考验收使用 PostgreSQL 17；`admin-install` 不创建数据库、用户或密码。普通 READ 只使用这一源库。

请设置这些环境变量：

- `LONGO_SOURCE_URL`：例如 `jdbc:postgresql://127.0.0.1:5432/cfa_read`。当前配置不接受 URL query、内嵌凭据或额外连接属性。
- `LONGO_SOURCE_USER`、`LONGO_SOURCE_PASSWORD`：实际源库用户和密码。
- `LONGO_MODEL_API_KEY`：实际模型凭据。
- `LONGO_READ_TOKEN`、`LONGO_MANAGEMENT_TOKEN`：两个不同的服务访问 token。
- `LONGO_INBOX_KEY`、`LONGO_MATERIAL_KEY`：各自独立、32 字节随机值的标准 Base64。

首次演示可生成后四项；重启和恢复必须保存并继续使用原 inbox key、材料解密 key 和稳定身份。不要每次启动重新生成。

```sh
export LONGO_READ_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
export LONGO_MANAGEMENT_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
export LONGO_INBOX_KEY="$(python3 -c 'import base64,secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')"
export LONGO_MATERIAL_KEY="$(python3 -c 'import base64,secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')"
```

以下脚本只写引用和非秘密配置。它生成一次 ownerBindingRef，作为本部署受信配置对该 owner 的稳定标识，不能当作 token 或权限。两个输出文件必须是新文件；后续原样保存。

```sh
python3 - <<'PY'
import json, os, secrets
from pathlib import Path
work = Path(os.environ['LONGO_WORK'])
for name in ['LONGO_SOURCE_URL', 'LONGO_SOURCE_USER', 'LONGO_SOURCE_PASSWORD', 'LONGO_MODEL_API_KEY',
             'LONGO_READ_TOKEN', 'LONGO_MANAGEMENT_TOKEN', 'LONGO_INBOX_KEY', 'LONGO_MATERIAL_KEY']:
    assert os.environ.get(name), 'Missing ' + name
spec = json.loads((work / 'read.json').read_bytes())
release = json.loads((work / 'release-summary.json').read_bytes())['releaseRef']
source = {'url': os.environ['LONGO_SOURCE_URL'], 'user': os.environ['LONGO_SOURCE_USER'],
          'password': {'env': 'LONGO_SOURCE_PASSWORD'}}
actor = {'issuer': 'demo-auth', 'subject': 'demo-user', 'kind': 'HUMAN'}
config = {
    'schema': 'cfa.managed-starter/v1', 'application': 'read', 'mode': 'PREVIEW',
    'scope': spec['source'], 'executionScope': 'read-demo-execution', 'source': source,
    'stateDirectory': 'state', 'inboxKey': {'env': 'LONGO_INBOX_KEY'},
    'material': {'namespace': 'read-demo-content', 'keyAuthorityId': 'deployment-keys', 'writeKeyId': 'key-1',
                 'keys': [{'keyId': 'key-1', 'secret': {'env': 'LONGO_MATERIAL_KEY'}}]},
    'releases': [{'bundle': 'releases/r1', 'modelSecret': {'env': 'LONGO_MODEL_API_KEY'}}],
    'defaultReleaseRef': release,
    'auth': {
        'business': [{'actor': actor, 'ownerBindingRef': 'sha256:' + secrets.token_hex(32),
                      'permissions': ['CREATE_SESSION', 'SUBMIT', 'READ', 'CANCEL_TURN', 'CLOSE_NEW_WORK', 'SEAL_COMMANDS'],
                      'tokens': [{'env': 'LONGO_READ_TOKEN'}]}],
        'management': [{'actor': {'issuer': 'demo-auth', 'subject': 'demo-operator', 'kind': 'HUMAN'},
                        'permissions': ['READ_OPERATIONS', 'UPDATE_PUBLICATION_POLICY'],
                        'tokens': [{'env': 'LONGO_MANAGEMENT_TOKEN'}]}],
        'approvers': []
    },
    'listen': {'host': '127.0.0.1', 'port': 8080}
}
for filename, value in [('serve.json', config), ('install.json', {'schema': 'cfa.managed-starter-install/v1', 'source': source})]:
    with (work / filename).open('x', encoding='utf-8') as out:
        json.dump(value, out, ensure_ascii=False, indent=2)
        out.write('\n')
PY
```

任一 secret 引用可改为 `{"file":"secrets/model-key"}`，与 `env` 二选一。文件路径相对配置目录，要求普通文件且不能向 group/others 开放权限；例如 `chmod 600`。内容为一个 UTF-8 单行值，允许最后一个换行。AES/inbox 文件内容仍为标准 Base64 文本。材料 key ring 可保留多个旧 key，`writeKeyId` 选择当前写入 key。

Auth 是进程启动时激活的受信内存授权表；修改配置文件不会在线撤权，必须重新部署进程。凭据轮换可在同一 actor 下配置多个 token。Business 和 management token 相互独立，不能复用同一 token。READ 应用拒绝 RESPOND 和 approver 配置。

## 4. 安装后启动

```sh
"$LONGO_HOME/bin/longo" admin-install "$LONGO_WORK/install.json"
"$LONGO_HOME/bin/longo" serve "$LONGO_WORK/serve.json"
```

安装命令只迁移显式配置的数据库；服务启动不会自动迁移。成功启动输出 `READY http://127.0.0.1:8080/`，以实际 ready URI 为准；端口为 `0` 时由操作系统分配。HTTP listener 仅绑定 loopback，外部接入需另外部署受信 TLS gateway。

首次启动从已配置的 Release 集合初始化在线接纳策略；已有策略不会被重启时的 `defaultReleaseRef` 覆盖。编辑 release 列表也不是热加载，必须重启才能注册新代码/句柄。旧 Session 始终绑定原 Release，不能回退到最新版本。

## 5. 使用公开 Java 客户端

另开终端，沿用相同的运行包和 `LONGO_READ_TOKEN`。将原 key 和意图保存在调用方；示例在发送命令前输出并 flush 原 scope/key。下列追加日志保留这些恢复身份，并保留 Java 进程退出码。

```sh
LONGO_CLASSPATH="$(python3 - "$LONGO_HOME" <<'PY'
import sys
from pathlib import Path
root = Path(sys.argv[1]).resolve()
print(':'.join(str(root / line) for line in (root / 'classpath.list').read_text().splitlines()))
PY
)"
if "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$LONGO_CLASSPATH" \
  io.github.ohyusu.longo.example.managed.ManagedClientExample \
  http://127.0.0.1:8080 LONGO_READ_TOKEN demo-auth demo-user HUMAN \
  demo-create-1 demo-submit-1 'Read getting-started and recovery, then explain command recovery.' \
  >> "$LONGO_WORK/client.jsonl"; then LONGO_CLIENT_STATUS=0; else LONGO_CLIENT_STATUS=$?; fi
cat "$LONGO_WORK/client.jsonl"
printf 'Client exit: %s\n' "$LONGO_CLIENT_STATUS"
```

示例只用公开 `AgentClient`：CREATE、SUBMIT、Turn 观察、固定 cut 输出分页和类型化内容。命令响应不确定时，仅查询原 key 并核对原 intent fingerprint；`ABSENT_AT_READ` 不是可以换新 key 的证明。重复上述命令必须保持原 create/submit key 和文本不变；需要新的业务 Turn 时才选择新的 submit key。

当前源码的普通 Turn outputs/effects 从原不可变前缀重建固定 cut，不占显式 Session snapshot 的 32 槽预算；多个 Session 的显式 snapshot 仍按同 owner 共享预算。集合引用保持原 cut 和到期时间，后续读取不会续期。收到显式 snapshot 的 `OBSERVATION_CAPACITY` 时保留原回执和 key，普通 Turn 读取仍可继续，不重复创建业务任务或撤销执行。旧冻结包遵从其自身合同；本三 Turn 验收不代表 PG 长会话持续观察和跨 JVM 旧引用恢复已取得完整资格。

命令 accepted 只表示已接纳，不表示执行完成。示例分别输出 progress、termination 和 effect knowledge：遇到 WAITING/BLOCKED、失败终态或本地等待到期会退出 `2`；客户端关闭不取消服务端执行。输出分页或权限发生变化时，应重新观察，不能拼接不同 cut。原 key 重放不产生新任务；每次命令前打印的身份应保留到结果已确认。

管理接口使用独立管理凭据。当前包含 `GET /v1/management/release-admission-policy`、带原 key/CAS revision 的 `PUT`、原管理命令回执查询，以及 `GET /v1/management/releases/{releaseRef}/dependencies`。关闭某 Release 的新 Session 接纳不会终止它的已有 Session；依赖计数只覆盖明确的源库快照和本机注册观察，不能据此删除 Release。没有 HTTP drain、retire 或 delete 接口。

## 可选 Orders 边界

`bin/longo prepare orders SPEC NEW_BUNDLE` 使用 `cfa.example.orders-release-spec/v1`，不是将 READ 配置改名即可运行。它要求独立源/目标数据库、真实受限 broker 角色及 `PostgresRefundDeployment.Binding`、原目标请求和当前 H/A/B 权限、目标材料加密，以及外部受信资格 registry 和对应 RuntimeCompatibility。管理员使用安装配置中的 `targetAdmin` 与 `targetDeployment` 显式安装目标表/ACL，运行配置只持 broker 连接；完整 broker 是可信计算边界，当前包不承诺 OS 进程隔离。

订单 spec 还包含 `target`、`accountId`、`operationNamespace`、逻辑 `targetBroker` 凭据引用和 `approvalWindowMillis`；源和目标的 `tenantId` 和 `applicationId` 必须一致。其余模型和源字段与 READ 同型，但没有 documents。服务配置每条 orders Release 需要 `compatibilityRef`，并增加 `orders.target/targetDeployment/targetMaterial/executor/security/qualificationRegistry/qualificationAuthorities`。`executor` 必须为 SERVICE，目标 scope/account/credential 与原 spec 精确相同。准备命令不生成资格、不签发 ALLOWED，也不创建业务退款请求。实际退款 key 只来自原 SUBMIT 的 `metadata.refundRequestId`，不能由模型输入另选。

当前 starter 仍为 PREVIEW；Orders 资格 reader 使用显式集成测试模式，不能将测试资格记录当作生产 LIVE。缺少原资格、原目标授权或原材料时，应先完成这些部署条件，不得编造记录使启动通过。正式生产部署、在线 IAM、远程 Host/KMS 隔离与独立资格签发不是此参考包的承诺。


### Orders 包外集成消费

仓库提供 `scripts/verify_managed_orders_package.py`，直接消费已冻结的运行包，不重新 Maven 构建，也不复制运行包。请使用未被编辑的正式包或已冻结的私有包；执行前后会核对全部发布文件和原 Release 的 SHA-256。输出目录必须在 checkout 之外且尚不存在。验证需要 JDK 21+、Python 3、`psql` 和独立的 PostgreSQL 17 测试集群。

数据库管理员先创建两个全新的数据库与四个独立角色：源库由 source LOGIN 拥有，目标库由管理员拥有；target owner 为 NOLOGIN，broker/source/workload 为 LOGIN，均无高权限、角色 membership 或 `session_replication_role` 参数权限。连接使用 SCRAM 和不同的随机密码。不要给 source/workload 目标权限，也不要手工创建目标表。脚本不会创建、清空或删除数据库/角色。运行前设置：

- `JAVA_HOME`：实际 JDK 21+ 的 home。
- `LONGO_PACKAGE_TEST_URL`、`LONGO_PACKAGE_TEST_USER`、`LONGO_PACKAGE_TEST_PASSWORD`：独立源库和 source 角色。
- `LONGO_PACKAGE_TARGET_TEST_URL`、`LONGO_PACKAGE_TARGET_USER`、`LONGO_PACKAGE_TARGET_PASSWORD`：独立目标库和 broker 角色。
- `LONGO_PACKAGE_ADMIN_USER`、`LONGO_PACKAGE_ADMIN_PASSWORD`：目标库迁移、ACL 安装和测试 seed 的管理员。
- `LONGO_PACKAGE_OWNER_ROLE`、`LONGO_PACKAGE_WORKLOAD_USER`：目标 NOLOGIN owner 和无目标访问权的 workload LOGIN。

```sh
python3 scripts/verify_managed_orders_package.py \
  --runtime /absolute/path/to/frozen-managed-preview \
  --output /absolute/path/to/new-orders-evidence \
  --psql /absolute/path/to/psql
```

`admin-install` 负责迁移源/目标 schema、目标对象归属与精确 SQL ACL；独立的 `OrdersPackageFixture.java` 仅在证据目录编译和运行，准备真实订单、H/A/B 权限、原退款请求及 `INTEGRATION_TEST_ONLY` 资格材料。服务仍只加载原 `classpath.list` 的发布 JAR，不加载 fixture 类。管理员密码不进入服务环境。测试不调用付费模型，而是让实际官方 SDK 消费受控 Responses 协议；真实 `lookup_order` 从目标 SQL 读取版本 7，再提议同版本退款。

同一场景验证 A 创建/提交、B 以自己的身份读取原 Interaction/Pview、原 WAIT 跨 JVM、原生审批采纳、唯一一次退款到余额 400/版本 8、终态再次重启后原回执保持，以及现有四个管理操作。代理仅丢失已观察到 HTTP 202 的 RESPOND 回复，随后按原 key 恢复；这不代表注入了目标 commit-ACK loss 或验证了包级 UNKNOWN 恢复。B 不继承 A 的 ownerBinding，也不能读取 A 的 Turn 或私有 PreparedCall。

结果写入 `result.json`，原 HTTP、SQL 事实、材料摘要和服务退出证据写入 `evidence/`。服务重启沿用同一持久材料目录和原 key；实际完整 JDK 测量会暂存归档，启动前按真实 JDK 大小检查剩余空间，失败不伪造资格或跳过测量。每 2 秒观察一次；本用例不覆盖长期高频观察。测试材料不授予生产 LIVE 资格，不替代真实模型质量、HA/PITR 或进程隔离验收。

### 继续尚未启动服务的准备阶段

若某次验证已完成准备、但从未启动服务，可用同版本验证器继续原阶段：

```sh
python3 scripts/verify_managed_orders_package.py \
  --runtime /absolute/path/to/original-frozen-runtime \
  --resume-prepared-run /absolute/path/to/original-unstarted-run \
  --output /absolute/path/to/new-resume-evidence \
  --psql /absolute/path/to/psql
```

沿用原数据库环境和角色凭据。入口校验原完整 runtime、Release、保留材料、源文件、数据库绑定与外部资格 registry，再用真实 SQL 验证源库没有 Session、命令或执行事实，目标原订单/退款请求、当前权限均匹配且没有审批、退款或回执。它不重新迁移、seed、prepare、签发资格或生成业务请求。原 provider 端口必须可绑定，不能换端口并改写 Release。当前 fixture 面向当前 Service 包；消费旧冻结 runtime 时须保留与其匹配的验证器适配，不改写旧 JAR。

此入口仅恢复首次服务启动前的准备工作。已经接纳命令、生成材料或执行工具的失败运行必须保留原密钥和身份，通过原运行的恢复路径处理；不能再次通过此入口替换密钥或重建业务请求。后续服务 JVM 仍使用同一组密钥。等待目标状态失败时，验证器保存 `*-last.json` 中的最后一次实际 Turn 观察，便于区分阻塞、失败终态与等待超时。
