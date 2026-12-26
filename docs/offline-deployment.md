# 天枢完全断网部署

适用于新装和保留原拓扑的应用更新。准备机需要公网或完整企业软件源，目标机只需连通实际内网依赖。基础安装不要求外部数据库、SFTP 或模型服务，选择“必需服务设为本机”即可。已安装的 Docker 和 Compose 是前提，归档不含操作系统、Docker 安装器、GPU 驱动、客户数据、商业模型或凭据。

## 联网准备

1. 使用与目标机同架构的 Linux Docker、BuildKit、支持 include / extends / !reset 的现代 Compose 插件、Python 3.10+ 和 Node.js。在源码根目录执行下面的命令。默认平台为 linux/amd64，arm64 需使用同架构主机、设置 PACKAGE_PLATFORM=linux/arm64，并确认每个上游镜像都提供目标架构。
2. 保留终端打印的脚本、ZIP 和 manifest.json 的 SHA256，通过独立的可信渠道交接。若脚本、ZIP、平台、标签或摘要不匹配，停止安装并重新核对来源。禁止将生产 .env 放进发布包。
3. 在 output 目录打开同版 DEPLOY.html，保持“完全断网”，选好服务、项目、端口、架构和镜像，再到“部署步骤”下载 offline-plan.json。清单只包含包名、平台、镜像和端口。含凭据的环境文件在受控电脑另行生成。先不要用示例凭据或真实环境文件在准备机启动服务。

```bash
node scripts/package-deployment.mjs --offline
```

**整包交接**　打包成功后，output 下的 `tianshu-offline-linux-amd64-版本号.zip`（或 arm64 对应包）与同名 `.sha256` 可整体传递。请使用独立渠道复核外层摘要，解压到空目录，在该目录运行 `sha256sum -c DELIVERY-SHA256.txt`。阅读 `READ-FIRST.txt`，用同目录的 DEPLOY.html 下载目标机计划。安装或升级只使用内层 `tianshu-deployment-版本号.zip`。单独交接材料时按下面的文件清单准备。

完整交付包括 ZIP、同名 .zip.sha256、DEPLOY.html、offline-images.py、下载的 offline-plan.json 和同一前缀的 -images/ 目录。该目录含 manifest.json 和按镜像分开的 TAR。-all.json 是全量导出用的计划，不代表现场选项。可以携带完整目录，也可按 manifest.json 只带所选镜像对应的文件，保留原文件名。主机工具、内网仓库认证、可信证书和网络拓扑由现场提供。

仅定制镜像需要另行导出。先在准备机备齐镜像并验收，再把同版 ZIP、.zip.sha256、offline-images.py 和计划放到单独的新目录。进入该目录，用页面提供的实际版本号执行以下命令，不要覆盖全量目录。若 containerd 导出的归档缺层或配置，工具仅在核验源索引和目标平台清单后用 Buildx 按摘要重建；版本、标签或平台不符时停止。重建归档会记录原始 sourceId，目标机仅复用原始索引或归档的确切镜像 ID，不会替换同名其他版本。

```bash
python3 offline-images.py export --plan offline-plan.json --bundle tianshu-deployment-版本号-images
```

## 断网安装

1. Linux 上准备 Bash、Python 3.10+、unzip、cmp、sha256sum、install、vi、curl、Docker Engine 和现代 docker compose。确认 CPU、架构、内存、可用磁盘、Docker 网段和端口。每个 server 副本单独占用配额，预留数据库、病毒库、模型预热、解压和版本回退空间。多套安装请使用独立路径、项目名、端口和网段。
2. 点击“部署步骤”，在上传目录执行 import 和 check。导入前会校验 ZIP、所有选中 TAR 和镜像身份。已存在的同名不同镜像会中断，先确认现有项目依赖，使用新的可信版本标签，切勿清空 Docker 数据。命令不会在线补拉缺失镜像。镜像数据盘需同时容纳压缩层和展开快照，不要使用内存盘。工具基于本机 Docker 根目录与 gzip 层估算；另行检查独立的 containerd 数据盘、虚拟机、实际解压目录、超大层及非 gzip 归档的可用空间。
3. 按清单第 1 至 3 步检查、选择性解压到新目录、放入环境文件和统一入口。手册根目录为 docs/。保留完整原包和源码，避免同名文件覆盖。环境文件权限设为 600，主密钥单独备份，确认终端没有同名环境变量覆盖配置。
4. 第 4 步逐行执行。先起基础服务，从受信 SFTP 启动日志核对完整主机指纹，填入 .env.server 后再启动 server。逐个核对副本健康、API readiness 为 UP 和 Web 200。首次访问注册管理员，创建业务项目并配置授权。使用独立 SDK 时按所选模式补齐 .env.client，再单独启动。可靠投递使用独立的 32 字节订单密钥及稳定调用方范围，备份密钥和订单卷。保持原 Nginx Proxy Manager 的 HTTPS 配置，核对访问来源。
5. 仅隔离演示库执行第 5 步。预制供应商镜像已含 OpenSSH。启动常驻供应商并运行一次性导入器后重启 server，复核 PASS、拒绝分支、账单和业务日志。保留供应商凭据和回执卷，日常更新不重新导入。
6. 打开“状态与日志”逐服务检查。服务器仅配置 Docker 内网时，允许服务相互访问，关闭外部出口前确认所有依赖已在本机或可信内网。不要禁用容器间的 DNS、数据库、Redis、SFTP 或已选择的服务连接。

