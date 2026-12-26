<p align="center">
  <img src="rule-engine-web/public/images/hscredit-loading.svg#readme" alt="衡枢真信" width="146" height="219"><br>
  <strong>天工开物，枢衡定策</strong><br>
  <sub>Creating Possibilities. Calibrating Decisions.</sub>
</p>
<p align="center">
  <img src="docs/project-usage/brand-values.svg" alt="鉴真伪 · 斟信用 · 衡风险 · 枢定策" width="292">
</p>

# 天枢决策引擎

天枢决策引擎是一套面向风控与业务决策的可视化平台，将变量、名单、外部数据、模型和函数连接到统一的规则流程。业务人员可以通过九类设计器配置决策逻辑，使用样例验证结果，完成审核发布，并从执行日志追溯每次决策的条件、动作和输出。

项目目前处于未发布阶段。平台基于 **Spring Boot 3.5、QLExpress 4、Vue 3 和 Element Plus**，提供独立部署的管理控制台、服务端 API 和 Java 客户端 SDK，支持服务端执行与业务应用内执行。

## 在线体验

**体验地址：[https://rule.hengshucredit.com/](https://rule.hengshucredit.com/)**

账户：`demo`　密码：`hengshucredit`

<p align="center">
  <a href="#在线体验">在线体验</a> ·
  <a href="#联系方式">联系方式</a> ·
  <a href="#功能总览">功能总览</a> ·
  <a href="#功能演示">功能演示</a> ·
  <a href="#九类规则配置与测试追踪">规则配置与追踪</a> ·
  <a href="#主题与工作台">主题与工作台</a> ·
  <a href="#部署与系统接入">部署与接入</a>
</p>

## 联系方式

天枢决策引擎由上海衡枢真信科技有限公司维护。产品咨询、部署支持与商务合作可通过以下方式联系：

| 联系方式 | 入口与说明 |
|:---------|:-----------|
| 官网 | [hengshucredit.com](https://hengshucredit.com/) |
| 产品咨询与合作 | [官网联系页](https://hengshucredit.com/contact/) |
| 邮箱 | [hscredit@hengshucredit.com](mailto:hscredit@hengshucredit.com) |
| 微信 | `itlubber`，可搜索微信号或扫描下方二维码 |
| 公众号 | **衡枢风控实验室**，关注后回复 **入群** 加入技术交流群 |

<table>
  <tr><th align="center">微信 · itlubber</th><th align="center">公众号：衡枢风控实验室</th></tr>
  <tr>
    <td align="center"><a href="https://raw.githubusercontent.com/hengshu-credit/.github/main/profile/assets/wechat.svg"><img src="https://raw.githubusercontent.com/hengshu-credit/.github/main/profile/assets/wechat.svg" alt="微信 itlubber 二维码" width="200" height="200"></a><br>扫一扫，添加微信交流</td>
    <td align="center"><a href="docs/project-usage/hscreditlab.png"><img src="docs/project-usage/hscreditlab.png" alt="衡枢风控实验室公众号二维码" width="200" height="200"></a><br>扫一扫关注，回复「入群」</td>
  </tr>
</table>

## 功能总览

| 能力 | 说明 |
|------|------|
| 可视化决策 | 决策表、决策树、决策流、规则集、交叉表、评分卡、复杂交叉表、复杂评分卡和 QL 脚本 |
| 数据准备 | 输入、计算、常量、API、数据库和名单变量；Java 实体、JSON、DDL 导入；数据对象字段与变量引用 |
| 模型与函数 | 模型字段配置、执行测试、版本管理；PMML/ONNX 推理；QLExpress、Java 类与 Spring Bean 函数 |
| 测试与追踪 | 按规则生成输入结构，收藏测试用例，查看命中条件、分支路径、评分明细与执行追踪 |
| 发布与治理 | 草稿、审核、批准、发布、下线；版本对比与回滚；依赖校验和不可变决策制品 |
| 运行分析 | 数据看板、血缘分析、分流实验、规则及外部资源调用日志、账单明细与汇总 |
| 审批与迁移 | 规则/模型/函数/实验审批；制品导入导出；按血缘生成配置包并在目标环境预检冲突 |
| 权限与体验 | 账户、角色和权限覆盖；多页签工作台；白天/夜间主题、自定义渐变与导航布局 |
| 系统配置 | 全局品牌、统一通知邮箱与 HTML 品牌邮件、账户访问策略、支持多对一的对外结果码映射和变更记录，见 [系统配置](docs/system-settings.md) |
| 系统集成 | 项目调用鉴权、开放接口说明、Java SDK、规则同步与 Redis 变更推送 |

## 功能演示

本组截图于 **2026-12-03** 采集。项目、规则、模型、外数和执行日志使用衡枢真信（`HENGSHUCREDIT`）演示库。要跟随一笔申请查看授信额度、期数和配套调用，可从[授信准入策略的完整订单示例](docs/kibana-order-history.md)进入。平台管理和九种设计器另用独立教学样例，九类规则的测试结果均由本地 QLExpress 实际执行生成。采集方式见[系统截图复现](scripts/docs/README.md)。

### 控制台登录界面

![控制台登录](docs/project-usage/project-usage-01-login.png)

### 数据看板

按项目、规则编码/名称和时间查询进件数、通过率、人审率、设备数及分布情况，并查看资源调用、执行耗时、规则集命中、审批和账单。各模块按当前账户权限展示。

![数据看板：进件决策与分布分析](docs/project-usage/project-usage-18-dashboard.png)

点击“看板设置”可关联统计字段，按“个人项目覆盖 → 个人默认 → 公共默认”逐项继承。具有全局 `system:edit` 权限的管理员可切换到“公共默认”，选择全局字段后保存；已有管理员个人配置可通过“载入我的默认配置”带入后再保存。未配置项会明确提示，不再猜测样例变量 ID；引用删除、停用或无权访问时仍报告不可用。公共默认保存在 `rule_dashboard_default`，启动时由 `schema.sql` 幂等建表，旧个人配置保留。默认初始化提供三个全局只读系统常量：`DECISION_PASS`（通过，0）、`DECISION_REVIEW`（人审，2）、`DECISION_REJECT`（拒绝，1），无需启用业务初始数据或导入样例。新版启动时按唯一索引补齐缺失项，已有同名业务字段保留原 ID 和配置。字段映射使用统一的引擎引用选择器；通过、人审、拒绝均可添加多个阈值、字段/常量引用、子路径或组合表达式，支持编辑和删除；表达式结果与决策结果值匹配，不作为布尔条件执行。引用按 ID 解析当前生效资源，路径从该指标选定的输入参数或输出结果读取，旧常量 ID 和文本取值兼容保留。看板只读取已有执行日志与常量，支持组合运算、取属性和类型转换，不调用用户函数或外部服务。静态取值重叠时拒绝保存；动态取值缺失、计算失败或组间重叠时计入未分类并提示原因。地图支持中心经纬度、缩放和视角恢复；非法坐标排除出地图统计，原始日志保持不变。

### 项目与规则管理

项目集中管理规则及相关资源，提供项目工作台、访问鉴权和接口说明。在项目列表点击「API」可下载离线 HTML，查看本项目已发布规则、开放接口与已启用分流实验的请求字段、鉴权和响应。在线调用支持按根追踪号查询执行状态、读取结果和断点恢复。点击「导出 OpenAPI 3.1」可下载同一契约的 JSON，导入 Postman 或 Apifox。

![项目管理](docs/project-usage/project-usage-02-project-list.png)

<details>
<summary>查看项目工作台与规则列表</summary>

![衡枢真信项目工作台](docs/project-usage/project-usage-07-project-detail.png)

![衡枢真信项目按 CREDIT_ADMISSION 筛选规则](docs/project-usage/project-usage-02-rule-list.png)

</details>

### 变量与数据对象

在同一入口维护变量、数据对象、常量和字段校验。API、数据库与名单变量支持在线测试和取数详情，便于核对参数、返回值和依赖关系。

![变量管理](docs/project-usage/project-usage-03-variable.png)

数据对象支持 Java 实体、JSON、DDL 导入及手动配置，也可绑定 API 外数或数据库查询。API 对象可选择整体响应结果，或为每个字段配置响应路径；数据库对象按查询结果首行绑定整体对象，或按列名/路径逐字段绑定。展开对象可按层级维护字段，在“引用变量”中选择已有变量：调用方未传入对象字段时，从来源或引用变量取值；已显式传入时优先使用当前字段值。列表元素内的字段不直接引用变量，可在 LIST 字段上整体引用。

![数据对象字段配置](docs/project-usage/project-usage-03-data-object.png)

字段、变量和模型通过稳定 ID 关联，编码与导入字段名原样保留，名称调整不会依赖文本猜测重建引用。

字段校验规则为可选配置：规则输入字段和开放规则 API 入参可直接绑定校验规则；分流实验按稳定字段键（`refType:refId`，无资源 ID 时使用 `PATH:path`）绑定；V2 外数 API 的请求字段、请求分支和多步请求字段也可绑定。配置保存、审批发布和运行时均会检查规则 ID 的作用域与启用状态，执行失败会返回具体字段和校验规则信息；未绑定规则的字段保持原有执行行为。

### 名单管理

规则集、决策树及决策流支持“调用外数”和“名单落库”动作：完整外数结果可赋值给变量/对象，名单支持多库多字段、合并/覆盖有效期、仅新增与剔除；名单写入采用独立连接池、持久化恢复队列和幂等重试，详见 [规则外数与名单动作](docs/rule-side-effect-actions.md)。

维护名单库和记录，支持导入、导出与匹配日志，可用于风险名单、准入名单及业务标签判断。

![名单管理](docs/project-usage/project-usage-09-list.png)

### 外数与数据库

外数管理集中配置 API 数据源、鉴权、请求与响应映射、超时、重试、缓存及计费。请求头、Query 和映射支持表单与 JSON 配置；复杂签名或响应处理可使用 QL 脚本。

![外数管理](docs/project-usage/project-usage-10-datasource.png)

外数配置按“供应商数据源 → API 接口 → 规则变量”串联。数据源页记录供应商、协议、基础地址和 OAuth2/API Key 等鉴权方式；API 页记录请求方法、路径、调用模式、超时、重试、请求体和响应字段映射。

![法院失信与执行信息接口 HS_API_COURT 的请求字段映射](docs/project-usage/project-usage-10-api-config.png)

这笔授信申请调用了“法院失信与执行信息”（`HS_API_COURT`）。在“外数管理 → 调用日志”按根流水和接口编码查询，打开详情即可看到调用 ID、根流水、供应商请求与响应映射的阶段记录。截图保留阶段和字段名称，并遮盖原始报文。

![HS_API_COURT 实际历史调用详情与外数调用链](docs/project-usage/project-usage-10-api-execution-trace.png)

数据库管理提供连接配置、连接测试、查询 SQL、结果映射和调用日志。SQL 可直接配置，数据源应使用只读账号和查询类语句。

![数据库管理](docs/project-usage/project-usage-11-database.png)

### 模型与函数

模型管理提供入参、出参、执行测试、版本和调用日志。PMML/ONNX 模型按声明精确匹配字段；ONNX 支持按模型选择 CPU 或 CUDA 运行设备，CUDA 需部署对应运行环境。

上传时模型大类可留空：PMML 按文件结构识别，通用 ONNX 无法确定训练算法时标为「通用模型」，手动分类仅用于展示与筛选。测试参数在模型详情的执行测试中填写和保存。

ONNX 默认使用通用推理，按文件原始节点名解析多输入、多输出，支持标量、嵌套数组和动态批次；输入 Tensor 支持 FLOAT、DOUBLE、INT8/16/32/64、UINT8、BOOL、STRING，其他输入类型在上传时明确拒绝。输入须满足文件声明的元素类型与维度，不自动进行特征工程或图片预处理。需要图像预处理时可选择原有八类专用任务。详情测试显示节点类型与维度；例如两个形状为 `[动态, 2]` 的输入 `Feature.Input` 和 `Offset`，可传入 `{"Feature.Input": [[1, 2]], "Offset": [[10, 20]]}`。SDK 使用服务端执行模式调用这些模型，纯本地规则执行模式不增加 ONNX 运行时依赖。

![衡枢真信项目的主 A 卡模型 MAIN_A](docs/project-usage/project-usage-13-model.png)

函数管理支持 QLExpress、Java 类和 Spring Bean，把可复用计算封装后用于规则与表达式。

![函数管理](docs/project-usage/project-usage-04-function.png)

### 血缘与分流实验

血缘分析从变量、规则、模型、外数、数据库和名单等资源查看上下游依赖，辅助评估变更影响。结构化引用可追踪，脚本中的复杂动态引用仅作静态识别。

按住 **Shift、Ctrl 或 ⌘** 点选节点，再打开 **对齐与分布**。两个节点即可按边缘或中心线对齐，三个及以上可横向或纵向等距排列。血缘图的调整仅用于当前查看，点击 **一键美化** 可恢复自动布局。

![在授信准入策略的血缘图上选择三个节点并展开对齐与分布菜单](docs/project-usage/project-usage-14-lineage.png)

分流实验支持冠军、挑战和测试组，可按条件或流量路由，并查看实验配置、执行情况与历史版本。

![授信额度分流实验 CREDIT_LIMIT_30_70 的分组与流量比例](docs/project-usage/project-usage-15-experiment-config.png)

分流日志会同时记录实验 `experiment_trace_id`、实际命中的组、子规则 `child_trace_id` 和分流原因。打开详情后可看到随机值/条件分支、命中组以及实际规则执行追踪，测试组的空跑结果也按同一结构保留。

![CREDIT_LIMIT_30_70 的历史分流与实际子规则执行](docs/project-usage/project-usage-15-experiment-trace.png)

### 执行日志与账单

执行日志关联规则、耗时、输入输出及追踪信息，支持回看具体决策。外数 API、数据库、名单和模型调用分别记录其请求与响应内容。

外数 API 的逻辑调用会生成稳定 `callId`，同一次调用的重试 attempt 共用该 ID。普通日志列表中的 `requestBody` / `responseBody` 是脱敏或脚本处理后的展示字段；业务分析需要原始供应商报文时，使用受控接口按关联键查询：

```text
GET /api/rule/runtime-log/{id}/payload
GET /api/rule/runtime-log/payload/by-call-id?callId={callId}
GET /api/rule/runtime-log/payload/by-root-trace-id?rootTraceId={rootTraceId}
GET /api/rule/runtime/external-calls/{callId}
```

返回中的 `requestBody` / `responseBody` 优先取按策略留存的内容，缺失时回退到日志展示值；`rawRequestAvailable` / `rawResponseAvailable` 表示对应留存内容是否可用；同时返回 `callId、traceId、rootTraceId、ruleTraceId、requestId、targetRefId、responseStatus、attemptNo`，外部系统可直接按 `callId` 或根 Trace 关联，不需要根据缓存、重试或响应映射状态自行判断。

其中 `/api/rule/runtime/external-calls/{callId}` 面向业务系统的项目令牌，按 `callId` 做项目隔离后返回同一 payload；规则执行返回值中的 `externalCall.callId`、`externalCall.rootTraceId`、`externalCall.request.rawBody`、`externalCall.rawResponseBody`、`externalCall.rawRequestAvailable`/`rawResponseAvailable` 和顶层 `rawRequestBody`、`rawResponseBody` 可直接用于实时分析。payload 的 `traceSteps` 按同一调用返回规则入参、请求拼装、脱敏鉴权、外部请求、响应处理、字段映射和实际 API 变量赋值步骤；缓存命中时不会虚构一次供应商请求，原始请求体可能为空，调用方可通过 `dataOrigin` / `cacheStatus` 判断报文是否来自真实上游请求。

API 配置中的“报文留存”可分别设置 `request` / `response`：`source` 为 `ORIGINAL`（供应商实际报文）或 `PROCESSED`（请求脚本通过 `state.logRequestBody`、响应脚本通过 `state.logResponseBody` 显式提供的中间副本），`excludePaths` 排除 JSONPath 字段，`maxFieldBytes` 按单字段大小自动省略；`decrypt` 支持 `BASE64` 和 `TRIPLE_DES_BASE64`，后者从接口鉴权配置的敏感脚本变量读取密钥。策略只处理日志和外部分析副本，实时规则结果不变；原文是否留存取决于请求和响应各自的保存方式，可通过 `originalRequestAvailable` / `originalResponseAvailable` 判断，`rawRequestMetadata` / `rawResponseMetadata` 说明解密、过滤、省略或失败状态。

生产表达式追踪可通过 `RULE_TRACE_MASK_PATHS` 配置持久化遮罩路径，例如 `$.input.idCard,$.items[*].phone`；遮罩只作用于执行日志中的 `trace_info`，不会改变本次规则结果或内存追踪。

数据库日志和计费写入、数据库恢复 outbox 同时不可用时，服务会把未完成事件 fsync 到本地 NDJSON 写前日志，数据库恢复后自动重放。生产应将 `RULE_EXECUTION_PERSISTENCE_JOURNAL_DIR` 指向独立持久化盘，限制目录访问权限并纳入备份、磁盘容量告警、断电和节点重启演练；日志目录不是跨节点共享复制，也不能替代备份。可通过 `RULE_EXECUTION_PERSISTENCE_JOURNAL_ENABLED`、`RULE_EXECUTION_PERSISTENCE_JOURNAL_MAX_ENTRY_BYTES` 和 `RULE_EXECUTION_PERSISTENCE_JOURNAL_REPLAY_DELAY_MS` 调整策略。

新增journal记录含版本与载荷摘要；单条字节上限包含JSON封装和换行。旧NDJSON仍可恢复，但没有逐条摘要可供核对，运行指标中的`integritySampleStatus`只描述本次有界采样。目录由单进程独占，损坏或写入失败后停止继续确认新记录，保留故障位置与未恢复字节；不要将采样通过或进程重启验证等同于断电零丢失保证。

![按根流水查询 CREDIT_ADMISSION 授信执行日志](docs/project-usage/project-usage-06-execution-log.png)

账单管理支持引擎执行、API 调用和数据库调用的计费配置、明细与聚合汇总。

服务端引擎在接受执行事件时冻结计费项ID、价格、数量、金额和发生时间，恢复期间改价、停用或新增计费项不会重算该事件。读取价格失败与“当时无计费项”分开保存：前者保留待处理事件及原因，需要核对原始计费依据。旧无快照事件标注`LEGACY_REPLAY`，客户端日志接收及其他直接计费标注`CURRENT_CONFIG`，二者不能用来证明执行当时的价格。

有计费项ID的引擎明细按根Trace与计费项ID去重，全局和项目的同编码计费项互不覆盖。同一根Trace若已有缺计费项ID的历史引擎账单，新事件会保留待核对状态，不按编码猜测归属或重复收费；旧节点并发写入的升级过程仍需单独演练。

![账单管理](docs/project-usage/project-usage-16-billing.png)

### 审批、账户与离线迁移

系统内置常量只读，不能编辑、停用、删除或恢复版本；自行新增的常量仍按原流程维护。日志、审批、版本和操作变更记录默认按账户 ID 隔离；查看其他账户记录需显式授予 `account:cross-record-view`，且仍需对应模块和项目权限。该权限不能通过项目覆盖授予，旧的 `account:approve` 兼容权限不再生效。

服务启动时按 `schema.sql` [自动补齐账户归属字段和账单汇总唯一索引](docs/deployment.md#数据库结构自动升级)。升级不推测历史记录的所属账户，来源不明的记录不会向普通账户默认开放。异步写入保留发起账户，计费汇总按账户分别聚合。

审批管理覆盖规则、模型、函数和实验的变更申请、依赖预检、评审、批准、发布与历史版本恢复；账户管理按角色和单项权限计算最终权限，明确拒绝优先。离线迁移按资源血缘导出配置包，目标环境在核对表选择资源与版本，内容一致时复用，有差异时新增独立版本，已有生产指向只在验证后显式切换，可按原申请回滚；名单记录、执行日志和账单不会进入配置包。

**权限目录升级首次启动时会清空普通账户的角色关联、角色授权、账户覆盖及项目分配。** 唯一超级管理员保留配置权限。管理员可先在「账户管理 → 角色 → 配置权限」按模块分配操作，再通过账户的「权限调整」绑定角色和项目。后续重启会保留重新分配的授权。

项目范围可选一个、多个或全部项目。全局内容可设为不可访问、只读或可编辑。选择零个项目并打开全局访问可配置仅全局账户；选择多个项目并打开全局访问可同时授权两种范围。逐项目的允许或拒绝只作用于该项目，可在保存前切换范围查看最终权限。

项目鉴权与全局项目鉴权分别授权。给普通账户配置项目凭据时，授予对应项目的项目查看、鉴权查看，再勾选需要的新增、修改或删除。查看完整凭据、更换密钥、启停、签发和撤销临时令牌各有独立权限。仅修改名称的操作员只需修改权限。

上述范围在服务端同时约束列表、分页总数、详情、子资源、历史、审批、统计、引用选择和内容导出，以及写入目标。名单、执行日志、账单、血缘和迁移仍有独立权限；审批提交和处理、测试与导入导出还会核对目标项目内的操作权限。新建项目要求全部项目的项目新增权限。授权调整使原会话失效，切换身份或权限版本后清理浏览器中的旧业务缓存；系统角色编码不可修改。新增功能权限仅补充给系统超级管理员角色，自定义角色由管理员按需授权。

执行日志以稳定项目 ID 判断可见性；无法确定项目归属的历史记录，只允许拥有所有项目对应查看权限的账号读取，受项目限制的账号不会按可变项目编码猜测归属。全局历史聚合预览要求所有项目的日志查看权限，权限不足时明确拒绝。SDK/OpenAPI 继续使用自身项目凭证，与控制台账号权限分离。

Java/Spring Bean 原生实现属于可信服务器代码能力，配置、导入或测试未发布的原生实现需要 `function:native`、账户管理及角色管理权限，并要求不限项目、全局可编辑；不能通过项目覆盖授予这项能力。系统内置函数的固定实现及已有已发布函数的正常调用保持兼容。脚本函数仍按其所属项目的模块权限管理。

首次访问控制台会进入注册页面，由部署方设置超级管理员用户名、显示名称和密码，不需要 SMTP，也不读取环境中的管理员凭证。初始化状态及 BCrypt 密码摘要保存在数据库，重启不会覆盖账户或再次开放初始化；已有系统升级也保持原账户与数据。

系统只保留一个超级管理员身份。升级启动时，历史上重复创建的超管自动合并到已有主账号，保留主账号 ID；其余超管归档，不再出现在账户列表，也不能登录或重新启用。原账号的草稿和迁移记录归属由主账号继承，业务内容不删除。账户管理不能再向其他账号授予超级管理员角色，也不能停用或移除唯一超管；普通账号仍可按业务需要分配管理权限。

若超管用户名和密码都忘记，可在服务器执行 `java -jar server.jar --console-admin-recovery-code`，将生成的30分钟一次性恢复码输入“管理员应急恢复”页面，同时设置新用户名和新密码。恢复保留原账户ID、授权及引擎业务内容，原有草稿和迁移记录继续归属同一账户；旧会话和旧恢复链接失效，再次签发恢复码会撤销前一个码。具体 JAR/Compose 命令见 [部署恢复说明](docs/deployment.md#管理员初始化与恢复)。

后续普通用户的邮箱注册、邮件找回需配置 SMTP、发件人和可信的 `CONSOLE_MAIL_BASE_URL`，恢复链接不使用请求 Origin/Host。过期验证邮件可重发。改密、管理员重置、停用及邮箱变更撤销旧恢复令牌；旧会话也不能再访问个人资料或主题偏好接口。控制台凭证尝试与发信由 Redis 统一限速。

普通用户注册仍采用邮箱验证激活，不设人工审核步骤；账户查看使用明确的 `account:view` 权限，不再接受旧 `account:approve` 配置。

账户管理的「操作日志」标签页需要 `account:audit` 权限，可按账号、模块、操作、结果、对象、页面路径、摘要和时间查询。日志记录对象名称与 ID、版本、页面路径及简短操作摘要，区分规则详情页、各设计页和调试页，以及新增、修改、删除、发布、调试、编译、审批等操作。路径只保留对象、版本、修订和页面焦点等定位参数；发布审批申请与实际发布在摘要中分别说明。仍不采集请求正文、响应内容、完整资源快照或变更前后对比。缓存页面及页签访问由前端呈报，对象身份由路径中的 ID 关联，未提交的输入不记为已修改。日志从功能启用后开始积累，不补造历史操作；没有可确认版本的操作显示「—」。

同一账户连续且日志元信息完全一致的操作合并为一条：进入时间保留首次开始，离开时间更新为最后一次完成；账户自己的不同操作会打断合并，其他账户的操作不会打断。时间筛选按进入时间计算。离开时间表示操作完成时间，不代表浏览器关闭或页面停留时长。已有历史记录不批量合并，缺失的离开时间显示「—」。服务启动时自动补齐操作锁表、离开时间和按账户查询的索引。

![审批管理](docs/project-usage/project-usage-21-approval.png)

![账户与角色管理](docs/project-usage/project-usage-23-account.png)

![离线配置迁移](docs/project-usage/project-usage-22-transfer.png)

### 台账事件与类型

台账的“事件与类型”Tab 集中维护事件和事件类型，支持新增、编辑、删除。事件和类型均须填写编码与名称，编码在各自类别中唯一；引用使用稳定 ID，修改编码或名称不会断开文章关联。已被事件、草稿或历史文章引用的内容不能直接删除。

新增事件时配置该事件自己的状态枚举，再选择当前状态；状态值必须唯一，显示名称可选。类型维护需要全局台账管理权限，事件仍按项目及作者权限控制。升级会补齐缺失的历史编码并保留旧状态含义。发布、测试、日志排障和血缘查询的本轮改进及验证结果见[实施记录](docs/research/2026-11-05-workflow-implementation.md)。

## 九类规则配置与测试追踪

规则设计的一般流程为：**配置输入输出 → 编辑条件与动作 → 保存草稿 → 编译检查 → 按需测试 → 审核发布**。“保存”只写入草稿；“编译”生成脚本并运行发布前检查；保存、编译、测试都不会自动发布线上规则。

规则、模型、分流实验及其他资源都可以不做业务测试，直接提交符合配置要求的草稿。固定用例的未测、失败或过期状态如实展示，不阻止送审和发布。分流实验可以直接在新建或编辑页离线试算当前配置，生产测试仍需单独审批。

规则测试页面可加载输入字段、手动填写样例、收藏固定用例并批量执行。在“表达式追踪树”页签中，系统按规则类型展示命中行、分支路径、矩阵单元格、评分明细或脚本表达式。可以按状态与关键字筛选，同时查看原始 JSON 追踪。

下面每一类都按“作用说明 → 设计页面 → 表达式追踪树”展示；规则详情页负责输入/输出字段、版本、开放接口、生命周期和 API 测试用例，设计器负责模型配置，追踪树负责核对实际执行证据。

![授信准入策略的已发布修订与审计记录](docs/project-usage/project-usage-08-rule-detail.png)

以下示例以人脸核验为业务背景，`livenessScore` 表示活体检测分，`faceSimilarity` 表示人脸相似度，`verified` 与 `riskLevel` 表示决策输出。每类规则均提供对应配置及测试截图。

### 1. 决策表

按行配置条件组合与动作，并选择首次命中、全部命中或唯一命中策略。示例在活体分 ≥ 0.95 且相似度 ≥ 0.90 时输出通过与低风险；输入 `0.98 / 0.936` 后，该行命中。

![决策表：条件与动作配置](docs/project-usage/project-usage-designer-table.png)

<details open>
<summary>测试追踪：命中行、条件与输出</summary>

![决策表测试追踪](docs/project-usage/project-usage-rule-table-trace.png)

</details>

### 2. 决策树

通过开始、判断、动作和结束节点组织分支，适合层次清晰的准入判断。树分支不允许汇合。示例沿活体与相似度达标的路径执行“核验通过”，其余路径转人工复核。

![决策树：分支与动作配置](docs/project-usage/project-usage-designer-tree.png)

<details>
<summary>测试追踪：命中路径与跳过分支</summary>

![决策树测试追踪](docs/project-usage/project-usage-rule-tree-trace.png)

</details>

### 3. 决策流

通过图形节点编排条件、动作和公共后续流程，支持无环分支汇合。示例的“通过”和“复核”动作完成后进入公共结束节点，便于将不同分支接入统一后续处理。

决策流和决策树都可用 **选区** 框选节点，或按住 **Shift、Ctrl 或 ⌘** 逐个点选。在 **对齐与分布** 中可将两个以上节点沿同一边缘或中心线排齐，也可让三个以上节点之间的水平或垂直间距相等。保存草稿后可保留调整后的布局。

![决策流：分支汇合配置](docs/project-usage/project-usage-designer-flow.png)

<details>
<summary>测试追踪：执行路径与动作结果</summary>

![决策流测试追踪](docs/project-usage/project-usage-rule-flow-trace.png)

</details>

### 4. 规则集

配置独立规则的名称、优先级、条件及动作。先按优先级降序、再按页面顺序执行；串行模式首次命中后停止，并行模式收集全部命中项。示例先判断相似度不足，再判断活体达标，返回命中的 `FACE_LIVENESS_PASS`。

![规则集：优先级与规则条件配置](docs/project-usage/project-usage-designer-ruleset.png)

<details>
<summary>测试追踪：逐条判断与命中规则</summary>

![规则集测试追踪](docs/project-usage/project-usage-rule-ruleset-trace.png)

</details>

### 5. 交叉表

配置行变量、列变量及交叉单元格的结果，适合有限枚举组合。简单交叉表按行列值匹配；示例用活体分 `0.95` 与风险等级 `LOW` 定位返回 `true` 的单元格。

![交叉表：行列与结果配置](docs/project-usage/project-usage-designer-cross.png)

<details>
<summary>测试追踪：行列匹配与单元格结果</summary>

![交叉表测试追踪](docs/project-usage/project-usage-rule-cross-trace.png)

</details>

### 6. 评分卡

设置初始分、评分项条件、分数和权重，将命中项的加权分累加到总分。示例初始分为 0，活体分达标增加 60 分，权重为 1，输出 `totalScore = 60`。

![评分卡：评分项与权重配置](docs/project-usage/project-usage-designer-score.png)

<details>
<summary>测试追踪：命中评分项与总分</summary>

![评分卡测试追踪](docs/project-usage/project-usage-rule-score-trace.png)

</details>

### 7. 复杂交叉表

行列可由多个维度及分段组合构成，适合区间与枚举共同参与的决策矩阵。示例按活体分“达标/待复核”和风险等级“低风险/需复核”划分组合；`0.98 / LOW` 命中通过单元格。

![复杂交叉表：维度分段与矩阵配置](docs/project-usage/project-usage-designer-cross-adv.png)

<details>
<summary>测试追踪：维度判断与矩阵命中</summary>

![复杂交叉表测试追踪](docs/project-usage/project-usage-rule-cross-adv-trace.png)

</details>

### 8. 复杂评分卡

按维度组配置评分维度、条件、分数和权重，并映射等级区间。每个维度只采用第一条命中规则，维度间累加。每档可使用“加条件”和“加条件组”嵌套且、或逻辑，旧版平铺条件按原有的且关系加载。空根组表示无条件命中，空子组或不完整的条件无法编译。可为每个维度单独选择数值型子分字段，返回该维度命中的原始分，不乘组权重或维度权重。未命中或未添加规则的维度返回 0，未选择字段的维度不输出子分。子分字段不能与总分、已启用的等级字段、输入或其他子分冲突。示例活体分达标获得 100 分，落入 `[90, 101)`，输出等级 `LOW`。

![复杂评分卡：维度评分与等级区间配置](docs/project-usage/project-usage-designer-score-adv.png)

<details>
<summary>测试追踪：维度得分、总分与等级</summary>

![复杂评分卡测试追踪](docs/project-usage/project-usage-rule-score-adv-trace.png)

</details>

评分卡和复杂评分卡共用等级配置。选择等级赋值字段后，按从上到下的顺序取首个命中等级，未命中返回“未知”。旧区间默认左闭右开 `[min, max)`。点击分数两侧的比较符可独立切换是否包含端点。相邻固定区间不能同时包含同一分数，双闭区间可以只包含一个分数。

在同一次编辑中切回判断方式或边界类型时会恢复上次输入和开闭状态，保存和编译只使用当前配置。“写入路径”可输入完整路径，也可以展开数据对象选取子字段，匹配后按资源类型与 ID 绑定。

上下界可直接填写负数、小数，或切换到“内容”选择数值字段、常量及数值表达式。下界可选负无穷，上界可选正无穷。动态端点为空时该档不命中。可在前面增加“为空”或“不为空”判断，默认检查总分，也可另选需要判断的数值内容。表达式追踪按本次实际执行展示命中、未命中和跳过，批量执行追踪按等级汇总。

### 9. QL 脚本

直接编写 QLExpress 脚本，适合需要灵活表达的逻辑；可从变量选择器插入字段并保留引用关系。示例执行活体与相似度判断，显式返回 `verified` 和 `riskLevel`。

![QL 脚本配置](docs/project-usage/project-usage-designer-script.png)

<details>
<summary>测试追踪：表达式求值与分支结果</summary>

![QL 脚本测试追踪](docs/project-usage/project-usage-rule-script-trace.png)

</details>

## 主题与工作台

点击右上角**账户菜单 → 主题设置**，即时预览界面外观。支持白天/夜间模式、8 个纯色与 4 个渐变预设、自定义纯色、两色/三色渐变、线性/径向渐变、深浅导航、流式/定宽内容区和色弱模式。

在**列表表格 → 滚动方式**中，默认使用“表格内滚动”，也可选择“随内容增高”。表格内滚动让管理列表填满主内容区剩余高度，表头和底部分页保持可见，50 行等大分页可在表格内部上下滚动。设置支持即时预览、取消还原和账户保存；窗口过小时仍可滚动访问筛选项与分页。

![主题设置：白天模式与预设](docs/project-usage/project-usage-19-theme-presets.png)

<details>
<summary>查看夜间模式、自定义渐变与顶部导航</summary>

![主题设置：夜间模式](docs/project-usage/project-usage-19-theme-dark.png)

![主题设置：自定义三色径向渐变](docs/project-usage/project-usage-19-theme-custom.png)

![主题设置：顶部平铺导航](docs/project-usage/project-usage-19-theme-top.png)

</details>

菜单可放在左侧或顶部，一级入口始终平铺；顶部空间不足时横向滚动访问。多页签工作台支持在业务页面间切换。

点击“保存设置”持久化；点击“取消”、关闭按钮或按 Esc 恢复打开前的设置。“恢复默认”先预览，再保存。启用登录时设置按账户保存，可跨设备恢复；未启用登录时保存在当前浏览器。设计器未保存内容支持同一浏览器会话内恢复，恢复后仍需保存并编译。

## 部署与系统接入

在「项目管理 → 全局项目鉴权」统一配置合作方的 Basic、API Key 或 HMAC 凭据。凭据可执行全局规则和实验，也可明确授权指定或全部项目；全部项目引擎客户端使用独立的 Ed25519 密钥。[全局项目鉴权与授权范围](docs/institution-auth.md)

**首次部署**打开[离线部署清单](docs/deployment-selector.html)或本次发布件中的 `DEPLOY.html`。默认项目名为 `tianshu`，按需选择本机服务并下载统一的 `docker/compose.yaml` 及所选服务的环境文件。保留原 docker 目录和挂载位置。外部 MySQL、Redis、SFTP 只配置连接，默认只列出 server 和 web。已有环境按原拓扑执行 `bash install-release.sh 本次发布包.zip`，不会自动合并项目。

新目录可运行 `bash install-release.sh 本次发布包.zip --quickstart`，自动启动本机 MySQL、Redis、SFTP、两个 server 副本与 web，在 `reports/` 查看 HTML 和 JSON 验收报告。[首次安装与版本更新](docs/deployment-quickstart.md) · [多主机部署、并发验收与滚动更新](docs/deployment-cluster.md)

在 Kibana Discover 用订单号查询同一笔授信的执行与调用记录，见 [CREDIT_ADMISSION 订单历史示例](docs/kibana-order-history.md)。

### 在数据库客户端查看 ER 图

外接 MySQL 需要 8.0.17 或更高版本，Compose 默认使用 8.4.6。血缘引用使用 InnoDB 多值索引；旧库在服务启动时补列建索引，后台逐批回填，期间仍可查询已授权的规则关系。[升级与回填说明](docs/audits/2026-12-04-product-fixes.md#版本与数据升级)

服务启动时按 `schema.sql` 创建或补齐物理外键。遇到同名约束冲突或 MySQL 因孤立引用拒绝补建外键时，server 记录失败对象并停止启动。

在 DBeaver 刷新业务库，打开「表」目录的 ER 图，点击「自动排列」。查看单个业务域时，可多选相关表打开关系图。例如从 `rule_project`、`rule_definition`、`rule_definition_content`、`rule_definition_input_field` 和 `rule_definition_output_field` 开始，就能看到项目、规则、设计内容及出入参的关系。布局由客户端保存。[DBeaver 图表操作说明](https://dbeaver.com/docs/dbeaver/ER-Diagrams/)

项目级资源通过数据库计算的 `project_ref_id` 指向项目。应用继续读写 `project_id`，全局资源的 `0` 或 `NULL` 在外键列中均为 `NULL`。按 `ref_type` 解析的多态引用、JSON 内的引用、跨库来源和独立留存的日志快照保留为逻辑关系。MySQL 的 InnoDB 分区表也不能参与物理外键，例如 `rule_execution_log` 和 `rule_definition_version`。[MySQL 外键约束说明](https://dev.mysql.com/doc/refman/8.4/en/create-table-foreign-keys.html)

| 组件 | 职责 | 默认端口 |
|------|------|----------|
| `rule-engine-web` | Vue 控制台，独立构建部署 | 9090（开发） |
| `rule-engine-server` | 管理、同步、执行与日志 API | 8080 |
| `rule-engine-core` / `rule-engine-model` | 规则编译执行、公共实体与 DTO | — |
| `rule-engine-client-sdk` | Java SDK，规则同步、缓存和执行 | — |
| `rule-engine-runtime` | 正式 SDK 本地执行运行时接入服务 | 7071 |
| MySQL / Redis | 持久化配置、规则变更通知 | 3306 / 6379 |

运行环境为 JDK 17、Maven 3.6+、MySQL 8、Redis 和 Node.js 20.19+。前端构建产物独立部署，业务系统通过服务端同步规则，不直连管理数据库。

业务系统可通过开放 API 或 Java SDK 接入，按项目使用访问令牌、账号密码、API Key 或 HMAC-SHA256 鉴权；需要跨项目读取全部已发布规则时，可由 server 配置 Ed25519 公钥，业务服务或 Java SDK 使用配对私钥签名访问。

管理接口、开放接口和 Server API/SDK 统一使用 `rule-engine-model` 中的公共平台响应契约（包名 `com.hengshucredit.rule.model`）：成功结果码为字符串 `000000`，固定描述为“成功”；失败码按领域、子类和原因编码，具体原因放入 `detail`，HTTP 状态按统一字典映射。接口格式和升级要求见 [平台请求与响应契约](docs/platform-api-contract.md)。

```java
RuleResult result = ruleEngineClient.execute("face_threshold_table", requestMap);
```

SDK 默认通过 Ed25519 全局鉴权同步全部已发布项目规则与函数，并订阅 Redis 变更通知；项目级模式下配置 `project-code`、项目 ID 和规则白名单，只加载授权项目。`app-name` 只标识调用应用。规则依赖 API、数据库或名单取数时，使用服务端执行配置。

SDK 本地执行日志默认通过 HTTP 上报；需要 Kafka 时显式启用，并在服务端按主题绑定项目 ID。配置、失败补报、死信处理和旧版迁移见 [Kafka 执行日志上报](docs/kafka-execution-logs.md)。

业务系统需要在引擎停机或更新期间继续收单时，可使用客户端 runtime 的持久投递入口。接单后按稳定订单号查询成功、失败或待核实结局，部署与接口见[客户端可靠投递](docs/reliable-rule-delivery.md)。

完整环境变量、Docker Compose 启动命令、ONNX CPU/CUDA 配置和 SDK 接入示例见 [部署与接入说明](https://hengshu-credit.github.io/tianshu-decision-engine/deployment.html)；生产 JAR/dist 制品位于 `docker/runtime`。

首次从源码启动时，先准备 MySQL 和 Redis，再启动独立 SFTP。从存储服务的可信日志取得 SHA256 主机指纹，在每个 server 和样例导入器的生效环境中填写可达的 SFTP 地址、服务账号、密码和指纹，然后启动 server、web 和所需的 SDK。可使用自管 SFTP，或按[独立 SFTP 部署说明](docker/README.md#启动独立-sftp)启动随包服务。纯计算规则同样需要业务节点在启动时连接默认文件仓。

服务端默认在启动时[按包内 schema 自动升级现有数据库](docs/deployment.md#数据库结构自动升级)，复核结构后再创建视图和补齐系统常量，需要内置变量和数据对象时将 `RULE_ENGINE_INITIAL_DATA_ENABLED=true` 交给 server，启动时会按编码补齐 `sql/initial-data.sql` 且不覆盖已有修改；执行 `node scripts/package-runtime.mjs` 可把后端 JAR 和前端 `dist/` 统一生成到 `docker/runtime`；正式部署推荐使用 `docker/docker-compose.server.yml` + `.env.server` 启动 server/web，再使用 `docker/docker-compose.client.yml` + `.env.client` 独立启动 SDK runtime，完整命令见 [`docker/README.md`](docker/README.md)。衡枢真信与模拟供应商使用专属只读账号，按需运行 `docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml --profile example-data run --rm --build example-data-import`，详见[导入与调用说明](docker/rule-engine-mysql/README.md)；`docker-compose.full.yml` 保留用于自带 MySQL/Redis/Kafka 的单机模式。Kafka 主题绑定、账号和死信策略详见 [`docs/kafka-execution-logs.md`](docs/kafka-execution-logs.md)。

衡枢真信也可接入独立的单容器供应商。容器内含合成业务 MySQL、材料 SFTP、七个同步外数接口和模拟人行征信五步流程。见[供应商部署与交件](docker/hengshu-supplier/DEPLOY.md)及[衡枢真信项目接入](docker/hengshu-supplier/integration/README.md)。

需要在 Docker 内一次生成后端、前端和可上传部署 ZIP 时执行 `node scripts/package-deployment.mjs`。公网部署使用 Nginx Proxy Manager 提供 HTTPS、证书和反向代理；Compose 不修改 Ubuntu 的防火墙和既有端口策略，MySQL、Redis、Kafka 按 `.env.server` 与现有安全组对外提供调试访问。

MySQL、Redis、Kafka 共用长期保留的一套环境。外层 `config/` 放生效配置，`docker/` 管理共享服务，外层原 env 仅作备份。应用放在 `deploy-prod/current/`，更新成功后旧版保存到 `previous/`，更早版本留在 `history/`；新包解压到 `deploy-prod/releases/`。现有旧 deploy-prod 用 `--adopt-layout` 一次性整理，以内层原 env 为准；之后只更新 JAR/前端，不覆盖固定配置或重建基础设施。库结构由 server 启动时自动复核。日常更新和首次部署都在安装目录运行 `bash install-release.sh 发布包.zip`，脚本自动识别安装状态，兼容 `docker compose` / `docker-compose`，完整流程见 [应用更新说明](docs/server-upload.md)。

当前发布脚本仍采用停止应用后重启的方式，不承诺不停机。16 GB / 4 核或更高环境的目标架构见 [蓝绿部署设计](docs/blue-green-deployment-design.md)：常驻网关、不可变版本、兼容迁移和受控切流。该文档为待实现方案，不能将现有部署命令当作蓝绿发布。

外部公司或业务系统直接调用 Server API：`POST /api/rule/sync/execute/{ruleCode}`；启用并发布开放接口后可调用 `POST /api/rule/openapi/{ruleCode}`。接口文档从项目「API」按钮下载，不需要部署转发服务或连接 Redis。

“业务端 → Java 服务 → 决策引擎”的完整配置、全局/项目规则访问、多项目客户端及日志追踪开关见 [Java 业务服务接入指南](https://hengshu-credit.github.io/tianshu-decision-engine/java-service-integration.html)。项目导出的 API 文档内也提供 Java 服务接入示例。

导出 API 文档右侧的在线调用台采用浏览器直连，跨域环境需要在服务端通过 `CORS_ALLOWED_ORIGIN_PATTERNS` 配置文档来源；从 `file://` 打开的离线文档若被浏览器拦截，可直接复制调用台生成的 cURL，在能访问目标服务的网络环境执行。


## 许可证与相关项目

项目许可证见 [LICENSE](LICENSE)，第三方组件与交付要求见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)。包含 JPMML 的制品或网络服务按 AGPL-3.0 要求提供对应源代码、许可证和重建材料。

相关项目：[QLExpress](https://github.com/alibaba/QLExpress) · [qlexpress-rule](https://github.com/xiachongbu/qlexpress-rule)
