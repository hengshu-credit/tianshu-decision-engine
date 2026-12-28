# 天枢多主机部署与滚动更新

两台应用主机各运行一套 `web` 和多个 `server`。同一份外接配置保证所有副本连接相同的 MySQL、Redis、平台 SFTP，并使用相同的主密钥和会话命名空间。已有负载均衡器可以直接接入各主机的两个入口。也可以把生成的 Nginx 配置交给专用内网网关，HTTPS 仍由现有 Nginx Proxy Manager（NPM）终止。

单机体验请看[快速安装](deployment-quickstart.md)。多机不要逐台执行 `--quickstart`，它会在各主机分别创建数据库和凭据。

## 1. 从一份私有配置生成节点文件

在准备机核验 ZIP 的 SHA256，取出同版 `install-release.sh`、`cluster.py`、`cluster_probe.py` 和 `.env.server.example` 放在同一目录。新建权限为 600 的 `.env.server`，只填写应用所需配置。生成工具只读这份文件，不执行其中的命令或解析环境变量。沿用模板的单行 `KEY=value` 语法，含 `#`、`$` 或首尾空格的值用单引号包裹。

| 配置 | 部署前核对 |
| --- | --- |
| `MYSQL_HOST`、`MYSQL_DATABASE`、`MYSQL_USERNAME`、`MYSQL_PASSWORD` | 已备份的共享数据库。应用账号具有本次升级所需权限。不要给应用发放 root 凭据 |
| `REDIS_HOST`、`REDIS_PASSWORD`、`REDIS_DATABASE`、`SESSION_REDIS_NAMESPACE` | 所有节点共用同一套会话与推送。独立环境使用不同命名空间 |
| `ENGINE_SFTP_HOST`、`ENGINE_SFTP_USERNAME`、`ENGINE_SFTP_PASSWORD`、`ENGINE_SFTP_HOST_FINGERPRINT` | 指向相同的文件仓。从可信服务日志取得完整 `SHA256:` 指纹，现场已有指纹须保留 |
| `RULE_AUTH_MASTER_KEY`、`RULE_GLOBAL_ACCESS_PUBLIC_KEY` | 空库使用新的专用主密钥，至少 32 位。接入已有库必须沿用现有主密钥。启用全局签名时使用业务方真实公钥，私钥留在业务方 |
| `CORS_ALLOWED_ORIGIN_PATTERNS`、`RULE_AUTH_TRUSTED_PROXY_CIDRS` | 明确填写实际控制台来源。后者仅信任 server 实际看到的独占 web 代理地址或网段，不确定时留空 |
| `FRONTEND_PORT`、`SERVER_PUBLIC_PORT`、`SERVER_REPLICAS` | 默认 9090、8080、每机 2 个副本。保留现场端口，避免与其他服务冲突 |

以下示例中，`10.20.1.11` 和 `10.20.1.12` 为应用主机，`10.20.1.10` 为内网网关的监听及出站地址，`10.20.1.9` 为覆盖 `X-Real-IP` 的可信 NPM。换成现场持有的内网 IPv4 地址。没有上游反代时省略 `--trusted-proxy`。

```bash
bash install-release.sh cluster --nodes 10.20.1.11,10.20.1.12 --gateway 10.20.1.10 --trusted-proxy 10.20.1.9
```

可选 `--env-file` 指定其他输入，`--replicas` 显式调整每台副本数，`--output` 指向新的输出目录。默认输出到 `output/cluster/`。已有目录不会覆盖。此步骤不连接目标主机，也不启动服务。

- `<IP>/.env.server` 含凭据，逐台安全传输。仅分发对应节点文件。不要把整个目录放到网站或提交到版本库。
- `plan.json` 记录预期拓扑和并发配置，`rollout.txt` 列出操作次序和检查命令。
- `nginx.conf` 是专用内网网关的完整 HTTP 配置片段。每个 `drain/<IP>.conf` 是临时摘除一台机器的替换片段，同一时刻只载入一份。

## 2. 在每台应用主机安装

在新的安装目录放入该节点的 `.env.server`、同版安装脚本、ZIP 和配套的 `.zip.sha256`。权限、网络、镜像及离线准备见[首次部署说明](deployment-quickstart.md)。首次按节点顺序执行，先让第一台完成数据库初始化并在受控网络内注册超级管理员，再接入第二台。已有部署使用原安装目录、项目名和配置，先核对差异，不覆盖已有环境文件。

```bash
bash install-release.sh 本次发布包.zip
bash install-release.sh verify server web
```

