# 天枢 Elasticsearch 部署

本发布包配套 Elasticsearch 8.17.3。下面的 Compose 启动单节点，将 `docker/rule-engine-elasticsearch/data/` 绑定到 `/usr/share/elasticsearch/data`，使用 512 MiB Java 堆和天枢已有的 Docker 网络。HTTP 发布在宿主机回环地址，引擎通过容器网络连接。同机单节点适合演示或接受单机故障的环境。已有高可用 ES 的生产环境可直接接入现有集群。

以下命令在服务器的天枢安装目录执行。已整理布局使用 `config/.env.server`，平铺布局将命令中的该路径换为 `.env.server`。保留实际的项目名、网络名、端口、覆盖文件和副本数。

## 1. 准备网络和生效配置

新装并启用 ES 时，先启动 MySQL 等基础服务建立引擎网络，再启动 ES、创建日志账号，最后启动 server。已有环境可在应用更新前完成 ES 部署。使用下面的命令核对现有 server 的网络，`ENGINE_NETWORK` 填实际网络名。[三种部署方式与更新命令](../../docs/deployment-quickstart.md)

```bash
docker ps --filter label=com.docker.compose.service=server --format '{{.Names}} {{.Networks}}'
```

在天枢安装根目录使用 `docker/docker-compose.elasticsearch.yml`。安装脚本会补齐缺少的 ES 定义和说明。若需先部署 ES，将交付包暂存目录中的这两个 Compose 文件及 `docker/rule-engine-elasticsearch/` 下的 README 和账号工具按原相对路径放入安装目录。已经运行过 ES 的环境，先检查挂载并按下方“旧命名卷迁移”处理。

首次部署准备数据和文件日志目录。`data/` 保存索引和节点元数据，`logs/` 接收镜像写入 `/usr/share/elasticsearch/logs` 的文件（例如 JVM GC 日志）。容器标准输出仍可通过 Compose 查看。官方镜像进程使用 UID 1000、GID 0，目录须允许该身份写入。以下 Bash 命令适用于标准 Linux Docker。使用 rootless 或用户映射时，按宿主机实际映射赋权。

```bash
sudo install -d -o 1000 -g 0 -m 0770 docker/rule-engine-elasticsearch/{data,logs}
```

下列变量写入生效的服务端 env。

```dotenv
ENGINE_NETWORK=tianshu-server-engine
ELASTICSEARCH_PROJECT=tianshu-elasticsearch
ELASTICSEARCH_HOST_PORT=9200
ELASTICSEARCH_IMAGE=docker.elastic.co/elasticsearch/elasticsearch:8.17.3
ELASTICSEARCH_BOOTSTRAP_PASSWORD=<从本安装的密钥管理系统取得的强密码>
```

首次使用空数据目录时，ES 使用该密码初始化管理员 `elastic`。复用已有数据目录时，使用已有管理员密码。env 文件中保留本安装的真实值并限制文件权限。更改索引前缀或 ES 项目名前，请先确认要使用的索引和实际挂载路径。

目标主机无法访问镜像仓库时，可在可联网的 Linux amd64 主机用 `docker image save -o elasticsearch-8.17.3.tar docker.elastic.co/elasticsearch/elasticsearch:8.17.3` 导出相同版本的镜像，传至目标机后执行 `docker image load -i elasticsearch-8.17.3.tar`，再运行下面的 Compose 命令。

## 2. 启动 ES 并自动授权

先在生效的服务端 env 配置 `RULE_SEARCH_ENABLED=true`、`RULE_SEARCH_INDEX_PREFIX`、`ELASTICSEARCH_BOOTSTRAP_PASSWORD`，以及 `RULE_SEARCH_USERNAME` 和 `RULE_SEARCH_PASSWORD`，或 `RULE_SEARCH_API_KEY`。默认前缀为 `tianshu`，对应的标准写入账号是 `tianshu_logs`。已有账号及管理员分别使用现场的原凭据。平铺安装读取 `.env.server`，共享布局读取 `config/.env.server`。离线安装还需提前准备 `python:3.12-alpine` 镜像。