## 选配与维护

### 离线刷新病毒库

联网打包时以 `clamav/clamav:1.4` 为基础，禁用构建缓存并执行 freshclam 和无害文件扫描。准备机须能访问病毒库更新源。可用 `PACKAGE_CLAMAV_IMAGE` 指定同平台可信基础镜像。失败时停止交付并排查来源。断网包的 `tianshu-clamav:版本号` 不会修改主机已有的镜像标签。

1. 复核并导入同版镜像。在已部署的项目中记录原 CLAMAV_IMAGE、signatures 卷的实际名称和原配置。新安装直接按清单执行。
2. **仅需刷新已有病毒库时**，暂停文件上传。备份签名卷和现场 Compose，在生效环境文件中将 CLAMAV_IMAGE 改为新标签。在原项目的顶层 `volumes.signatures` 下为 `name` 设置新的、尚未使用的独立卷名，例如 `站点英文名-signatures-版本号`。保留原卷，勿将空卷挂到其他服务。
3. 保持原项目和覆盖顺序，先重新执行清单第 4 步中 upload-clamd 的签名预检与启动两条命令，新卷会从本版镜像初始化。查看“上线验收 → 病毒库与扫描”，核对日期、版本和服务健康，上传无害文件确认扫描通过后再恢复业务。
4. 失败时恢复原配置、原镜像标签和原卷名，按相同步骤重建并复核扫描服务。常规应用升级不会自动切换签名卷。

### 组件核对

- **扫描**　断网清单停用在线 freshclam，首次用空命名卷从镜像初始化。已有 signatures 卷不会被新镜像刷新。官方 1.4 镜像即使禁用后台更新，缺 main.cvd 也会尝试联网。启动前检查实际卷中 main.cvd、daily 和 bytecode，并核对病毒库日期；仅有 main.cld 或库过期时请先补齐可信签名，不要简单改扩展名。定期从受信准备机同步验签后的最新病毒库并核对摘要，安排维护窗口暂停上传，备份旧签名卷，按原 Compose 项目把新库恢复到该卷并保留 clamav 属主。启动后核对 clamdscan --version、服务健康和无害样例上传。失败时恢复原卷并重新验证，不跳过扫描。
- **Python**　镜像提供主管、受管 CPython 和轻量执行基础。模型依赖要另行冻结。按[模型包说明](python-model-packages.md)准备同平台、同 ABI 的解释器和 Wheel，带齐已审批的版本、原件和 Python 状态卷。新主机先在独立目录核验环境摘要再接入。完全断网的本机 Runtime 使用 `UV_OFFLINE=1`，不访问内外网索引。旧站升级须将新版 `compose.python-offline.yml` 的设置合并到生效覆盖文件，`--python-offline` 仅控制镜像，不会更新现场配置。GPU 使用 docker-compose.python-gpu.yml，预装驱动、NVIDIA Container Toolkit，核对 nvidia-smi 和实际模型推理。
- **AI**　按[AI 离线部署](offline-ai.md)准备内网模型、配置和密钥，确认 Node、Office、原生工作台、个人 SFTP 及同实例会话。镜像不包含推理模型。首装使用单副本，扩容前确认实例亲和。
- **Kafka**　先按[日志上报](kafka-execution-logs.md)创建主主题和 .DLT，绑定实际项目 ID，核对生产与消费授权。服务器配置单行 KAFKA_SERVER_APPLICATION_JSON，设置 RULE_KAFKA_ENABLED=true 后按清单重建 server。SDK 切换 KAFKA 前核对主题、项目与 HTTP 补报策略。做一笔可追踪调用并检查入库。
- **ES 与 Kibana**　外部私有 CA 选择 PEM，使用宿主机绝对路径，确认 Temurin 容器内 /certificates/tianshu-es.crt 和 Kibana 信任库。自定义 Java 镜像需支持 Temurin 证书导入入口。保留 /es/ 反代入口。服务日志采集需另按[采集说明](../docker/rule-engine-elasticsearch/service-logs/README.md)部署专用采集器，核对 projects、services、索引前缀及账号授权。用系统服务管理器运行 collector.py，单一状态目录只启一个实例。使用请求 ID 核对 Discover，保留失败探测和业务事件。
- **更新与回退**　按[更新手册](server-upload.md)在原安装目录操作。先用新清单和 --upgrade 导入核验，确认生效镜像标签。原固定 Compose 和配置不会自动替换，新增覆盖须单独评审。记录原标签及项目、卷、端口、网络，备份数据库、配置、主密钥、SFTP 主机密钥和数据、模型、订单、Python 状态等。数据库备份用 --hex-blob 和 --result-file，另建恢复库比对逐表行数和内容。应用回退不会撤销 DDL，失败时先停写并核对结构日志，按一致时间点恢复。
