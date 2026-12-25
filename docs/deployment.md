# 天枢决策引擎部署与接入

本文介绍运行环境、Compose 部署参数与业务接入。已有实例请按[更新指南](server-upload.md)操作，保留原配置、数据卷和加密主密钥。

其他 Compose 拓扑见 [`docker/README.md`](../docker/README.md)，其中按服务端/客户端分离、外接数据库及完整单机 Compose 说明启动、验证和更新流程；本文保留参数、安全和业务接入细节。

## 离线部署清单

**部署机不能访问公网时**，请在联网准备机执行 `node scripts/package-deployment.mjs --offline`，用同版 DEPLOY.html 选择“完全断网”并下载镜像清单。按[断网交付与验收](offline-deployment.md)准备镜像归档和离线材料。目标机仅校验、导入并启动，模拟供应商已预装 OpenSSH。

在[部署教程内使用清单](deployment.html#deployment-selector)，或[单独打开清单](deployment-selector.html)。填写实际 ZIP 文件名和新目录，按需选择本机服务，核对文件、挂载、配置模板和启动命令。默认只列出 server、web，外部依赖仅填写连接信息。当前浏览器自动保存上次的服务选择和普通参数。重新打开时请补填密码、令牌和密钥。点击「恢复默认」可清除本地记录。点击“下载离线版”可将清单保存为单个 `DEPLOY.html`，在没有网络的电脑上打开。

新安装保持「统一项目」，在「环境配置」中核对必填项，可按变量名搜索可选项。先按[功能与组件对照表](deployment.html#modules)决定是否启用扫描、检索和模型运行环境。浏览器可生成 32 位随机编码，批量填充只为新建服务的空白凭据分别生成独立值。已有外部凭据、证书和 SFTP 指纹从可信来源取得。逐个选择文件并下载 compose.yaml、env.server 和可选的 env.client。环境文件包含已填的值，请妥善保管。按[统一项目步骤](deployment-quickstart.md#新安装使用统一项目)放入原目录。切换拓扑不会操作已部署实例，旧项目合并需单独执行[迁移检查](deployment-quickstart.md#已有部署迁移)。

在「本机服务」中选择全部或单个组件，切换「状态与日志」即可复制相应命令。命令使用所选组件的环境和 Compose 覆盖文件。外部依赖不生成本机查询。详见[查看状态与日志](deployment-quickstart.md#查看状态与日志)。

## 按业务选择运行组件

清单默认只启动 `server` 和 `web`，MySQL、Redis 和平台 SFTP 均使用外部连接。需要同机提供这三项时，点击“必需服务设为本机”。新安装优先使用统一项目，已有实例保留原拓扑，直接查看[更新步骤](deployment.html#docker)。

| 要使用的功能 | 需要准备 | 部署后核对 |
| --- | --- | --- |
| 控制台、规则、账户和审批 | MySQL 8.0.17+、Redis、平台 SFTP。所有 server 共用数据库、Redis、主密钥和 SFTP 指纹 | 注册首个管理员，检查项目范围和工作台菜单 |
| 模型、台账素材、离线迁移 | 平台 SFTP 及可用的 ClamD。上传前核对病毒库、超时和大小上限 | 复核扫描结果和各节点的文件读取权限 |
| 衡枢真信授信演示 | 本机 MySQL、Redis，平台 SFTP，ClamD 和随包模拟供应商 | 查看 `CREDIT_ADMISSION`、`MAIN_A`、`HS_PBOC_SFTP` 和 `CREDIT_HTTP` |
| Python 模型 | Python Runtime，独立的管理与执行令牌。外接节点还需 mTLS 证书与交换目录 | 在模型管理核对环境、预览和测试。普通 PMML 不依赖 Python |
| 日志检索 | Elasticsearch 用于检索，Kibana 用于 Discover。按需单独启用 Kafka 日志上报 | 在执行日志的运行状态核对检索及投递情况，从 Discover 按申请号查单 |
| Java 接入与可靠投递 | HTTP 和嵌入式 SDK 可直接接入。独立 SDK Runtime 选 `sdk` 本地纯计算或 `delivery` 可靠投递 | 本地计算核对 Redis 订阅，可靠投递核对订单卷和独立密钥 |
| AI 工作台 | 在 server 实际运行环境另备 Node.js、`rule-engine-ai` 依赖、模型连接及账户权限 | 打开新会话，检查页面引用、个人文件和插件可用性 |

### 文件、AI 和运行环境

- **文件存储**。独立 SFTP 服务先启动，核对可信启动日志里的完整 `SHA256:…` 后填写 `ENGINE_SFTP_HOST_FINGERPRINT`，再启动 server。外接服务由提供方确认指纹。项目 SFTP 数据源和机构交件权限在控制台分别管理。见[机构 SFTP](institution-sftp.md)。
- **Python**。管理和执行令牌须不同，各至少 32 位。使用离线镜像时先导入并核对 `PYTHON_RUNTIME_IMAGE`，选择“已导入本机镜像”。外部节点设置 `RULE_PYTHON_ENDPOINTS`、`PYTHON_CLIENT_TLS_DIR`、`PYTHON_SHARED_EXCHANGE_DIR`。详见[模型包与运行环境](python-model-packages.md)。
- **AI 工作台**。Java 基础镜像不自带完整的 AI 运行环境。按 `rule-engine-ai/package.json` 的 Node.js 版本要求部署同版源码、插件、packages 和锁文件，在实际运行目录执行 `npm ci` 与 `npm run office:check`。为 server 指定可访问的 `TIANSHU_AI_NODE` 和 `TIANSHU_AI_WORKER`，部署预设模型时另配 `TIANSHU_AI_CONFIG` 和密钥。容器须显式挂载文件、传入变量。核对网关 `/dsh-native/` 同源代理。个人文件使用 SFTP 的 `/ai`，与 Harness 配置目录分开。详见[原生工作台](ai-native-web.md)和[模型与权限](ai-assistant.md)。
- **系统配置**。首次登录后在控制台核对品牌、访问策略、通知邮箱、对外结果码和变更记录。配置作用于整个实例。详见[系统配置](system-settings.md)与[台账记录](ledger-records.md)。

## 衡枢真信演示与验收

仅在隔离演示环境使用，建议先完成[管理员初始化](deployment.html#console-bootstrap)。清单中选择“统一项目”，将 MySQL 和 Redis 设为“本机部署”，为平台 SFTP 提供可达连接，启用本机或外部 ClamD。最后将“衡枢真信”设为“本机部署”。下载本次生成的配置，并按“部署步骤”重新核对 ZIP 文件清单。普通启动、版本更新和 `RULE_ENGINE_INITIAL_DATA_ENABLED` 都不会导入这两个项目。

### 统一项目的第 5 步

以下现场构建命令仅适用于可联网的部署机。完全断网时使用清单第 5 步的预制镜像命令。

前四步完成后，确认 server 就绪、SFTP 指纹已填写，ClamD 已加载病毒库。示例只使用 `.env.server`，没有选择独立 SDK 或本机 Python。其他组合请直接复制清单第 5 步命令。首次构建需要基础镜像和 OpenSSH 软件包。

```bash
docker compose --env-file .env.server -f docker/compose.yaml --profile example-data build example-supplier &&
docker compose --env-file .env.server -f docker/compose.yaml --profile example-data run --rm example-data-import
```

导入器在目标库绑定资源 ID，校验模型、编译规则并为本次安装生成凭据。保留 `example-credentials`、`example-supplier-credentials`、`example-supplier-receipts` 和平台 SFTP 数据，演示期间保持模拟供应商运行。不要把样例 SQL 直接交给 mysql 客户端。已有同码项目时先检查来源。重复导入不会替换已发布的自定义策略。若旧样例提示 MODEL_OUTPUT 只允许业务版本，请在 SFMX 和 CREDIT_ADMISSION 的草稿中用字段选择器重新选择主 A 卡 V9 的标准分，核对依赖并按审批流程发布。

首次导入后，在隔离演示环境重启 server 并等待各副本就绪，让服务加载新规则的本地制品。重启会短暂中断应用。已有样例升级时，使用同版导入器和样例 SQL 再次执行导入，未编辑的随包用例会原位更新，原有自定义输入和预期保留。

### 从项目到调用记录

1. **项目管理**应出现衡枢真信 `HENGSHUCREDIT` 和模拟供应商 `HENGSHU_SUPPLIER`。主项目使用授信准入策略 V3、主 A 卡 V9 和八个外数接口。模拟供应商通过 `example-supplier:28084` 提供 HTTP 服务，并在 `22084` 端口提供独立的只读征信取件服务。
2. **规则测试 → 测试用例**搜索 `CREDIT_ADMISSION`，找到“衡枢 PASS · 正常授信与定价”，点击“载入测试”，保持离线模式直接执行。确认“校验通过”，额度 20000、期数 12、定价 16、主 A 卡分 594.02、多头分 550。再从“当前规则用例”选择全部启用用例，批量核对六条主流程场景。
3. **项目管理 → 衡枢真信 → 鉴权**核对 `CREDIT_HTTP`。按[开放接口示例](java-service-integration.html#example)分别发起 `DEMO-PASS` 和 `DEMO-COURT-REJECT`。通过申请的额度、期数和定价依次为 20000、12、16，法院拒绝时三项均为 0。
4. **执行日志 → 详情**按这两次响应的 `traceId` 分别查看调用与费用。留存完整快照时可进一步查看表达式追踪树。样例不带历史进件或账单明细。可参照[订单查询示例](kibana-order-history.html)核对自己的记录。

已有 full 或独立 MySQL 安装请沿用其[样例导入入口](../docker/rule-engine-mysql/README.md)。另行准备的[分流演示包](../docker/rule-engine-mysql/credit-review-example/README.md)通过离线迁移安装。基础演示不含该实验和历史订单。

## 管理员初始化与恢复

查找各服务密码、开通 Kibana Discover 账号或轮换项目密钥，请查阅[生产密码与凭据恢复手册](credential-recovery.md)。

在 Kibana Discover 用订单号查询同一笔授信的执行与调用记录，见 [CREDIT_ADMISSION 订单历史示例](kibana-order-history.md)。

首次启动后访问控制台，会自动进入注册页面。设置超级管理员用户名、显示名称和密码即可完成初始化，不依赖 SMTP；无需在环境文件填写管理员账号或密码。初始化标记及账户保存于当前 MySQL 数据库，重启保留原账户和引擎内容。已有系统升级后不会重新开放首次初始化。

系统仅保留一个 `SUPER_ADMIN` 身份。历史重复超管在升级启动或签发恢复码时合并：优先保留初始化标记指向的有效账号，否则选择最早的有效超管；全部停用时保留标记账号，标记无效则保留最早的超管供恢复。主账号 ID 和授权不变，其余超管归档并撤销登录及令牌；原操作人名称保留，草稿和迁移记录归属由主账号继承。合并后账户列表不展示归档账号，不能重新启用或向其他账号分配超管角色；普通账号及其授权不受影响。

普通用户随后仍按邮箱注册和管理员授权流程使用系统。只使用 `.env.server`、`.env.client` 及对应 `.example` 模板，其他环境文件不参与配置。

若超管账号和密码都忘记，由具备服务器权限的运维生成一次性恢复码：

```bash
# 本仓库服务端 Compose：沿用原项目名和配置，只执行维护命令
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml exec -T server java -jar /app/app.jar --console-admin-recovery-code
```

维护命令使用服务端原数据库连接，不启动第二个 Web 服务。它先确认并合并历史重复超管，再签发账户恢复令牌和记录安全审计，不修改业务内容。输出的随机恢复码30分钟有效、只能使用一次，再次签发会撤销旧码。到登录页的“管理员应急恢复”中填写恢复码、新用户名和新密码，无需原用户名；可以使用已合并超管原来的登录名，恢复仍更新同一个主账号，不新增账号。

恢复保留原账户ID和授权，仅更改登录凭证并启用该账户，撤销旧会话与旧令牌。项目、规则、变量、模型、名单、版本及日志不删除；历史记录继续保留原操作人名称。恢复不修改 `RULE_AUTH_MASTER_KEY`，也不删除数据卷、清空数据库或重新导入样例数据。

## 一、部署参数总览

参数可以来自操作系统环境变量、JAR 启动参数或仓库根目录（JAR 从 `rule-engine-server` 目录启动时为上一级目录）的 `.env.server`。优先级为：命令行参数/操作系统环境变量 > `.env.server` > `application.yml` 默认值。生产环境请把密码和密钥放在 Secret/KMS 或容器编排的 Secret 中，不要提交到 Git。

### 1.1 服务、前端与数据库参数

| 参数名 | 默认值 | 含义与具体作用 |
|---|---:|---|
| `SERVER_PORT` | `8080` | Spring Boot 监听端口；容器内端口和负载均衡器后端端口应保持一致。 |
| `VITE_PORT` | `9090` | 仅用于 `npm run dev` 的 Vite 开发端口；不会改变生产 `dist` 静态站点端口。 |
| `VITE_DEV_PROXY` | 空 | Vite 开发服务器 `/api` 代理目标；设置后优先于 `SERVER_PORT` 推导出的后端地址。 |
| `MYSQL_HOST` | `localhost` | MySQL 主机名。后端在 Compose 网络中运行时填 `mysql`，不能填容器内的 `127.0.0.1`。 |
| `MYSQL_PORT` | `3306` | MySQL 端口。 |
| `MYSQL_DATABASE` | `rule_engine` | 后端连接的数据库名；JDBC 首次连接使用 `createDatabaseIfNotExist=true` 自动创建，完整 Compose 也按此值初始化；首次部署账号需要建库权限。 |
| `MYSQL_USERNAME` | 空 | 后端连接 MySQL 的应用账号；应只授予 `rule_engine` 所需权限。 |
| `MYSQL_PASSWORD` | 空 | 后端应用账号密码。 |
| `MYSQL_ROOT_PASSWORD` | 无 | 仅由 MySQL 容器初始化使用的 root 密码；不能替代 `MYSQL_PASSWORD`。 |
| `MYSQL_ALLOW_MULTI_QUERIES` | `false` | 是否在 JDBC URL 中开启多语句；只有确认 SQL 来源可信且确实需要时才开启。 |
| `REDIS_HOST` | `localhost` | Redis 主机名。多节点必须指向同一个 Redis 实例或同一高可用服务。 |
| `REDIS_PORT` | `6379` | Redis 端口。 |
| `REDIS_DATABASE` | `0` | 引擎和使用本地缓存的 SDK 连接同一实例和 database。 |
| `REDIS_PASSWORD` | 空 | Redis 认证密码；所有 Docker Compose 运行模式都会强制要求非空。 |
| `SERVER_LOG_LEVEL` / `RUNTIME_LOG_LEVEL` | `WARN` | 容器 stdout 日志级别，可设为 `ERROR`、`WARN`、`INFO`、`DEBUG`；生产建议使用 `WARN`。 |
| `DOCKER_LOG_MAX_SIZE` / `DOCKER_LOG_MAX_FILES` | `10m` / `3` | Docker `json-file` 日志轮转上限；达到大小后自动轮转，避免 stdout 日志无限增长。 |
| `RUNTIME_TRACE_ENABLED` | `false` | SDK runtime 是否收集执行 trace；生产默认关闭，按请求仍可由业务侧显式开启时需评估日志量。 |

### 1.2 鉴权、控制台与安全参数

| 参数名 | 默认值 | 含义与具体作用 |
|---|---:|---|
| `RULE_AUTH_MASTER_KEY` | 无 | 项目长期凭证的活动加密主密钥，至少 32 个字符；缺失或使用公开示例值时服务拒绝启动。所有节点必须一致。 |
| （自动生成） | `auto-<master-key-hash>` | 服务根据 `RULE_AUTH_MASTER_KEY` 稳定生成密钥版本 ID；不需要配置环境变量。同一主密钥在多节点上会得到相同 ID，并保留 `v2` 作为历史密文兼容别名。 |
| `RULE_GLOBAL_ACCESS_ENABLED` | 清单 `false`，模板 `true` | 是否启用 Ed25519 全局规则访问；启用后必须同时配置公钥、Key ID 和时间窗。关闭后客户端改用项目级凭据。 |
| `RULE_GLOBAL_ACCESS_KEY_ID` | `default` | 全局访问公钥的 Key ID，客户端必须使用相同 ID。 |
| `RULE_GLOBAL_ACCESS_PUBLIC_KEY` | 空 | Ed25519 X.509 公钥的 Base64 值；私钥只放在 业务服务或 Java SDK。 |
| `RULE_GLOBAL_ACCESS_TIME_WINDOW_SECONDS` | `300` | 全局签名允许的时间偏差，服务端同时按 nonce 防重放。 |
| `CORS_ALLOWED_ORIGIN_PATTERNS` | `*` | 允许访问后端的控制台来源，多个来源用英文逗号分隔；源码模板默认允许所有来源，清单按前端端口生成回环地址。部署时改为实际 HTTPS 来源。 |
| 会话 Cookie Secure | 按请求协议自动设置 | HTTPS 请求自动带 `Secure`，HTTP 请求不带；域名 HTTPS 和 IP+端口 HTTP 不需要两套配置。 |

### 1.3 初始化、追踪与资源解析参数

| 参数名 | 默认值 | 含义与具体作用 |
|---|---:|---|
| `SPRING_SQL_INIT_MODE` | `always` | 默认每次启动按包内 schema 比对、升级并复核结构，再初始化视图和常量。`never` 跳过结构升级，要求数据库已准备好。 |
| `RULE_ENGINE_INITIAL_DATA_ENABLED` | `false` | 可选：设为 `true` 后，server 每次启动按编码执行 `sql/initial-data.sql`，补齐内置变量、数据对象及字段，不覆盖已有修改。 |
| `RULE_ENGINE_INITIAL_DATA_LOCATION` | `classpath:sql/initial-data.sql` | 可选：替换初始配置脚本位置；自定义脚本也必须按编码幂等插入。 |
| `SPRING_SQL_INIT_CONTINUE_ON_ERROR` | `false` | 仅对自定义初始化脚本有效；包内 schema 升级失败始终阻止启动。 |
| `RULE_TRACE_MAX_PERSIST_BYTES` | `0` | 单条持久化追踪 JSON 的大小上限，单位是字节（Bytes）；`0` 表示不限制，设置为正数时只截断持久化副本，不截断本次请求结果。 |
| `SHUTDOWN_TIMEOUT` | `120s` | 容器停止时，Spring 每个生命周期阶段等待正在处理的请求、队列和资源释放的最长时间；可设 `30s`-`300s`。 |
| `RULE_TRACE_MASK_PATHS` | 空 | 持久化追踪副本的 JSONPath 脱敏列表，逗号分隔，例如 `$.input.idCard,$.items[*].phone`。 |
| `SOURCE_RESOLUTION_PARALLELISM` | `4` | API、数据库、名单等外部变量并行解析线程数；按外部依赖容量调整。 |

Compose 还会使用 `MYSQL_HOST_PORT`、`REDIS_HOST_PORT`、`FRONTEND_PORT` 和 `SERVER_PUBLIC_PORT` 等宿主机端口参数，它们只改变宿主机暴露端口，不会改变应用在容器网络中的端口。Docker 的 `-p` 左侧同样只是宿主机端口。

### 1.4 Compose 部署方案

服务操作统一使用 `docker compose`。选择一套拓扑，已有环境沿用原项目名和网络，不能直接改成另一套方案。

| 方案 | 服务 | 数据库/Redis |
|---|---|---|
| 统一项目（新安装推荐） | server、web 加上明确选择的本机组件，共用 docker/compose.yaml | 各自选择本机或外接 |
| 分项目部署（兼容） | server + web；SDK、Kafka 按需独立管理 | 复用现有实例 |
| 外接数据库 Compose | server + runtime-sdk + web | 外接实例 |
| 完整单机 Compose | MySQL + Redis + Kafka + server + sdk + web | 内置实例 |

远程执行直接调用 Server API，当前不再提供 HTTP 转发 runtime。旧调用方迁移及旧容器清理顺序见 [上传指南](server-upload.md)。

#### 服务端容器配额

在生效的 `.env.server` 中可以分别设置以下上限。CPU 以核计，内存以 MiB 或 GiB 计。每个 server 副本按同一上限分别计量。下表第二列是未设置变量时的 Compose 取值，第三列是全新复制服务端示例配置时的取值。

| 服务 | 未设置配额时 | 新部署示例 | CPU、内存变量 |
| --- | --- | --- | --- |
| server，每副本 | 0.45 核 / 1536 MiB | 2 核 / 3 GiB | `SERVER_CPU_LIMIT`、`SERVER_MEMORY_LIMIT` |
| MySQL | 0.40 核 / 1536 MiB | 2 核 / 4 GiB | `MYSQL_CPU_LIMIT`、`MYSQL_MEMORY_LIMIT` |
| Redis | 0.10 核 / 384 MiB | 0.5 核 / 512 MiB | `REDIS_CPU_LIMIT`、`REDIS_MEMORY_LIMIT` |
| Nginx web / API 代理 | 0.05 核 / 256 MiB | 0.5 核 / 512 MiB | `WEB_CPU_LIMIT`、`WEB_MEMORY_LIMIT` |
| 自建 Kafka | 0.25 核 / 1 GiB | 1 核 / 2 GiB | `KAFKA_CPU_LIMIT`、`KAFKA_MEMORY_LIMIT` |

同机运行两个 server、MySQL、Redis 和 web 时，新示例的上限之和为 7 核和 11 GiB。自建 Kafka 另计 1 核和 2 GiB。选择宿主机容量时还要计入操作系统及同机其他服务。JVM 堆通过 `SERVER_JAVA_TOOL_OPTIONS` 调整，InnoDB 缓冲池通过 `MYSQL_BUFFER_POOL_SIZE` 调整。新示例分别设为 1536 MiB，并为 JVM 堆外内存、MySQL 连接和缓存预留空间。Redis 数据内存通过 `REDIS_MAXMEMORY` 控制，示例为 256 MiB。

对于与本次压测相似的业务，可先保留原内存、JVM 堆和 InnoDB 缓冲池，只提高两个应用副本与数据库的 CPU。测试中仅将 `SERVER_CPU_LIMIT=2`、`MYSQL_CPU_LIMIT=2` 就使 32 并发持续吞吐达到 1.22 正确单/秒。需要处理更大突发且宿主机有余量时，在新示例基础上把这两项改为 `4`，两副本与 MySQL、Redis、web 的 CPU 上限合计 13 核。

已有安装需要在实际使用的 Compose 文件中合入相应服务的 CPU 和内存变量，再修改生效环境文件。目录整理后的安装使用外层 `docker/` 及 `config/.env.server`。在原项目名下运行对应拓扑的 `config --quiet` 验证配置，再按维护窗口用同一拓扑的 `up -d` 重建变更的服务。外接托管 MySQL 或 Redis 的配额在对应实例上调整。

[服务端扩容压测数据和适用负载](quality-gates/server-resource-scaling.md)

### 1.5 可选 Kafka 执行日志

系统默认通过 HTTP 上报客户端执行日志；需要 Kafka 日志链路时，可使用部署包中的单节点 KRaft Kafka Compose，或接入外部 Kafka 集群，并配置生产者、服务端消费者、项目主题绑定和 TLS/SASL/ACL。Kafka 的独立 Compose 使用 `KAFKA_ADVERTISED_HOST`、`KAFKA_USERNAME`、`KAFKA_PASSWORD`，full Compose 会同时启动一个 broker。

完整配置、主题隔离、失败补报、重试、死信和迁移说明见 [`docs/kafka-execution-logs.md`](kafka-execution-logs.md)。部署时至少确认：

- Kafka broker 及其公布的地址从应用侧可访问。Compose 的 `KAFKA_BOOTSTRAP_SERVERS` 映射到 server、SDK 容器的 `SPRING_KAFKA_BOOTSTRAP_SERVERS`；源码开发直接运行 JAR时 使用后者或外部 YAML。
- SDK 只有显式设置 `SDK_LOG_REPORT_TRANSPORT=KAFKA` 才会发送 Kafka；HTTP 补报需要保留有效项目鉴权。
- 服务端只有显式设置 `RULE_KAFKA_ENABLED=true` 才会消费 Kafka。Compose 使用 `KAFKA_SERVER_APPLICATION_JSON` 绑定主题到真实 `project_id`；源码 JAR 使用 `SPRING_APPLICATION_JSON` 或外部 YAML。SDK 的项目 ID 必须与绑定一致。
- 主主题、对应的 `<topic>.DLT`、生产者 ACL、消费者组 ACL 和死信写入权限须由 Kafka 管理员提前准备；不能只依赖消息头中的项目编号。

## 环境要求

- 发布包部署需要 Bash、Python 3、unzip、sha256sum、cmp、Docker 和支持 include、extends 的现代 Docker Compose。使用本机 Kibana 时还需要支持 `!reset`。
- 运行依赖包括 MySQL 8.0.17 或更高版本、Redis 与平台 SFTP。上传模型和素材前准备 ClamD。
- 源码构建需要 JDK 17、Maven 3.6+、前端 Node.js 20.19+。AI 运行时另按自身的 engines 声明选择 Node.js。
- 可选 NVIDIA GPU：默认构建使用可移植的 ONNX Runtime CPU 包，不要求 NVIDIA 驱动、CUDA 或 cuDNN；只有使用 `-Ponnx-gpu` 构建 CUDA 版后端时，才需安装与项目 ONNX Runtime GPU 版本兼容的 NVIDIA 驱动、CUDA 和 cuDNN，并确保其动态库在服务进程的 `PATH`/`LD_LIBRARY_PATH` 中。

## 启动与配置

### 数据库与基础设施

首次安装请先使用[离线部署清单](deployment.html#deployment-selector)，按需解压文件并填写 `.env.server`。只有部署独立 SDK 时才需配置 `.env.client`。外部 MySQL、Redis、SFTP 只填写实际连接参数，跳过对应的本机启动命令。

以下两条命令仅供分项目模式使用。统一项目请使用离线清单生成的命令。新建数据库时使用独立凭据，复用已有库时请核对账号权限和备份。

```bash
docker compose --env-file .env.server -f docker/docker-compose.mysql.yml up -d --no-deps --wait mysql
docker compose --env-file .env.server -f docker/docker-compose.redis.yml up -d --no-deps --wait redis
```

#### 复用已经运行的 Compose 容器

如果 MySQL 和 Redis 已由 Docker Compose 启动，不需要再次创建容器。确认端口和健康状态：

```powershell
docker compose --env-file .env.server -f docker/docker-compose.mysql.yml ps
docker compose --env-file .env.server -f docker/docker-compose.redis.yml ps
```

服务端在宿主机上用 Maven 启动时，将 `.env.server` 设置为：

```dotenv
MYSQL_HOST=127.0.0.1
MYSQL_PORT=3306
REDIS_HOST=127.0.0.1
REDIS_PORT=6379
```

如果服务端也运行在同一个 Compose 网络内，使用 Compose 服务名：

```dotenv
MYSQL_HOST=mysql
MYSQL_PORT=3306
REDIS_HOST=redis
REDIS_PORT=6379
```

以下命令适用于宿主机开发，先确认外部服务地址可从该主机访问。

```powershell
cd rule-engine-server
mvn spring-boot:run
```

`MYSQL_HOST`、`MYSQL_PORT` 由 `application.yml` 读取；Redis 已通过 `REDIS_HOST`、`REDIS_PORT` 读取。不要在 `.env.server` 中写入 Spring 风格的 `${NAME:default}` 表达式，因为 Docker Compose 会把它解析为非法模板；`.env.server` 中应使用已经展开的实际值。

### 数据库结构自动升级

上传更新包后照常更新并重启 server；默认 `SPRING_SQL_INIT_MODE=always`。每个 server 在同一个 MySQL 连接上获取目标库的命名锁（最多等待 120 秒），读取 JAR 内的 `sql/schema.sql`，通过会话临时表让当前 MySQL 归一化列和索引定义，再与当前库实际比较。不创建影子数据库，不扫描或修改业务配置中的外部数据源。即便包版本没变，也会发现后来丢失的列或索引。

| 差异 | 启动行为 |
|---|---|
| 缺表、可空列、有默认值的必填列、生成列、索引或外键 | 按依赖顺序补齐。先建表和键，后加外键；唯一键和外键由 MySQL 校验已有数据。 |
| 同类型变长字段扩容、整数或文本类型安全扩容、兼容的小数精度、默认值、中文注释、可空性、普通或同为唯一的索引定义 | 同表变更合并为一条 ALTER；收紧可空性前检查有没有 NULL。只接受能够无损执行的修改。 |
| 实际库中多出的表、列和自定义索引 | 保留，不猜测删除或重命名；只有明确识别的历史兼容规则例外。 |
| 缩短字段、非空表新增无默认值的必填列、不同生成表达式、主键替换、索引唯一性切换、同名外键改义、字符集/显式排序规则或分区布局改变 | 停止启动，日志指出对象。先停写、备份，在维护窗口完成数据核对和显式迁移，再重启。不要通过放宽 MySQL 严格模式、关闭外键检查或设为 `never` 来跳过修复。 |

结构复核通过后才执行系统常量、视图与原有业务初始化。旧库的历史数据回填应按实际数据与源版本单独评估。常规启动流程见[数据库初始化说明](../rule-engine-server/src/main/resources/sql/README.md)。分区表在新库按 schema 创建，已有库核对 HASH 或 RANGE 的键、数量及边界，不自动搬迁审计行。正式升级前应备份数据库：多条 MySQL DDL 不共享一次回滚，失败后已经成功的步骤保留；解决原因再启动会重新比对，只做剩余差异。

运行账号在**当前业务库**除原有表/索引/视图及业务读写权限外，还需 `CREATE TEMPORARY TABLES` 和建立外键的 `REFERENCES`。未显式指定排序规则的表沿用目标库该表已有的同字符集排序规则。使用 MySQL 8 的严格模式、外键/唯一性检查和标准 MySQL 引号转义方式。自定义替换 Spring schema 资源的部署沿用自定义脚本兼容流程；自动比对的权威来源是发布包内的 schema。

在已整理的外层部署目录查看日志（替换为实际 Compose 项目名）：

```bash
docker compose --project-name tianshu-server --env-file config/.env.server -f docker/docker-compose.server.yml logs --since 30m server | grep -F '[SchemaUpgrade]'
```

日志包含目标库、schema SHA256、计划数、执行对象/动作、耗时和已成功的 DDL 数。重复启动时 `planned=0`、`applied=0` 表示受管业务表结构已经符合要求。遇到重复键、孤儿外键或权限不足，会给出失败步骤、SQLState 和 MySQL 错误码。通过发布包的 `deploy.py` 更新时，本次健康检查结束后还会将结构日志保存到该次备份目录的 `schema-upgrade.log`，即使启动失败也会尝试归档。升级大表时为 DDL 预留维护窗口和健康检查时间。

服务端默认使用 classpath 的 `schema.sql` 初始化结构和系统常量。统一项目按[衡枢真信演示步骤](deployment.html#credit-demo)操作。只有使用完整单机 full 拓扑的演示环境才从根目录运行 `docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml --profile example-data run --rm --build example-data-import`。入口加载两个样例项目的 SQL 并按目标环境编译发布、生成和校验凭据。独立 MySQL 模式、账号权限与调用示例见[样例导入说明](../docker/rule-engine-mysql/README.md)。

### 后端

在仓库根目录准备 `.env.server`，核对 MySQL、Redis、平台 SFTP 和主密钥。以下启动命令用于源码开发。

Windows 本机如果 JDK 默认 Unix Domain Socket 临时目录导致 Redis/Lettuce 健康检查出现 `Unable to establish loopback connection`，先为本次进程指定工作区目录，再启动后端：

```powershell
$env:JAVA_TOOL_OPTIONS='-Djdk.net.unixdomain.tmpdir=$env:TEMP'
cd rule-engine-server
mvn spring-boot:run
```

这是本机 JDK 临时目录兼容性配置，不应替代生产 Redis、网络和 readiness 检查。

```bash
mvn clean install -DskipTests
cd rule-engine-server
mvn spring-boot:run
```

以上命令构建并启动 CPU 版，适用于没有 NVIDIA GPU/CUDA 的机器。需要 CUDA 推理时，构建和启动必须使用同一个 Maven Profile：

```bash
mvn clean install -Ponnx-gpu -DskipTests
cd rule-engine-server
mvn spring-boot:run -Ponnx-gpu
```

GPU 构建完成后，可在仓库根目录执行真实 CUDA 诊断。诊断直接使用启动进程的 `PATH`，不需要额外传入 CUDA/cuDNN 目录：

```powershell
mvn "-Ponnx-gpu" "-Dtianshu.cuda.diagnostic=true" "-Dtest=CudaEnvironmentDiagnosticTest" "-Dsurefire.failIfNoSpecifiedTests=false" -pl rule-engine-server -am test
```

诊断通过后使用同一 `onnx-gpu` Profile 启动服务，并在模型管理页面将目标 ONNX 模型的执行设备显式设置为“GPU（CUDA）”。仅启用 GPU Profile 不会自动修改已有模型的 CPU/CUDA 配置。

后端启动时会将当前目录的 `.env.server` 和上级目录的 `.env.server` 作为可选配置源读取：在仓库根目录运行 JAR 时读取 `./.env.server`，在 `rule-engine-server` 目录运行 `mvn spring-boot:run` 时读取 `../.env.server`。操作系统环境变量和命令行参数的优先级高于 `.env.server`，因此生产环境仍应通过 Secret/KMS 注入真实凭据；缺少必填密钥时，现有安全校验仍会拒绝启动。关键配置如下：

| 配置 | 要求 |
|------|------|
| `MYSQL_USERNAME` / `MYSQL_PASSWORD` | 必填；生产使用仅具备 `rule_engine` 所需权限的独立账号 |
| `REDIS_PASSWORD` | 必填；与 server 和 SDK 实际连接的 Redis 实例一致 |
| `RULE_AUTH_MASTER_KEY` | 必填；至少 32 位的私有随机密钥，生产通过 Secret/KMS 注入 |
| `CORS_ALLOWED_ORIGIN_PATTERNS` | 模板默认 `*`；生产建议配置精确 HTTPS 域名/IP来源 |
| 会话 Cookie | 按请求协议自动设置 Secure；通过 Nginx Proxy Manager 的 HTTPS 域名和 HTTP IP+端口均可登录 |


ONNX 神经网络模型可在“模型管理”中逐个选择 CPU 或 CUDA，并配置 GPU 设备号、显存上限、显存扩展策略、cuDNN 卷积算法搜索和默认 CUDA 流。CPU 版后端即使读取到历史 CUDA 配置也会自动回退 CPU，不影响服务启动；CUDA 版后端会实际检查 CUDA 共享库及其依赖是否可加载。服务按“模型文件内容 + 运行配置”缓存推理会话；开启“启动预加载”后会在服务启动阶段创建对应 CPU/CUDA 会话。配置 CUDA 的模型在 GPU 会话初始化或推理失败时会自动重试 CPU，CPU 成功后同一服务进程内后续调用会直接使用 CPU；修复 GPU 环境后需重启服务以重新尝试 CUDA。YuNet 人脸检测同样通过 ONNX Runtime 执行，OpenCV 仅保留图片解码、缩放和检测结果后处理。

模型文件、测试参数和执行并发受服务端上限保护：常规模型 `RULE_MODEL_MAX_FILE_SIZE_BYTES` 默认 256 MiB，[Python 模型包](python-model-packages.md)单独使用 `RULE_PYTHON_MAX_FILE_SIZE_BYTES`，默认 1 GiB，`RULE_MODEL_MAX_TEST_PARAMS_BYTES` 默认 1 MiB，`RULE_MODEL_EXECUTION_PARALLELISM` 默认 8，`RULE_MODEL_EXECUTION_QUEUE_CAPACITY` 默认 256，`RULE_MODEL_MAX_CONCURRENT_PER_MODEL` 默认 8。队列或单模型并发达到上限时返回 503/`THROTTLED`，可通过模型运行时能力接口观察活动数、队列深度和完成数。

模型运行时当前使用 JPMML Evaluator Metro 1.7.7 和 ONNX Runtime 1.26.0。PMML 输入字段按模型声明精确匹配，不自动转换大小写、驼峰或下划线；PMML/ONNX 缓存键均包含模型内容或运行配置，替换文件后不会继续复用旧模型。本项目已选择以 AGPL-3.0 开源方式交付 JPMML：凡对外提供包含 JPMML 的制品或网络服务，都必须同步提供与运行版本一致的完整 Corresponding Source、许可证和重建材料，详见 [THIRD_PARTY_LICENSES.md](../THIRD_PARTY_LICENSES.md)。

#### 模型原件、上传检测与热加载

模型上传和替换保留原始文件名、长度和 SHA-256 摘要。模型与文件元数据按项目关联，版本快照引用冻结包。迁移时核对目标环境的扫描能力和文件可用性，详见[离线迁移、模型文件与 Python 环境](offline-transfer-files-python.md)。

模型与台账素材共用 ClamD INSTREAM 扫描器。通过 `UPLOAD_ANTIVIRUS_HOST`、`UPLOAD_ANTIVIRUS_PORT`、`UPLOAD_ANTIVIRUS_TIMEOUT_MS` 连接受信内网扫描服务，兼容原有 `LEDGER_ANTIVIRUS_*` 配置。ClamD 的流大小、单文件和扫描上限须覆盖允许的模型大小，开启超限告警并更新病毒库。扫描超时、未配置或未明确返回通过时，模型上传失败，可在服务恢复后重传。台账保留待检素材和原有重试入口。模型还会检查文件大小、格式和内容，ONNX 使用内嵌权重，PMML 禁用 DTD 和外部实体。扫描结果无法保证检测出所有未知威胁。

启动时使用已有的 `preloadOnStartup` 配置定位已发布版本。审批事务提交后，当前节点与通过 Redis 接收通知的其他 server 节点按模型 ID 和已发布版本预热 ONNX 会话或 PMML evaluator。全局 `RULE_MODEL_PRELOAD_ON_PUBLISH` 默认为 `true`，可在模型配置中用 `preloadOnPublish` 单独覆盖。关闭预热的模型仍可在调用时加载；已运行的请求和固定历史版本继续使用各自的内容摘要。文件字节缓存预算由 `RULE_MODEL_FILE_CACHE_BYTES` 设置，默认 128 MiB。缺失文件和摘要错误会报告失败；热加载失败记录模型 ID 和版本，可恢复文件后重试或重启。

模型原件、冻结模型制品和台账素材统一存入平台 SFTP。所有 server 和导入器连接同一主机，数据库保存元数据、权限和不可变文件引用。旧模型卷可通过 `RULE_MODEL_STORAGE_DIRECTORY`（Compose 为 `MODEL_FILES_MOUNT`）提供给迁移节点。[独立 SFTP 部署与升级](../docker/README.md#启动独立-sftp)

历史内联数据和旧卷引用由 `java -jar server.jar --migrate-model-files` 迁移。先停写，备份管理库和旧卷，并用独立库验证恢复。迁移节点必须能访问真实扫描器和原有文件；迁移后在未挂载旧卷的节点验证原件和固定版本摘要，再切流量。旧 JAR 回滚应使用迁移前的匹配备份。[共享文件库与压缩实测](model-ledger-storage.md)

### 前端

```bash
cd rule-engine-web
npm ci
npm run dev
```

开发访问地址为 `http://localhost:9090/`，`/api` 会代理到 `http://localhost:8080`。

在仓库根目录 `.env.server` 中设置以下配置，可统一修改后端和前端开发端口：

```dotenv
SERVER_PORT=8081
VITE_PORT=9091
```

修改后重启后端和 `npm run dev`，访问 `http://localhost:9091/`，`/api` 会自动代理到 `http://localhost:8081`。未配置时仍使用后端 `8080`、前端 `9090`；前端端口被占用时会直接报错，不会自动切换端口。

后端运行在其他地址时，可额外设置 `VITE_DEV_PROXY=http://后端地址:端口`，该配置优先于 `SERVER_PORT` 推导的地址。系统环境变量优先于 `.env.server`。这些配置不会改变生产静态站点的监听端口，生产前端仍需配置 Nginx 或容器端口映射。

前端生产静态服务器需要保留 `dist/vs/` 下的 Monaco 资源，并将 AMD loader 生成的资源标识 URL 重写后再读取静态文件：`/vs/css!vs/<path>` 映射到 `/vs/<path>`，`/vs/nls!vs/<path>` 映射到 `/vs/<path>.js`（已有 `.js` 后缀时不重复添加）。若静态服务器不支持此重写，规则设计器、SQL 和 JSON 编辑器会出现资源 404，页面控制台会报 Monaco 加载错误。

未设置 `CORS_ALLOWED_ORIGIN_PATTERNS` 时，后端默认允许所有来源（`*`）；生产环境建议显式填写实际 HTTPS 域名/IP，多个来源用英文逗号分隔。会话 Cookie 会根据请求协议自动决定是否附加 `Secure`，不需要额外配置。


## 二、Docker 构建与上传

开发机在仓库根目录执行；Maven 和前端依赖在 Docker 内构建，默认使用 ONNX CPU 包。

```bash
node scripts/package-deployment.mjs --with-tests
```

输出 `output/tianshu-deployment-时间戳.zip` 和 `.zip.sha256`；包内包含 JAR、前端 dist、Compose、对应源码、许可证与逐文件校验清单。`--with-tests` 运行后端测试、前端 lint 和单元测试。运行基础服务的目标机无需 Maven 或前端构建工具，须准备所选镜像。AI 运行时另按上文部署。

### 已有安装的日常更新

将本次 ZIP、同名 `.zip.sha256` 和安装脚本放在原安装目录。先核对布局、备份数据库、SFTP、配置和主密钥，再在维护窗口运行下列命令，将文件名换为实际包名。

```bash
bash install-release.sh 本次发布包.zip
```

统一项目使用现场 `docker/compose.yaml` 和原模块文件。共享布局使用 `config/` 内的生效配置和 `deploy-prod/current`，外层旧环境文件仅作备份。脚本保留原项目名、网络、端口和卷。更新会重启应用，新增挂载或网关规则需单独核对。离线 Python 镜像按清单追加 `--python-offline`。旧目录整理单独执行 `--adopt-layout`。应用回退不会撤销数据库变更，详见[服务器部署与升级](server-upload.md)。

## 三、Docker Compose 启动

### 新安装使用统一项目

以下示例仅在 MySQL、Redis 和平台 SFTP 均由外部提供时使用。将清单下载的 `compose.yaml` 放入 `docker/`，按清单将 `env.server` 安装到根目录的 `.env.server`。保留原模块文件与空的 `docker/build.env`。已选择本机依赖时先按清单启动相应组件。

```bash
docker compose --env-file .env.server -f docker/compose.yaml config --services
docker compose --env-file .env.server -f docker/compose.yaml up -d --no-deps --wait server
docker compose --env-file .env.server -f docker/compose.yaml up -d --no-deps --wait web
docker compose --env-file .env.server -f docker/compose.yaml ps --all
docker compose --env-file .env.server -f docker/compose.yaml logs --tail 100 server web
```

### 既有分项目部署

按原项目名和挂载执行。以下先启动服务端，只有单独部署 SDK Runtime 才运行最后两条命令。外部 MySQL、Redis、平台 SFTP 均须从容器可达。

```bash
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml config --quiet
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml up -d --scale server=2 --wait --wait-timeout 300
docker compose --project-name tianshu-client --env-file .env.client -f docker/docker-compose.client.yml config --quiet
docker compose --project-name tianshu-client --env-file .env.client -f docker/docker-compose.client.yml up -d --wait --wait-timeout 300
```

直接调用 Server API 的业务可以跳过 SDK。完整单机、独立 Kafka 及外接数据库方案见 [Docker 部署](../docker/README.md)，不要同时启动不同方案占用同一端口。

## 四、前端与 Nginx Proxy Manager

web 从 `RUNTIME_DIR/dist` 挂载前端，同时在 `FRONTEND_PORT` 提供控制台、在 `SERVER_PUBLIC_PORT` 提供集群 API 入口。两个 server 仅在容器网络内监听 8080，由 web 的 Docker DNS upstream 动态发现和均衡请求。

NPM 沿用现有服务器 IP 和控制台宿主机端口，管理域名、HTTPS 和证书；同域 `/api/` 已有代理。不要修改宿主机 Nginx、UFW、Fail2ban 或现有安全组。Monaco 资源与压缩/缓存规则已包含在 `docker/nginx/default.conf` 中，首次部署时安装，普通更新保留；版本确有兼容变更时单独说明。

```bash
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml exec -T web nginx -t
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml ps -a
```

## 五、多节点与就绪检查

控制台使用 Spring Session Redis 共享会话。所有 server 必须连接相同 MySQL、Redis 和平台 SFTP，使用相同 `RULE_AUTH_MASTER_KEY` 和 `SESSION_REDIS_NAMESPACE`；web 当前采用 `least_conn`，无需节点本地会话粘性。规则推送、鉴权与跨节点执行保护同样依赖共享 Redis。

```bash
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml exec -T server wget -qO- http://127.0.0.1:8080/actuator/health/readiness
docker compose --project-name tianshu-server --env-file .env.server -f docker/docker-compose.server.yml logs --tail 100 server web
```

`ps -a` 应显示配置的全部 server 副本均 healthy，单次 exec 只抽查一个副本。readiness 检查 MySQL、Redis、模型与规则预热；失败时先查看日志并恢复依赖，不要绕过检查或将节点接入流量。

应用升级使用 `up -d --force-recreate` 重新读取挂载制品和配置，可能同时重启两个副本，不承诺零停机。启动成功后通过浏览器验证登录、项目、设计器、规则测试与执行日志，再由调用方验收真实鉴权、规则同步和执行。

每个 server 副本就绪后会使用业务客户端检查连接，每项检查结束 30 秒后再检查。搜索 server 标准日志中的 `基础组件连接失败` 或 `component=clamd` 可定位故障。首次成功、恢复和未启用记为 INFO，失败及错误类型变化记为 WARN。若启动未到达就绪阶段，同一日志中可查看 Spring 启动异常、MySQL 错误码或 SFTP 认证错误。

| 组件 | 启用条件和检查方式 |
|---|---|
| MySQL、Redis、默认 SFTP | 复用管理库连接池、Redis 连接工厂和已校验主机指纹的 SFTP 会话，分别执行 JDBC 校验、PING 和托管目录属性读取 |
| ClamD | 配置上传扫描地址（可继承台账扫描地址）后检查 PING/PONG |
| Elasticsearch | 启用日志检索后，使用引擎身份查询认证信息。无认证的部署检查 ES 版本响应 |
| Kibana | 启用日志检索并配置 `KIBANA_PUBLIC_URL` 后，使用 Discover 的 API 地址和凭据读取数据视图列表 |
| Python Runtime | 对 `RULE_PYTHON_ENDPOINTS` 的每个节点分别使用管理凭据调用只读 gRPC 接口 GetProfiles |

## 业务系统 SDK 集成

外部客户直接调用 Server API，接口与字段文档从项目「API」按钮下载。衡枢真信的 [OpenAPI 示例](java-service-integration.html#example)直接发送合成申请，同时带上 `X-Auth-Code: CREDIT_HTTP` 和 `X-Rule-Api-Key`。以下配置属于可选 Java SDK `rule-engine-client-sdk`，本地执行时才需要 Redis 和规则同步。

从业务 HTTP 接口到引擎结果返回的完整示例、全局规则关联、多项目客户端及日志开关语义见 [Java 业务服务接入指南](java-service-integration.html)。

业务系统引入 `rule-engine-client-sdk` 后，可继续使用项目原有访问令牌，也可按项目配置账号密码、API Key 或 HMAC-SHA256。非旧令牌方式默认先调用 `/api/rule/auth/token` 换取短期 Bearer Token，再同步或执行规则；标准接口根据凭据识别鉴权配置。

```yaml
rule-engine:
  client:
    server-url: ${RULE_SERVER_URL}
    app-name: credit-service
    project-id: ${CREDIT_PROJECT_ID}
    project-code: HENGSHUCREDIT
    auth-type: API_KEY
    api-key: ${CREDIT_API_KEY}
    api-key-placement: HEADER
    api-key-parameter-name: X-Rule-Api-Key
    server-side-execution: true
    http-timeout-ms: 30000
    trace-enabled: false
    log-report-enabled: false
```

本地执行使用项目鉴权时，`project-code` 是项目级实时推送和项目函数隔离的路由键，必须与服务端项目编码完全一致；`app-name` 只标识调用应用。使用 server 配置的 Ed25519 全局鉴权时，客户端改用 `auth-type: GLOBAL_KEY` 和私钥，不设置 `project-code`，本地执行时 SDK 的 `/sync/all` 和 `/sync/functions/all` 会同步全部已发布规则与启用函数，并订阅所有规则 Redis 频道。使用全量同步时需启用本地纯计算模式并连接同一 Redis。项目级调用应在业务服务限定允许执行的规则。

```yaml
rule-engine:
  client:
    server-url: ${RULE_SERVER_URL}
    app-name: global-rule-service
    auth-type: GLOBAL_KEY
    global-key-id: default
    global-private-key: ${RULE_GLOBAL_PRIVATE_KEY}
```

以下仅适用于另行配置的 Basic 凭据。衡枢真信自带的 CREDIT_HTTP 使用 API Key。账号密码方式示例（默认 Token 有效期 2 小时、失效后宽限 10 分钟，均可在项目鉴权配置中调整）：

```yaml
rule-engine:
  client:
    server-url: ${RULE_SERVER_URL}
    app-name: credit-service
    project-code: HENGSHUCREDIT
    server-side-execution: true
    auth-type: BASIC
    username: ${CALLER_USERNAME}
    password: ${CALLER_PASSWORD}
    token-exchange-enabled: true
    token-refresh-ahead-seconds: 60
```

API Key 使用 `auth-type: API_KEY` 并配置 `api-key`、`api-key-placement`（`HEADER` 或 `QUERY`）和 `api-key-parameter-name`；HMAC 使用 `auth-type: HMAC_SHA256` 并配置 `access-key` 与 `hmac-secret`。Java Builder 分别提供 `basicAuth(...)`、`apiKeyAuth(...)` 和 `hmacAuth(...)`。

HMAC 请求固定携带 `X-Rule-Access-Key`、`X-Rule-Timestamp`、`X-Rule-Nonce` 和 `X-Rule-Signature`。签名值为以下标准串使用 HMAC-SHA256 计算后的小写十六进制结果；Query 使用原始编码串，请求体使用原始字节。下面每行代表一个字段，字段之间使用 LF（换行符）连接，最后的 `NONCE` 后不再追加换行符。全局 Ed25519 请求对应携带 `X-Rule-Global-Key-Id`、`X-Rule-Global-Timestamp`、`X-Rule-Global-Nonce` 和 Base64 编码的 `X-Rule-Global-Signature`，使用同样的标准串由配对私钥签名。

```text
HTTP_METHOD
REQUEST_URI
RAW_QUERY
SHA256_HEX(REQUEST_BODY)
UNIX_TIMESTAMP_SECONDS
NONCE
```

SDK 调用已发布规则时，`requestMap` 直接包含项目文档中的业务字段，服务端执行模式会组装标准请求。

```java
RuleResult result = ruleEngineClient.execute("CREDIT_ADMISSION", requestMap);
```

下列同步行为仅适用于本地纯计算模式。

- 启动时通过 HTTP 同步规则和函数，再建立 Redis 订阅。授权失败会中断启动。成功的全量响应替换远端快照，失败的响应保留旧缓存。
- 项目客户端订阅 `rule:push:{projectCode}` 和 `rule:push:broadcast`，规则及函数变化后增量刷新。缓存未命中时可按规则编码单条拉取。
- 同名远端函数按“当前项目 PROJECT → GLOBAL”解析；删除项目函数后自动回退同名 GLOBAL 函数，删除 GLOBAL 函数不会删除仍存在的项目函数。HTTP 成功快照与 Redis 删除消息都会真正撤销已删除函数，不需要重启业务应用。
- 如果规则依赖 API 变量、数据库变量或名单变量，必须开启 `server-side-execution: true`，或直接调用服务端接口 `POST /api/rule/sync/execute/{ruleCode}`。这些外部变量只在服务端通过 `VariableSourceResolver` 解析，本地 SDK 不会直连外部 API、数据库或名单库。

### 鉴权与日志上报

- SDK 在 Token 到期前 60 秒自动续期；续期失败时继续使用旧 Token，直到其宽限期结束。
- 仅本地执行启用上报且没有外部 `ExecutionLogReporter` 时，日志通过有界 HTTP 队列异步上报，不阻塞规则结果；达到 `log-batch-size` 立即发送，否则最多等待 `log-flush-interval-ms`。队列达到 `log-buffer-size` 后采用 drop-newest 并记录丢弃计数/告警；HTTP 或业务响应失败最多尝试 3 次，最终失败记录批次和日志计数。
- `RuleEngineClient.close()` 会在有界等待内冲刷自己创建的 HTTP reporter；规则结果不会因 reporter 抛错而改为失败。应用提供的外部 reporter 生命周期归应用容器管理，客户端不会替它启动或关闭。
- `trace-enabled` 控制本地及服务端执行的表达式追踪，默认 true；直接 HTTP 调用通过顶层 `traceEnabled` 字段控制。关闭后仍保留 traceId 和服务端基础执行日志。
- 服务端持久化追踪默认不限制大小；通过 `RULE_TRACE_MAX_PERSIST_BYTES` 设置为正数后，超过上限的日志保存截断标记和原始大小，请求结果及内存中的本次追踪不受该持久化上限影响。
- `log-report-enabled=false` 禁止 SDK 本地日志上报，包括自定义、HTTP 和 Kafka reporter；不关闭服务端基础日志、鉴权审计或计费。开启上报时 Spring 容器中的自定义 `ExecutionLogReporter` 优先；内置通道默认 HTTP，Kafka 需显式设置 `log-report-transport: KAFKA`。服务端需启用 Kafka 消费并将主题绑定真实项目 ID；完整配置、失败补报和旧版迁移见 [Kafka 执行日志上报](kafka-execution-logs.md)。

查看完整凭据需要相应授权。长期凭证在数据库中使用 AES-GCM 可逆加密存储；启动服务前必须通过 `RULE_AUTH_MASTER_KEY` 配置至少 32 位的独立主密钥并妥善保管，未配置或使用公开开发密钥时服务会拒绝启动。服务根据主密钥稳定生成当前密文版本 ID，历史 `v2` 密文仍可使用同一主密钥解密。所有节点必须使用相同的 `RULE_AUTH_MASTER_KEY`。访问审计记录所有受保护接口调用；只有实际规则执行进入计费，计费明细可区分 `authCode` 和 `tokenCode`，按日汇总到鉴权配置维度。

## 计费汇总币种升级与历史重建

计费日汇总按原始币种分别统计。同一天、同一计费对象和鉴权配置下的 CNY 与 USD 会产生两条汇总，金额和调用次数各自对应原始明细。

升级后，服务启动时依据包内 schema 为 `rule_billing_summary.uk_billing_summary_key` 加入 `currency`。旧索引通过一条 `ALTER TABLE` 替换，已符合要求的索引保持原状。启动迁移只调整约束，不改写计费明细，也不自动重算历史日期。

如果旧版本曾在同一天更改计费项币种，需要重建受影响日期：

1. 在“账单管理 → 计费明细”核对该日期、计费编码和鉴权配置，分别统计每种币种的金额与调用次数。
2. 进入“计费汇总”，在右侧“选择日期”输入框中选择对应日期，点击“刷新汇总”。不填日期时刷新当天。
3. 等待页面显示“汇总已完成”，再按相同计费编码查询，确认各币种分别显示，金额与步骤 1 的明细一致。重复刷新不会把金额再次累加；服务端处理失败时事务回滚，原汇总保留。

刷新现在提交持久后台任务，立即返回任务 ID。页面显示等待、运行、完成或失败，离开页面后任务继续；重新进入“计费汇总”并选择原日期可恢复进度。进度查询失败时点击“重试查询”，不会重新发起汇总。任务处理失败后可重新点击“刷新汇总”。

同一日期正在等待或运行时，多人、多个节点的重复提交共用该任务；成功后再次刷新会创建新任务，纳入后续到达的明细。数据库事务以一次查询的一致快照聚合并原子替换当天汇总，读取者在完成前仍看到上次成功结果；不同币种与鉴权配置保持分组。运行进程终止后，数据库回滚未提交替换，存活或重启的节点恢复未完成任务。

服务启动会创建 `rule_billing_summary_task` 与 `rule_billing_summary_lock`。每节点同时运行一个汇总任务，数据库聚合语句设置 120 秒超时；不再把全天明细加载到 Java 内存。固定本机样本已验证 128 MiB Java 堆下处理 100 万条明细及 2 万分组，部署库的磁盘、索引、并发执行压力和长时间稳定性仍需按实际业务验收。实现采用 `READ COMMITTED` 使 `INSERT ... SELECT` 的来源查询使用一致读取，避免给账单明细加共享间隙锁；锁语义依据 [MySQL 官方说明](https://dev.mysql.com/doc/refman/8.0/en/innodb-locks-set.html)。

管理接口 `POST /api/rule/billing/summary/refresh` 的响应现为任务信息，包含 `taskId`、`summaryDate`、`status`；不能把初始响应当作完成结果。通过 `GET /api/rule/billing/summary/refresh/{taskId}` 查看该任务，或 `GET /api/rule/billing/summary/refresh?summaryDate=YYYY-MM-DD` 查询该日最新任务；只有 `SUCCEEDED` 的 `summaryCount` 和 `recordCount` 是本次完成统计。前后端应一起升级，提交继续要求 `billing:edit`，进度查询要求 `billing:view`。

## 名单导出、资源选择和审批依赖提示

名单内容导出使用分页查询和流式 Excel 响应，服务端不会先把整个名单加载为实体列表。导出过程会按创建时间和 ID 稳定排序，导出的内容是当前已保存记录，名单变更仍必须通过原审批入口。部署时应为应用临时目录预留 SXSSF 工作文件空间；导出失败或客户端中断时由框架清理临时文件，磁盘配额和超大名单并发导出仍需按生产规模压测。

项目级配置页面的项目选择使用服务端搜索分页，空搜索也只加载一页；编辑已有配置会按项目 ID 回填当前名称。项目编码、项目名称和配置引用继续按 ID 提交，切换项目后页面会清空并重新加载对应规则、目标或字段候选。若权限不包含项目完整管理，选择器只访问项目选项接口，不返回访问凭据。

审批详情中的依赖问题先显示中文资源类型、依赖状态、阻断原因和处理建议，JSON/结构化引用路径仅用于技术定位。`未发布/已停用`、`资源缺失`、`版本缺失`、`版本不可用`、`类型不匹配`和`自引用`都不能通过审批；先按建议修复上游并重新执行预检。资源名称跳转仍受当前账号授权范围约束，不能通过名称替代稳定资源 ID。

## 规则集命中统计升级

服务启动会补充执行日志的统计处理状态与格式版本，创建 `rule_execution_statistics`、`rule_set_statistics_event` 及逻辑统计视图。新日志在原日志的同一事务中提取规则集和规则项；重复上报和执行恢复更新仍以原逻辑日志身份为准，不累加重复统计。统计写入失败会使该次日志事务回滚，由原持久化恢复机制重试。

历史日志由后台线程每批最多处理 10 条，使用行锁和 `SKIP LOCKED` 支持多个节点共同补齐；格式版本为空或低于当前版本的记录会重建，原始追踪不被修改。补齐过程可以中断，已提交批次保留，未提交批次会再次处理。不要通过手工修改格式版本绕过补齐，否则页面可能把缺失统计当作已完成。

执行日志页与看板会说明所选项目、时间范围内尚待补齐、未记录追踪、无法解析及已截断的日志数量。统计值只反映当前可用的规则集追踪，不能把这些缺口解释为零命中；补齐或新增执行后重新查询即可更新。规则集的计数是执行次数，嵌套调用可以在一条根日志中产生多次规则集执行。P95/P99 按精确耗时频次计算，查询不再读取全部原始追踪到 Java 内存。

执行日志及其统计素材遵循当前业务证据永久保留策略，辅助日志清理器不会删除它们。备份恢复应同时覆盖原日志、逻辑身份和两张统计表；统计表可由原始追踪重建，但必须同步重置相应日志的统计格式版本并等待后台补齐，不能仅清空统计表。长期累积数据的存储容量、宽时间范围与并发查询仍需在部署环境验收；单次百万样本不代表多年数据和生产并发已达标。