应用 API 和控制台只绑定各自的内网 IP。默认首次注册地址为 `http://10.20.1.11:9090/#/register`。生产环境应通过受限的 HTTPS 通道完成注册。逐台检查安装目录的 `reports/` 下 HTML 和 JSON 验收报告。任一副本未就绪或组件降级时，保持该主机摘流并修复原因。

## 3. 接入网关并验收

已有负载均衡器将控制台流量发往两台主机的 9090，内部 API 发往 8080。主动健康检查直连每台主机的 `/actuator/health/readiness`，要求 HTTP 200 且 `status` 为 `UP`。只允许受信网关和运维端访问主机入口。对写入和执行请求关闭自动重放。AI 及 DSH 会话按会话 Cookie 固定主机。

使用随清单生成的 Nginx 片段时，在专用网关的 `http` 中仅引入 `nginx.conf`，核对监听 IP、端口和实际出站 IP，执行 `nginx -t` 后平滑重载。NPM 只代理控制台入口，保留 Host、WebSocket 和原始 HTTPS 协议信息。网关拦截 `/actuator`，普通业务使用最少连接分流。开源 Nginx 模板仅依据实际请求失败被动避开故障主机，首次失败请求仍会返回调用方。需要主动摘除未就绪主机时选用支持主动检查的现有负载均衡器。

在可直连各主机的已安装节点执行以下命令，将本机逐副本核验及跨主机探测写入同一份报告。自定义端口时替换示例中的 8080。

```bash
bash install-release.sh verify server web --node http://10.20.1.11:8080 --node http://10.20.1.12:8080 --requests 20 --concurrency 4 --max-p95-ms 1000
```

跨机探测只检查存活、就绪和响应时间。通过后还要从正式入口核对登录、规则执行、账单、执行日志和必要的外部调用。使用有授权的隔离压测数据和业务成功断言验证并发，避免向真实供应商重复发起收费请求。

## 4. 容量规划与滚动更新

已有专用网关首次采用新版方案时，用同版 `cluster.py` 重新生成并核对完整及摘流配置。仅 Web 入口的 `/assets/` 允许 GET 和 HEAD 在遇到 404、连接错误或超时后向另一台在线主机补取。业务请求仍禁用跨节点重放。外部负载均衡器需实现同等静态资源策略，或事先向所有节点分发两版资源。

更新脚本在 `dist/assets` 内保留上一版带内容摘要的文件。清单 `.web-retained-assets.json` 随制品切换和失败回退，位于 `dist` 同级。重复部署同一组资源不会提前清理，连续跨越多版的旧页面仍需刷新。验收时从网关分别打开新页面和之前未刷新的页面，再进入未使用过的设计器，检查入口脚本与按需资源均可加载。

复检时若出现 `OOMKilled` 内存预警，核对宿主机内存事件、容器限额、同时运行的任务和进程峰值。自动重启后副本可能已恢复，报告会分别记录历史预警和本次健康检查结果。

逐台核对 `plan.json` 中的名额、队列和线程预算。规则并发为 0 时各 JVM 按 `max(4, 可用处理器数 × 4)` 计算，清单中的 `executionSlots` 留空。模型推理线程、来源解析并行度、外部数据库并发与规则执行名额分别计量。核对各副本 MySQL、Redis 连接池上限之和，给后台任务和运维连接预留余量。按单台退出后的剩余容量复测吞吐、P95、错误率、队列积压和内存。提高排队上限会增加等待时间和内存压力。

1. 验证备份恢复、共享组件高可用、数据库变更对新旧版本的兼容性、剩余主机容量及前端资源兼容性。条件不足时安排维护窗口。
2. 在负载均衡器摘除第一台。使用 Nginx 时，以对应的 `drain/<IP>.conf` 替换网关的生效片段，执行 `nginx -t` 后平滑重载。确认在途请求、长连接和异步写入已排空。
3. 在摘流的应用主机执行 `bash install-release.sh 本次发布包.zip`，再执行 `bash install-release.sh verify server web`。核对报告、版本和业务请求，确认通过后恢复完整网关配置并复核流量。失败时保持摘流，暂停其余主机更新。
4. 先恢复上一台，再按顺序处理下一台。全部恢复后重做跨机验收，核对业务日志对账和错误率。

每次应用更新会重启目标主机上的应用副本。会话亲和无法迁移进程内的 AI 或 Office 状态，切换前应保存编辑内容。单个网关及单点数据库、Redis、SFTP 仍需单独部署冗余和验证故障恢复。
