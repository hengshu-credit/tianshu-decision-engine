# Python 模型运行时

平台进程处理认证、制品、环境、队列和截止时间。每个模型执行版本使用其冻结环境中的常驻 CPython 进程。Worker 通过私有 socketpair 交换长度受限的 JSON。标准输出和标准错误自解释器启动起走独立日志通道，容量统计保留字节数。部署启用的模型代码与私有 Wheel 均须经过审核。Linux 进程组和 Windows Job Object 用于清理阻塞任务及其子进程。

模型包支持 .py、ZIP、7z 和 TAR 系列，原件默认上限 1 GiB。7z 由 Runtime 管理进程在独立子进程中解码到编号临时文件，模型自身的环境无需安装 py7zr。格式与部署要求见 [Python 模型包](../docs/python-model-packages.md)。

## 运行设备与内置环境

在「模型管理 → Python 环境 → 构建环境」分别选择运行基座和内置环境。默认选 CPU 和轻量环境。

| 内置环境 | 构建内容 |
| --- | --- |
| 轻量环境 | 受管 CPython、标准库、天枢 SDK。直接依赖留空即可。 |
| HSCredit 全量 | 在轻量环境上安装 `hscredit[all]`。从受管源选择当前 Python 可用的最新稳定版，固定版本后解析整套依赖。出现冲突时构建失败。 |

联网部署首次启动会准备两套全局 CPU 环境。已有的「标准库 CPU」可继续使用。全量环境通过后台任务构建，准备完成后在环境列表刷新查看，按现有流程审批发布。全量环境下载量较大，部署时需给共享制品和各节点安装目录预留空间。初次构建失败时，检查受管源、网络和磁盘后，在控制台选择 HSCredit 全量重新构建。重启不升级已有版本。克隆默认保留原直接依赖，可选择「改用最新版」重新解析 HSCredit。历史模板的冻结版本仍按原清单恢复。

完全断网清单通过 `compose.python-offline.yml` 在容器内设置 `UV_OFFLINE=1`。轻量环境照常初始化，已有冻结环境继续复用；全量环境尚不存在且项目 `0` 未登记 `hscredit` Wheel 时不自动排队。离线构建只用已备齐的本地依赖，不会从公网或内网源补包。下方 `register-wheel` 示例操作前先将已审核文件只读挂载到容器可读的 `/approved`，全局包使用 `--project 0`。补齐全量依赖后可手动构建，再用 `verify` 从新的安装目录校验。

CPU 进程设置 `CUDA_VISIBLE_DEVICES=-1`。GPU 使用 NVIDIA CUDA，要求每个运行节点都可见 GPU 且驱动支持 CUDA 12.8 或更高版本。构建前、环境恢复和启动推理进程时均检查设备。GPU 基座的轻量环境也不预装 Torch。需要时添加 `torch` 或选用 HSCredit 全量，系统分别使用 PyTorch CPU 和 cu128 索引。模型需显式选择设备，例如 `torch.tensor(values, device=os.environ["TIANSHU_DEVICE"])`，设备值为 `cpu` 或 `cuda`。

Docker 部署时，默认配置保留 CPU 模式。配置 NVIDIA 容器运行环境后，在当前 Compose 文件组合末尾叠加 `docker/docker-compose.python-gpu.yml`，为 Python Runtime 申请一块显卡。统一 Compose 部署也可把该覆盖文件中 `python-runtime` 的设备预留配置合并到对应服务。单独核算主机内存和显存，原有进程内存限额不管理显存。可在运行时执行 `python -m tianshu_runtime.environment_cli profiles` 检查实际可见性。

全量构建沿用二进制安装和离线恢复。默认 PyPI 上的 `pure-sasl 0.6.2` 和 `autograd-gamma 0.5.0` 缺少 Python 3 Wheel，运行时核对固定发行归档的 SHA-256 后，仅取指定的纯 Python 模块和许可证生成可复现 Wheel，不执行源包构建脚本。使用企业源或离线部署时，请预先提供兼容的 Wheel。GPU 使用 `torch-scatter` 时需要另行登记匹配 PyTorch 和 CUDA 的原生 Wheel。

Linux 的单进程地址空间上限包括 PyTorch 动态库和 CUDA 驱动映射。可独立配置 HSCredit 全量 CPU 环境的 `PYTHON_RUNTIME_HSCREDIT_CPU_WORKER_MEMORY_BYTES` 和 GPU 基座的 `PYTHON_RUNTIME_GPU_WORKER_MEMORY_BYTES`。两者仅在高于进程池默认值且模型未明确设置 `memoryLimitBytes` 时生效。线上池和预览池均按实际配置预留，容量不足时拒绝加载。请按模型实测调整，避免将地址空间大小当作实际占用的物理内存或显存。

## 环境和离线恢复

在 Runtime 安装目录运行运维命令。镜像内解释器为 `/opt/supervisor/bin/python`。本地开发可用 `uv run --locked python`。环境制品默认写在 `$PYTHON_STATE_DIR/environments`，`--state` 可显式选择共享目录。环境版本 ID 与环境内容摘要是两个独立字段，构建结果会返回两者。

