# 配置天枢宿主机端口

本例适用于同机 Docker 分离部署和 full 部署。使用本次引擎发布包内的 `docker/publish-ports/` 和同版本的服务 Compose 文件。Web、server 和基础服务接入引擎网络，SFTP 通过宿主机 TCP 端口直接接入。

## 1. 编辑生效的 .env.server

仓库和引擎 ZIP 中的通用模板叫 `.env.server.example`。下面的数值对应本次六个宿主机端口。例如模板的 `FRONTEND_PORT=9090` 在这套部署中改为 `28085`。Docker 网络内的 SFTP、ES、ClamD 分别使用 2222、9200、3310。

旧部署缺少下列环境变量时，需手工补上 `ENGINE_SFTP_HOST_PORT`、`CLAMD_HOST_PORT`、`TIANSHU_SERVICE_BIND_IP`。三个参数由本页的 Compose 覆盖文件读取。请将端口配置合并进正在使用的 `.env.server`（共享布局为 `config/.env.server`），保留本站密码、主密钥和 SFTP 指纹。

把下面同名行改成示例值，缺少的行再补上。把三处 `192.168.10.20` 换成这台服务器**实际拥有、调用方能到达的内网网卡 IPv4 地址**。ES、Kibana 和 ClamD 的内网监听使用这个具体地址。ES 和 Kibana 同时保留回环入口供本机运维。包内 ES 使用 HTTP，ClamD 的 TCP 服务没有用户鉴权，这两个端口应只向可信内网放行。

~~~dotenv
FRONTEND_PORT=28085
SERVER_PUBLIC_PORT=28086
ENGINE_SFTP_HOST_PORT=28090
ELASTICSEARCH_HOST_PORT=28091
KIBANA_HOST_PORT=28092
CLAMD_HOST_PORT=28093

APP_BIND_ADDRESS=192.168.10.20
SERVER_PUBLIC_BIND_ADDRESS=192.168.10.20
TIANSHU_SERVICE_BIND_IP=192.168.10.20
ENGINE_SFTP_BIND_ADDRESS=0.0.0.0

ENGINE_SFTP_HOST=sftp
ENGINE_SFTP_PORT=2222
RULE_SEARCH_URL=http://elasticsearch:9200
KIBANA_PUBLIC_URL=https://rule.example.com/es
LEDGER_ANTIVIRUS_HOST=upload-clamd
LEDGER_ANTIVIRUS_PORT=3310
UPLOAD_ANTIVIRUS_HOST=upload-clamd
UPLOAD_ANTIVIRUS_PORT=3310
~~~

