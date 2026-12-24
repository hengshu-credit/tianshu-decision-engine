# 大模型包上传与迁移的扫描资源

模型原件使用 ClamD 的 INSTREAM 协议分块发送。Python Runtime 解包后会逐个扫描首次存入的文件。只有收到完整的 `stream: OK` 才放行。服务未配置、队列已满、响应中断、超时、告警或检出威胁都会阻止相应的新模型文件入库。台账素材保留待检或隔离状态。已加载模型的正常推理不占用上传扫描队列。

## 同机部署

独立扫描器和样例导入扫描器分别使用以下配置。两套环境在同一台主机部署时，要为两个容器分别预留容量，还要计入 MySQL、Redis、应用副本、Python 运行时和操作系统的峰值开销。

| 范围 | 默认配置 | 作用 |
| --- | --- | --- |
| 每个 ClamD 容器 | 1.5 核，内存与内存加交换空间上限均为 3 GiB | 限制扫描、解包和更新占用，避免额外换页 |
| 每个 ClamD 进程 | MaxThreads=1，MaxQueue=4 | 一次处理一项扫描，总队列容量含正在处理的任务 |
| 病毒库重载 | ConcurrentDatabaseReload=no | 更新时允许暂停扫描，减少新旧引擎同时驻留的内存 |
| 每次 INSTREAM | 流与单文件 1536 MiB，累计扫描 3072 MiB，扫描时间 600 秒，开启超限告警 | 为 1 GiB 原件和内部文件留出空间，嵌套或高压缩率包仍可能超限 |
| 每个 Java 服务实例、每个 Python 运行时进程 | 各一个发送连接和一个本地等待位 | 本地等待计入扫描超时，默认 600 秒。Java 已开启事务时若本地发送连接被占用，立即返回待检 |

同一批次中有多个模型时，按每次发送的原件或内部文件核对扫描上限。Java 的 `UPLOAD_ANTIVIRUS_TIMEOUT_MS` 可以缩短等待时间。Python 的预热 RPC 另受 `RULE_PYTHON_PREPARE_SECONDS` 约束，需计入解包、逐文件扫描与加载耗时。扫描器还需要磁盘空间暂存收到的流和解包内容。

## 核对生效配置

普通应用更新会保留外层 Compose。升级已有安装时，请对照 [ClamD 服务定义](../docker/docker-compose.clamd.yml) 合并资源与队列设置，保留原项目名、网络、挂载和病毒库卷，再按[扫描服务部署说明](server-upload.md#模型与素材上传扫描)更新该服务。外部 ClamD 需由运维在扫描主机核对对应限制。ClamD 端口仅对可信应用网络开放。

下面的命令适用于平铺安装的独立扫描器。共享布局使用生效的 `config/.env.server` 和原有 Compose 文件组合。

```bash
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml exec -T upload-clamd grep -E '^(MaxThreads|MaxQueue|ConcurrentDatabaseReload|StreamMaxLength|MaxFileSize|MaxScanSize|MaxScanTime|AlertExceedsMax) ' /etc/clamav/clamd.conf
docker compose --env-file .env.server -f docker/docker-compose.clamd.yml exec -T upload-clamd cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/memory.max /sys/fs/cgroup/memory.swap.max /sys/fs/cgroup/memory.events
```

第二条命令适用于 cgroup v2。CPU 配额与周期之比应为 1.5，内存上限应为 3221225472 字节，交换空间上限应为 0。压测时比较前后的 oom、oom_kill 和容器重启次数，同时观测两端 MySQL 查询、Redis PING、服务就绪检查和已有规则执行。若内存耗尽或探测开始超时，先减少同机负载或将扫描器迁至独立主机。保留超限告警和入库前检查。

ClamD 的队列与病毒库重载选项见 [ClamAV 1.4 配置说明](https://github.com/Cisco-Talos/clamav/blob/clamav-1.4.3/etc/clamd.conf.sample)。模型包的内容限制见 [Python 模型包大小与部署要求](python-model-packages.md#python-模型包大小与部署要求)。
