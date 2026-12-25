# 天枢完全断网部署

适用于新装和保留原拓扑的应用更新。准备机需要公网或完整企业软件源，目标机只需连通实际内网依赖。基础安装不要求外部数据库、SFTP 或模型服务，选择“必需服务设为本机”即可。已安装的 Docker 和 Compose 是前提，归档不含操作系统、Docker 安装器、GPU 驱动、客户数据、商业模型或凭据。

## 联网准备

1. 使用与目标机同架构的 Linux Docker、BuildKit、支持 include / extends / !reset 的现代 Compose 插件、Python 3.10+ 和 Node.js。在源码根目录执行下面的命令。默认平台为 linux/amd64，arm64 需使用同架构主机、设置 PACKAGE_PLATFORM=linux/arm64，并确认每个上游镜像都提供目标架构。
2. 保留终端打印的脚本、ZIP 和 manifest.json 的 SHA256，通过独立的可信渠道交接。若脚本、ZIP、平台、标签或摘要不匹配，停止安装并重新核对来源。禁止将生产 .env 放进发布包。
3. 在 output 目录打开同版 DEPLOY.html，保持“完全断网”，选好服务、项目、端口、架构和镜像，再到“部署步骤”下载 offline-plan.json。清单只包含包名、平台、镜像和端口。含凭据的环境文件在受控电脑另行生成。先不要用示例凭据或真实环境文件在准备机启动服务。

```bash
node scripts/package-deployment.mjs --offline
```

完整交付包括 ZIP、同名 .zip.sha256、DEPLOY.html、offline-images.py、下载的 offline-plan.json 和同一前缀的 -images/ 目录。该目录含 manifest.json 和按镜像分开的 TAR。-all.json 是全量导出用的计划，不代表现场选项。可以携带完整目录，也可按 manifest.json 只带所选镜像对应的文件，保留原文件名。主机工具、内网仓库认证、可信证书和网络拓扑由现场提供。自定义镜像须预先在准备机准备并验收。将定制计划放到同版 ZIP 旁，在空目录导出，传输时按页面提示对齐目录名称。

```bash
python3 offline-images.py export --plan offline-plan.json --bundle custom-images
```

## 断网安装

1. Linux 上准备 Bash、Python 3.10+、unzip、cmp、sha256sum、install、vi、curl、Docker Engine 和现代 docker compose。确认 CPU、架构、内存、可用磁盘、Docker 网段和端口。每个 server 副本单独占用配额，预留数据库、病毒库、模型预热、解压和版本回退空间。多套安装请使用独立路径、项目名、端口和网段。
2. 点击“部署步骤”，在上传目录执行 import 和 check。导入前会校验 ZIP、所有选中 TAR 和镜像身份。已存在的同名不同镜像会中断，先确认现有项目依赖，使用新的可信版本标签，切勿清空 Docker 数据。命令不会在线补拉缺失镜像。
3. 按清单第 1 至 3 步检查、选择性解压到新目录、放入环境文件和统一入口。手册根目录为 docs/。保留完整原包和源码，避免同名文件覆盖。环境文件权限设为 600，主密钥单独备份，确认终端没有同名环境变量覆盖配置。
4. 第 4 步逐行执行。先起基础服务，从受信 SFTP 启动日志核对完整主机指纹，填入 .env.server 后再启动 server。逐个核对副本健康、API readiness 为 UP 和 Web 200。首次访问注册管理员，创建业务项目并配置授权。使用独立 SDK 时按所选模式补齐 .env.client，再单独启动。可靠投递使用独立的 32 字节订单密钥及稳定调用方范围，备份密钥和订单卷。保持原 Nginx Proxy Manager 的 HTTPS 配置，核对访问来源。
5. 仅隔离演示库执行第 5 步。预制供应商镜像已含 OpenSSH。启动常驻供应商并运行一次性导入器后重启 server，复核 PASS、拒绝分支、账单和业务日志。保留供应商凭据和回执卷，日常更新不重新导入。
6. 打开“状态与日志”逐服务检查。服务器仅配置 Docker 内网时，允许服务相互访问，关闭外部出口前确认所有依赖已在本机或可信内网。不要禁用容器间的 DNS、数据库、Redis、SFTP 或已选择的服务连接。

## 选配与维护

- **扫描**　使用含 main、daily、bytecode 的 ClamAV 镜像。断网清单停用在线 freshclam，首次用空命名卷从镜像初始化。已有 signatures 卷不会被新镜像刷新。定期从受信准备机同步验签后的最新病毒库并核对摘要，安排维护窗口暂停上传，备份旧签名卷，按原 Compose 项目把新库恢复到该卷并保留 clamav 属主。启动后核对 clamdscan --version、服务健康和无害样例上传。失败时恢复原卷并重新验证，不跳过扫描。
- **Python**　镜像提供主管、受管 CPython 和轻量执行基础。模型依赖要另行冻结。按[模型包说明](python-model-packages.md)准备同平台、同 ABI 的解释器和 Wheel，带齐已审批的版本、原件和 Python 状态卷。新主机先在独立目录核验环境摘要再接入。自定义全量环境需要完整内网软件源或已冻结制品，断网时不从公网补包。GPU 使用 docker-compose.python-gpu.yml，预装驱动、NVIDIA Container Toolkit，核对 nvidia-smi 和实际模型推理。
- **AI**　按[AI 离线部署](offline-ai.md)准备内网模型、配置和密钥，确认 Node、Office、原生工作台、个人 SFTP 及同实例会话。镜像不包含推理模型。首装使用单副本，扩容前确认实例亲和。
- **Kafka**　先按[日志上报](kafka-execution-logs.md)创建主主题和 .DLT，绑定实际项目 ID，核对生产与消费授权。服务器配置单行 KAFKA_SERVER_APPLICATION_JSON，设置 RULE_KAFKA_ENABLED=true 后按清单重建 server。SDK 切换 KAFKA 前核对主题、项目与 HTTP 补报策略。做一笔可追踪调用并检查入库。
- **ES 与 Kibana**　外部私有 CA 选择 PEM，使用宿主机绝对路径，确认 Temurin 容器内 /certificates/tianshu-es.crt 和 Kibana 信任库。自定义 Java 镜像需支持 Temurin 证书导入入口。保留 /es/ 反代入口。服务日志采集需另按[采集说明](../docker/rule-engine-elasticsearch/service-logs/README.md)部署专用采集器，核对 projects、services、索引前缀及账号授权。用系统服务管理器运行 collector.py，单一状态目录只启一个实例。使用请求 ID 核对 Discover，保留失败探测和业务事件。
- **更新与回退**　按[更新手册](server-upload.md)在原安装目录操作。先用新清单和 --upgrade 导入核验，确认生效镜像标签。原固定 Compose 和配置不会自动替换，新增覆盖须单独评审。记录原标签及项目、卷、端口、网络，备份数据库、配置、主密钥、SFTP 主机密钥和数据、模型、订单、Python 状态等。数据库备份用 --hex-blob 和 --result-file，另建恢复库比对逐表行数和内容。应用回退不会撤销 DDL，失败时先停写并核对结构日志，按一致时间点恢复。
