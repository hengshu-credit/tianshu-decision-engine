# Python 模型包部署

天枢控制台的「模型管理」支持 Python 源文件，以及 ZIP、7z、TAR、tar.gz、tgz、tar.bz2、tbz2、tar.xz 和 txz 归档。Java 服务保留项目权限、字段绑定、执行归因、草稿和审批管理。独立的 Python Runtime 接收 gRPC 调用，每个 Worker 常驻一个冻结的模型版本和 uv 环境。已有部署可按需启用此服务。

## 启用 Runtime

首次部署按同版 `DEPLOY.html` 选择本机 Python Runtime。发布包的 `docker/runtime/python-runtime/` 含 Runtime 源码与锁文件。已有站点新增 Python 时，需按清单从同版包提取应用目录和 `docker/docker-compose.python.yml` 等覆盖文件，普通应用更新不会自动添加这些文件。在生效的服务端 env 中分别设置 `PYTHON_MANAGEMENT_TOKEN` 和 `PYTHON_EXECUTION_TOKEN`，使用两个不同的随机值，每个至少 32 个字符。共享布局使用 `config/.env.server`，平铺安装使用 `.env.server`。确认本套服务的 `DEPLOY_PROJECT`、`ENGINE_NETWORK`、`RUNTIME_DIR` 和 `UPLOAD_ANTIVIRUS_HOST` 已配置。服务与 ClamD 必须可以互通。

**完全断网请使用清单生成的完整命令和下方断网步骤，勿直接套用本段联网示例。** 联网环境在安装目录运行 `bash install-release.sh start python`。标准 Compose 配置会复用匹配的本地镜像。使用已导入的镜像时，在生效 env 中填写对应的 `PYTHON_RUNTIME_IMAGE`，并追加 `--python-offline`，让安装器在创建容器前核对镜像是否存在。已有 server 首次接入 Runtime 时，待 Python 服务就绪，再按现场项目名、覆盖文件和副本数重建 server。全量 Compose 继续使用原主文件和两份原环境文件，再追加 Python 覆盖文件。

```bash
docker compose --env-file config/.env.server -f docker/docker-compose.server.yml -f docker/docker-compose.python.yml --profile python-runtime config --quiet
bash install-release.sh start python
docker compose --env-file config/.env.server -f docker/docker-compose.server.yml -f docker/docker-compose.python.yml --profile python-runtime up -d --no-deps --wait server
docker compose --env-file config/.env.server -f docker/docker-compose.server.yml -f docker/docker-compose.python.yml --profile python-runtime ps python-runtime server
```

Runtime 默认没有宿主机端口，服务间连接使用本套部署的网络别名。管理和推理调用分别认证。项目级命名卷保存已校验原件、文件树清单、环境闭包及作业。节点本地目录保存可重建的解释器环境。备份时一并保留数据库、SFTP、部署主密钥、Python 交换卷和环境状态卷。源码检出目录验证时可将 `PYTHON_RUNTIME_SOURCE` 指向检出的 `rule-engine-python`。

跨主机部署可在 Java 和 Runtime 各自的运行环境设置 `PYTHON_TLS_DIR`，挂入信任的 CA、服务端或客户端的证书及对应私钥。为每个节点配置可单独寻址的 endpoint，并在 Java 的 `RULE_PYTHON_ENDPOINTS` 中用逗号列出。节点需要同一套不可变环境制品、模型原件和执行记录。不同业务部署分别配置网络、数据目录、主密钥和调用凭据。

### 完全断网启动与更新

清单在本机 Python 配置后叠加 `docker/compose.python-offline.yml`，禁止现场构建和拉取镜像，并在 `python-runtime` 容器内固定 `UV_OFFLINE=1`。此时 uv、版本查询和 Wheel 下载只用本地材料，内网索引也不会访问。空状态卷仍创建轻量 CPU 环境；没有已冻结的全局 HSCredit 全量环境、也没有登记全局 `hscredit` Wheel 时，跳过全量自动构建。已冻结版本继续按原摘要恢复。若需要新建全量环境，在同平台准备并审核全部传递依赖，在项目 `0` 登记所需 Wheel 后手动构建并核验。镜像本身不含这套全量依赖。