在安装目录执行 `bash install-release.sh start es` 即可启动并授权。若直接使用新版 Compose 文件，下面的命令会启动 ES 并等待一次性授权任务退出。平铺安装将 `config/.env.server` 换为 `.env.server`。

```bash
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml run --rm -T es-authorization
```

直接运行完整 ES Compose 的 `up -d` 也会启动授权任务。若只点名 `up -d elasticsearch`，Compose 仅启动 ES 容器。

| 身份 | 自动处理范围 |
| --- | --- |
| 日志写入账号 | 创建或核验 `RULE_SEARCH_USERNAME`，维护本前缀的 `<前缀>_log_access`。该角色拥有集群模板管理权限，以及执行、调用、历史特征、规则步骤和运维五类索引的管理、写入及读取权限。 |
| 订单读者 | 准备 `<前缀>_log_reader`，允许读取执行和调用日志、在默认空间使用 Discover。配置 `KIBANA_READER_USERNAME/PASSWORD` 可同时创建或核验个人账号。 |
| 运维读者 | 准备 `<前缀>_operations_reader`，只读本前缀的运维索引，具有默认空间的 Discover 读取权限。配置 `KIBANA_OPERATIONS_READER_USERNAME/PASSWORD` 可同时创建或核验独立账号。 |
| Kibana | `start kibana` 会准备并复用私有卷中的 `elastic/kibana` 服务令牌，也支持使用现场显式提供的令牌。标准写入账号负责创建数据视图时会自动补齐所需 Kibana 权限。 |

### 已有服务账号升级

日常 ZIP 更新和 `start server` 会读取生效的 `.env.server`，在启动 server 前核对授权。旧版四类索引的标准写入角色将自动补齐 `operations`；已有账号先验证原密码。不同权限的现场角色、停用的账户或错误密码会给出明确结果。对使用已有自定义角色的写入账号或 API Key，引导器核验有效权限，权限调整由该身份的管理方负责。授权任务不会更改索引副本策略。

在默认自动模式下，若本地 ES 尚未就绪，安装器会为 server 留下一个专属后台任务，继续启动引擎。ES 恢复后，任务自动补齐权限并退出，运行期间可用安装器输出的 `docker logs` 命令查看进度。凭据、证书和角色不匹配会明确报错。专门执行 `start es` 时会等待授权结果。

ES 容器健康后，安全索引仍可能在恢复。管理员认证成功后，授权接口若短暂返回 `503`，授权器会在 60 秒的重试窗口内重新读取现有账号和角色，再补齐缺失授权。持续返回 `503` 时，用原项目和生效 env 查看集群健康与角色接口。`curl` 会提示输入管理员密码。

```bash
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml exec elasticsearch \
  curl -sS -u elastic --max-time 70 -w '\nHTTP %{http_code}\n' \
  'http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow&timeout=60s&filter_path=status,timed_out,unassigned_primary_shards' \
  'http://127.0.0.1:9200/_security/role?filter_path=error.type,error.reason,status'
```

