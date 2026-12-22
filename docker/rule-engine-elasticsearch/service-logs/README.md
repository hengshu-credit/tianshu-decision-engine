# 组件日志与请求追踪

同一部署共用 ES 和一个 Discover 数据视图。数据流名为 `<prefix>-service-v1-<service>`。服务名取自受管容器标签，业务项目只出现在 `project_id`。同一服务的不同副本由 `node_id` 区分。规则执行、查单、账本和原有运维月索引保留原有授权、写入和保留策略。

## 安装

1. 将本目录放到受信任的宿主机。需要 Python 3.10+、Docker CLI 和运行监控的专用系统身份。该身份有读取容器日志及在容器里读取指定日志文件的权限，按 Docker 管理员保护。不要把 Docker socket 提供给业务服务。
2. 在仓库外的私有目录复制 `config.example.json` 为 `config.json`。用实际集群前缀、环境名、地址和服务清单替换示例值。`projects` 是允许采集的 Docker Compose 部署名，和天枢业务项目无关。使用 `docker ps --format '{{.Label "com.docker.compose.project"}} {{.Label "com.docker.compose.service"}}'` 核对容器。只填实际部署的常驻服务，服务重命名可配置 `"aliases":{"hp-runtime":"python-runtime"}`。一套集群中不同部署使用不同前缀，所有业务项目共享该前缀。多机部署每台运行一个采集器，分别配置本机服务清单并共用已准备的服务流。
3. 升级 Server、SDK Runtime、配套模拟供应商、Web 静态文件和两个 Nginx 配置。在原有固定 Compose 应用服务环境中合并 `TIANSHU_SERVICE_LOGS=true`。只对受控网关、内网服务入口使用 `TIANSHU_TRUST_REQUEST_ID=true`。网关覆盖外来关联头，业务鉴权头保持原值。直连公网的应用应关闭信任。允许接收内部追踪头的主机由 `TIANSHU_TRACE_HOSTS` 逗号分隔，默认 hengshu-supplier、example-supplier、server、router。其他外数仍记录本端出站结果。嵌入式 SDK 的宿主须开启开关、接入请求上下文并加入采集清单。不要覆盖现场证书和代理设置。
4. 在管理进程临时注入 `ES_ADMIN_USER` 和 `ES_ADMIN_PASSWORD`，仅使用可信 ES 和 Kibana 地址。非回环地址要求 HTTPS。以下示例在本目录执行，私有目录权限设为 0700。

```bash
python3 -B setup_logs.py /var/lib/tianshu-logs/config.json --issue-key
unset ES_ADMIN_USER ES_ADMIN_PASSWORD
python3 -B collector.py /var/lib/tianshu-logs/config.json --once
python3 -B collector.py /var/lib/tianshu-logs/config.json
```

5. 首次创建受限写入密钥 `collector.key`。重复核验去掉 `--issue-key`。将最后一条命令交给系统服务管理器常驻，每个状态目录只运行一个实例。给运维人员单独授予 `<prefix>_service_reader`，只读新服务流和 Discover。现有查单账号保持原权限，项目筛选不提供访问隔离。采集器不能读取文档正文。新服务加入清单后重跑初始化，再重启采集进程。
6. 回退时停止采集进程，保留状态目录和日志流。恢复原网关和应用配置即可，不删除旧日志、密钥目录或数据卷。

## 查一次故障

在响应头查看 `X-Tianshu-Request-Id`。使用新数据视图，时间范围覆盖本次请求，按 `@timestamp` 升序排列。字段英文名及中文说明见 [fields.json](fields.json)。

| KQL | 作用 |
|---|---|
| `request_id:"实际请求号"` | 从网关到服务入口、规则、各次下游请求与错误。恢复关联记录可同时命中首次受理号与当前请求号。 |
| `root_trace_id:"原订单追踪号"` | 检查同笔订单跨次执行、断点、等待与终态。原始输入输出仍从受控查单入口读取。 |
| `event_type:"order" and (execution_status:FAILED* or execution_status:*UNKNOWN* or stage:"CHECKPOINT_RESTORED")` | 找到失败、结果未知和恢复记录。 |
| `event_type:"http_out" and url_path:"/data/income"` | 通过 `span_id` 与接收侧 `parent_span_id` 核对每次调用，按 `call_id`、`attempt_no` 看重试。 |
| `level:"ERROR" or event_type:"browser_error"` | 查询服务与前端异常。区分 HTTP 状态、接口成功和规则结果。 |
| `event_type:"monitor" and level:("WARN" or "ERROR")` | 查询容量、采集失败和服务缺失告警。 |

日志使用严格映射。业务事件不展开原始 SQL、请求体、响应体、凭据、查询参数、模型输入、AI 对话和文件内容。浏览器只上报固定错误类别、路由名及可用的关联号。非结构化进程日志逐行提取时间、级别、错误类型、可识别的栈帧、阶段和分组指纹。无法可靠解析的自由文本不复制进 ES。应用内所有权以业务鉴权为准，日志标识不作为授权凭证。

## 运行边界

- 每个服务全部在存后备索引主分片合计达到 50,000,000 字节时写入 `CAPACITY_EXCEEDED`，低于 45,000,000 时写入恢复记录。检查周期约一分钟。告警写入 ES 和进程输出，超限继续采集。副本、快照、业务索引和宿主机磁盘另行监控。
- 7 天或 1 GB 主分片先到时滚动，滚动后至少 7 天再清理。低流量通常保存 7 至 14 天，调度会有延迟。设置只作用于新服务流。
- 首次扫描容器可见的最近 168 小时输出，并读取 [collector.py](collector.py) 列出的 GC、路由、MySQL、Redis 和 Kafka 文件。日志轮转前须留足采集时间。短命容器在两次扫描之间被删除、未输出日志的外部进程、磁盘耗尽和超出本机保留窗口的故障仍可能导致缺口。第三方内部执行、数据库内部步骤不承诺携带业务请求号。
- 采集器不产生容器 `RUNNING` 和自身 `HEARTBEAT` 心跳。成功的 Actuator 健康探测跳过入队，Web 容器本机对首页的成功 GET 探测不写访问日志。健康检查照常运行，失败、服务退出、采集异常及订单的 `RUNNING` 检查点仍保留。安静的服务可能没有新日志，检查运行状态请看宿主进程和容器健康检查。
- 读取位置和脱敏待发事件原子写入本地 SQLite。ES 中断时继续积压，恢复后逐项确认。相同事件在同一写索引内重复提交按 ID 去重，跨滚动边界的重复需按 `event_id` 核对。不可投递的格式错误暂存至 `rejected` 并告警。待发队列达到 25,000 条或有拒收记录时触发 `DELIVERY_ALERT`，两项恢复正常后记录 `DELIVERY_RECOVERED`。ES 不可用期间在宿主机检查采集进程及队列深度。
- 自检命令为 `python3 -B -m unittest discover -s tests -v`。上线后从浏览器执行受控合成订单，核对请求 ID、下游收发、重试和恢复。启用 Kafka、外接 Python 或自定义供应商的部署还需单独核对实际采集入口。
