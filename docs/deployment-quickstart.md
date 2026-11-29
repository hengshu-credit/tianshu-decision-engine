# 天枢决策引擎从零部署与版本更新

适用版本 **286edeb2**，已交付的引擎包为 `tianshu-deployment-20261129T015531344Z.zip`，目标平台为 Linux amd64。命令在服务器 Bash 中执行，服务端配置文件名为 **.env.server**。以后每次发版，将命令中的引擎 ZIP 换成当次 `output/` 的实际文件名，同时使用该次生成的校验文件与安装脚本。

**新装**先准备发布件和环境配置，启动六项基础服务，再从下表选一种方式启动天枢。**已有环境升级**可以直接跳到更新步骤。[首次登录和演示项目](#4-首次登录和业务接入) · [已有服务器更新](#5-已有服务器更新) · [上线验收](#6-上线验收)

| 方式 | 基础服务 | 天枢应用 | 日常更新 |
| --- | --- | --- | --- |
| A · JAR 直跑 | 可用已有服务，也可按第 2 节启动 | 宿主机 Java 运行 server，静态站点提供 Web | 停 Java 服务，切换 JAR 与 dist，再启动 |
| B · 基础服务与天枢分开 | MySQL、Redis、Kafka、ES、SFTP、ClamD 独立 Compose | server Compose 提供 Web 和多个 server 副本 | 安装目录执行 install-release.sh |
| C · full | full 提供 MySQL、Redis、Kafka。ES、SFTP、ClamD 单独启动 | full 同时提供 Web、多个 server、可选 SDK | 同一个 install-release.sh，自动识别已运行的 full 拓扑 |

## 1. 准备服务器和发布件

示例环境为 Ubuntu 24.04 LTS x86_64。安装主机准备 Python 3、curl、openssl 和 sha256sum。运行 Compose 的主机另装 Docker Engine 与现代 Compose 插件。方式 A 的 Java 主机可直接使用 `apt-get update` 和 `apt-get install -y openjdk-17-jre-headless` 安装 Java 17。域名 HTTPS 由现有 Nginx Proxy Manager（NPM）提供。[Ubuntu 安装 Docker](https://docs.docker.com/engine/install/ubuntu/) · [Ubuntu Java 17 运行时](https://packages.ubuntu.com/noble/openjdk-17-jre-headless)

资料包含引擎、三个演示项目和 Elasticvue 镜像。首次拉取基础服务镜像、构建模拟供应商和初始化 ClamAV 病毒库需要可达的软件源。隔离网络请提前准备对应镜像、构建依赖和病毒库。安装后在 Compose 主机检查版本及 `--wait` 支持。

~~~bash
uname -m
docker version
docker compose version
docker compose up --help | grep -E -- '--wait|--wait-timeout'
python3 --version
~~~

**构建机每次发版**在源码仓库根目录运行，需 Node.js 20.19+ 和 Linux 容器模式的 Docker。产物在 `output/`，包括引擎 ZIP、同名 `.sha256` 和 `install-release.sh`。直接使用本次交付时从下一步开始。两条打包命令任选一条。

~~~bash
node scripts/package-deployment.mjs
# 或
node scripts/package-deployment.mjs --with-tests
~~~

**上传哪些文件**。在接收主机创建暂存目录，例如 `mkdir -p /root/tianshu-upload`，再通过已有的 SSH/SCP 或运维文件渠道上传。

| 文件 | 用途 |
| --- | --- |
| `tianshu-deployment-20261129T015531344Z.zip`、同名 `.sha256`、`install-release.sh` | 安装和更新引擎。本次引擎 ZIP 的 SHA-256 为 `165ac95f142ae796d91af04a6aa077af60ac64ed4ae49045014093e8581595bd` |
| `hengshu-demo-runtime.zip`、`hengshu-credit-routing-cache.project-set.zip` 及各自的 `.sha256` | 需要三个演示项目时使用，分别是模拟供应商和控制台导入的项目合集 |
| `tianshu-elasticvue2-bb568f75-linux-amd64.zip` 和同名 `.sha256` | 可选，包含与本版 Compose 镜像标签匹配的 Elasticvue 2 离线镜像 |

**使用配套资料总包时**，先将 `天枢部署资料-286edeb2.zip` 和同名 `.sha256` 上传到运维暂存目录。下例从 root 的暂存目录 `/root/tianshu-upload` 解包。

~~~bash
set -e
cd /root/tianshu-upload
sha256sum -c '天枢部署资料-286edeb2.zip.sha256'
MEDIA=$(mktemp -d "$PWD/media-XXXXXXXX")
python3 -X utf8 -m zipfile -e '天枢部署资料-286edeb2.zip' "$MEDIA"
(cd "$MEDIA" && sha256sum --quiet -c SHA256SUMS.txt)
~~~

若已逐个上传文件，直接将 `MEDIA` 设为这些文件所在的绝对路径。日常更新脚本接收上表第一行的**内层引擎 ZIP**。以下步骤在同一个 shell 执行。

**首次部署**使用新安装目录和根目录的 .env.server。方式 B/C 以下例的 `/root/tianshu-decision-engine` 为准，方式 A 改用 `/opt/tianshu`。已整理为共享布局的现有服务器从第 5 节开始，使用 config/.env.server 和 config/.env.client。

~~~bash
set -e
ZIP=tianshu-deployment-20261129T015531344Z.zip
APP=/root/tianshu-decision-engine    # 方式 A 在此改为 /opt/tianshu
if [ ! -d "$APP" ]; then install -d -m 0755 "$APP"; fi
cd "$APP"
if [ -e .env.server ] || [ -e .env.client ] || [ -e docker ] || [ -e config ] || [ -e deploy-prod ]; then echo '已有安装，请转第 5 节'; exit 1; fi
cp -- "$MEDIA/$ZIP" "$MEDIA/$ZIP.sha256" .
sha256sum -c "$ZIP.sha256"
STAGE=$(mktemp -d)
(umask 022; python3 -X utf8 -m zipfile -e "$ZIP" "$STAGE")
(cd "$STAGE" && sha256sum --quiet -c SHA256SUMS.txt)
cp -a "$STAGE/docker" .
install -m 0755 "$STAGE/install-release.sh" ./install-release.sh
install -m 0600 "$STAGE/.env.server.example" .env.server
# full 或另行部署 SDK 时执行
install -m 0600 "$STAGE/.env.client.example" .env.client
# 给独立 SFTP 保留稳定的 JAR 路径
install -D -m 0644 docker/runtime/server.jar docker/rule-engine-sftp/server.jar
~~~

编辑配置后再启动。模板中的示例密码、密钥和域名须换成现场值。

MySQL root、MySQL 应用账号、Redis、Kafka、SFTP、ES 管理员、ES 日志账号和 RULE_AUTH_MASTER_KEY **分别生成**独立随机值，例如每项运行一次 `openssl rand -hex 32`。ES 管理员和应用密码分别填入 ELASTICSEARCH_BOOTSTRAP_PASSWORD 和 RULE_SEARCH_PASSWORD。请为正式安装备份生效配置与主密钥。

| 配置 | 如何填 |
| --- | --- |
| 拓扑与端口 | 同机示例统一使用 DEPLOY_PROJECT=tianshu-server、ENGINE_NETWORK=tianshu-server-engine、RUNTIME_DIR=./runtime、SERVER_REPLICAS=2。Web 默认 9090，API 默认 8080。 |
| MySQL、Redis | 设置 MYSQL_DATABASE、MYSQL_USERNAME、MYSQL_PASSWORD、MYSQL_ROOT_PASSWORD、REDIS_PASSWORD。应用数据库账号在本库需有读写、表/索引/视图 DDL、REFERENCES 和 CREATE TEMPORARY TABLES 权限。 |
| Kafka | 设置 KAFKA_USERNAME、KAFKA_PASSWORD、KAFKA_ADVERTISED_HOST。最后一项填调用方可达的宿主机地址。broker 可先启动。启用日志消费时再设置 RULE_KAFKA_ENABLED=true，创建每个项目的主题和对应的 .DLT 主题，并通过 KAFKA_SERVER_APPLICATION_JSON 把主题绑定到目标库的真实项目 ID。 |
| ES | 设置 ELASTICSEARCH_BOOTSTRAP_PASSWORD、RULE_SEARCH_ENABLED=true、RULE_SEARCH_INDEX_PREFIX、RULE_SEARCH_USERNAME 和 RULE_SEARCH_PASSWORD。默认前缀 tianshu 对应应用账号 tianshu_logs。 |
| SFTP、ClamD | 设置 ENGINE_SFTP_USERNAME、ENGINE_SFTP_PASSWORD、SFTP_SERVER_JAR=./rule-engine-sftp/server.jar。首次启动后填真实主机指纹。ClamD 容器服务名为 upload-clamd，默认端口 3310。 |
| 引擎鉴权 | 所有副本共用本安装的 RULE_AUTH_MASTER_KEY。CORS_ALLOWED_ORIGIN_PATTERNS 填操作端真实来源，例如 `https://rule.hengshucredit.com,http://127.0.0.1:9090`。只通过项目或机构 HTTP 凭据执行时，可设 RULE_GLOBAL_ACCESS_ENABLED=false。需要全项目 SDK 时按第 4 节配本安装的 Ed25519 密钥对。 |
| full 配置 | 同时读取 .env.client、.env.server，同名值以最后的 .env.server 为准。full 在解析 Compose 时还要求 RUNTIME_RULE_SERVER_URL、SDK_ACCESS_TOKEN 和 RUNTIME_CORS_ALLOWED_ORIGINS 有值。容器内引擎地址可用 http://web:8080。runtime 访问令牌独立生成，来源填写实际调用方。 |

同机部署时，按 server 的运行位置选择连接地址。下表使用发布包默认端口。

| 连接 | A · 宿主机 JAR | B / C · 容器内 server |
| --- | --- | --- |
| MySQL、Redis | MYSQL_HOST=127.0.0.1、REDIS_HOST=127.0.0.1，端口用宿主机映射端口 | mysql:3306、redis:6379。分离模式填 MYSQL_HOST=mysql、REDIS_HOST=redis |
| Kafka | 对外 SASL 监听，默认 127.0.0.1:9092 | KAFKA_BOOTSTRAP_SERVERS=kafka:19092。full 已内置此地址 |
| ES | RULE_SEARCH_URL=http://127.0.0.1:9200 | RULE_SEARCH_URL=http://elasticsearch:9200 |
| SFTP | ENGINE_SFTP_HOST=127.0.0.1，默认 2222 | ENGINE_SFTP_HOST=sftp，端口 2222 |
| ClamD | UPLOAD_ANTIVIRUS_HOST=127.0.0.1，使用下节回环端口覆盖 | UPLOAD_ANTIVIRUS_HOST=upload-clamd、UPLOAD_ANTIVIRUS_PORT=3310 |

同机且通过 NPM/SSH 访问时，可将 APP_BIND_ADDRESS、SERVER_PUBLIC_BIND_ADDRESS、MYSQL_BIND_ADDRESS、REDIS_BIND_ADDRESS、KAFKA_BIND_ADDRESS、ENGINE_SFTP_BIND_ADDRESS 设为 127.0.0.1。NPM 到后端走已接入的 Docker 网络或可达的专用内网地址。需要跨机连接时，按真实入口分别设置绑定地址、路由和来源授权。

## 2. 启动六个基础服务

**先启动 MySQL、Redis、Kafka。方式 A 或 B** 使用独立文件，MySQL 首次启动会创建共享网络。已有远程服务时直接填写连接信息。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.mysql.yml up -d --wait mysql
docker compose --env-file .env.server -f docker/docker-compose.redis.yml up -d --wait redis
docker compose --env-file .env.server -f docker/docker-compose.kafka.yml up -d --wait kafka
~~~

**方式 C** 用 full 的服务定义启动这三个组件。后续应用使用相同的 full 文件、env 顺序和项目名。

~~~bash
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --wait mysql redis kafka
~~~

**三种方式接下来都准备 ES、SFTP 和 ClamD。** ES 和 ClamD 的 Compose 需要上面已经建立的 ENGINE_NETWORK。以下示例假定基础服务位于同一 Docker 主机。若复用远程 MySQL、Redis、Kafka，本机要运行 ES 等容器时先用 `docker network inspect 实际网络名` 确认引擎网络存在，首次可用 `docker network create 实际网络名` 创建。

**Elasticsearch** 将索引和日志分别挂载到 `docker/rule-engine-elasticsearch/data/` 和 `logs/`。标准 Linux Docker 的目录属主为 1000:0。ES 8.17 所在主机用 `sysctl vm.max_map_count` 核对，低于 1048576 时在该主机的 sysctl 配置中调到至少 1048576 并生效。[Elastic 的 Docker 部署要求](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/docker.html)

~~~bash
install -d -o 1000 -g 0 -m 0770 docker/rule-engine-elasticsearch/{data,logs}
docker compose --env-file .env.server -f docker/docker-compose.elasticsearch.yml up -d elasticsearch
curl --fail --retry 30 --retry-connrefused --retry-delay 2 -u elastic 'http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow&timeout=60s'
python3 docker/rule-engine-elasticsearch/setup_es_user.py --port 9200 --prefix tianshu
~~~

健康响应应为 yellow 或 green 且 timed_out=false。账号工具提示输入 elastic 当前密码及 tianshu_logs 密码，后者应与 RULE_SEARCH_PASSWORD 相同。已有集群沿用实际凭据和前缀。[外部 ES 的 HTTPS 与 CA 设置](../docker/rule-engine-elasticsearch/README.md)

**SFTP** 使用数据库做账号校验。包内独立 SFTP Compose 默认有自己的网络。首次在安装目录保存下面这个覆盖文件，让 SFTP 通过共享网络访问 mysql，也让容器内的 server 可以解析 sftp。覆盖文件中的 MYSQL_HOST 只对 SFTP 生效，因此宿主机 JAR 仍可使用 127.0.0.1 连接数据库。

~~~bash
cat > docker/docker-compose.sftp.engine-network.yml <<'YAML'
services:
  sftp:
    environment:
      MYSQL_HOST: mysql
      MYSQL_PORT: "3306"
    networks: [engine]
networks:
  engine:
    external: true
    name: ${ENGINE_NETWORK:?Set ENGINE_NETWORK}
YAML
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml up -d --wait sftp
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml logs --no-color sftp | grep 'SFTP host fingerprint' | tail -1
~~~

把日志中完整的 SHA256:… 填入 .env.server 的 ENGINE_SFTP_HOST_FINGERPRINT，保存后再启动 server。保留 SFTP 的 sftp-data 命名卷，重建容器后继续使用同一主机密钥。

外部合作方可直接连 TCP 2222，或通过 Nginx Proxy Manager 的 Stream 连接 SFTP。可使用控制台公钥上传账户，也可为项目或机构凭据开通 SSH 密码登录。[SFTP 公网接入](sftp-public-access.md) · [机构鉴权](institution-auth.md)

**ClamD** 是 ClamAV 的扫描服务，上传 ONNX 等模型和导入含模型的项目时会使用。**方式 B/C** 通过容器网络连接扫描服务。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml up -d --wait --wait-timeout 900 upload-clamd
~~~

**方式 A** 选择下面这条带回环端口的启动方式，宿主机 Java 才能连接容器内的 3310。首次病毒库下载需要可用的软件源或内部镜像。

~~~bash
cat > docker/docker-compose.clamd.host.yml <<'YAML'
services:
  upload-clamd:
    ports: ["127.0.0.1:3310:3310"]
YAML
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml -f docker/docker-compose.clamd.host.yml up -d --wait --wait-timeout 900 upload-clamd
~~~

**跨主机分离部署**时，在基础服务主机启动这些 Compose，并把应用端地址换成可达的内网 DNS/IP 和实际监听端口。Docker 服务名只能在对应网络内解析。MySQL、Redis、SFTP 和 Kafka 使用各自的绑定地址与映射端口。包内 ES 默认只发布 127.0.0.1:9200，ClamD 默认只有容器端口。跨主机时，为 ES 提供内网认证入口，为 ClamD 增加仅应用主机可达的内网端口。若 MySQL 也与 SFTP 分机，覆盖文件里的 MYSQL_HOST 和 MYSQL_PORT 同样填真实数据库地址。Kafka 对外公布的地址必须能从应用主机访问。

## 3. 三选一，启动天枢应用

### A · JAR 直接部署

在 `/opt/tianshu` 执行。server 从工作目录读取 `.env.server`。首次建立 `current`，指向成套的 JAR 和 Web 文件。

~~~bash
ln -s docker/runtime current
java -version
~~~

前台启动命令为 `java -jar current/server.jar`。长期运行时选择 systemd 托管，配套 Web 提供 `current/dist/` 静态文件并将完整的 `/api/` 路径代理到 JAR。首次创建服务用户、安装 systemd 单元及启动 Web 的命令见 [JAR 部署步骤](deployment-jar.md)。

宿主机 JAR 如果启用 Kafka 消费，需要在 Spring 的外部配置中设置 spring.kafka.bootstrap-servers、对外监听所需的 SASL_PLAINTEXT / PLAIN 凭据及 rule-engine.kafka.topic-projects。可通过 `java -jar current/server.jar --spring.config.additional-location=file:./jar-kafka.yml` 加载该文件。Compose 会替容器映射这些参数。配置格式见[项目级 Kafka 日志接入](kafka-execution-logs.md)。

### B · 基础服务与天枢分开部署

六个基础服务就绪、指纹已保存后，运行一个 Web 和两个 server。副本数按机器容量调整，每个副本分别占用 SERVER_MEMORY_LIMIT。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.server.yml up -d --wait --scale server=2 server web
docker compose --env-file .env.server -f docker/docker-compose.server.yml ps
~~~

Web 内的 Nginx 将 `/api/` 分配给多个 server。按第 1 节设置回环绑定后，控制台为 `127.0.0.1:9090`，API 健康检查为 `127.0.0.1:8080`。NPM 使用同网络的 `web:80`，或使用可达的内网 Web 地址。同机多副本用于进程级扩容。

### C · full 部署

完成第 2 节的 full 基础服务启动及 ES、SFTP、ClamD 准备后，在同一安装目录启动应用。

~~~bash
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --wait --scale server=2 server web
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml ps
~~~

需要独立 SDK runtime 时，先在 .env.client 中填入与鉴权方式匹配的真实凭据和相应项目配置，然后启动 sdk（默认 7071，可用 RUNTIME_SDK_PORT 调整）。配置齐备时，以下命令一次启动 full 中的全部默认服务。

~~~bash
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --wait --scale server=2
~~~

## 4. 首次登录和业务接入

**首次注册**。先用 SSH 本地转发连接 Web，在运维电脑执行 `ssh -N -L 9090:127.0.0.1:9090 运维用户@服务器`，浏览器打开 `http://127.0.0.1:9090/#/register` 创建首个超管。随后在 NPM 的 Proxy Host 把业务域名转发至 Web，启用该域名的 HTTPS。示例为 `https://rule.hengshucredit.com/`。已有环境沿用已注册的账号。

**Elasticvue 2 同域登录**。在生效的服务端 env 设置 `ELASTICVUE_PUBLIC_URL=https://rule.hengshucredit.com/es/`，将域名换成本站域名，重新创建 server 副本或重启 JAR 使修改生效。先在 ES 创建个人只读账号。`setup_es_user.py` 创建的是写入日志的服务账号。只读账号的创建命令和快照查看权限见 [ES 账号配置](../docker/rule-engine-elasticsearch/README.md#首次开通个人只读账号)。

如使用配套离线镜像，在 `MEDIA` 中验包加载，再启动 Elasticvue。下例用于 NPM 已与 Elasticvue 共用引擎网络的情况。

~~~bash
(cd "$MEDIA" && sha256sum -c tianshu-elasticvue2-bb568f75-linux-amd64.zip.sha256)
EV_STAGE=$(mktemp -d)
python3 -X utf8 -m zipfile -e "$MEDIA/tianshu-elasticvue2-bb568f75-linux-amd64.zip" "$EV_STAGE"
docker image load -i "$EV_STAGE/tianshu-elasticvue2-linux-amd64.tar"
docker compose --env-file .env.server -f docker/docker-compose.elasticvue2.yml up -d --no-build elasticvue
~~~

若 NPM 有独立网络，在 env 中填写 `NPM_NETWORK` 并在同一条启动命令追加第二个 `-f docker/docker-compose.elasticvue.npm-network.yml`（放在 `up` 前）。在线构建可将 `--no-build` 换成 `--build`。在原 Proxy Host 增加 Custom Location，路径填 `/es/`，协议 `http`，主机 `elasticvue`，端口 `8080`，转发时保留路径。打开同域 `/es/`，输入个人 ES 账号密码即可。页面自动连接 `/es/backend/`。包内代理上游是 `elasticsearch:9200`。接外部集群时同步调整 Elasticvue 的上游和 CA。具备全局及全部项目日志查看权限的操作者还可从 **执行日志 → 运行状态 → 打开 Elasticvue** 进入。

**三个演示项目**。在需要导入的安装根目录准备两个 ZIP。B/C 使用以下命令。方式 A 使用同样的前四行准备文件，然后按 [宿主机 JAR 的演示绑定](deployment-jar.md#导入三个演示项目) 启动模拟供应商。

~~~bash
cp -- "$MEDIA"/hengshu-{demo-runtime,credit-routing-cache.project-set}.zip{,.sha256} .
sha256sum -c hengshu-demo-runtime.zip.sha256
sha256sum -c hengshu-credit-routing-cache.project-set.zip.sha256
python3 -X utf8 -m zipfile -e hengshu-demo-runtime.zip .
bash demo-runtime/init-demo.sh hengshu-credit-routing-cache.project-set.zip
~~~

初始化脚本为本安装生成模拟供应商、数据库、SFTP 凭据，并为正在运行的所有 server 挂载私有绑定。全模型演示会把低于 6 GiB 的已有正数 server 容器内存上限调到 6 GiB，两个副本应分别预留容量。控制台进入 **离线迁移 → 配置迁移**，选择 `hengshu-credit-routing-cache.project-set.zip` → **预检项目合集**，确认 ClamD、项目编码和绑定 → 勾选恢复发布 → **导入项目合集**。控制台按 1 MiB 分块上传，经过的 HTTP 代理需允许每个分块请求。完成后应有衡枢模拟供应商、衡枢真信、衡枢 KYC，合计 37 条已发布规则、2 个已启用实验和 3 条白名单样例。

**B/C 导入完成后恢复日常启动参数**。等 39 项验证发布结束，在生效的 `.env.server` 中为全模型演示保留相应的 `SERVER_MEMORY_LIMIT`（单副本需 6g 时填 6g，原有更高配置沿用）。初始化器只给 server 临时追加了凭据卷覆盖文件。下面用日常的 Compose 文件重建 server，使安装器按同一套文件识别 Web 和 server。两条选本拓扑的一条，副本数、env 路径、已有的长期覆盖文件取现场值。

~~~bash
# B
docker compose --env-file .env.server -f docker/docker-compose.server.yml up -d --no-deps --force-recreate --wait --scale server=2 server
# C
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --no-deps --force-recreate --wait --scale server=2 server
~~~

业务运行读取已导入的项目配置。保留模拟供应商、凭据卷和回执卷，以便查询原进件或日后重新预检。已有环境若长期需要安装级绑定，可将生成的 `server.volumes` 条目与对应的顶层 `volumes` 定义合入该安装原有的 Compose 后再重建。升级已有项目沿用原数据，合集按项目编码新建，编码冲突时先核对预检。[离线导入与继续验证发布](offline-project-sets.md)

**机构与 SFTP**。进入 **项目管理 → 全局项目鉴权**，按机构新增凭据，同种方式可同时给多家机构使用。每条凭据可选择仅全局、全局及指定项目或全局及全部项目。勾选开通 SFTP 后，Basic 用原用户名密码，API Key 用控制台给出的 SFTP 登录名和原 Key，HMAC 用原 Access Key 和 Secret，一步登录。全项目 SDK 另配 Ed25519 密钥，server 只保存公钥。控制台中登记公钥的个人上传账号使用对应 SSH 私钥。[项目及 SDK 鉴权](institution-auth.md) · [机构 SFTP 登录](institution-sftp.md)

需要全项目 SDK 时，在受信客户端创建**本站专用**密钥。以下命令在新的私有目录执行。把 `public.b64` 注入 server 的 `RULE_GLOBAL_ACCESS_PUBLIC_KEY` 并设置 `RULE_GLOBAL_ACCESS_ENABLED=true`、`RULE_GLOBAL_ACCESS_KEY_ID`。客户端设置 `RULE_AUTH_TYPE=GLOBAL_KEY`、相同的 `RULE_GLOBAL_KEY_ID` 和来自 `private.b64` 的 `RULE_GLOBAL_PRIVATE_KEY`。

~~~bash
KEYDIR=$(mktemp -d "$PWD/sdk-key-XXXXXXXX")
(
umask 077
openssl genpkey -algorithm Ed25519 -out "$KEYDIR/private.pem"
openssl pkey -in "$KEYDIR/private.pem" -pubout -outform DER | openssl base64 -A > "$KEYDIR/public.b64"
openssl pkcs8 -topk8 -nocrypt -in "$KEYDIR/private.pem" -outform DER | openssl base64 -A > "$KEYDIR/private.b64"
)
~~~

公网直连时将 `ENGINE_SFTP_BIND_ADDRESS` 设为存储主机的入站地址，保留内部端口 2222，重建 SFTP。在边界向合作方来源开放对应 TCP 端口。使用 NPM 时由 **Streams** 转发单独的 TCP 端口，例如公网 22222 → `tianshu-sftp:2222`。合作方从外网执行 `sftp -P 22222 登录名@sftp.实际域名`，核对主机指纹后输入对应凭据，上传并读回样本文件。[公网直连和 NPM 配置命令](sftp-public-access.md)

**可选的 SDK Kafka 上报**。先取得目标环境的真实项目 ID。单机示例用以下命令建主题。方式 C 换成第 2 节 full 的两个 env 和 full 文件。将服务端 `RULE_KAFKA_ENABLED=true`、`KAFKA_SERVER_APPLICATION_JSON={"rule-engine":{"kafka":{"topic-projects":{"rule-log-credit":23}}}}` 中的示例 23 替换为实际 ID，再让 server 加载配置。SDK 设置 `log-report-transport=KAFKA`、对应主题、真实项目 ID 及认证参数。生产按项目配置 broker ACL、分区和副本因子。[Kafka 日志接入](kafka-execution-logs.md)

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.kafka.yml exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:19092 --create --if-not-exists --topic rule-log-credit --partitions 1 --replication-factor 1
docker compose --env-file .env.server -f docker/docker-compose.kafka.yml exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:19092 --create --if-not-exists --topic rule-log-credit.DLT --partitions 1 --replication-factor 1
~~~

## 5. 已有服务器更新

**更新前**，记录当前副本数、端口、Compose 主文件和所有覆盖文件。若之前运行了演示初始化脚本并单独给 server 追加了临时覆盖，先按第 4 节恢复日常启动参数。备份 MySQL（含二进制模型，逻辑备份使用 `mysqldump --single-transaction --hex-blob`）、生效 env 与原 `RULE_AUTH_MASTER_KEY`、模型文件、SFTP 数据卷及主机密钥。使用 ES 时保存可恢复快照，使用演示绑定时保留私有卷。若首次开启 ES，先完成第 2 节的 ES 启动、账号验证和应用连接配置，再运行应用更新。

**方式 B/C** 将本次引擎 ZIP、同名 `.zip.sha256` 和配套 `install-release.sh` 放入**原安装根目录**。如果使用第 1 节的资料总包，在原安装根目录执行 `cp -- "$MEDIA"/tianshu-deployment-20261129T015531344Z.zip{,.sha256} .` 及 `install -m 0755 "$MEDIA/install-release.sh" ./install-release.sh`。平铺结构用 `.env.server`。存在 `.deployment-layout.json` 的共享布局用 `config/.env.server`，full 同时使用相同目录的 `.env.client`。安装器会识别布局。已有 `deploy-prod/` 旧目录但缺少布局记录时，先按包内 `README-DEPLOY.md` 核对原运行目录及挂载。

~~~bash
bash install-release.sh tianshu-deployment-20261129T015531344Z.zip
~~~

安装器识别现有 Compose 和副本数，备份应用，替换 server、Web 以及已部署的 SDK，重建并等待健康检查。维护窗口内有短暂停服。数据库结构由 server 在命名锁内自动比对、升级、复核。已有机构凭据升级后默认仅全局，可在项目管理中逐条扩大范围。若现场 Compose 早于 ES 或 SFTP 功能，更新前先将本包相同拓扑中缺少的服务环境变量映射合入原定义。旧版首次接入新 ES 副本策略时，在维护窗口执行一次 `python3 docker/rule-engine-elasticsearch/log_replica_policy.py --url http://127.0.0.1:9200 --prefix tianshu`，前缀和地址取现场值。[索引副本和旧卷迁移](../docker/rule-engine-elasticsearch/README.md)

**方式 A** 将引擎 ZIP 和校验文件放入 `/opt/tianshu`，在该目录执行。示例使用第 3 节的 systemd 服务和 `current` 链接。更新前记录 `readlink -f current` 的结果，保留原版本目录。

~~~bash
set -e
ZIP=tianshu-deployment-20261129T015531344Z.zip
sha256sum -c "$ZIP.sha256"
if [ ! -d releases ]; then install -d -m 0755 releases; fi
NEW=$(mktemp -d "$PWD/releases/release-XXXXXXXX")
(umask 077; python3 -X utf8 -m zipfile -e "$ZIP" "$NEW")
(cd "$NEW" && sha256sum --quiet -c SHA256SUMS.txt)
chmod 0711 "$NEW" "$NEW/docker"
chmod -R a+rX "$NEW/docker/runtime"
test -L current
ln -s "$NEW/docker/runtime" "$NEW/current.next"
systemctl stop tianshu-server.service
mv -Tf "$NEW/current.next" current
systemctl start tianshu-server.service
~~~

如使用 JAR 教程中的静态 Web 容器，还需按该教程重建 `jar-web`，让绑定挂载指向新版 dist。

**本次独立 SFTP 也要更新**。等所有 server 完成表结构升级后，在存储主机的原安装目录使用同版引擎 ZIP 和校验文件。下例对应第 1 节设置的专用 `SFTP_SERVER_JAR=./rule-engine-sftp/server.jar`。先核对实际挂载源。若与引擎共用一个已经替换过的 JAR，直接执行最后的重建命令。若有 NPM 等覆盖，两条 Compose 命令都保留原来的全部 `-f` 参数。

~~~bash
set -e
ENVFILE=.env.server
if [ -f .deployment-layout.json ]; then ENVFILE=config/.env.server; fi
SFTP_ID=$(docker compose --env-file "$ENVFILE" -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml ps -q sftp)
SFTP_JAR=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/app/server.jar"}}{{.Source}}{{end}}{{end}}' "$SFTP_ID")
test "$(realpath -e "$SFTP_JAR")" = "$(realpath -e docker/rule-engine-sftp/server.jar)"
ZIP=tianshu-deployment-20261129T015531344Z.zip
sha256sum -c "$ZIP.sha256"
NEXT=$(mktemp "$(dirname "$SFTP_JAR")/.server-XXXXXXXX")
python3 - "$ZIP" "$NEXT" <<'PY'
import shutil, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as archive, archive.open('docker/runtime/server.jar') as jar, open(sys.argv[2], 'wb') as out:
    shutil.copyfileobj(jar, out)
PY
chmod 0644 "$NEXT"
mv -Tf -- "$NEXT" "$SFTP_JAR"
docker compose --env-file "$ENVFILE" -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml up -d --no-deps --force-recreate --wait sftp
~~~

若使用其他专用路径，将 `realpath` 比对右侧换为原有专用路径。保留原项目名、数据卷和指纹。随后执行第 6 节的 SFTP 读写验证。

**失败恢复**。查看安装器输出的备份路径、`schema-upgrade.log` 和 server 启动日志。若在停服、替换或重启阶段失败，安装器会尝试恢复原制品并保持应用停止。平铺备份在 `backups/update-*`，共享布局在 `deploy-prod/history/update-*`。成功更新后的上一版在共享布局的 `deploy-prod/previous/`。修正依赖、权限或配置后可以重跑安装命令。必须退版时，先确认库结构和日志正文与旧版兼容，需要时从升级前备份恢复数据库，再恢复相同版本的 JAR、dist 和 SFTP 服务。

## 6. 上线验收

~~~bash
curl -fsS --retry 60 --retry-connrefused --retry-delay 2 http://127.0.0.1:8080/actuator/health/readiness
curl -fsS -o /dev/null -w 'Web HTTP %{http_code}\n' http://127.0.0.1:9090/
~~~

1. **进程和页面**。readiness 返回 `UP`，Web 返回 200。B/C 使用第 3 节本拓扑的 `ps` 逐个核对 server 副本健康，再从实际 HTTPS 域名登录控制台。
2. **决策与账单**。用已授权凭据从规则或实验的正式接口执行一笔已知输入，记录响应中的追踪号。使用演示时分别验证授信准入、人脸活体识别、证照一致性对比。从授信的随机额度实验发起新进件，按命中分支核对结果。有断点的进件以原凭据和原追踪号继续，核对实验分支、衍生值、缓存命中及计费明细。
3. **MySQL 与 ES 对账**。在天枢库按同一追踪号查询下面的行，等后台完成投递后 `es_due_at` 应为 NULL。在 Elasticvue 的搜索页选择实际前缀的执行日志月索引，搜索 `trace_id:"实际追踪号"`。比对规则、成功状态、`_version` 与 MySQL 的 `es_revision`，需要查外数/模型调用时切到运行调用索引。[日志存储与投递](elasticsearch-log-storage.md)
4. **上传与鉴权**。从合作方网络实际登录 SFTP，在本账户目录上传、下载样本并比对摘要。用只授予指定项目的凭据分别调用已授权和未授权的已发布资源，确认范围按预期生效。在 Elasticvue 用个人 ES 账号登录。获准查看快照的账号再验证快照页。

~~~sql
SELECT id, trace_id, rule_code, success, es_revision, es_due_at
FROM rule_execution_log
WHERE trace_id = '替换为实际追踪号';
~~~