```sh
python -m tianshu_runtime.environment_cli profiles
python -m tianshu_runtime.environment_cli register-wheel --project 17 --file /approved/example_weights-1.0-py3-none-any.whl --sha256 "$APPROVED_SHA256"
python -m tianshu_runtime.environment_cli build --project 17 --name score-cpu --requirement 'example-weights==1.0'
python -m tianshu_runtime.environment_cli build --project 17 --name light-cpu --profile cpu
python -m tianshu_runtime.environment_cli build --project 17 --name hscredit-gpu --profile gpu --requirement 'hscredit[all]'
python -m tianshu_runtime.environment_cli list --project 17
python -m tianshu_runtime.environment_cli --installs /node/restored verify --project 17 --version-id "$ENVIRONMENT_VERSION_ID"
```

登记私有 Wheel 时核对文件摘要、文件名、包元数据和目标平台标签。项目 0 表示全局批准的 Wheel。同一项目的同名 Wheel 只绑定一份内容。平台 SDK 通过无外部构建依赖的 PEP 517 后端生成，可用 `uv build --wheel ./tianshu` 构建独立开发用 Wheel。

环境构建会冻结受管 CPython 的可重定位文件归档、版本与 ABI、基座指纹、SDK、uv 锁文件以及目标平台实际安装的每个 Wheel。首次恢复从这些制品在最终安装前缀运行离线 `uv pip sync --require-hashes`，随后检查完整安装清单和依赖一致性。`verify` 还会逐个复核归档和 Wheel 的 SHA-256。空节点需要相容的基础系统和主管，镜像部署可用 `PYTHON_BASE_IMAGE_DIGEST` 声明固定镜像摘要。切换操作系统或原生 ABI 时应构建新的环境版本。

Windows 会优先采用文件系统提供的 8.3 短路径启动 Worker。无法缩短路径时，解释器使用 Windows 扩展路径加载深层 Python 依赖，模型工作目录仍使用普通路径。部分第三方原生模块和 Java 加载器对扩展路径支持有限，建议采用较短的节点安装目录并实际验收原生依赖。

### 受管软件源

默认软件源为 PyPI。受管 CPU 图环境绑定 PyTorch CPU 索引和已核验的 torch-scatter 原生 Wheel。运维可将 `TIANSHU_PYTHON_SOURCES` 指向仅部署管理员可写的 JSON 文件，按包名明确指定企业源和下载主机。

```json
{
  "defaultIndex": "https://pypi.org/simple",
  "indexes": {
    "enterprise": {
      "url": "https://packages.example.com/simple",
      "packages": ["example-weights"],
      "wheelHosts": ["artifacts.example.com"],
      "authHosts": ["artifacts.example.com"]
    }
  }
}
```

构建进程从 `UV_INDEX_ENTERPRISE_USERNAME` 和 `UV_INDEX_ENTERPRISE_PASSWORD` 读取该源凭据。下载器只向对应索引主机和显式授权的 `authHosts` 发送认证。模型进程使用独立的环境变量清单。

### 旧版 Torch / PyG CPU 环境的离线构建与预热

在隔离网络中，按 `benchmarks/cpu-environment/uv.lock` 的平台标记、解释器标签和 SHA-256 选取 Wheel，通过上面的 `register-wheel` 登记模板依赖和传递依赖。项目 0 对所有项目可用。注意同时备齐 CPU 版 Torch、对应的原生 torch-scatter，以及 Torch 和 Pydantic 分别要求的 sympy、pydantic-core 版本。构建后用 `verify` 核对制品，再用下方图计算样例验证预热和推理。

Linux 单进程地址空间包含 `libtorch_cpu.so` 等共享库映射。若 512 MiB 下导入失败，可在 `.env.server` 中设置 `PYTHON_RUNTIME_TORCH_PYG_CPU_WORKER_MEMORY_BYTES=1073741824`，为该模板的线上和预览进程分别预留 1 GiB。只在该值高于进程池默认值且模型未显式设置 `memoryLimitBytes` 时生效。留空或设为 0 沿用原配置。每个进程的预留量计入所属池的内存预算，容量不足时拒绝加载。应按实际模型峰值和容器可用内存调整。

## 草稿热池回收

控制台的草稿、历史、当前模型和规则试跑使用独立的预览进程与管理 RPC。预览 Worker 使用同一签名契约和环境，每版本加载一份实例。单节点默认有一个预览槽，同一项目最多一个，繁忙时立即拒绝新的试跑。独立设置 `PYTHON_RUNTIME_PREVIEW_WORKERS`、`PYTHON_RUNTIME_PREVIEW_CPU_BUDGET` 和 `PYTHON_RUNTIME_PREVIEW_MEMORY_BUDGET_BYTES` 可调整该节点的试跑资源。在容器 CPU、内存和 PID 总预算中同时计入线上及预览进程。

