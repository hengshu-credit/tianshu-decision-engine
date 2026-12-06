# Elasticsearch 与 MySQL 日志存储

服务端可以通过 `RULE_SEARCH_ENABLED=true` 启用混合存储。MySQL 提交执行身份、当前修订、可恢复的原始事实和正式账本。Elasticsearch（ES）承担读取量较大的日志正文、历史特征和规则集追踪。SDK 的 HTTP 和 Kafka 上报继续走原有鉴权及逻辑日志入口。服务端写 ES 直接使用 Bulk HTTP。

设计来源见[原始架构讨论](https://chatgpt.com/share/6b0801b5-4978-83ec-accc-ed2dc108d71c)。批次中每个条目单独确认，读取时处理分片级部分失败，协议参见 [Elastic Bulk API](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/docs-bulk.html) 和 [Multi get API](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/docs-multi-get.html)。

## 数据与事务

| 数据 | 写入和读取 |
| --- | --- |
| 执行日志 | 每个物理执行行对应一个 `execution-log` 文档。逻辑重试更新代表行并递增检索修订。控制台列表通过 `summaryOnly=true` 只读取 MySQL 摘要。打开详情时按日志 ID 和分区时间鉴权读取当前正文。原完整列表和回放入口仍可读取 ES 正文。 |
| 调用日志 | 外数逻辑调用、尝试、步骤、数据库、名单、模型和 SFTP 调用按原事件粒度写 `runtime-call`。混合模式在接收时落库，随后异步投递。正文开关、脱敏副本与原始报文的读取权限沿用原接口。 |
| 历史特征 | `history-feature` 按逻辑执行修订替换。只有带受管快照、执行成功的正式根记录参与统计。来源为 `CLIENT_SERVER` 或 `EXPERIMENT_LIVE`。失败重试使上一成功修订退出。控制台试算保留审计记录。 |
| 规则集统计 | `rule-step` 在一个文档内替换同一执行的所有规则集帧、条件项及其耗时。统计按当前修订计算精确频数、命中率和 P95/P99。窗口超过 5 万行或投影不完整时走已有 SQL 聚合。追踪解析与统计明细展开交由已有后台补齐器，待提取修订在统计覆盖数中显示。其他设计器的完整节点树在执行文档中。 |
| 运维事件 | `operations` 保存引擎日志模板和 Python Runtime 生命周期诊断。两个来源在后台分别缓冲和投递。 |
| 看板和计费 | 运行耗时与模块调用指标支持 ES 维度读取。可变业务映射、进件去重、管理配置、计费流水和账单继续使用 MySQL。 |

物理日志行同时是检索投递待办。行内修订、下次可领取时间和领取次数随原记录一起提交。历史数据获得初始待办，启动后逐批补齐。各节点在短事务内用 `FOR UPDATE SKIP LOCKED` 领取，提交后才做网络 I/O。固定月索引、物理身份和 ES 外部版本共同防止迟到写入覆盖新修订。一个执行的全部索引项均收到成功且可见的确认后才清除待办。部分失败、超时和进程退出由共享租约与退避重试恢复。

正式根事实与待计费事件在同一个 MySQL 事务中提交后才确认请求。下一笔请求能在任一 server 上读取它。已有的计费消费者仍负责幂等入账。ES 停止或索引延迟期间，决策和查询可以继续读取 MySQL。MySQL 无法提交正式事实时，请求会报告持久化失败。

## 查询引擎与 Python Runtime 运维事件

运维事件按 UTC 发生月份写入 `<前缀>-operations-v1-yyyy.MM`。后台从每个 Python 管理端点读取最多 100 个事件，ES 确认后按原节点 ID 和事件 ID 回告。连接超时、部分写入失败或确认响应丢失时，各节点分别退避重试。同一事件在多个引擎实例上重读仍对应同一 ES 文档。Runtime 事件缓冲有容量上限，持续故障超过保留容量时可能丢失最旧事件。可在运行指标的 `logSearch.pythonLifecycle` 查看确认数、失败批次数、不符合协议的事件数，以及各 Runtime 自进程启动以来报告的丢弃数合计 `reportedDropsSinceRuntimeStart`。

在 Kibana 创建数据视图 `<前缀>-operations-v1-*`，将时间字段设为 `created_at`。可为指定运维人员单独授予该索引模式的 `read`、`view_index_metadata` 和所在空间的 Discover 读取权限。此角色可读取该部署所有项目的运维事件。随包订单日志读者角色只覆盖执行与调用索引。

| 要查的问题 | Discover 的 KQL 示例 |
| --- | --- |
| 查看规则本身和其下某次 Python 模型调用的诊断 | `trace_id:"规则帧追踪号" or trace_id:"模型调用追踪号"` |
| 只查看一次 Python 推理尝试 | `trace_id:"模型调用追踪号" and task_id:"任务 ID" and attempt_id:"尝试 ID"` |
| 哪个模型的 worker 发生替换 | `source:"PYTHON_RUNTIME" and stage:"WORKER_REPLACE" and project_id:7 and model_id:12` |
| 预览模型的资源加载或预热是否成功 | `mode:"PREVIEW" and stage:"MODEL_LOAD_WARMUP"` |
| 哪些引擎实例报告异常 | `source:"ENGINE" and (level:"ERROR" or level:"WARN")` |

按 `created_at` 排序后，使用 `node_id`、`generation`、`model_execution_digest` 区分节点、worker 和冻结版本。Python 事件的 `elapsed_ms`、`input_bytes`、`output_bytes`、`resource_modules`、`warmup_cases` 分别记录阶段耗时、输入输出字节数、资源模块数和预热用例数，按阶段有选择地填充。引擎事件使用 `logger`、`message_template` 和 `exception_type` 定位代码路径。规则上下文或调用标识可用时可按 `trace_id` 关联，节点启动、停止等事件可按节点和时间检索。

在控制台打开执行日志的「表达式追踪树」，展开对应规则帧的「过程调用 → 模型调用过程」。按照实际执行路径可看到引擎入参映射、Python gRPC 调用、Runtime 接收、排队、工作进程执行、返回、引擎出参映射与写回。阶段列出状态、耗时、字段数或字节数。异步环境构建完成或失败、制品检查、预热、退池及节点启动可在运维索引中按相应项目、版本、工作进程代际、节点和时间查询。混跑旧 Runtime 时，Java 仍会记录本地可观测的调用。关闭表达式追踪后，常规模型调用日志继续按原配置记录。

需要核对特定业务值时，可在 server 的生效环境中设置 `RULE_PYTHON_TRACE_VALUE_FIELDS`。例如，`{"7":{"45":{"inputs":["points"],"outputs":["score"]}}}` 表示项目 ID 7 下模型 ID 45 的原生输入 `points` 和原生输出 `score`；全局项目键为 `"0"`。已有固定 Compose 定义需要将这个变量传入 server。只有开启详细追踪的匹配模型才会在规则树的 Python 调用节点中出现 `input.selectedValues` 或 `output.selectedValues`。每侧最多 16 个明确命名的顶层字段，支持有界 JSON 数值、布尔值和显式 null；缺失字段不生成值。字符串、数组和对象保留原有摘要。模型调用日志继续只保存安全摘要，运维索引中也没有这些业务值。

浏览器无法无损显示的有界整数或高精度小数以带 `type` 和 `exact` 的对象呈现，`exact` 保存精确数值文本。针对新增投影可配置精确的规则追踪遮罩，例如 `$[0].events[*].traceSteps[*].output.selectedValues.score`。若既有来源遮罩无法在模型映射后安全判定，新增字段退回摘要。超出追踪大小预算时先舍弃新增诊断，以便保留原表达式树。

引擎在正常 Logback 输出之外收集 `com.hengshucredit.rule` 下按现有级别实际发出的日志事件，以及引擎启动、就绪、关闭事件。只有能在该 logger 所属类中核实的固定字符串才进入 `message_template`。动态拼接消息仅记录来源和级别等元数据。异常只保存类型。业务执行正文仍沿用原来的权限、脱敏、大小限制和 ES 开关。

启用 `RULE_SEARCH_ENABLED=true` 后，写入线程先将引擎运维事件存入持久卷，投递线程逐项确认 ES 回执。每个进程最多缓冲 2,048 条，每个共享目录最多保存 256 个批次，每批最多 100 条。可在运行指标 `engineDiagnostics` 中查看等待落盘数、最近观察到的磁盘批数、确认数、投递/存储错误和缓冲溢出数。长时间中断超出容量时会丢弃新到的诊断，进程被强杀时仍在内存的诊断也可能丢失。原有执行日志和追踪继续走其 MySQL 持久路径。

标准 Compose 使用 `server-logs` 卷下的 `/data/logs/engine-operations`。已有固定 Compose 文件的部署会根据执行日志恢复目录定位同一日志卷。自定义挂载可以用 `RULE_ENGINE_LOG_SPOOL_DIR` 指向可写、支持文件锁及原子替换的持久目录。多副本共享该目录时，任一存活副本均可补投已落盘批次。

## 历史计算

已有 `history-feature` 月索引补齐索引字段后，服务端会在该月物理索引的映射中写入 `_meta.tianshu_history_requires_replay=true`。新增映射不会为旧文档生成这些字段的索引值。查询涉及已标记月份时，历史计数和地理筛选使用精确计算路径，仍可从 `_source` 读取原始快照，避免漏算旧文档。保留标记即可继续使用，日常升级无需例行重投。

若要恢复该月的索引加速，先按下文的补投流程重新投递该月全部历史特征记录，并对照 MySQL 核实文档身份和修订齐全、计数及地理筛选结果一致。确认后，从该月物理索引读取完整映射 `_meta`，仅移除 `tianshu_history_requires_replay`，将其余元数据原样写回，再重启所有 server 重新核对。

查询先用 MySQL 的逻辑视图、账户和项目权限、根规则集合、时间窗及当前 trace 排除条件确定候选身份。ES 只接受这些候选的当前修订。批内可见部分由 ES 计算，待投递部分取同一 MySQL 读快照。缺项、版本不匹配、超时和分片失败均转入精确读取路径。系统不以最大日志时间或最大自增 ID 推断可见性。

- 普通计数和单字段关联计数可合并最多 32 个同条件时间窗口。单字段标量或列表关联采用带类型的 HMAC 等值键。数字与字符串保持区别。密钥轮换或字段令牌超出上限时回读完整快照。
- 半径计数先检查候选是否都有可用的数值坐标，以保守纬度范围缩小结果，再用引擎原有球面距离与边界容差复核。缺少坐标投影时使用已有数据库索引与历史字段解析。
- 多步关联、复合主体、主体去重、最新一条、字段时间窗、金额、方差、Unicode 字符长度和自定义函数继续用原有精确计算器。ES 批量提供受管字段原始 JSON。旧记录所需的外数结果仍通过当次逻辑调用日志补齐。保留原有 10 万条、64 MiB 及查询超时保护。
- 原始输入、中间结果、模型输出和再次衍生的字段遵循执行时冻结的字段 ID 与记录开关。显式 null、缺失、零、空串在快照中保留。索引投递不会重新执行规则、调用供应商或补造历史字段。

月索引名为 `<前缀>-<种类>-v1-yyyy.MM`。执行日志、调用日志和符合条件的历史特征快照在写入 ES 时将 `body` 保存为明文 JSON 字符串，`value` 中是正文。`body` 仅存于 `_source`，按 `trace_id` 等外层字段检索。拥有索引读取权限的账号可直接查看其中留存的业务数据，包括调用日志中留存的原始报文。请按该范围分配 ES 读取权限。

升级后新投递的文档使用明文。已投递的旧文档继续使用原格式，服务端可读取普通密文及压缩后加密的正文。如需在 Kibana Discover 中以明文查看历史文档，先升级所有写入节点，再按下文的流程分批重新投递。索引映射和月索引名均兼容两种格式。多节点使用同一数据库、同一索引前缀、相同的业务时区及相同的主密钥配置，主密钥仍用于读取旧密文和计算历史字段匹配键。各安装的索引前缀应独立。

## 部署和回切

在 `.env.server` 中设置 `RULE_SEARCH_ENABLED=true`、`RULE_SEARCH_URL`、`RULE_SEARCH_INDEX_PREFIX`。生产集群可以使用 HTTPS 和限定前缀权限的 `RULE_SEARCH_API_KEY`，也支持 `RULE_SEARCH_USERNAME` 与 `RULE_SEARCH_PASSWORD`。服务账户需要集群权限 `manage_index_templates`，以及本前缀五类日志索引上的 `manage`、`index`、`read`。已有标准服务账号使用本次发布包账号工具的 `--role-only` 升级授权。自签发 CA 应加入服务器 JVM 信任库。[服务账号升级步骤](../docker/rule-engine-elasticsearch/README.md#已有服务账号升级)

单节点部署使用安装目录内的 `docker/docker-compose.elasticsearch.yml`，宿主机的 `docker/rule-engine-elasticsearch/data/` 挂载到容器的 `/usr/share/elasticsearch/data`。首次创建目录并赋予镜像用户写权限，设置 `ELASTICSEARCH_BOOTSTRAP_PASSWORD`、核对已有 `ENGINE_NETWORK` 后启动。server 使用 `http://elasticsearch:9200`，宿主机端口绑定回环。旧命名卷切换前需先完成快照迁移和核验。[ES 部署、权限和旧卷迁移](../docker/rule-engine-elasticsearch/README.md)

```bash
sudo install -d -o 1000 -g 0 -m 0770 docker/rule-engine-elasticsearch/{data,logs}
docker compose --env-file config/.env.server -f docker/docker-compose.elasticsearch.yml up -d elasticsearch
```

平铺安装将上面命令的 `config/.env.server` 换为 `.env.server`。

按业务订单号联查执行与调用日志时，在 **执行日志 → 运行状态 → 打开 Kibana Discover** 使用个人 ES 账号登录。server 每次启动会核对数据视图和订单历史会话；就绪后入口直接打开该会话，按 `created_at` 从早到晚排列。输入 KQL `order_no:"实际订单号"`，同一单号可能跨项目时同时筛选 `project_id`。可用 `trace_id`、`root_trace_id`、`rule_trace_id` 追查一次执行。详见 [CREDIT_ADMISSION 查单实景示例](kibana-order-history.md) 和 [Kibana 部署与授权](../docker/rule-engine-elasticsearch/README.md#kibana-discover)。

可从 ES 分片状态检查未分配副本。明确配置的单节点可在日志索引上使用弹性副本，高可用集群按部署方的冗余目标设置固定副本。已有环境升级时需要同时处理历史月索引和后续月份的索引模板，见[日志副本策略与升级命令](../docker/rule-engine-elasticsearch/README.md#4-验收和回切)。

已有安装使用外层固定 Compose 时，需将新版 server 的 `RULE_SEARCH_*` 环境映射合并到现有定义并重建应用容器。server 根据 `schema.sql` 升级 MySQL 投递列和索引。ES 的目标映射随 server JAR 的 `elasticsearch/log-mappings.json` 交付。启用 ES 后，各 server 在后台通过 MySQL 命名锁串行核对四类模板、生效映射及已有月索引。托管模板的 `_meta.tianshu_log_schema_version` 记录映射版本。首次向新的月份投递时也会核对该月实际索引。服务端更新托管模板，补齐已有月索引中兼容的缺失字段，并保留现场副本策略和现有文档。已有月索引的字段类型冲突，或更高优先级的现场模板产生不兼容映射时，系统保留原索引，交由管理员通过快照、新索引迁移或修正模板处理。自动核对不会删除索引或重新索引历史文档。历史文档需要新字段值时，仍须按下文的显式补投步骤处理。

逐个 server 查看已鉴权的 `GET /api/rule/ops/execution-metrics` 返回的 `logSearch` 对象。启用检索后，`schemaStatus` 可能为 `PENDING`（待检查）、`CHECKING`（检查中）、`WAITING_FOR_LOCK`（等待其他实例）、`RETRYING`（上次失败，等待重试）或 `READY`（本机已确认）。以 `schemaReady=true` 确认本节点已通过结构检查，并结合投递失败数和待办量验收实际投递。核对时若 ES 不可达、权限不足或映射冲突，`lastError` 提供脱敏错误。后台保留 MySQL 待办，等待结构检查通过再向 ES 写入。ES 读取失败时，查询沿用已有的 MySQL 回退路径。修复连接、授权或映射后，后台自动复核并继续投递。

可选 `RULE_SEARCH_COMPACT_LOGS=true` 会在 ES 确认之后，将至少 4 KiB 的追踪正文无损压缩到 `rule_execution_log.es_trace_archive`，读取、重建和回放均支持数据库副本。两个字段的合并 SQL 为 `COALESCE(trace_info,CONVERT(UNCOMPRESS(es_trace_archive) USING utf8mb4))`。调用日志也会逐字节比较供应商原件与相应的留存副本。达到 4 KiB 且完全相同时，物理表仅保存一份，受控报文接口仍按原契约返回。直连表的旧报表需使用上述追踪表达式，并按 `es_body_aliases` 的请求位（1）、响应位（2）读取对应的 `raw_*_body`。切回当前版本的 MySQL 读取只需关闭 `RULE_SEARCH_ENABLED`。若回滚到不识别压缩列的旧二进制，需要先停写，将归档追踪解压回原字段，并按标志将共用的大报文复制回 `original_*_body` 后清零标志。

运行指标接口 `GET /api/rule/ops/execution-metrics` 的 `logSearch` 显示本节点投递、读取、失败与回退，以及两类表的共享待办数量。重建丢失的索引或切换集群时，保留 MySQL 备份，选择独立索引前缀，按表的实际分区或主键范围分批将 `es_due_at` 设为 `CURRENT_TIMESTAMP(6)`。这会重新投递原行和原修订。已确认的数据仍能从 MySQL 重建，包括归档追踪。日志保留期和 ES 快照按部署配置，程序不会自动清除历史进件。生产容量、快照恢复时间及多机吞吐需按实际日志规模验收。

## 回归入口

- 常规 `mvn test` 包括序列化、精确关联、明文读写、旧密文读取、部分 Bulk 失败、修订覆盖和数据库增量合并。设置本机 MySQL 的 `MYSQL_*` 连接信息、回环 `RULE_SEARCH_URL` 与 ES 认证后，`mvn -DlogSearch.integration=true test` 会进一步用独立测试库与唯一 ES 索引前缀验证并发投递、存量补齐、压缩、替换与统计一致性。
- 在装有三个样例项目及模拟供应商的演示环境，设置 `E2E_DEMO_BASE_URL`、`E2E_USERNAME`、`E2E_PASSWORD`。在 `rule-engine-web` 运行 `npx playwright test tests/e2e/elasticsearch-demo.spec.js`，通过页面执行供应商、授信及三项 KYC 规则，并逐条按 trace 核对结果和日志。授信历史阈值的正式进件准备说明见样例目录。
- 同一测试文件还接受 `E2E_DEMO_SERVER_URL`、`E2E_DEMO_PEER_URL` 和 `E2E_DEMO_CREDIT_API_KEY`。配置后会交替向两台 server 提交合成进件，核对同设备第 4 笔、同区域第 12 笔触发的具体规则。请使用隔离演示库，这些是正常记账的正式请求。

## 2026-11-26 本地验收

两台 server 连接同一 MySQL 8.4.6、Redis、ES 8.17.3 和演示供应商。供应商与授信的 145 个启用固定用例全部通过，五组白名单实验分别核对分组和业务结果。KYC 的三项草稿在隔离库经控制台审批发布后，使用合成图片通过正式接口完成定位、活体检测和比对。两台 server 的直接内存上限均为 256 MiB。

停止 ES 后，浏览器仍能执行并查看五条代表规则，跨节点两种拒绝阈值仍命中。恢复后逐条比较物理身份、追踪号和修订。1,257 条执行日志、3,991 条调用日志及 753 笔符合口径的历史进件全部对齐，待投递为零。631 份执行追踪的 MySQL 正文由 62,167,308 字节无损压缩到 6,550,556 字节。直接通过 SQL 删除业务行、还原数据库或回滚旧写入程序后，可按上面的独立前缀流程重建索引，使直接访问 ES 的分析工具也与新事实集一致。

在固定的 368 条授信日志中读取同一页 20 条记录，每轮预热后交替测量完整列表与摘要各 25 次，并逐项核对显示字段。响应正文约从 5.25 MB 降至 14.3 KB。两轮完整列表 P95 分别为 112、139 毫秒，摘要为 61、43 毫秒。这组数据衡量的是本机日志列表，不据此推算生产决策吞吐。

## 冻结制品和订单恢复

运行时按不可变文件引用、包摘要与制品摘要共享已校验的目录，目录缓存只保留业务配置和模型描述。模型原件按项目、文件名、长度及摘要绑定；各请求仍独立装配变量、模型和部署映射。首次冷读合并，同一节点上的推理使用有界工作队列，排队时间计入模型截止时间。容器中默认每个 ONNX 会话用一个算子线程，可用 `ONNX_INTRA_OP_THREADS` 调整。

根日志保留请求明确提交的空数组、空对象和 null。已完成订单使用保持 JSON 值的结果快照，查单、按原单恢复和幂等重复请求共用该表示。读取旧成功快照时，只从项目、根规则、追踪、尝试号、修订及制品摘要全部相符的成功审计行补回业务输出。

## 模拟供应商的回调与断点

两台 server 可在配置中填写相同的 `RULE_EXECUTION_CALLBACK_PROJECT_IDS`，值为目标库中已授权的模拟供应商项目 ID。该项目独占 `RULE_EXECUTION_CALLBACK_PARALLELISM` 个有界回调执行槽，默认四个。原有项目鉴权、QPS 和并发限制照常生效。模拟供应商可用 `EXAMPLE_ENGINE_URLS` 列出逗号分隔的两个内部引擎地址；按请求轮换，建立连接失败时尝试备用地址。

仅当提供方承诺按 Idempotency-Key 保存并返回同一次结果、同键只计费一次时，才在同步单步接口的“请求字段”勾选“供应商幂等”。引擎在发送前持久化随机调用键，恢复使用同一业务请求、调用键和计费键。演示供应商使用专用的 `example-supplier-receipts` 卷保留回执，复用该卷才能跨容器重建查回原结果。多步征信仍凭原受理回执继续轮询。旧版冻结模型的传输端点如具备同一供应商承诺，可通过部署配置 `RULE_PROVIDER_IDEMPOTENT_ENDPOINTS` 逐项明确声明，例如 `POST http://example-supplier:28084/data/income`。引擎在真正发出请求前复核方法与目的地址。此前没有可靠键或票据的未知调用仍需原单对账。