将 `KIBANA_PUBLIC_URL` 的示例域名换成本站域名。启动 Kibana 前，先在已就绪的 ES 中签发 `elastic/kibana` 服务令牌，将值填入 `KIBANA_SERVICE_ACCOUNT_TOKEN`。首次部署先执行下面的 ES 启动命令，完成签发后再执行 Kibana 命令。[服务令牌与个人读者授权](../rule-engine-elasticsearch/README.md#kibana-discover)

同一数据库的 server 副本继续使用相同的 ES 索引前缀。full 若同时运行独立 SDK，它也会使用 `APP_BIND_ADDRESS`。如需从公网交件，在公网入口将获准合作方的 TCP 28090 转发至 SFTP 主机 28090。

## 2. 应用映射

在安装根目录执行。以下使用平铺布局。共享布局的命令把 `.env.server`、`.env.client` 改为 `config/.env.server`、`config/.env.client`。保留现场原 Compose 项目名和网络覆盖文件。新装先按主教程准备网络、持久化目录、密码与镜像。如果缺少 `docker/docker-compose.sftp.engine-network.yml`，将引擎部署资料总包 `docker/` 下的同名文件复制到安装目录的 `docker/`。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml -f docker/publish-ports/sftp.yml up -d --wait sftp
docker compose --env-file .env.server -f docker/docker-compose.elasticsearch.yml -f docker/publish-ports/elasticsearch.yml up -d elasticsearch
docker compose --env-file .env.server -f docker/docker-compose.kibana.yml -f docker/publish-ports/kibana.yml up -d kibana
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml -f docker/publish-ports/clamd.yml up -d --wait --wait-timeout 900 upload-clamd
~~~

SFTP 覆盖文件用 `!override` 将宿主机端口替换为 28090。若旧版 Compose 提示不认识该标签，在原 `docker/docker-compose.sftp.yml` 中将 `ports` 下的映射改为 `"${ENGINE_SFTP_BIND_ADDRESS:-127.0.0.1}:${ENGINE_SFTP_HOST_PORT:-2222}:2222"`，再执行上面的 SFTP 命令并省略 `-f docker/publish-ports/sftp.yml`。首次启动后从可信 SFTP 日志取指纹填回 `.env.server`。[Docker Compose 端口覆盖](https://docs.docker.com/reference/compose-file/merge/#replace-value)

若 Kibana 与 NPM 共用独立网络，设置 `NPM_NETWORK` 并在 `up` 前追加 `-f docker/docker-compose.kibana.npm-network.yml`。Kibana 就绪后，按本页端口初始化数据视图和角色。

~~~bash
python3 docker/rule-engine-elasticsearch/setup_kibana.py --url http://127.0.0.1:28092/es --prefix tianshu
~~~

首次部署本机 ES，待集群就绪后创建引擎写入账号。升级旧环境时沿用原账号、前缀及宿主端口，在本次发布包解压目录给下列命令加上 `--role-only` 以升级映射管理权限。[已有服务账号升级](../rule-engine-elasticsearch/README.md#已有服务账号升级)

~~~bash
python3 docker/rule-engine-elasticsearch/setup_es_user.py --port 28091 --prefix tianshu
~~~

Web 与 server 按现场拓扑**选一条**。以下以两个 server 副本为例，已有安装沿用实际副本数。

~~~bash
# 分开部署
docker compose --env-file .env.server -f docker/docker-compose.server.yml up -d --wait --scale server=2 server web
# full 部署
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d --wait --scale server=2 server web
~~~

## 3. 验收

| 服务 | 宿主机访问 | Docker 网络内的地址 |
| --- | --- | --- |
| Web | http://服务器内网IP:28085/ | web:80 |
| Server API | http://服务器内网IP:28086/actuator/health/readiness | web:8080 |
| SFTP | sftp -P 28090 用户名@合作方可达域名 | sftp:2222 |
| ES | http://服务器内网IP:28091 | elasticsearch:9200 |
| Kibana Discover | http://服务器内网IP:28092/es/ | kibana:5601 |
| ClamD | 服务器内网IP:28093（TCP） | upload-clamd:3310 |

首次注册可从运维内网打开 `http://服务器内网IP:28085/#/register`。如按站点策略配置了 `CORS_ALLOWED_ORIGIN_PATTERNS`，加入浏览器实际使用的来源（包括端口）。容器内的模拟供应商回调继续用 `http://web:8080`。

NPM 与服务同网络时，域名根路径转发到 `web:80`，`/es/` 完整转发到 `kibana:5601`。NPM 在另一台机器时，对应上游使用服务器内网 IP 的 28085 和 28092。

若改由**同机 NPM Stream** 接公网 SFTP，将 `ENGINE_SFTP_BIND_ADDRESS` 设为 `127.0.0.1`、`ENGINE_SFTP_HOST_PORT` 设为 `2222`，让 NPM 独占宿主机 TCP 28090。NPM 发布 `28090:28090/tcp`，Stream 转发至共享网络的 `sftp:2222`。若使用原有 NPM 专用网络覆盖，保留其 Compose 参数，转发主机使用该网络别名 `tianshu-sftp`。

**宿主机 JAR 直跑**时，Java API 设置 `SERVER_PORT=28086`。若使用上面的 SFTP 直连映射，JAR 配 `ENGINE_SFTP_HOST=127.0.0.1`、`ENGINE_SFTP_PORT=28090` 和 `RULE_SEARCH_URL=http://127.0.0.1:28091`。Kibana 容器另设 `KIBANA_ELASTICSEARCH_URL=http://elasticsearch:9200`。两组杀毒 HOST 填上面选的内网 IP，PORT 填 `28093`。JAR 教程配套的静态 Web 使用 `FRONTEND_PORT=28085` 和 `jar-web:80`，模拟供应商回调可用 `http://jar-web:8080`。
