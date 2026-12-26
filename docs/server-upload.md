# 共享环境与应用版本部署

**当前实现为重启式更新，会中断应用。** 针对 16 GB / 4 核或更高配置，目标方案采用常驻网关和蓝绿双版本，设计及实施缺口见 [蓝绿部署设计](blue-green-deployment-design.md)。本页命令尚不具备在线切流能力。

## 首次同机安装

在新的 Linux 目录放入本次 ZIP、同名 `.zip.sha256` 和同版 `install-release.sh`。只需运行 `bash install-release.sh 本次发布包.zip --quickstart`，安装器会生成独立凭据、启动本机基础服务和两个 server 副本。打开 `reports/` 中的 HTML 报告查看结果。请先阅读[端口与首次注册](deployment-quickstart.md)，生产多机按[集群部署与滚动更新](deployment-cluster.md)操作。

## 自选组件安装

打开[手册中的离线部署清单](deployment.html#deployment-selector)，或在电脑上打开发布包旁的 **DEPLOY.html**。填写发布包文件名和新的安装目录，逐个选择服务。在「环境配置」中生成新凭据并下载文件，按「部署步骤」核对目录、挂载和命令。下载的环境文件含已填写的值，请妥善保管。先核对清单，确认后自行在服务器执行。无需初始化脚本。

- **外部已有**只在 .env.server 填地址、端口和凭据。默认 MySQL、Redis、SFTP 均外接，不创建这些服务的本机容器、目录或数据卷。
- **本机部署**只添加选中服务所需的文件和独立 Compose 操作。例如只选 SFTP 时保留现有 MySQL 和 Redis 地址。
- **不启用**不加入本次清单。Kafka、ES、Kibana、ClamD、Python 和独立 SDK 按需选择。

仅在隔离的新安装中选择[衡枢真信演示](deployment.html#credit-demo)。使用统一项目、本机 MySQL 和 Redis，启用 ClamD 并核对平台 SFTP 指纹。样例需要在常规启动完成后单独导入。日常更新沿用原数据。

详细文件和目录说明见[从零部署与更新](deployment-quickstart.md#目录与服务选择)。新安装的平铺目录使用根目录 .env.server，只有独立 SDK 需要另配 .env.client。完整 ZIP 请另行保存，便于按需提取文件和对应源码。

## 已有共享目录

以下仅适用于已有共享布局。固定外层目录为 `/root/tianshu-decision-engine`。外层原有 `.env.server`、`.env.client` 只是备份，**不作为启动配置**；当前运行配置来自旧 `deploy-prod` 内的 env。一次性整理后，生效配置放到外层 `config/`，MySQL、Redis、Kafka 和固定部署定义放到外层 `docker/`，内层只管理应用版本。

```text
/root/tianshu-decision-engine/
├── .env.server / .env.client        # 原来的备份，保留不改、不用于启动
├── config/
│   ├── .env.server                  # 从原 deploy-prod 复制的生效配置
│   └── .env.client                  # SDK 生效配置
├── docker/                          # 固定部署定义，普通更新不覆盖
│   ├── docker-compose.server.yml
│   ├── docker-compose.client.yml
│   ├── docker-compose.mysql.yml
│   ├── docker-compose.redis.yml
│   ├── docker-compose.kafka.yml
│   ├── docker-compose.elasticsearch.yml          # ES 单节点
│   ├── docker-compose.elasticsearch.snapshot.yml # 可选的快照仓库挂载
│   ├── nginx/
│   ├── rule-engine-mysql/           # 原配置、数据和日志
│   ├── rule-engine-redis/           # 原配置、数据和日志
│   ├── rule-engine-elasticsearch/   # data/ 索引，logs/ 文件日志，snapshots/ 迁移快照
│   └── rule-engine-kafka/           # 原启动配置；数据继续使用原命名卷
├── deploy-prod/
│   ├── current/                     # 当前运行版本
│   │   ├── server.jar
│   │   ├── runtime.jar
│   │   ├── dist/
│   │   └── BUILD-INFO.txt
│   ├── previous/                    # 上一次成功更新前的完整 current
│   ├── releases/update-XXXXXXXX/    # 新包独立解压目录，含 deploy.py 和运行制品
│   └── history/update-XXXXXXXX/     # 历史备份、失败尝试及更早的 previous
├── legacy/before-layout-XXXXXXXX/   # 一次性整理前的旧 env、文档及源码
├── .deployment-layout.json          # 原项目名、部署文件和服务记录，不含密码
├── tianshu-deployment-版本.zip
└── tianshu-deployment-版本.zip.sha256
```

Compose 自动兼容现代 `docker compose` 与 `docker-compose`，优先前者；要求支持 `config --format json`、`up --wait`，不支持旧 Python Compose v1。服务器需要 Python 3.8+ 标准库和 Docker，无需 Maven、Node.js 或第三方 Python 包。构建入口见 [跨平台发布构建](release-packaging.md)。

## Elasticsearch

外部 ES 仅填写已有的连接和写入凭据，并设置 `ELASTICSEARCH_MANAGED_BOOTSTRAP=false`。外部 Kibana 仅设置访问地址。选择本机 ES 或 Kibana 时才执行清单中对应的部署和授权步骤。如果使用外部 ES 和本机 Kibana，请配置现有的服务令牌，跳过本地授权引导。

已运行天枢的安装先核对 ES 挂载。新装 ES 时，在外层 `docker/rule-engine-elasticsearch/` 准备 `data/` 和 `logs/`，再启动 `docker/docker-compose.elasticsearch.yml`。此前使用命名卷时，先从旧集群制作快照，并在新目录恢复和核对原索引，再启用引擎写入。[ES 部署与迁移步骤](../docker/rule-engine-elasticsearch/README.md)

## 默认文件服务

已有外部 SFTP 时，所有业务节点配置其地址、服务凭据和可信主机指纹即可。选择本机 SFTP 时先按清单独立启动它。已有部署需要合并新 Compose 环境项，并搬迁上一版的上传目录与主机密钥。[独立 SFTP 部署与升级](../docker/README.md#启动独立-sftp)

## 模型与素材上传扫描

含 PMML、ONNX 原件的导入需要每个 server 副本都能访问 ClamD。已有可信内网扫描器时，直接填写该服务的主机和端口。需要随本安装部署扫描器时，将包内的 `docker/docker-compose.clamd.yml` 放到安装目录的 `docker/`。该服务保留病毒库卷，使用引擎现有网络，未发布宿主机扫描端口。

1. 运行 `docker ps --filter label=com.docker.compose.service=server --format '{{.Names}} {{.Networks}}'` 核对当前 server 的网络名。在生效的服务端 env 中将 `ENGINE_NETWORK` 填为同一个网络，`UPLOAD_ANTIVIRUS_HOST` 填为 `upload-clamd`，`UPLOAD_ANTIVIRUS_PORT` 填为 `3310`，`UPLOAD_ANTIVIRUS_TIMEOUT_MS` 填为 `600000`。已有扫描服务使用其实际地址。多套独立安装在同一 Docker 主机上时，请给各自的扫描器设置独立的 `CLAMD_PROJECT`。
2. 平铺安装使用下面的命令启动扫描器。已整理为共享布局的安装，把 `--env-file .env.server` 改为 `--env-file config/.env.server`。独立 Compose v2+ 可使用对应的 `docker-compose` 入口。

```bash
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml up -d --wait --wait-timeout 900 upload-clamd
```

3. 待扫描器健康后，在维护窗口使用本安装的 `install-release.sh` 和发布 ZIP 重建应用，使全部 server 副本读取新环境。沿用原 Compose 项目、覆盖文件和副本数。普通容器 restart 不会更新环境变量。可在每个 server 容器内执行 `printenv UPLOAD_ANTIVIRUS_HOST` 核对实际值。若仍为空，请检查原 server Compose 的 environment 段是否传入上述三个变量，以及最后一个覆盖文件是否改写它们。
4. 返回「离线迁移」重新预检。扫描服务的可用性检查使用小样本，正式写入时仍逐个检测模型原件。扫描器配置为单文件与传输流分别预留 1536 MiB，详见 [Python 模型包大小与部署要求](python-model-packages.md#python-模型包大小与部署要求)。扫描器健康依赖可用的病毒库，请确保首次初始化及后续更新具备获取病毒库的条件。

## 单独启动服务

新安装推荐[统一项目](deployment-quickstart.md#新安装使用统一项目)。打开 DEPLOY.html，选择组件后下载配置。入口保存到 `docker/compose.yaml`，原模块文件与挂载目录不动。以下是仅部署应用时的命令。

~~~bash
docker compose --env-file .env.server -f docker/compose.yaml config --services
docker compose --env-file .env.server -f docker/compose.yaml up -d --no-deps --wait server
docker compose --env-file .env.server -f docker/compose.yaml up -d --no-deps --wait web
docker compose --env-file .env.server -f docker/compose.yaml ps --all
docker compose --env-file .env.server -f docker/compose.yaml logs --follow --timestamps --tail 100
~~~

选择本机 SDK 时，每条命令按顺序指定 `--env-file .env.client --env-file .env.server`。选择本机 Python 时额外指定 `--profile python-runtime`。页面会自动反映这两项选择。不要对同一套服务交替使用独立模块文件和统一入口。

### 更新结果和故障恢复

ZIP 更新在停止旧应用前，使用新版 JAR 从应用网络验证 MySQL 目标库的 `SELECT 1`、Redis 认证和选库、SFTP 主机指纹、服务账号及托管目录。预检容器只挂载只读 JAR。首次安装空库时，本机 SFTP 的认证依赖尚未创建的策略表，建表后再逐副本验证。

| 更新退出码 | 含义与处理 |
| --- | --- |
| 0 | 本次计划内的应用就绪，已配置的七类连接探测通过 |
| 1 | 更新失败。预检失败时旧应用继续运行。替换阶段失败时先核对备份、服务状态和数据库兼容性，再按原版本恢复或修复后重试 |
| 2 | 新应用已运行，部分可选组件降级或待核验。修复后执行 `bash install-release.sh verify all`，全部通过时核验退出码为 0 |

保留安装目录下的 `.deployment-apps.json`。它记录项目名、Compose 和环境文件路径、应用服务及副本数，供移除容器后重建。平铺目录首次执行停机脚本时也会保存应用记录。旧目录整理失败时，脚本恢复原路径后依次尝试启动原服务，逐项列出恢复异常并保留最初的错误。

已有分项目或 full 部署按原项目名、原 Compose 文件及原环境配置运行。已整理布局使用 config/ 下的 env。只有旧部署在明确增加本机依赖时才使用兼容的 `--with` 参数。统一项目更新不自动补齐服务或覆盖清单。需要合并旧项目时单独安排[迁移与回退](deployment-quickstart.md#已有部署迁移)。可用 `bash install-release.sh verify all` 核验本安装已部署组件。

`verify` 只读检查，不重建容器。它读取当前安装实际使用的 Compose 项目、环境文件和覆盖文件，检查每个副本的状态、实际环境、网络和宿主机端口，并在对应容器执行 MySQL 应用账号查询、Redis 认证 PING、Web 首页及上游 readiness、Python 管理 RPC 等只读探测。server 列出 Kafka、ES、Kibana、ClamD 和 Python 的功能开关；脚本通过 `docker exec` 读取每个 server 容器的 `/tmp/tianshu-component-checks.json`。快照仅含组件标识、状态和检查时间。启用项每轮结束 30 秒后复查。早于本次启动、超过 90 秒、节点缺失或与配置不符的结果均无法通过核验。旧版本日志只供定位，独立核验在缺少实时快照时返回失败。实际订单、Kafka 消费和计费链路仍需使用已授权的业务用例验收。发布完成后建议执行 `bash install-release.sh verify all`，发现配置漂移时先修正生效 env，再重试发布。

### Kibana 入口和读者验收

在安装根目录执行。`verify all` 对随包 HTTP Elasticsearch 读取集群健康和索引状态，红色集群、主分片不可用、Kibana 或安全索引读写受限会返回失败。单节点仅缺少副本时允许黄色状态。首次登录前用户配置索引可能尚未创建，工具会提示当前检查范围。

~~~bash
bash install-release.sh verify es kibana
bash install-release.sh verify kibana --public
bash install-release.sh verify kibana --login
~~~

仅对本机已部署的服务点名。`--public` 从运行脚本的主机检查 `KIBANA_PUBLIC_URL` 下的状态、入口跳转和登录页面。`--login` 额外在终端输入专用读者凭据，建立一次真实会话并验证默认空间中的订单历史。远程登录需要 HTTPS，允许本机回环 HTTP。凭据和会话只在本次进程中使用。此检查适用于随包 Kibana 8.17 的 basic 登录，需先让 server 准备好 Discover 保存对象。

### 发布空间与历史归档

安装脚本在解包前比较归档展开大小和发布目录可用空间。新包在复制前按实际文件系统汇总新制品暂存及旧版备份，空间不足时会在停服前退出。上传的 ZIP 已占用空间，估算中只额外计算待写入内容。85% 为容量提醒线，ES 实际水位由集群设置决定。

~~~bash
bash install-release.sh archive
bash install-release.sh archive --output /mnt/backup/tianshu-history.tar
~~~

第一条列出可归档的旧解包和备份目录及源文件总量。第二条将它们写入指定的新 tar，核对脚本输出的 SHA256 后，再按现场保留策略处理原件。请使用可写的独立备份盘和新文件名，历史包可能含私有配置。当前与上一版应用目录、授权器指向的版本、最近一次解包和最近一次备份均排除在候选范围外。归档本身保留源文件。

### 授权和服务启动排查

| 现象 | 处理 |
| --- | --- |
| `ES 缺少写入用户名和密码` | 根据错误里的生效环境文件路径，填回原 `RULE_SEARCH_USERNAME` 和 `RULE_SEARCH_PASSWORD`，或原 `RULE_SEARCH_API_KEY`。首次开通使用独立写入身份。 |
| `缺少已校验的 ES 授权器` | 用同版完整 ZIP 校验并登记入口。外部 ES 仅核对已有写入账号。本机授权任务见部署清单。 |
| Kibana 连接 ES 失败 | 同机随包部署先启动 ES 并等待授权成功。复用已有 ES 时核对容器可达的 `KIBANA_ELASTICSEARCH_URL` 和实际 Docker 网络。 |
| ES 容器健康，Security API 持续返回 `503` | 安装器会在短暂恢复时重新核对现有授权。超时后检查集群健康、`.security` 主分片和数据盘空间，再用原命令重试。 |
| Kibana 宿主机端口被占用 | 根据安装器报告定位占用容器。若是原 Elasticvue 且需要复用该端口，只停止该网页服务，再启动 Kibana。 |
| 内部健康而外部访问 502 | 查看实际端口映射、NPM 共享网络和代理上游。修改端口或网络后按现场 Compose 重建 Kibana，再执行 `verify kibana --public`。 |
| 登录页可打开，登录返回 500 | 检查 `.security-profile-8` 和会话索引的主分片、写入锁及磁盘水位。分片恢复后执行 `verify kibana --login`。 |
| Python 构建提示 `proxyconnect` 或无法访问镜像仓库 | 核对 Docker/BuildKit 代理。可在联网构建机准备并校验同版镜像，在生产使用已导入镜像，追加 `--python-offline` 启动。 |

## 停止部署

将与发布包一同提供的 `compose-down.sh` 放在安装目录，在该目录运行 `bash compose-down.sh --dry-run` 可查看目标项目和服务。运行 `bash compose-down.sh` 停止并移除 server、web 及已部署的 SDK 容器。需要同时关闭本安装管理的 MySQL、Redis、Kafka 等服务时，使用 `bash compose-down.sh --all`，也可加 `--dry-run` 预览。两种模式均保留数据卷和宿主机文件。停机脚本优先使用 `docker compose`，也支持独立的 `docker-compose` v2+。对于只能整组执行 `down` 的旧版 v2，脚本按选定服务执行 `stop` 和 `rm --force`，保留网络。

## 已有部署的日常更新

在原安装目录上传新 ZIP 和同名 `.zip.sha256`，保留现场配置与数据，并替换命令中的包名。

```bash
cd /root/tianshu-decision-engine
bash install-release.sh tianshu-deployment-具体版本.zip
```

入口先校验指定 ZIP，再调用这次包内的 `deploy.py`。解压暂存目录保留完整发布包文件，与生效的 docker/ 分开管理。只读取到外部地址不会触发本机组件安装。已有安装按原项目名和副本数更新 JAR 与前端。平铺目录读取根目录的有效 env，已整理布局读取 `config/`。可选变量和对象由生效 env 中的 `RULE_ENGINE_INITIAL_DATA_ENABLED` 控制。仍在使用强制关闭该开关的旧版入口时，可用本次随包脚本替换一次。

入口为本次运行启用 `SPRING_SQL_INIT_MODE=always`。server 根据新包中的 `schema.sql` 自动检查目标库。更新前请备份数据库并确认应用账号有 `CREATE TEMPORARY TABLES` 和所需 DDL 权限。server 健康检查结束时，终端显示实际改表对象和结果，`applied=0` 表示受管表已符合要求。完整的 `[SchemaUpgrade]` 日志在终端列出的本次备份目录里，文件名为 `schema-upgrade.log`。平铺安装的备份在 `backups/update-*/`，已整理布局在 `deploy-prod/history/update-*/`。发布说明要求回填历史数据等显式迁移时，在同一命令后追加 `--migration-script /绝对路径/本次迁移.sh`。

经 Nginx Proxy Manager 部署时，首次配置 web 或修复已有鉴权日志的客户端 IP，请同步合并外层 Nginx 与 Compose 的模板挂载改动，设置生效 env 中的 `WEB_TRUSTED_PROXY` 后单独重建 web。具体配置和按请求核对入库地址的步骤见包内 `docker/README.md` 的「项目鉴权日志的客户端 IP」。

**只有新版健康检查通过，更新前的 current 才成为 previous。** 已有 previous 移到本次 `history/update-*/older-previous/`，不自动删除。升级失败会恢复当前应用文件并保持应用停止，previous 保持原样；文件恢复不代表数据库回退。已有 SDK 随应用一起更新。独立 SDK 机器使用已解压包的 `deploy.py --client-only`。

<details>
<summary>已整理布局的手工解包步骤，供维护时直接调用包内工具</summary>

```bash
cd /root/tianshu-decision-engine &&
PKG=包文件名.zip &&
sha256sum -c "$PKG.sha256" && test ! -L deploy-prod && mkdir -p deploy-prod/releases && test ! -L deploy-prod/releases &&
RELEASE_DIR=$(mktemp -d "$PWD/deploy-prod/releases/update-XXXXXXXX") && (umask 022 && python3 -X utf8 -m zipfile -e "$PKG" "$RELEASE_DIR") &&
python3 -X utf8 "$RELEASE_DIR/deploy.py" --target "$PWD"
```

`README-DEPLOY.md` 的正文使用 UTF-8。每次手工解压使用独立的私有目录，并沿用安装目录中的配置和项目名。解包时单独设置 `umask 022`，使 Web 和 Python 容器的运行账户可读制品。入口脚本还会将随包私有 env 的权限限制为 `0600`。

</details>

## 一次性目录整理：适用于现有 deploy-prod 环境

这一步只搬迁目录并恢复原来正在部署的版本，**不安装新 JAR，不运行本次包的数据库迁移脚本**。不要把外层备份 env 复制进 deploy-prod。

展开上面的手工解包步骤，在同一 Bash 会话执行前四行，再运行目录整理命令。

```bash
python3 -X utf8 "$RELEASE_DIR/deploy.py" --target "$PWD" --adopt-layout
```

整理完成后，在同一安装目录运行统一入口。

```bash
bash install-release.sh "$PKG"
```

整理过程会：

1. 从旧容器读取原项目名、部署文件、服务和副本数；核对实际挂载与旧 Compose 一致。缺失容器、路径不符或数据卷名称不符时，在停止服务前拒绝整理，不猜测项目名。
2. 从 `deploy-prod/.env.server`、`.env.client` 复制生效配置到 `config/`，只把 `RUNTIME_DIR` 改为 `../deploy-prod/current`；外层旧备份原样保留。
3. 在维护窗口先停应用，再停本机相关 MySQL/Redis/Kafka。将原 `deploy-prod/docker` 移到外层 `docker`，其中 runtime 移到 `deploy-prod/current`；MySQL/Redis 数据随原目录迁移，不重新初始化，Kafka 继续使用原命名卷。
4. 再次核对搬迁后的挂载路径；若配置仍写死旧数据绝对路径则恢复旧布局，避免创建空数据目录。使用原项目名先恢复基础设施，再恢复原应用并检查健康；旧 env、文档、源码及许可证归档到外层 `legacy/`。原服务端和 SDK journal 命名卷保留。目录切换失败时，先停止新容器，再恢复旧目录和原部署；若停止或恢复失败，保留现场并明确报错，不删除数据。

如果旧 `runtime-sdk` 的容器仍绑定外层 `docker/runtime/runtime.jar`，而这个宿主机路径已消失，脚本支持恢复该已确认的历史布局：在停止任何服务前，先核对各 SDK 副本的 JAR 摘要和当前运行参数，再通过无 TTY 的二进制流从仍运行的容器取回 JAR，复核摘要后保存原内层 JAR 与 env，修正内层 `.env.client` 的 `RUNTIME_DIR=./runtime` 并继续整理。**以内核中仍挂载的运行版 JAR 为准，不能用摘要不同的发布目录 JAR 冒充旧版本。** 多个副本版本不同、复制摘要不符、运行参数与配置不符或其他自定义路径，仍在停机前拒绝处理。不要先停止/删除旧 SDK 容器，也不要直接改路径后强制重建。

原文件与恢复摘要保存在 `legacy/before-layout-*/sdk-mount-recovery/`，不会覆盖外层 env 备份。若 SDK 恢复已成功、后续目录整理失败，回退到旧目录时仍保留取回的运行版 JAR 和修正后的有效路径；不能再把 SDK 指向已失效的外层路径。原内层文件与配置始终保留在恢复备份中。此恢复不修改新发布包或其校验清单。

**第一次整理会有维护窗口，以后的普通更新只动应用。** 提前完成数据库可恢复备份；二进制决策制品的 MySQL 备份使用 `--hex-blob` 配合 `--result-file` 或容器内原始管道。外部 MySQL/Redis/Kafka 不会被此命令管理；只整理本机旧目录对应的容器。自定义制品路径、目录外 override、外层已有 docker/config 或其他非标准结构会被拒绝，避免覆盖现有环境。

整理后正常运维用 `--env-file config/.env.server` 或 `config/.env.client`，Compose 文件仍在 `docker/`。项目名以原部署和 `.deployment-layout.json` 记录为准，不能改名，也不要执行 `down -v` 或 `--remove-orphans`。Nginx Proxy Manager、HTTPS、端口和主密钥保持原值。

目录整理适用于已经运行的旧 deploy-prod 安装。新机器按 [Docker 部署说明](../docker/README.md) 准备共享服务后，直接使用本页的统一入口。旧平铺安装的手工操作与回退见 [旧版维护说明](deployment-flat-legacy.md)。

## 有数据库迁移的应用更新

业务库结构由 server 启动时统一升级。如需在维护窗口运行现场准备的 Bash 脚本，可在安装命令后追加以下参数。

```text
--migration-script /root/tianshu-decision-engine/本次迁移.sh
```

迁移脚本在应用停止后、替换制品前执行，须先完成数据库备份，遇错非零退出；跨机器旧节点须提前停止。Bash 脚本可读取 `TIANSHU_RELEASE_DIR`、`TIANSHU_DEPLOY_DIR`、`TIANSHU_BACKUP_DIR`。共享基础设施在普通更新和 SQL 迁移期间保持运行，不自动遍历历史 SQL。

目录整理参数 `--adopt-layout` 不能与数据库迁移参数一起使用。若回填依赖新版新增的列、表或视图，先保持停流，让新版 server 完成结构升级并复核，再停止相关写入节点、执行回填，验证后恢复业务。

## 验收与回退

更新成功后检查登录、项目列表、规则详情、设计器、规则测试和执行日志，并由调用方验证项目鉴权、SDK 同步及日志上报。两个 server 可能同时重启，本流程不承诺零停机。

`previous/` 始终用于保存上一次成功更新前的应用内容，不能通过换回文件来撤销数据库迁移。需要回退时先确认数据库兼容性，在维护窗口停止应用，保留失败版本后恢复 previous 中的制品，再以原 Compose/项目名重建并验收。不要直接对整个安装目录做删除或覆盖。失败或强制中断遗留 `.deploy.lock` 时，先确认没有其他部署进程；不能在另一个更新仍运行时删除锁。