两个请求均返回 `200`，集群为 `yellow` 或 `green` 且 `timed_out=false` 时，可重试原 `start es` 或更新命令。集群为 `red` 或权限接口持续 `503` 时，结合 ES 日志检查安全索引主分片及数据盘空间，沿用原数据挂载。 [集群健康 API](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/cluster-health.html) · [主分片排查](https://www.elastic.co/docs/troubleshoot/elasticsearch/diagnose-unassigned-shards)

`ELASTICSEARCH_MANAGED_BOOTSTRAP` 默认是 `auto`。随包 ES 使用容器地址 `http://elasticsearch:9200`；宿主机 JAR 使用本机回环和已配置的 `ELASTICSEARCH_HOST_PORT` 时，引导器会换用容器地址。要委托管理外部 ES，设置 `true`、受信任的 HTTPS 地址和有效管理员凭据；私有 CA 使用 `KIBANA_ES_CA_FILE`。安装器会挂载该文件，直接运行 Compose 时加 `-f docker/es-authorization.ca.yml`。`false` 适用于授权完全由部署方管理的环境。

## 3. 启用所有 server 副本

仅对外部受托 HTTPS 集群执行一次核对时，可使用下面的独立 Compose 定义。使用系统受信 CA 时省略第二个 `-f`。

```bash
docker compose --env-file config/.env.server -f docker/es-authorization.compose.yml -f docker/es-authorization.ca.yml run --rm --no-deps -T es-authorization
```

在同一份服务端 env 中填写以下应用连接参数。

```dotenv
RULE_SEARCH_ENABLED=true
RULE_SEARCH_URL=http://elasticsearch:9200
RULE_SEARCH_INDEX_PREFIX=tianshu
RULE_SEARCH_API_KEY=
RULE_SEARCH_USERNAME=tianshu_logs
RULE_SEARCH_PASSWORD=<该部署的应用密码>
RULE_SEARCH_COMPACT_LOGS=false
```

容器内使用 `elasticsearch:9200`。前缀须与账号授权一致，所有副本共用同一前缀、业务时区和主密钥。需要压缩已确认投递的大追踪时可将 `RULE_SEARCH_COMPACT_LOGS` 设为 `true`。已有部署先备份数据库，再核对实际 server Compose 的 `services.server.environment` 是否传入以上 `RULE_SEARCH_*` 项。旧定义缺项时，从本包内相同拓扑的 Compose 合并这些映射。安装入口会保留服务器现有 Compose 和 env。

在安装目录执行本次更新，所有副本会加载新配置并核对数据库结构。

```bash
bash install-release.sh 本次引擎发布包.zip
```

**接入已有 ES 集群**时，从本节开始配置即可。将 `RULE_SEARCH_URL` 设为 server 可达的 HTTPS 地址，私有 CA 加入各 server 的 JVM 信任库。可使用预先签发且具备上述权限的 `RULE_SEARCH_API_KEY`，填入 encoded 值并留空用户名和密码。每套独立引擎安装使用独立索引前缀。

## 4. 验收和回切

**日志副本策略。** 需要调整日志索引冗余时，使用独立的 `log_replica_policy.py` 核对 ES 节点配置。只有集群完整返回、且唯一节点明确设置了 `discovery.type=single-node` 时，才为该前缀的执行日志、模块调用、历史特征、规则步骤和运维事件月索引配置 `auto_expand_replicas=0-1`。单节点保存一份主分片；如需容忍节点故障，应部署多个数据节点并规划固定副本数。多节点发现模式的集群即使暂时只剩一台，也会保留缺失副本告警。

**原有环境升级。** 升级到包含本修复的 server 后，使用 ES 运维账号在维护窗口执行一次下列命令。工具随发布包安装，支持重复执行。前缀使用当前部署的 `RULE_SEARCH_INDEX_PREFIX`。没有自定义该值时为 `tianshu`。

```bash
python3 docker/rule-engine-elasticsearch/log_replica_policy.py --url http://127.0.0.1:9200 --prefix tianshu
```

外部集群可以使用 `--url https://实际集群地址 --username 运维账号`，私有 CA 使用 `--ca-file` 指定。自动模式会保留现有月索引的自定义副本设置。部署方可显式传入 `--replicas 1`（或自身 SLA 要求的副本数）统一更新该前缀五类月索引和后续月份；将单节点部署改成高可用集群时应执行此步骤。显式设置固定副本数后，重复配置服务账号会沿用该策略。运维账号需要查看节点设置、管理模板以及更新目标索引设置的权限。

策略存储在 ES 组件模板 `<前缀>-log-replicas-v1` 中。server 在核对月索引模板时保留该组件引用及现场副本设置，未配置组件时使用 ES 的原有默认值。更高优先级自定义模板由部署方维护，须使最终生效的映射兼容服务端定义。升级后可分别核对实际月索引和未来月份的模板模拟结果（将月份、前缀替换成现场值）。

```bash
curl --fail -u elastic 'http://127.0.0.1:9200/_cat/shards/tianshu-*-v1-*?v'
curl --fail -u elastic -X POST 'http://127.0.0.1:9200/_index_template/_simulate_index/tianshu-execution-log-v1-2030.01?filter_path=template.settings'
```

先核对 ES 的挂载类型和绝对路径。输出应为 `bind` 和以 `/docker/rule-engine-elasticsearch/data` 结尾的安装路径。

```bash
docker inspect --format '{{range .Mounts}}{{if eq .Destination "/usr/share/elasticsearch/data"}}{{.Type}} {{.Source}}{{end}}{{end}}' "$(docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml ps -q elasticsearch)"
```

以下示例使用独立 server Compose。实际使用 full 或多覆盖文件部署时，沿用该安装原有的 Compose 参数。

```bash
docker compose --env-file config/.env.server -f docker/docker-compose.server.yml exec -T server printenv RULE_SEARCH_ENABLED RULE_SEARCH_URL RULE_SEARCH_INDEX_PREFIX
curl --fail -u elastic 'http://127.0.0.1:9200/_index_template/tianshu-*-v1?filter_path=index_templates.name'
```

应出现 `execution-log`、`runtime-call`、`history-feature`、`rule-step` 四套模板。首次投递引擎或 Python Runtime 运维事件时还会核对 `operations` 模板。在已鉴权的 `GET /api/rule/ops/execution-metrics` 响应中核对各 server 的 `logSearch.schemaReady=true`。若持续为 `false`，查看 `schemaStatus` 和 `lastError`；权限不足时先核对当前账号或 API Key，字段冲突时按返回的索引与字段检查实际映射。历史月份的缺失字段会自动补齐，类型冲突时保留索引、文档及 MySQL 待办，待修复后由后台重新核对。通过正式入口执行一笔规则，再打开控制台执行日志核对 trace。带数据的月索引会在投递时创建，可用应用账号检查文档数。

```bash
curl --fail -u tianshu_logs 'http://127.0.0.1:9200/tianshu-execution-log-v1-*/_count?filter_path=count'
```

在天枢 MySQL 数据库核对后台投递进度。已有历史数据首次启用时会按批补投，安静窗口内待办应逐步归零。

```sql
SELECT COUNT(*) AS pending_execution_logs FROM rule_execution_log WHERE es_due_at IS NOT NULL;
SELECT COUNT(*) AS pending_runtime_calls FROM rule_runtime_call_log WHERE es_due_at IS NOT NULL;
```

回切时，将所有 server 的 `RULE_SEARCH_ENABLED` 改为 `false`，再次执行同一条安装命令并复核查单。ES 停止或重建后，索引仍保存在上述宿主机目录。若还需回滚到不识别压缩列的历史二进制，请先按引擎包内 `docs/elasticsearch-log-storage.md` 的步骤还原正文。

```bash
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml logs --tail=100 elasticsearch
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml stop elasticsearch
```

## Kibana Discover

Kibana 8.17.3 与包内 Elasticsearch 同版。浏览器通过现有 Nginx Proxy Manager（NPM）的 `/es/` 访问 Kibana，Kibana 再连接 Elasticsearch。启用 `RULE_SEARCH_ENABLED=true` 并配置公开地址后，具有全局及全部项目日志查看权限的天枢账户可以从 **执行日志 → 运行状态 → 打开 Kibana Discover** 进入。Kibana 另行验证个人账户；可以读取某个索引的用户能看到该索引内各项目留存的原始日志正文。

### 随包 ES 与 Kibana

1. 在生效的服务端 env 填写 `RULE_SEARCH_ENABLED=true`、`RULE_SEARCH_INDEX_PREFIX`、现有 ES 管理员密码 `ELASTICSEARCH_BOOTSTRAP_PASSWORD` 和标准服务账号凭据。默认前缀是 `tianshu`，对应 `RULE_SEARCH_USERNAME=tianshu_logs`。新建时在密钥库生成其密码，已有账号使用原密码。设置 `KIBANA_PUBLIC_URL=https://rule.example.com/es`，域名换成本站 HTTPS 域名。宿主机 JAR 通过回环访问 ES 时，另设 `KIBANA_ELASTICSEARCH_URL=http://elasticsearch:9200` 供容器使用。
2. 确定获准读取本前缀下**全部项目**执行与调用日志的人员。要随首次部署开通一位个人读者，将其用户名和独立密码分别填入 `KIBANA_READER_USERNAME`、`KIBANA_READER_PASSWORD`。用户名可用 1 至 64 位字母、数字、下划线、短横线，密码至少 12 位。两项留空时只准备读者角色。已有同名用户仅在已启用且恰好属于该读者角色时复用，继续使用原密码。
3. 在安装目录运行下面的命令。平铺安装将 `config/.env.server` 换为 `.env.server`。离线新装提前准备目标平台的 `docker.elastic.co/kibana/kibana:8.17.3` 和 `python:3.12-alpine` 镜像。NPM 使用独立 Docker 网络时，在 env 设置现有网络名 `NPM_NETWORK`，并在子命令前追加 `-f docker/docker-compose.kibana.npm-network.yml`。

   ```bash
   docker compose --env-file config/.env.server -f docker/docker-compose.kibana.yml config --quiet
   docker compose --env-file config/.env.server -f docker/docker-compose.kibana.yml up -d kibana
   docker compose --env-file config/.env.server -f docker/docker-compose.kibana.yml ps -a
   docker compose --env-file config/.env.server -f docker/docker-compose.kibana.yml logs --tail=40 kibana-bootstrap kibana
   ```

   `kibana-bootstrap` 成功退出后启动 Kibana。它通过 ES 安全 API 准备 `<前缀>_log_reader`、标准服务账号和 `elastic/kibana` 服务令牌。自动签发的令牌保存在 `kibana-service-auth` 命名卷。在 Kibana Compose 中，仅该一次性服务接收 ES 管理员密码。保留原 Compose 项目名和令牌卷。
4. 将现有 NPM Proxy Host 的 Custom Location `/es/` 完整转发到 `http://kibana:5601`。远端 NPM 使用可访问的内网地址和实际发布端口。server 经 `KIBANA_INTERNAL_URL` 配置 Discover，Compose 默认为 `http://kibana:5601/es`，JAR 默认为上述公开基址。同机 JAR 可显式设置 `http://127.0.0.1:8090/es`（端口取实际值）。按原拓扑将生效配置加载到所有 server 副本。

### 每次启动的配置与验收

- ES 检索启用并配置公开地址后，每个 server 在后台核对默认空间的数据视图 **执行与调用日志（前缀）** 和保存的 **订单历史（前缀）** 会话。视图包含 `<前缀>-execution-log-v1-*`、`<前缀>-runtime-call-v1-*`，以 `created_at` 为时间字段。已有同名视图只在索引范围和时间字段匹配时复用。会话直接引用它，保留空间原有默认视图。
- 受限服务账号以默认空间的 Discover、Data View Management 写权限维护对象。服务端优先使用专用 `KIBANA_SETUP_API_KEY` 或完整的 `KIBANA_SETUP_USERNAME`、`KIBANA_SETUP_PASSWORD`，均未指定时使用 `RULE_SEARCH_API_KEY` 或标准服务账号密码。专用配置不完整时，运行指标显示 `CONFIG_ERROR`。
- 用有全局及全部项目日志权限的控制台会话查看 `GET /api/rule/ops/execution-metrics` 的 `data.logSearch.kibanaStatus`。值为 `READY` 时，运行状态页面提供 **打开 Kibana Discover**，打开本站 `/es/` 也会进入该会话。用已授权的个人 ES 账号登录，输入 KQL `order_no:"实际订单号"`，按时间顺序查看执行与调用。没有业务订单号时可用 `trace_id`、`root_trace_id` 或 `rule_trace_id` 核对一笔已知请求。见 [CREDIT_ADMISSION 订单历史查询及实景图](../../docs/kibana-order-history.md)。
- `RETRYING` 时检查 `logSearch.kibanaLastError`、Kibana 健康及实际授权。Kibana 恢复后，server 自动再次核对。规则服务启动和 ES 日志投递独立运行。已有视图的索引范围或时间字段冲突时，管理员先核对该对象归属，再调整其名称或定义。
- 读者角色仅含上述两类索引的 `read`、`view_index_metadata` 与默认空间 Discover 只读权限。其他个人用户可在 **Stack Management → Security → Users** 分配 `<前缀>_log_reader`，外部身份通过角色映射授权。有项目限制的人员从天枢控制台查看授权记录。读者密码恢复见[生产密码与凭据恢复手册](../../docs/credential-recovery.md#kibana)。

### 外部集群与已有 Kibana 部署

外部受管 ES 可显式委托自动授权，也可继续使用管理员预配的日志写入和读者身份。选择自管授权时设置 `KIBANA_MANAGED_BOOTSTRAP=false`、`KIBANA_ELASTICSEARCH_URL` 和预先签发的 `KIBANA_SERVICE_ACCOUNT_TOKEN`。使用站点 CA 时设置 `KIBANA_ES_CA_FILE` 为宿主机 PEM 绝对路径，在 Kibana Compose 命令子命令之前追加 `-f docker/docker-compose.kibana.ca.yml`。仅给天枢 server 配置 `KIBANA_SETUP_*`。直接复用外部 Kibana 时，将 `KIBANA_PUBLIC_URL`、`KIBANA_INTERNAL_URL` 指向实际可访问的基址，天枢入口直达该空间的订单会话。[Elastic 服务令牌 API](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/security-api-create-service-token.html)

已有随包 Kibana 的安装，应从本次释放的部署目录对照合并新版 `docker-compose.kibana.yml`、实际使用的覆盖文件及相邻的 `rule-engine-elasticsearch/` 引导脚本。保留现场端口、网络、项目名、ES 索引和数据目录。在原 server Compose 合入新版 `KIBANA_PUBLIC_URL`、`KIBANA_INTERNAL_URL` 和 `KIBANA_SETUP_*` 映射，按原副本数重建 server 并执行上面的 Kibana 启动命令。已有个人账号继续使用原密码；已签发的服务令牌可在切换期间沿用。

### 从 Elasticvue 切换

- 先记录原入口、端口、网络及 NPM 的 Custom Location，准备本版 Kibana Compose、所需覆盖文件和初始化工具。现有独立服务的升级以安装器打印的本版解压路径为准。将缺少的文件按原相对路径补到安装根目录。已启用 ES 的环境继续使用原集群、数据目录和索引前缀。
- 先确认 ES 已经完成授权。若 Kibana 无法解析 `elasticsearch:9200`，随包安装用 `bash install-release.sh start es` 启动并授权已有 ES，复用外部集群时核对 `KIBANA_ELASTICSEARCH_URL` 和容器网络。将 `KIBANA_HOST_PORT` 设为计划使用的端口，再检查占用情况。安装器会在授权之前报告占用目标端口的 Docker 容器。
- 若确认旧 Elasticvue 占用要复用的端口，在维护窗口用原项目、原 env 和原 Compose 文件停止该网页服务。例如使用标准 Elasticvue 2 的共享布局执行以下命令。平铺安装使用 `.env.server`，旧版使用现场的 `docker-compose.elasticvue.yml`。保留原定义和容器以便回切。

  ```bash
  docker compose --project-name tianshu-elasticvue --env-file config/.env.server -f docker/docker-compose.elasticvue2.yml stop elasticvue
  bash install-release.sh start kibana
  ```

- `KIBANA_HOST_PORT` 可沿用已释放的 `ELASTICVUE_HOST_PORT`。若占用者是其他服务，核对端口用途和监听地址后再部署。按上节合并新版 Kibana、server Compose 及引导脚本，移除原 `ELASTICVUE_PUBLIC_URL` 映射。用本版 JAR 和 Web 更新应用，按原拓扑及副本数加载新配置。Kibana 健康后，将 NPM 的 `/es/` 上游切换至 `kibana:5601`，保留请求路径并移除旧网页专用的 ES 直通转发（如 `/es/backend/`）。跨主机反代使用配置的可信内网地址和实际发布端口。
- 原个人 ES 账号沿用原密码。管理员逐人核对旧角色，分配上文的 Discover 角色，并收回已不需要的旧日志、集群监控或快照权限。ES 用户的有效权限是所有角色权限的并集。使用个人账户从天枢入口按已知追踪号找到结果后完成切换。

## 旧命名卷迁移

先用正在运行的 ES 容器和上面的 `docker inspect` 命令查看挂载。类型为 `volume` 时，记录实际卷名、Compose 项目名、旧定义和 env。更新引擎会保留现场已有的 ES 定义。切换 ES 定义属于单独的维护操作，换成新文件后首次启动会打开新目录中的集群。

下面迁移单节点上的天枢日志索引。示例前缀为 `tianshu`，旧主文件位于安装目录的 `docker/`。若使用自己的仓库或共享集群，沿用该集群的快照和恢复流程。完整集群迁移还需覆盖其他索引、系统功能状态、用户及密钥。这里的快照专门选择天枢的五类索引。该流程采用 Elastic 支持的索引快照和恢复接口。[Elastic 快照与恢复](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/snapshot-restore.html)

1. 在维护窗口暂停相关写入，等 MySQL 待投递数归零，再暂停投递节点。保存旧 ES 的索引名、逐索引文档数，并选一笔已知 trace 作为恢复核对样本。保留旧 Compose 和命名卷。
2. 使用现有快照仓库，或建立下列临时文件系统仓库。将交付包的 `docker/docker-compose.elasticsearch.snapshot.yml` 放到旧主文件旁边，仍用**旧主文件**启动 ES。附加文件只增加快照目录和 `path.repo`。

```bash
sudo install -d -o 1000 -g 0 -m 0770 docker/rule-engine-elasticsearch/snapshots
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml -f docker/docker-compose.elasticsearch.snapshot.yml up -d elasticsearch
curl --fail -u elastic 'http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow&timeout=60s'
curl --fail -u elastic -X PUT http://127.0.0.1:9200/_snapshot/tianshu_move -H 'Content-Type: application/json' --data-binary '{"type":"fs","settings":{"location":"/mnt/tianshu-snapshots"}}'
snap="move-$(date -u +%Y%m%d%H%M%S)"
curl --fail -u elastic -X PUT "http://127.0.0.1:9200/_snapshot/tianshu_move/$snap?wait_for_completion=true" -H 'Content-Type: application/json' --data-binary '{"indices":"tianshu-execution-log-v1-*,tianshu-runtime-call-v1-*,tianshu-history-feature-v1-*,tianshu-rule-step-v1-*,tianshu-operations-v1-*","ignore_unavailable":true,"include_global_state":false,"feature_states":["none"]}'
```

3. 确认返回的快照状态为 `SUCCESS`、失败分片为零、索引清单与记录一致。记下 `$snap` 的值。停止旧 ES，备份旧主文件，并将**新版主文件**放到同一位置。用第 1 节的权限命令准备空的 `data/` 和可写的 `logs/`。原项目名和网络继续使用现场值。

```bash
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml -f docker/docker-compose.elasticsearch.snapshot.yml stop elasticsearch
# 在此完成上述主文件备份、替换和空目录准备，再继续。
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml -f docker/docker-compose.elasticsearch.snapshot.yml up -d elasticsearch
curl --fail -u elastic 'http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow&timeout=60s'
curl --fail -u elastic -X PUT http://127.0.0.1:9200/_snapshot/tianshu_move -H 'Content-Type: application/json' --data-binary '{"type":"fs","settings":{"location":"/mnt/tianshu-snapshots","readonly":true}}'
curl --fail -u elastic -X POST "http://127.0.0.1:9200/_snapshot/tianshu_move/$snap/_restore?wait_for_completion=true" -H 'Content-Type: application/json' --data-binary '{"include_global_state":false,"feature_states":["none"]}'
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml -f docker/docker-compose.elasticsearch.snapshot.yml run --rm -T es-authorization
```

4. 比对新旧索引数、逐索引文档数和样本 trace，按第 4 节确认实际挂载路径。原服务使用 API Key 时，从新集群签发并更新环境变量。使用前述账号密码时将 `RULE_SEARCH_API_KEY` 留空。恢复引擎时使用同一业务时区、主密钥和索引前缀，验证相应的索引模板、业务查单和新增日志。恢复写入前若核对失败，可停止新 ES，恢复旧主文件并按原 Compose 项目名重新启动旧卷。迁移完成后，在新集群注销临时仓库，再单用主文件重建 ES。注销仓库会保留磁盘上的快照文件。按站点备份策略将快照转存到独立存储。

```bash
curl --fail -u elastic -X DELETE http://127.0.0.1:9200/_snapshot/tianshu_move
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml up -d elasticsearch
```
