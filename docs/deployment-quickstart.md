# 天枢决策引擎从零部署与版本更新

## 一条命令体验天枢

在 Linux 新目录放入同版 `install-release.sh`、`tianshu-deployment-*.zip` 和同名 `.zip.sha256`。安装 Bash、Python 3.10+、Docker 与支持 `extends`、`!reset`、`--wait` 的 Compose 插件，确保能拉取镜像或已导入对应镜像。将下方文件名换成本次实际包名。下载包旁的 `DEPLOY.html` 已填好命令。

```bash
bash install-release.sh 本次发布包.zip --quickstart
```

脚本校验 ZIP，生成项目名、网络、私有 `.env.server` 和统一的 `docker/compose.yaml`。启动 MySQL、Redis 和平台 SFTP，核对本机 SFTP 指纹后，再启动两个 server 副本和 web。只在回环地址发布 9090 和 8080 两个入口。初始业务数据、全局签名和其他可选服务默认关闭。请备份主密钥和配置，接入生产系统时按业务方提供的公钥启用全局签名。

安装成功后打开 `http://127.0.0.1:9090/#/register` 创建首位超管。远程服务器先从运维电脑执行 `ssh -N -L 9090:127.0.0.1:9090 运维用户@服务器`。HTTPS 继续由现有 Nginx Proxy Manager 管理。

初装可追加 `--web-port 39090 --api-port 38080 --replicas 2`，每台支持 1 至 32 个副本。Docker 默认地址池不足时可用 `--subnet 10.247.212.0/27`，先核对网段不与现有网络冲突。安装中断可按原参数重跑，复用已生成的密码与数据。成功安装后只运行 `bash install-release.sh 本次发布包.zip`，保留原配置、卷和端口。已配置外部依赖时使用下方自选安装流程。

## 查看部署验收报告

安装和复检将带时间戳的 HTML 与同名 JSON 写入当前目录的 `reports/`。HTML 可离线打开，JSON 适合留档和流水线读取。报告记录本次实际检查的服务、期望和实际副本、各副本组件状态、执行阶段、耗时与结论。应用更新只核验本次启动的服务。复检全部组件请运行以下命令。

```bash
bash install-release.sh verify all
bash install-release.sh verify server web --node http://127.0.0.1:8080 --requests 100 --concurrency 8 --max-p95-ms 1000
```

入口选用 API 端口，按实际端口调整。每个 `--node` 先检查存活、就绪，再按指定并发测量就绪延迟。合计最多 128 并发、10 万次请求，`--probe-deadline` 默认 30 秒。响应异常、请求未完成或超过指定 P95 阈值均会失败。负载均衡后端的各个副本仍靠相应主机的本地复检核对。业务吞吐需另用真实请求做容量验收。

退出码 0 表示本次指定范围通过，部署退出码 2 表示应用已启动但有组件降级或待核验，失败返回非零。ZIP 外层校验或解压失败时尚未运行报告程序，请先核对终端提示。报告包含内网地址和副本标识，按内部运维资料保管，不随站点公开。

## 生产多主机

按[多主机部署与滚动更新](deployment-cluster.md)从同一套外接依赖生成各节点的私有配置、网关与摘流文件。逐机完成安装、入口验收、业务压测和故障演练。单机快速安装的各实例使用独立存储，不能直接拼成集群。

## 自选组件安装