更新前先导入对应版本镜像，按 `BUILD-INFO.txt` 修改生效的 `PYTHON_RUNTIME_IMAGE`。更新沿用现场 Compose，**`--python-offline` 只约束镜像，不会增加离线环境变量**。旧版安装需先在实际加载的 Python 覆盖文件中合并新版断网配置，或在已有 `python-runtime.environment` 下补入 `UV_OFFLINE: "1"` 并保留禁拉取、禁构建设置。仅在 `.env.server` 中填写 `UV_OFFLINE` 不生效。确认配置后运行 `bash install-release.sh 本次发布包.zip --python-offline`，重建后再核实容器内变量。

在 `python-runtime` 容器内逐项执行。`0` 表示全局，项目专属环境改用实际项目 ID；从 `list` 结果选取目标版本的 `id`，不是 `envDigest`。核验目录选用新的可写节点目录，预留解释器和依赖安装空间。

```sh
printenv UV_OFFLINE
/opt/supervisor/bin/python -m tianshu_runtime.readiness wait
/opt/supervisor/bin/python -m tianshu_runtime.environment_cli --installs /node/installed list --project 0
# 先将 ENVIRONMENT_VERSION_ID 设置为上一步核对过的 id
/opt/supervisor/bin/python -m tianshu_runtime.environment_cli --installs /node/restored verify --project 0 --version-id "${ENVIRONMENT_VERSION_ID:?请先填写环境版本 ID}"
```

确认首行输出 `1`，在线模型就绪，`verify` 返回 `inventoryVerified: true` 且摘要与审批记录一致，再用目标模型实际推理。`profiles` 只检查设备。完整登记与恢复命令见发布包 `docker/runtime/python-runtime/README.md` 或源码 `rule-engine-python/README.md`。

### 仅镜像仓库不可达

Docker 构建无法获得基础镜像时，检查运行 Docker 守护进程和 BuildKit 的主机代理。`proxyconnect tcp ... connection refused` 表示构建进程无法连到配置的代理。也可在联网构建机用 `node scripts/package-deployment.mjs --with-python-image` 生成同版 Runtime 镜像 TAR 和 SHA256，部署机校验后导入。

```bash
sha256sum -c 本次发布包-python-runtime.tar.sha256
docker load --input 本次发布包-python-runtime.tar
```

将本次 `BUILD-INFO.txt` 里的 `PYTHON_RUNTIME_IMAGE` 写入生效 env，再执行 `bash install-release.sh start python --python-offline`。已有 Runtime 的环境更新应用时，使用 `bash install-release.sh 本次发布包.zip --python-offline`。两条命令都会使用本地镜像，应用更新仍会在停服前检查冻结模型的兼容性。镜像标签应与本次发布匹配。若要使用内网索引，需另行配置受管源和容器挂载，不能同时启用 `UV_OFFLINE=1`。

## 控制台操作

1. 在「Python 环境」选择全局或目标项目，指定依赖并构建。uv 固化解释器、实际 Wheel、SDK 和基座摘要。环境版本先完成构建校验，再经草稿与审批发布。退役可阻止新绑定，并为已冻结版本保留材料。
2. 在模型列表上传文件或从已授权的个人 SFTP 收件目录选择文件。选择已发布的环境版本，通过静态解析选择或手动指定入口。普通函数采用 `module:function`，需要初始化状态时可选择工厂与实例方法。
3. 选择整笔对象或函数参数绑定，检查字段、类型、默认值及输出映射。验分用例可留空。提供用例时，每个 Worker 都会核对输入和预期输出。未提供时仍检查环境、执行入口和字段契约。含代码的管理操作要求 `model:python-code` 及目标模块权限。
4. 可按需在草稿中测试，也可直接送审。使用「文件与代码」更新代码或资源时，文件变更与入口配置按草稿摘要一并保存。出现冲突时载入当前草稿后再合并。历史版本的文件和用例只读。
5. 提交审批。Python 模型的审批决定、候选就绪与实际生效有独立状态。审批任务在各配置节点核实冻结身份和容量后切换生效版本，失败可查看任务状态。回滚仍通过既有版本恢复和审批入口。