Java 根据 MySQL 已发布模型、可调用的规则制品和固定版本依赖生成在线版本清单。每次模型制品准备前或定期更新时，Runtime 保存最新清单至 `$PYTHON_STATE_DIR/residency/online.json`。启动后优先恢复清单中的冻结身份，可通过管理 RPC `GetCapacity` 的 `required`、`missing` 查看进度。草稿试跑前可显式恢复精确的冷版本。准备新版本遇到容量限制时，运行时可以回收无在线引用的空闲草稿，也会回收编辑冲突留下的候选。已受理的调用和在线固定引用在回收时受保护。

运维可向管理端 `POST /api/rule/model/{id}/python-drafts/{draftId}/retire-pool` 提交含 `executionDigest` 的 JSON 对象。端点验证模型代码管理、项目审批和记录归属权限。审批单必须已撤回或驳回，当前模型、全部保留版本、其他活动草稿和发布任务都须能排除该执行身份。未知历史继续保留。

每个节点独立报告 `RETIRED`、`COLD`、`IN_USE` 或 `UNAVAILABLE`。默认至少空闲 60 秒，可通过服务端 `RULE_PYTHON_DRAFT_MIN_IDLE_MS` 调整。节点保留冻结制品和契约，支持通过受权的版本就绪操作恢复。线上推理沿用原始预算，无自动重发。

## 预测阶段与生命周期事件

调用方在 `Infer` 或 `InferPreview` 中设置 `include_stage_summary=true`，可从 `stage_summary_json` 取得 trace、task、attempt 三个关联 ID 和实际经过的接收、排队、Worker 执行、完成阶段。每次最多 16 段。输入、输出按 IPC 载荷字节数汇总。执行耗时从向 Worker 发起交换起算，包含 IPC 与返回值校验。排队被拒绝的请求只记录已发生的阶段。线上和预览分别使用各自的工作池。

Runtime 将进程启动与关闭、Worker 启动、加载和预热结果、退池、释放、异常替换写入自治事件。所有失败预测和请求阶段摘要的成功预测各记一条 `INFER_COMPLETE`，可用 trace、task、attempt ID 与规则和模型调用日志关联。加载和预热耗时覆盖一次完整的 Worker 准备交换，可结合代际、预热用例数和资源模块数定位问题。稳定事件 ID 用于去重。输入与输出仅记大小，异常仅记平台结果码。

管理面的 `ENVIRONMENT_BUILD` 在后台作业保存为 `READY` 或 `FAILED` 后记录，`taskId` 对应环境构建的作业 ID。`MODEL_INSPECT` 记录制品静态检查结果和候选入口数。`MODEL_PREPARE` 记录整次模型准备 RPC 的结果，包括配置解析、环境解析和制品冻结失败。各 Worker 的加载及预热由 `MODEL_LOAD_WARMUP` 单独记录。

管理 RPC `ReadLifecycleEvents` 每次按来源节点返回至多 100 条事件，响应包含 `nodeId`。消费端持久写入后，通过 `AckLifecycleEvents` 提交该批 `node_id` 和成功写入的 `event_ids`。重复读取保留事件 ID，重复确认返回实际删除条数。运行中的节点独立消费。节点退出后，同部署节点可重投其已落盘的事件。共享的 `$PYTHON_STATE_DIR/lifecycle` 需要支持 SQLite 事务和系统文件锁，节点身份保存在 `$PYTHON_NODE_DIR/lifecycle`。保留共享状态卷即可在重建节点卷后接续旧批次。

磁盘写入在后台执行，队列暂存最多 512 条，另有最多 100 条正在写入。每个来源节点最多保留 4096 条，部署合计最多 16384 条，容量满时淘汰旧记录。批读取中的 `droppedSinceStart` 统计当前进程观察到的容量丢弃次数。磁盘故障时保留有界队列并重试，断电或强制结束可能丢失尚未落盘的记录。

## 测试与基准

`benchmarks.runtime_load` 可对一个或多个已预热版本进行混合压测，按版本分别输出成功、拒绝、超时、有效吞吐和延迟分位数。清单是本机 JSON 数组，每个元素包含 `endpoint`、`tokenEnv`、完整的 `key`（proto 字段名）和 `casesFile`。用例文件是包含 `input` 与 `expected` 的数组。通过环境变量提供推理凭据。指定 `--rate` 时延迟从计划到达时刻计算。命令为 `uv run --locked python -m benchmarks.runtime_load <本机清单> --clients 32 --requests 500 --rate 20`。

```sh
uv sync --locked
uv run --locked pytest -q
uv run --locked python -m benchmarks.worker_load --requests 500 --workers 2 --rate 250
uv sync --project benchmarks/cpu-environment --locked --no-build
uv run --locked python -m benchmarks.validate_cpu_profile benchmarks/cpu-environment/.venv/bin/python
```

Windows 将最后一条命令的解释器路径改为 `benchmarks/cpu-environment/.venv/Scripts/python.exe`。基准使用合成数据，分别输出直接 Python 调用、含 JSON 编解码的直接调用、1/4/8/16/32 并发及固定到达率的主管与 IPC 数据。报告包含所有请求的延迟、各结果计数、成功吞吐、CPU 时间以及操作系统提供的内存指标。Linux 报告驻留内存，Windows 报告 Job 的内存提交峰值。科学环境验证计算三节点 PyG 图与原生 scatter_max，并对照确定的逐字段输出。