本文以 Linux amd64 为例。在[部署教程的离线部署清单](deployment.html#deployment-selector)中选择依赖、预览本机目录和命令，或打开同版发布件中的 **DEPLOY.html**。页面离线运行，配置由浏览器生成，命令由部署人员在服务器执行。也可以直接使用下方手工步骤。

**默认仅运行 server 和 web**。MySQL、Redis、平台 SFTP 必须可用，可以分别外接或由本机提供。其余服务按业务选择。已有环境直接看[第 5 节](#5-已有服务器更新)，首次登录见[第 4 节](#4-首次登录和业务接入)。

| 方式 | 适用场景 | 文件和启动范围 |
| --- | --- | --- |
| 统一项目（新安装推荐） | 单台主机，支持混合外接 | 保留 docker/ 内原有路径。选择页生成 docker/compose.yaml，只引入所选服务 |
| A · JAR | 已有 Java 和静态站点 | 只取 JAR、dist 和服务端模板，基础服务按需选 |
| B · 分项目（兼容已有安装） | 外部依赖或混合部署 | server 文件只定义应用。每个自建依赖单独选择 Compose 文件，分别启动 |
| C · full（兼容已有拓扑） | 明确要在同一套 Compose 中管理本机 MySQL、Redis 和 Kafka | full 固定包含这些定义，不适用于外接模式。请用原项目名及原挂载维护 |

## 新安装使用统一项目

**完全断网**请先按[断网交付与验收](offline-deployment.md)准备对应架构的离线包，再使用同版 DEPLOY.html 生成的命令。下文涉及现场下载、安装软件和构建镜像的示例只适用于可联网环境。

新版清单与同版 `docker/docker-compose.server.yml` 配套，新增了会话、邮件、模型并发、执行队列与业务日志留存参数映射。旧安装若需要这些参数，请先核对并合入对应的 `server.environment` 配置。标记为「参考配置」的字段以注释导出。

同一台主机上本套天枢使用一个 Compose 项目，默认项目名为 `tianshu`，共享网络为 `tianshu-engine`。工作目录、制品位置、模块文件与数据路径不变。在不同主机或不同业务系统间共享的服务选择「外部已有」。同一主机运行多套实例时分别核对项目名、网络名、端口和安装目录。

1. 按第 1 节准备 Bash、Python 3、unzip、sha256sum、cmp 和 Docker。统一项目使用支持 [include](https://docs.docker.com/compose/how-tos/multiple-compose-files/include/) 和 [extends](https://docs.docker.com/compose/how-tos/multiple-compose-files/extends/) 的现代 Compose。本机 Kibana 使用 [`!reset`](https://docs.docker.com/reference/compose-file/merge/#reset-value) 清除默认启动依赖，只有本机 ES 才会列出一次性授权命令。在目标机用下方命令校验解析结果，旧版本仍可用原来的分项目方式。
2. 打开本次发布件的 `DEPLOY.html`，保持「统一项目」，选择本机组件。在「环境配置」核对必填项，按需搜索可选参数。「一键填充空白凭据」使用浏览器安全随机数，为每个新凭据独立生成 32 位编码。外部密码、签发令牌、密钥对、主机指纹请向服务方核对。切换文件页签分别下载 `compose.yaml`、`env.server` 和可选的 `env.client`。环境文件包含填入的凭据，请妥善保管。切换服务位置后重新核对并下载。
3. 使用页面给出的命令校验 ZIP、检查路径、选择解压文件。把刚下载的配置上传到新安装根目录。按清单第 3 步把入口放到 `docker/compose.yaml`，并从下载的环境文件创建根目录的 `.env.server` 和可选 `.env.client`。文件有重名时先核对，不直接覆盖。配置权限为 600，填入真实连接与独立凭据，备份主密钥。
4. 使用清单中当前生成的命令核对、逐项启动。先准备明确选中的本机依赖，再启动 server 和 web。本机 SFTP 先单独复制制品、启动并核对指纹，再填写服务端配置。外部 SFTP 使用提供方确认的指纹。ES 和 Kibana 的一次性引导任务使用 setup profile，只有明确需要时单独执行。
5. 本机 SDK 需要在第一次校验前准备两个 env，按 `.env.client`、`.env.server` 顺序读取，共用同一套 Redis 和网络。先填独立 SDK 入口令牌。项目生效后补齐项目令牌、真实项目 ID、项目编码与规则白名单，再单独启动 SDK。选择本机 Python 时使用清单给出的 `--profile python-runtime`。外部 Python 只挂入已有的证书与交换目录。

仅应用和外接依赖的示例。若选了 SDK、Python 或其他本机组件，请直接按清单中的命令执行。无需再运行后面的分项目命令。

~~~bash
docker compose --env-file .env.server -f docker/compose.yaml config --services
docker compose --env-file .env.server -f docker/compose.yaml up -d --no-deps --wait server
docker compose --env-file .env.server -f docker/compose.yaml up -d --no-deps --wait web
docker compose --env-file .env.server -f docker/compose.yaml ps --all
docker compose --env-file .env.server -f docker/compose.yaml logs --follow --timestamps --tail 100 server web
~~~

统一入口引用包内原文件。不要仅复制 YAML 而遗漏对应的模块、模板和制品。保留随包的空文件 `docker/build.env`，它防止 include 加载目录内遗留的 .env，业务配置仍从命令明确指定的环境文件读取。组件就绪后进入[首次登录](#4-首次登录和业务接入)。

### Kibana 反代和 Python 镜像

选择本机 Kibana 后，按代理位置选择接入方式。在 `KIBANA_PUBLIC_URL` 填写浏览器使用的完整地址，例如 `https://rule.example.com/es`。代理保留 `/es/` 路径。旧安装请在原项目合入对应覆盖并重建 Kibana。

| 选择 | 清单生成的连接方式 |
| --- | --- |
| 同机回环或引擎网络 | 宿主机进程使用 `127.0.0.1` 和 `KIBANA_HOST_PORT`。已加入引擎网络的代理使用 `kibana:5601`。 |
| 独立 NPM 容器网络 | 在 `NPM_NETWORK` 填写 NPM 已加入的网络名。清单只把 Kibana 加入该代理网络，使用 `kibana:5601`。 |
| 跨主机内网地址 | 在 `TIANSHU_SERVICE_BIND_IP` 填写宿主机持有的可信内网 IPv4 地址。清单同时发布回环和内网端口，代理连接该内网地址和实际映射端口。 |

本机 Python 选择「已导入本机镜像」时，先将校验过的镜像导入 Docker，并将 `PYTHON_RUNTIME_IMAGE` 填为本次实际标签。清单使用 `--no-build --pull never` 启动，并为版本更新追加 `--python-offline`。 [离线镜像步骤](python-model-packages.md#镜像仓库不可达)

## 目录与服务选择

下面列出新建独立 Compose 安装的实际位置。检查 ZIP 和 Compose 配置时不会创建数据目录。执行解压仅写入选定文件。挂载和卷按启动的服务生效。

| 位置 | 何时出现 | 用途 |
| --- | --- | --- |
| `docker/compose.yaml` | 新统一项目 | 从清单保存，引用同目录现有模块文件，不改变挂载位置 |
| `.env.server` | 手动填写 | 应用和所选本机组件的连接设置，权限 600 |
| `docker/runtime/server.jar`、`docker/runtime/dist/`、`docker/nginx/` | 选取应用文件 | 后端、前端与代理配置 |
| `docker/docker-compose.server.yml` | 独立应用 | server、web。使用 server-logs、model-files 应用卷 |
| `install-release.sh`、`deploy.py`、`compose-down.sh` | 选取维护工具 | 日常更新和维护，解压时不会执行 |
| `docker/rule-engine-mysql/`、`docker/rule-engine-redis/` | 只在本机选择相应组件时 | 配置、数据和日志 |
| `docker/rule-engine-sftp/`、sftp-data 卷 | 本机 SFTP | 独立的服务 JAR、文件及主机密钥 |
| `docker/rule-engine-kafka/`、kafka-data 卷 | 本机 Kafka | 启动文件及消息 |
| `docker/rule-engine-elasticsearch/` | 本机 ES 或 Kibana 引导 | 工具文件。只有本机 ES 需要 data 和 logs |
| `docker/runtime/python-runtime/` | 本机 Python | 工作进程源码。外部 Python 只给 server 增加连接和现有目录挂载 |
| `.env.client`、`docker/runtime/runtime.jar` | 选择本机 SDK | 独立运行时配置及制品 |
| `releases/`、`backups/` | 平铺目录执行后续更新 | 包的暂存和备份，不是运行服务。已有共享布局沿用原 config 和 deploy-prod |

## 1. 准备服务器和发布件

示例环境为 Ubuntu 24.04 LTS x86_64。安装主机准备 Python 3、curl、openssl、unzip、cmp 和 sha256sum。运行 Compose 的主机另装 Docker Engine 与现代 Compose 插件。方式 A 的 Java 主机可直接使用 `apt-get update` 和 `apt-get install -y openjdk-17-jre-headless` 安装 Java 17。域名 HTTPS 由现有 Nginx Proxy Manager（NPM）提供。[Ubuntu 安装 Docker](https://docs.docker.com/engine/install/ubuntu/) · [Ubuntu Java 17 运行时](https://packages.ubuntu.com/noble/openjdk-17-jre-headless)

可选的 Discover 使用与包内 ES 配套的官方 Kibana 8.17.3 镜像和引导镜像 `python:3.12-alpine`。首次拉取基础服务镜像、构建模拟供应商和初始化 ClamAV 病毒库需要可达的软件源。隔离网络请提前准备对应镜像、构建依赖和病毒库。安装后在 Compose 主机检查版本及 `--wait` 支持。

~~~bash
uname -m
docker version
docker compose version
docker compose up --help | grep -E -- '--wait|--wait-timeout'
python3 --version
~~~

### 第一步　将本次发布件传到服务器

新服务器上先建一个收文件的目录。已经在运行天枢的服务器请按[第 5 节更新](#5-已有服务器更新)。

~~~bash
mkdir -p /root/tianshu-upload
~~~

将当次的 ZIP 和同名 `.zip.sha256` 上传到 `/root/tianshu-upload/`。离线清单保留在操作电脑。下面用 `本次引擎发布包.zip` 代指实际文件名。

### 第二步　核对包和文件清单

~~~bash
cd /root/tianshu-upload
sha256sum 本次引擎发布包.zip | cmp - 本次引擎发布包.zip.sha256 && unzip -Z1 本次引擎发布包.zip
~~~

确认包名、摘要和计划解压的路径。校验失败不要继续。发布包包括可选组件定义、许可证和源码，保留完整包以便后续查阅和重建。

### 第三步　选择文件并手动解压

**方式 B 的手动示例（分项目）**。统一项目按选择页的文件清单解压，须额外包含 docker/build.env。以下命令对已存在的安装目录会停止。确认安装位置再执行。只取列出的文件，不解压其他组件的定义或私有 env。

~~~bash
sha256sum 本次引擎发布包.zip | cmp - 本次引擎发布包.zip.sha256 &&
mkdir -m 0755 /root/tianshu-decision-engine &&
unzip -n 本次引擎发布包.zip '.env.server.example' 'install-release.sh' 'deploy.py' 'compose-down.sh' 'SHA256SUMS.txt' 'BUILD-INFO.txt' 'README-DEPLOY.md' 'docker/docker-compose.server.yml' 'docker/nginx/default.conf' 'docker/nginx/proxy.conf' 'docker/runtime/server.jar' 'docker/runtime/dist/*' -d /root/tianshu-decision-engine
~~~

**混合部署**。使用 DEPLOY.html 的完整选择清单，或在上述解压命令的 `-d` 前加上选定文件。只添加所需行。例子如下。

| 用户选择 | 额外解压的文件 |
| --- | --- |
| 本机 MySQL | `docker/docker-compose.mysql.yml`、`docker/credit-example.compose.yml`、`docker/rule-engine-mysql/conf.d/itlubber.cnf`。示例文件用于解析 extends，不自动导入业务数据 |
| 本机 Redis | `docker/docker-compose.redis.yml`、`docker/rule-engine-redis/redis.conf` |
| 本机 SFTP | `docker/docker-compose.sftp.yml`、`docker/docker-compose.sftp.engine-network.yml` |
| 本机 Kafka | `docker/docker-compose.kafka.yml`、`docker/rule-engine-kafka/start-kafka.sh` |
| 本机 ClamD | `docker/docker-compose.clamd.yml` |
| 本机 Python | `docker/docker-compose.python.yml` 和 `docker/runtime/python-runtime/*` |
| 外部 Python | 只加 `docker/compose.python-external.yml`，不包含运行时服务 |

JAR 方案在新的 `/opt/tianshu` 目录只解压 `.env.server.example`、`docker/runtime/server.jar` 以及 `docker/runtime/dist/*`。需要 SDK、ES 或 Kibana 时使用选择页显示的文件清单。已在运行 full 的服务器沿用旧目录，不能用上面的新装步骤覆盖。

### 第四步　填写本机配置

在安装目录创建 `.env.server`。下方创建操作会拒绝覆盖已有文件。直接将 DEPLOY.html「环境配置」中复制的内容贴入编辑器，或按 `.env.server.example` 逐项填写。私有配置包可在核验后手动取出自己的 env，保护其权限，切勿粘贴到清单页面。

~~~bash
cd /root/tianshu-decision-engine &&
(umask 077; set -C; : > .env.server) &&
vi .env.server
~~~

外部服务只填实际地址、端口和获授权的账号。外部 MySQL 无需 root 密码，外部 ES 无需本机引导密码。每个本机新凭据和 `RULE_AUTH_MASTER_KEY` 分别生成，示例命令为 `openssl rand -hex 32`。请妥善备份主密钥和生效配置。使用已有库前先备份，server 启动会核对表结构。

| 配置 | 如何填 |
| --- | --- |
| 拓扑与端口 | 同机示例统一使用 DEPLOY_PROJECT=tianshu-server、ENGINE_NETWORK=tianshu-server-engine、RUNTIME_DIR=./runtime、SERVER_REPLICAS=2。Web 默认 9090，API 默认 8080。 |
| MySQL、Redis | 设置 MYSQL_DATABASE、MYSQL_USERNAME、MYSQL_PASSWORD、REDIS_PASSWORD。仅新建本机 MySQL 时设置 MYSQL_ROOT_PASSWORD。应用数据库账号在本库需有读写、表/索引/视图 DDL、REFERENCES 和 CREATE TEMPORARY TABLES 权限。 |
| Kafka | 设置 KAFKA_USERNAME、KAFKA_PASSWORD、KAFKA_ADVERTISED_HOST。最后一项填调用方可达的宿主机地址。broker 可先启动。启用日志消费时再设置 RULE_KAFKA_ENABLED=true，创建每个项目的主题和对应的 .DLT 主题，并通过 KAFKA_SERVER_APPLICATION_JSON 把主题绑定到目标库的真实项目 ID。 |
| ES | 外部 ES 设 ELASTICSEARCH_MANAGED_BOOTSTRAP=false，只有本机 ES 需要 ELASTICSEARCH_BOOTSTRAP_PASSWORD。设置 RULE_SEARCH_ENABLED=true、RULE_SEARCH_INDEX_PREFIX、RULE_SEARCH_USERNAME 和 RULE_SEARCH_PASSWORD。默认前缀 tianshu 对应应用账号 tianshu_logs。 |
| SFTP、ClamD | 所有模式填写 ENGINE_SFTP_HOST、ENGINE_SFTP_PORT、ENGINE_SFTP_USERNAME、ENGINE_SFTP_PASSWORD 和 ENGINE_SFTP_HOST_FINGERPRINT。只有本机 SFTP 需要 SFTP_SERVER_JAR=./rule-engine-sftp/server.jar。ClamD 容器服务名为 upload-clamd，默认端口 3310。 |
| 引擎鉴权 | 所有副本共用本安装的 RULE_AUTH_MASTER_KEY。CORS_ALLOWED_ORIGIN_PATTERNS 填操作端真实来源，例如 `https://rule.hengshucredit.com,http://127.0.0.1:9090`。只通过项目或机构 HTTP 凭据执行时，可设 RULE_GLOBAL_ACCESS_ENABLED=false。需要全项目 SDK 时按第 4 节配本安装的 Ed25519 密钥对。 |
| full 配置 | 同时读取 .env.client、.env.server，同名值以最后的 .env.server 为准。full 在解析 Compose 时还要求 RUNTIME_RULE_SERVER_URL、SDK_ACCESS_TOKEN 和 RUNTIME_CORS_ALLOWED_ORIGINS 有值。容器内引擎地址可用 http://web:8080。runtime 访问令牌独立生成，来源填写实际调用方。 |

同机部署时，按 server 的运行位置选择连接地址。下表使用发布包默认端口。

宿主机使用 Web 28085、API 28086、SFTP 28090、ES 28091、Kibana 28092、ClamD 28093 时，按[自定义端口示例](../docker/publish-ports/README.md)填写环境变量并启动服务。

| 连接 | A · 宿主机 JAR | B / C · 容器内 server |
| --- | --- | --- |
| MySQL、Redis | MYSQL_HOST=127.0.0.1、REDIS_HOST=127.0.0.1，端口用宿主机映射端口 | mysql:3306、redis:6379。分离模式填 MYSQL_HOST=mysql、REDIS_HOST=redis |
| Kafka | 对外 SASL 监听，默认 127.0.0.1:9092 | KAFKA_BOOTSTRAP_SERVERS=kafka:19092。full 已内置此地址 |
| ES | RULE_SEARCH_URL=http://127.0.0.1:9200 | RULE_SEARCH_URL=http://elasticsearch:9200 |
| SFTP | ENGINE_SFTP_HOST=127.0.0.1，默认 2222 | ENGINE_SFTP_HOST=sftp，端口 2222 |
| ClamD | UPLOAD_ANTIVIRUS_HOST=127.0.0.1，使用下节回环端口覆盖 | UPLOAD_ANTIVIRUS_HOST=upload-clamd、UPLOAD_ANTIVIRUS_PORT=3310 |

同机且通过 NPM/SSH 访问时，可将 APP_BIND_ADDRESS、SERVER_PUBLIC_BIND_ADDRESS、MYSQL_BIND_ADDRESS、REDIS_BIND_ADDRESS、KAFKA_BIND_ADDRESS、ENGINE_SFTP_BIND_ADDRESS 设为 127.0.0.1。NPM 到后端走已接入的 Docker 网络或可达的专用内网地址。需要跨机连接时，按真实入口分别设置绑定地址、路由和来源授权。

## 2. 只启动明确选择的本机服务

本节供分项目和 JAR 方式使用。统一项目请用同一份 docker/compose.yaml，不能交替使用独立服务文件启动同一套服务。

**全部依赖外接时直接到第 3 节。** 每一行只供选择该本机服务的用户使用。执行前可将对应命令的 `up` 及后续参数改成 `config --services` 核对服务名。不要直接执行未指定服务名的 `up`。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.mysql.yml up -d --no-deps --wait mysql
docker compose --env-file .env.server -f docker/docker-compose.redis.yml up -d --no-deps --wait redis
docker compose --env-file .env.server -f docker/docker-compose.kafka.yml up -d --no-deps --wait kafka
~~~

如果选择以上任一服务，Compose 会建立本机共享网络。若三项均不在本机，而需要在本机单独启动 SFTP、ES、Kibana 或扫描服务，先确认共享网络。使用默认网络名且尚未存在时显式运行 `docker network create tianshu-server-engine`，在 `.env.server` 中设置 `ENGINE_NETWORK=tianshu-server-engine` 和 `ENGINE_NETWORK_EXTERNAL=true`。这时 server 复用已有网络，不负责创建或删除它。

**外部 Python**。填写 `RULE_PYTHON_ENDPOINTS`、两个独立令牌 `PYTHON_MANAGEMENT_TOKEN` 和 `PYTHON_EXECUTION_TOKEN`，以及已有的 `PYTHON_CLIENT_TLS_DIR`、`PYTHON_SHARED_EXCHANGE_DIR`。证书目录包含 ca.crt、client.crt、client.key。交换目录应已与目标环境共享。第 3 节的 server、web 命令在主文件后追加 `-f docker/compose.python-external.yml`，仅向 server 传入连接和挂载参数。目录不存在应先核对，不自动创建。使用本机 Python 时改按[本机 Python 运行时](python-model-packages.md)部署，两种覆盖文件不可混用。

**本机 Elasticsearch** 将索引和日志分别挂载到 `docker/rule-engine-elasticsearch/data/` 和 `logs/`。标准 Linux Docker 的目录属主为 1000:0。ES 8.17 所在主机用 `sysctl vm.max_map_count` 核对，低于 1048576 时在该主机的 sysctl 配置中调到至少 1048576 并生效。[Elastic 的 Docker 部署要求](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/docker.html)

在生效的服务端 env 设置 `RULE_SEARCH_ENABLED=true`、`RULE_SEARCH_INDEX_PREFIX`、`ELASTICSEARCH_BOOTSTRAP_PASSWORD` 和引擎写入身份。原有账号使用原 `RULE_SEARCH_USERNAME` 与 `RULE_SEARCH_PASSWORD`，或已有 `RULE_SEARCH_API_KEY`。已有 ES 沿用原集群及数据挂载。需要本机初始化授权时单独运行授权任务。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.elasticsearch.yml up -d --no-deps --wait elasticsearch
docker compose --env-file .env.server -f docker/docker-compose.elasticsearch.yml run --rm --no-deps es-authorization
~~~

看到 `ES 日志写入授权及两类读者角色已核对` 后即可启动 Kibana。容器健康后安全接口短暂返回 `503` 会重试，持续失败时按授权排查步骤检查集群。 [外部 ES、CA 和授权排查](../docker/rule-engine-elasticsearch/README.md#已有服务账号升级)

**本机 SFTP** 使用业务数据库校验账号。仅本机选择 SFTP 时复制独立 JAR，设 `ENGINE_SFTP_HOST=sftp`、`ENGINE_SFTP_PORT=2222` 和 `SFTP_SERVER_JAR=./rule-engine-sftp/server.jar`。MySQL 在外部时保留原远程地址。指纹由用户从本机本次启动的可信日志核对并写入 env。外部 SFTP 直接使用对方确认的指纹，不复制 JAR、不启动本机 SFTP。

~~~bash
test ! -e docker/rule-engine-sftp/server.jar && install -D -m 0644 docker/runtime/server.jar docker/rule-engine-sftp/server.jar
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml up -d --no-deps --wait sftp
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml logs --no-color sftp | grep 'SFTP host fingerprint' | tail -1
~~~

外部合作方可直接连 TCP 2222，或通过 Nginx Proxy Manager 的 Stream 连接 SFTP。控制台上传账户支持控制台密码、独立密码或 SSH 公钥。项目或机构凭据也可单独开通 SFTP。[SFTP 公网接入](sftp-public-access.md) · [机构鉴权](institution-auth.md)

**ClamD** 是 ClamAV 的扫描服务，上传 ONNX 等模型和导入含模型的项目时会使用。**方式 B/C** 通过容器网络连接扫描服务。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml up -d --no-deps --wait --wait-timeout 900 upload-clamd
~~~

**方式 A** 选择下面这条带回环端口的启动方式，宿主机 Java 才能连接容器内的 3310。首次病毒库下载需要可用的软件源或内部镜像。

~~~bash
cat > docker/docker-compose.clamd.host.yml <<'YAML'
services:
  upload-clamd:
    ports: ["127.0.0.1:3310:3310"]
YAML
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml -f docker/docker-compose.clamd.host.yml up -d --no-deps --wait --wait-timeout 900 upload-clamd
~~~

**跨主机分离部署**时，在基础服务主机启动这些 Compose，并把应用端地址换成可达的内网 DNS/IP 和实际监听端口。Docker 服务名只能在对应网络内解析。MySQL、Redis、SFTP 和 Kafka 使用各自的绑定地址与映射端口。包内 ES 默认只发布 127.0.0.1:9200，ClamD 默认只有容器端口。跨主机时，为 ES 提供内网认证入口，为 ClamD 增加仅应用主机可达的内网端口。若 MySQL 也与 SFTP 分机，覆盖文件里的 MYSQL_HOST 和 MYSQL_PORT 同样填真实数据库地址。Kafka 对外公布的地址必须能从应用主机访问。

## 3. 兼容部署方式的应用启动

### A · JAR 直接部署

在 `/opt/tianshu` 执行。server 从工作目录读取 `.env.server`。首次建立 `current`，指向成套的 JAR 和 Web 文件。

~~~bash
ln -s docker/runtime current
java -version
~~~

前台启动命令为 `java -jar current/server.jar`。长期运行时选择 systemd 托管，配套 Web 提供 `current/dist/` 静态文件并将完整的 `/api/` 路径代理到 JAR。首次创建服务用户、安装 systemd 单元及启动 Web 的命令见 [JAR 部署步骤](deployment-jar.md)。

宿主机 JAR 如果启用 Kafka 消费，需要在 Spring 的外部配置中设置 spring.kafka.bootstrap-servers、对外监听所需的 SASL_PLAINTEXT / PLAIN 凭据及 rule-engine.kafka.topic-projects。可通过 `java -jar current/server.jar --spring.config.additional-location=file:./jar-kafka.yml` 加载该文件。Compose 会替容器映射这些参数。配置格式见[项目级 Kafka 日志接入](kafka-execution-logs.md)。

### B · 基础服务与天枢分开部署

实际依赖可达、SFTP 指纹已保存后，运行一个 Web 和两个 server。副本数按机器容量调整，每个副本分别占用 SERVER_MEMORY_LIMIT。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.server.yml config --services
docker compose --env-file .env.server -f docker/docker-compose.server.yml up -d --no-deps --wait server
docker compose --env-file .env.server -f docker/docker-compose.server.yml up -d --no-deps --wait web
docker compose --env-file .env.server -f docker/docker-compose.server.yml ps
~~~

Web 内的 Nginx 将 `/api/` 分配给多个 server。按第 1 节设置回环绑定后，控制台为 `127.0.0.1:9090`，API 健康检查为 `127.0.0.1:8080`。NPM 使用同网络的 `web:80`，或使用可达的内网 Web 地址。同机多副本用于进程级扩容。

### C · full 部署

仅供已选 full 的本机 MySQL、Redis 和 Kafka 拓扑。核对密钥和挂载，逐项确认要启动的服务。

~~~bash
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --no-deps --wait mysql redis kafka
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --no-deps --wait --scale server=2 server web
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml ps
~~~

需要独立 SDK runtime 时，先在 .env.client 中填入与鉴权方式匹配的真实凭据和相应项目配置，然后启动 sdk（默认 7071，可用 RUNTIME_SDK_PORT 调整）。仅在需要 SDK 时执行以下命令。

~~~bash
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --no-deps --wait sdk
~~~

## 4. 首次登录和业务接入

**首次注册**。先用 SSH 本地转发连接 Web，在运维电脑执行 `ssh -N -L 9090:127.0.0.1:9090 运维用户@服务器`，浏览器打开 `http://127.0.0.1:9090/#/register` 创建首个超管。随后在 NPM 的 Proxy Host 把业务域名转发至 Web，启用该域名的 HTTPS。示例为 `https://rule.hengshucredit.com/`。已有环境沿用已注册的账号。

**启用 Kibana Discover**。完成 ES 启动与授权后，在生效 env 设置 `KIBANA_PUBLIC_URL=https://rule.example.com/es` 和 `KIBANA_HOST_PORT`。要同时开通一位获准查看此前缀全部项目日志的个人读者，填写 `KIBANA_READER_USERNAME` 及至少 12 位的 `KIBANA_READER_PASSWORD`。旧 Elasticvue 正占用目标端口时，先按切换步骤停止该网页服务。 [独立网络、外部集群和 CA 配置](../docker/rule-engine-elasticsearch/README.md#kibana-discover) · [Elasticvue 切换](../docker/rule-engine-elasticsearch/README.md#从-elasticvue-切换)

~~~bash
# 仅本机 ES 且需要授权时选择下面的引导任务。外部 ES 请直接配置已有服务令牌。
docker compose --env-file .env.server -f docker/docker-compose.kibana.yml run --rm --no-deps kibana-bootstrap
docker compose --env-file .env.server -f docker/docker-compose.kibana.yml up -d --no-deps --wait kibana
~~~

外部 Kibana 只填写入口地址，跳过本机部署。Kibana 健康后，在 NPM 将完整的 `/es/` 路径转发到 `kibana:5601`。让所有 server 加载新配置。容器默认从 `http://kibana:5601/es`、JAR 默认从公开基址核对数据视图，可用 `KIBANA_INTERNAL_URL` 覆盖。待 `logSearch.kibanaStatus=READY`，在 **执行日志 → 运行状态 → 打开 Kibana Discover** 或从本站 `/es/` 用读者账号查单。 [订单查询示例](kibana-order-history.md)

**统一项目的衡枢真信演示**。仅在隔离新环境中使用。选择本机 MySQL、Redis 和可用的 ClamD，确认平台 SFTP 连接，再把“衡枢真信”设为“本机部署”。下载并安装本次配置，完成普通启动后按[第 5 步](deployment.html#credit-demo)单独导入。用[开放接口示例](java-service-integration.html#example)验证通过和法院拒绝。此流程无需以下离线项目集。

**另行分发的演示项目集**。先在天枢安装目录复制演示 ZIP 和对应的校验文件，再解压模拟供应商。

~~~bash
cp /root/tianshu-upload/hengshu-*.zip* . &&
sha256sum -c hengshu-demo-runtime.zip.sha256 hengshu-credit-routing-cache.project-set.zip.sha256 &&
  python3 -m zipfile -e hengshu-demo-runtime.zip .
~~~

方式 B/C 在安装目录执行下面一行。方式 A 按 [宿主机 JAR 的演示步骤](deployment-jar.md#导入三个演示项目) 启动模拟供应商。

~~~bash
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

**机构与 SFTP**。进入 **项目管理 → 全局项目鉴权**，按机构新增凭据，同种方式可同时给多家机构使用。每条凭据可选择仅全局、全局及指定项目或全局及全部项目。勾选开通 SFTP 后，Basic 用原用户名密码，API Key 用控制台给出的 SFTP 登录名和原 Key，HMAC 用原 Access Key 和 Secret，一步登录。全项目 SDK 另配 Ed25519 密钥，server 只保存公钥。控制台个人上传账户默认使用控制台密码，也可选择独立密码或 SSH 公钥。[项目及 SDK 鉴权](institution-auth.md) · [机构 SFTP 登录](institution-sftp.md)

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

统一项目也使用原有更新入口。保留现场 `docker/compose.yaml`、模块定义、网络、项目名和数据卷，根据实际应用容器更新 server、web 以及已部署的 Python Runtime 和 SDK。不要在统一项目的更新命令上追加 `--with` 或 `--sdk`。如需增减组件，先核对新的清单、实际配置和挂载，再单独实施。

原分项目和 full 继续按容器标签与布局记录更新，不会自动合并。迁移是独立的维护操作，详见[已有部署迁移](#已有部署迁移)。

<details>
<summary>需要自己生成新版本 ZIP 时，在构建机上打包</summary>

在源码仓库根目录运行一条打包命令，构建机需 Node.js 20.19+ 和支持 Linux 容器的 Docker。新 ZIP、同名 `.sha256` 和安装脚本会出现在 `output/`。若需同时运行测试，给这条命令追加 `--with-tests`。

~~~bash
node scripts/package-deployment.mjs
~~~

</details>

**更新前**，记录当前副本数、端口、Compose 主文件和所有覆盖文件。若之前运行了演示初始化脚本并单独给 server 追加了临时覆盖，先按第 4 节恢复日常启动参数。备份 MySQL（含二进制模型，逻辑备份使用 `mysqldump --single-transaction --hex-blob`）、生效 env 与原 `RULE_AUTH_MASTER_KEY`、模型文件、SFTP 数据卷及主机密钥。使用 ES 时保存可恢复快照，使用演示绑定时保留私有卷。旧部署首次启用本机随包 ES 时先配置连接和写入身份，再在下面的更新命令末尾追加 `--with es`。安装器会先启动并授权 ES。

**统一项目、方式 B/C 日常更新**。在电脑上打开资料包，把里面这两个文件上传到服务器**原来运行天枢的安装目录**，也就是已有 `install-release.sh` 的目录。自己打包时，这两个文件来自 `output/`。

- `本次引擎发布包.zip`
- `本次引擎发布包.zip.sha256`

登录服务器，进入原安装目录（通常是 `cd /root/tianshu-decision-engine`），执行下面一行。脚本缺失或需要更新时，将同一批发布文件中的 `install-release.sh` 一并上传。

~~~bash
bash install-release.sh 本次引擎发布包.zip
~~~

原来用根目录 `.env.server` 的部署继续读取这份配置。带 `.deployment-layout.json` 的共享部署读取 `config/.env.server`，full 同时使用同目录的 `.env.client`。安装器会识别布局。已有 `deploy-prod/` 旧目录但缺少布局记录时，先按包内 `README-DEPLOY.md` 核对原运行目录及挂载。

安装器识别现有 Compose 和副本数，备份应用，替换 server、Web 以及已部署的 SDK，重建并等待健康检查。维护窗口内有短暂停服。数据库结构由 server 在命名锁内自动比对、升级、复核。已有机构凭据升级后默认仅全局，可在项目管理中逐条扩大范围。若现场 Compose 早于 ES 或 SFTP 功能，更新前先将本包相同拓扑中缺少的服务环境变量映射合入原定义。

更新启用 ES 的 server 时，安装器在替换应用前使用本次已校验的发布文件和现场配置核对授权。原标准角色会补齐五类日志索引权限，密码不匹配或角色冲突会报告失败，旧应用继续运行。外部 HTTPS 集群可通过 `ELASTICSEARCH_MANAGED_BOOTSTRAP=true` 显式委托授权。[服务账号与升级](../docker/rule-engine-elasticsearch/README.md#已有服务账号升级)

**旧日志查看入口**。已有 Kibana 的部署需先对照合并新版 Kibana Compose、引导脚本及 server 环境变量映射，保留现场配置，再启动 Kibana 并重建原副本。已有独立 Elasticvue 的部署，在维护窗口停止旧网页容器，复用原宿主机端口并切换 NPM 上游。原 ES 用户由管理员追加 Discover 角色。详细步骤含现有 Compose 合并和账号核验。[迁移已有入口](../docker/rule-engine-elasticsearch/README.md#从-elasticvue-切换)

**方式 A** 将引擎 ZIP 和校验文件放入 `/opt/tianshu`，在该目录执行。示例使用第 3 节的 systemd 服务和 `current` 链接。更新前记录 `readlink -f current` 的结果，保留原版本目录。

~~~bash
set -e
ZIP=本次引擎发布包.zip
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
ZIP=本次引擎发布包.zip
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

## 已有部署迁移

原项目正常使用时可以继续保留。需要合并本机多个 Compose 项目时，单独安排维护窗口，先在隔离副本演练。不能仅修改 DEPLOY_PROJECT 后直接执行 up。

1. **盘点**。记录每个旧项目名、原 -f 顺序、env、生效端口、网络和副本数。逐项核对容器的实际挂载来源，特别是 Kafka、SFTP、SDK 订单、Python 环境和交换目录。备份数据库与二进制制品、文件目录、主密钥、服务凭据、SFTP 主机密钥与所有命名卷，验收可恢复性。
2. **编制候选清单**。以旧 server 项目名和旧网络名为首选，同机服务逐个勾选。保持旧目录和全部绑定挂载不变。先在独立副本或同目录候选文件中校验，不覆盖原定义。已整理的部署继续使用 config/ 下的 env 和实际 RUNTIME_DIR。原来的独立服务若有不同的逻辑网络键，仅在候选副本中按本版模块定义对齐，例如 ClamD 统一使用 rule-engine。
3. **复用数据卷**。新项目名会影响默认卷名。对原属于其他项目的卷逐个绑定实际卷名，在声明该卷的文件中设置 external 和 name。例如下面的 sftp-data。server 通过 include 引入的卷在相应模块中调整，不能在入口重复声明同名资源。原网络由其他项目创建且继续沿用时设置 ENGINE_NETWORK_EXTERNAL=true。先确认网络和外部卷确实存在，不能用新空卷代替原数据。

~~~yaml
volumes:
  sftp-data:
    external: true
    name: tianshu-sftp_sftp-data
~~~

示例卷名仅供说明，以原容器实际挂载为准。使用新旧文件分别执行 config 核对服务、卷、网络、别名及主机端口。注意完整渲染结果可能包含敏感凭据，切勿粘贴到工单。

4. **切换**。停止业务入口和写入，按原项目逐项停止相关容器，妥善保留原定义与可恢复的旧实例。不要删除数据卷、使用 --remove-orphans 或让两个数据库容器同时挂载同一份数据。确认原服务释放端口、网络别名和文件后，才按候选清单逐个启动。核对数据库内容、SFTP 指纹、应用副本、规则实际版本、日志与费用。切换成功后确认不再有重复的旧容器标签被日常更新识别。
5. **回退**。如果验证失败，先停止新项目写入和本次启动的容器，再核对数据结构与备份兼容性，恢复原 Compose 文件、项目名、环境和卷绑定。确认数据一致后逐项恢复旧服务。不要把此流程与旧版目录整理或版本升级合并执行。

## 查看状态与日志

打开[离线部署清单](deployment.html#deployment-selector)，按已部署的拓扑选择本机组件。点击「全部」或组件名，再选择运行状态、资源用量、最近日志或实时日志。已有共享布局将配置位置切换到 `config/`。命令在原安装目录执行，若启用了自定义项目名或其他覆盖文件，请保留原来的 `-p` 与 `-f` 参数。

以下示例适用于根目录使用 `.env.server` 的统一项目。状态查询包含已停止的容器。资源用量按服务采样。最近日志按容器取 200 行，实时日志先显示最近 100 行再持续跟踪。不同 Compose 组合的实时命令分别在独立终端执行，按 `Ctrl+C` 可停止查看，服务继续运行。

~~~bash
docker compose --env-file .env.server -f docker/compose.yaml ps --all
docker compose --env-file .env.server -f docker/compose.yaml stats --no-stream server
docker compose --env-file .env.server -f docker/compose.yaml logs --timestamps --tail 200 server web
docker compose --env-file .env.server -f docker/compose.yaml logs --follow --timestamps --tail 100
~~~

## 6. 上线验收

~~~bash
curl -fsS --retry 60 --retry-connrefused --retry-delay 2 http://127.0.0.1:8080/actuator/health/readiness
curl -fsS -o /dev/null -w 'Web HTTP %{http_code}\n' http://127.0.0.1:9090/
~~~

1. **进程和页面**。readiness 返回 `UP`，Web 返回 200。B/C 使用第 3 节本拓扑的 `ps` 逐个核对 server 副本健康，再从实际 HTTPS 域名登录控制台。
2. **决策与账单**。用已授权凭据从规则或实验的正式接口执行一笔已知输入，记录响应中的追踪号。使用演示时分别验证授信准入、人脸活体识别、证照一致性对比。从授信的随机额度实验发起新进件，按命中分支核对结果。有断点的进件以原凭据和原追踪号继续，核对实验分支、衍生值、缓存命中及计费明细。
3. **MySQL 与 ES 对账**。在天枢库按同一追踪号查询下面的行，等后台完成投递后 `es_due_at` 应为 NULL。从运行状态打开“订单历史（实际前缀）”，输入 KQL `trace_id:"实际追踪号"`。按 `_index` 区分执行与调用日志，在执行行比对追踪号、规则、成功状态，以及 `stamp` 最后一个 `#` 后的修订与 MySQL 的 `es_revision`。[日志存储与投递](elasticsearch-log-storage.md)
4. **上传与鉴权**。从合作方网络实际登录 SFTP，在本账户目录上传、下载样本并比对摘要。用只授予指定项目的凭据分别调用已授权和未授权的已发布资源，确认范围按预期生效。用获准的个人 ES 账号登录 Discover，确认可以查询本前缀的执行与调用日志。

~~~sql
SELECT id, trace_id, rule_code, success, es_revision, es_due_at
FROM rule_execution_log
WHERE trace_id = '替换为实际追踪号';
~~~