「快捷改造」可以根据确认的入口和字段生成独立适配器，先预览差异，再与入口变更一起应用。已有业务函数内部的资源加载逻辑可由算法人员编辑，并用真实预热用例验证。

### 管理依赖和切换模型版本

从「Python 环境」点击「详情」或依赖数。「依赖管理」按包名、版本、直接依赖和操作列出环境清单。直接依赖可以移除。如果其他包仍需要它，重新解析后会保留为间接依赖。升级间接依赖会把它加入直接声明，仍需满足其他包的要求。平台 SDK 随运行时升级，可以按原版本重装。

「新增依赖」的代码编辑器和表单共用同一份清单。切换时保留版本约束、环境标记、空行和注释，任一方式都能提交整批依赖。

- 在代码编辑器中每行输入一项，允许空行和 `#` 注释。仅支持受管软件源的包声明，不接受安装命令、本地路径和下载地址。
- 在表单中输入包名，点击版本框从新到旧选择兼容版本，也可手输完整版本号或版本区间。版本留空时由受管软件源解析。点击「添加一行」继续填写。

```text
packaging==25.0
six>=1.16,<2
```

在「下载源」中选择 PyPI、清华源、阿里源、豆瓣源或使用部署默认源。新增自定义源时填写名称和 Simple 索引地址，点击「使用」后保存。地址不得携带用户名、密码、查询参数或片段。内网源须先在部署端的 `TIANSHU_PYTHON_SOURCES` 中登记。当前项目已登记的私有 Wheel 和指定专用索引的包优先使用原有通道。

`Trusted Host` 可留空。填入当前源的主机名和可选端口会跳过该主机的证书校验，仅在可信网络使用。HTTP 源须显式填写匹配的主机。改选其他源会清除这个值。点击「恢复默认源」后保存即可恢复部署配置。

下载设置按环境版本保存，作用于后续版本查询和依赖构建。任务入队时记录源设置，新版本首次创建时继承。隔离网络须具备对应索引的访问条件，或事先登记所需的全部 Wheel。若控制台提示缺少运行时接口，检查实际挂载到 `/opt/tianshu/runtime` 的代码及协议是否与服务端同版。

重装使用原锁文件及已校验的 Wheel，在新目录恢复全部依赖。构建成功后弹窗切至结果版本。先发布该环境，再从**原环境**的「关联模型」勾选生效模型，选择新的目标环境并生成迁移草稿。每个草稿沿用原文件和回归用例。单独构建或发布环境不会改变现有模型的绑定。

模型审批时，服务端先保护在用版本和固定引用，确认各 Python 节点的候选进程全部预热完成后再提交切换。容量不足或候选验分失败时保留原生产版本。已经交给旧进程的请求继续执行，固定版本引用仍按原绑定运行。

## 并发容量和故障

通过执行日志的「表达式追踪树」查看一次模型调用的引擎映射、gRPC、排队、工作进程执行和写回。环境构建、预热、工作进程替换及退池记录可按项目、模型和代际在 ES 运维索引中查询。[字段投影、追踪关联与 ES 授权](elasticsearch-log-storage.md#查询引擎与-python-runtime-运维事件)

Java 复用 gRPC channel，以 `RULE_PYTHON_MAX_INFLIGHT` 控制本节点同时发起的调用。Runtime 统一按版本、项目和全局预算决定受理，并限制运行与排队的报文字节数。长时间占用 CPU 的模型应同时测量内部并行线程或子进程数、每 Worker 的峰值内存和实际计算耗时。

### 多页浏览和编辑

在模型文件区选择「在新页面打开」，新页面按模型、草稿或版本、文件路径读取已经保存的内容。各页面分别保留已打开的文件和未保存修改。历史修订在新页面仍为只读。没有已知扩展名的小文件可选择「按文本预览」，仅支持不超过 512 KiB 的有效 UTF-8 文本。二进制文件仍显示元信息，并按权限提供下载。

同一草稿在另一页保存后，支持 BroadcastChannel 的浏览器会提示更新。不同文件的改动可核对后合并，同一文件发生冲突时保留本页修改并阻止覆盖。页面之间只发送草稿摘要，即使浏览器禁用通知，保存时仍校验服务端草稿和原文件摘要。

管理试跑使用独立的预览进程与准入额度，`PYTHON_RUNTIME_PREVIEW_WORKERS` 默认值为 2，同一项目的不同冻结身份可以并行预览。单一冻结身份在同一 Java 实例内按顺序试跑，预览最多等待 30 秒并受请求剩余时限约束，超过容量时明确报错。预览不会转到线上进程，也不会自动重发已提交的推理。即使草稿和生产版绑定同一签名，试跑也使用自己的 Python 全局变量和模型实例。容器的内存和进程预算应能同时容纳在线进程、预览进程和发布时的候选进程。

| 配置 | 作用 |
| --- | --- |
| `PYTHON_RUNTIME_MAX_WORKERS`、`PYTHON_RUNTIME_MAX_PROJECT_WORKERS` | 限定单节点和单项目常驻进程数，预留候选预热及旧版在途调用所需空间 |
| `PYTHON_RUNTIME_POOL_QUEUE_CAPACITY`、`PYTHON_RUNTIME_QUEUE_CAPACITY`、`PYTHON_RUNTIME_QUEUE_WAIT_MS` | 同时限制队列深度与等候时间。单模型短队列默认 2 个请求、25 毫秒 |
| `PYTHON_RUNTIME_QUEUE_BYTES`、`PYTHON_RUNTIME_INFLIGHT_BYTES` | 限制排队和正在执行的输入占用 |
| `PYTHON_CPU_LIMIT`、`PYTHON_MEMORY_LIMIT`、`PYTHON_PIDS_LIMIT` | 对整个 Runtime 容器设置资源上限，包含所有 Worker 的原生线程及子进程 |

按「目标每秒成功请求数 × 单笔平均占用 Worker 的秒数」估算同时执行槽位，再依据同机混合模型实测的尾延迟和内存留出余量。容量拒绝单独计数。已受理后遇到超时、连接中断或未知结果时不会自动重发。执行到期后主管清理进程树，补位 Worker 完成预热后才对外受理。

同一容器内的 Worker 适用于同一信任域的已审核代码。不同信任域部署单独的 Runtime。CPU 运行时覆盖独立进程和依赖隔离，第三方代码沙箱和 GPU 需要各自的部署验收。集群滚动升级前确认新节点能够重建冻结版本，执行器或依赖不兼容时保留原节点，按新环境重新验分发布。

### Python 模型包大小与部署要求

本地上传和个人 SFTP 选择的 Python 模型包默认最多 **1 GiB（1,073,741,824 字节，含边界）**。用 `RULE_PYTHON_MAX_FILE_SIZE_BYTES` 可单独收紧。ZIP、7z 和 TAR 系列按同一套路径、摘要、脚本编码和文件扫描规则校验。解压后单个文件最多 1 GiB，文件与目录合计最多 4096 项，普通文件合计最多 4 GiB。拒绝加密包、链接、路径穿越、特殊文件及重复或冲突路径。压缩包通过上限校验后仍须通过 ClamAV 的实际扫描，过大、过深、超时或未完成的扫描会阻止入库。

大于常规模型嵌入上限（默认 256 MiB）的 Python 原件在受管文件仓按摘要保存。草稿和发布版冻结项目、原件摘要、环境与版本身份，下游规则复用该引用。目标环境缺少对应受管原件时不能用其他版本代替。备份与恢复须包含受管文件仓、Python 运行环境和原件。离线迁移会从已固定的版本读取完整原件。单个 Python 模型原件上限 1 GiB，普通资源包和项目合集的总上限均为 16 GiB，ZIP 压缩前后均须满足该限制。普通 PMML、ONNX 模型的独立内存读取限制仍然生效。

已有安装启用大包时，同步更新 Java 服务、内置 SFTP、Python Runtime 镜像、控制台、Nginx 的 `default.conf` 和 `proxy.conf` 以及 ClamAV 的 Compose 定义。日常安装保留外层代理与基础设施，须核对实际生效配置。外部反向代理应为模型请求预留至少 1056 MiB 请求体和足够的超时时间。扫描器配置示例允许 1536 MiB 扫描流及单文件、3072 MiB 累计扫描量，启用超限告警。对耗时较长的原件，检查 `UPLOAD_ANTIVIRUS_TIMEOUT_MS` 与 `RULE_PYTHON_PREPARE_SECONDS`，默认分别为 600000 毫秒和 600 秒。部署时为临时文件、交换区、受管原件、运行目录和扫描器预留空间。资源紧张时串行上传大包。

在「离线迁移」可以选择一个或多个 Python 模型作为导出起点。每个模型以独立 ZIP 条目写入，导出、预检与审批后执行分别校验实际长度与 SHA-256。下载超过 8 MiB 的配置包时查看浏览器下载进度。控制台使用 1 MiB 分块上传，连接中断后重试未确认的分块。大于单次表单上限的包请使用控制台任务入口。

目标端在执行审批后，先在业务写入事务外扫描待新增的 Python 原件，写入前重新检查目标版本和绑定。大型迁移会使用磁盘及 MySQL 分块表，请预留导出临时文件、上传暂存、审批原包、解包目录与受管原件的空间。扫描器的默认限制及生效方法见[大模型包扫描资源](clamd-scanning.md)。

导出会读取源 SFTP 的原件，并附上入口、预热用例及依赖摘要。迁移包含模型代码和验分输入，请按模型原件的权限保管。

### 按版本清单重建 Python 环境

迁移包中的环境定义只含名称、基座标识、精确到补丁号的 Python 版本、直接依赖声明、已安装的全部包版本（含间接依赖及平台 SDK）和核对用的摘要。虚拟环境、解释器、Wheel、下载源凭据和原始 uv.lock 都留在源端。模型原件仍按原样迁移，因此权重或用户自行打进模型 ZIP 的文件仍占用空间。

1. 目标端先准备同版 Python Runtime、兼容的运行基座和指定的受管解释器。可在「离线迁移 → Python 环境迁移」单独导出和检查 JSON，也可随模型迁移在核对表中打开「配置环境」。
2. 选择满足全部锁定依赖的已发布版本，或选择「在目标范围新建环境」，填写名称后点击「补齐依赖并构建」。新建时使用目标受管源，按完整清单重新解析和安装。解释器、SDK 或实际包版本不一致会阻止使用该构建。断网部署需预先在目标端登记相容的 Wheel，缺包时先补齐再重试。请参阅[运行时操作说明](../rule-engine-python/README.md)。
3. 新建版本经发布审批后重新预检，核对目标环境 ID。已发布的环境允许额外的包，界面会标注数量。需精确还原全部包时请新建。旧包缺少依赖清单，仅支持按原环境摘要和基座摘要匹配。
4. 模型迁移还需 SFTP 和扫描服务。审批后重新核验所选环境的归属、发布状态和锁定依赖。版本失效时须重新选择。通过后将校验过的原件写入目标 SFTP，重建执行绑定和预热结果。新模型以草稿呈现，经模型发布审批后可用于生产。

环境制品恢复、私有 Wheel、草稿热池回收及通用压力工具见[运行时操作说明](../rule-engine-python/README.md)。
