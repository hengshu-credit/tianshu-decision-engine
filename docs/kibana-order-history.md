# 用授信准入策略查看一笔订单的完整记录

天枢控制台打开 **执行日志 → 运行状态 → 打开 Kibana Discover**。也可以直接访问本站的 `/es/`。使用获授权的个人读者账号登录后，页面会打开 **订单历史**，按时间升序显示执行和调用记录。新月份自动加入同一个数据视图。首次启用时，server 会在后台为已有记录补齐可确认的订单关联；部署状态和授权步骤见[日志检索部署指南](../docker/rule-engine-elasticsearch/README.md#kibana-discover)。

![天枢执行日志运行状态中的 Kibana Discover 入口](project-usage/project-usage-credit-runtime.png)

## 找到授信订单

下面这笔记录来自 **衡枢真信（HENGSHUCREDIT）→ 授信准入策略（CREDIT_ADMISSION）** 的本地演示历史。输入参数 `request_id` 是业务申请号。在 Discover 顶部查询框输入下列 KQL，点击 **更新**。可以将引号内的值换成自己的订单号。

```text
order_no: "21fddad4-401b-4aab-8c89-bf5dd000cd1d"
```

在这笔演示订单中，查询返回 **56 条**。其中 1 条是授信主策略执行，47 条是这次执行关联到的模块调用记录，另外 8 条是配套模拟供应商项目用同一申请号执行的规则。供应商包含法院、黑名单、逾期、多头、收入、欺诈、信用和征信模拟规则。可以点击字段值添加筛选，也可以展开一行，在详情中查看该记录留存的字段。

![Discover 按业务申请号展示授信和配套供应商记录](project-usage/project-usage-credit-kibana-order.png)

## 只看这一次授信执行

同一个业务号可以涉及不同项目或多次执行。从目标 `CREDIT_ADMISSION` 执行行复制 `trace_id`，用它筛选 `root_trace_id`。本例查询得到 **48 条**，可以按时间查看模块调用以及最后落库的授信执行结果。

```text
order_no: "21fddad4-401b-4aab-8c89-bf5dd000cd1d" and root_trace_id: "DFP000220261128162431738338LAGJK0U0D"
```

![Discover 按根执行追踪号展示同次授信的记录](project-usage/project-usage-credit-kibana-execution.png)

| 本次执行记录 | 数量 | 核对内容 |
| --- | ---: | --- |
| 外数调用 | 40 | 对照目标接口、动作和调用标识，区分逻辑调用、尝试及步骤记录 |
| 数据库调用 | 4 | 展开查看已留存的查询调用信息 |
| 名单、模型、SFTP 调用 | 各 1 | 分别核对名单匹配、模型执行及文件传输记录 |
| 授信策略执行 | 1 | 核对策略编码、成功状态、总耗时、决策输入和最终结果 |

## 回到天枢核对结果与规则路径

在天枢 **执行日志** 按上述完整追踪号查询，打开 **详情**。先在 **输入参数** 中核对 `request_id`，确认正在查看同一笔授信。下图保留演示申请号，并遮盖其余输入值。

![在授信执行详情的输入参数中核对业务申请号](project-usage/project-usage-credit-order-input.png)

这次策略执行耗时 **8,628 毫秒**。在 **输出结果** 中核对业务结果 `result="0"`、额度 `credit_limit=20000`、期数 `credit_period=12` 和定价结果 `priced_rate=16`。

![授信准入策略的决策结果](project-usage/project-usage-credit-order-output.png)

要解释这个结果，打开详情的 **表达式追踪树**，沿本次留存的执行路径查看决策流和子规则节点。需要了解某个节点在完整策略中的位置时，再从 **规则管理** 打开 `CREDIT_ADMISSION` 的决策流设计器。图中七项准入检查沿主线从上往下执行，每项的拒绝出口位于右侧。所有检查通过后，沿底部折返的节点依次查看额度、期数和利率定价。

![在表达式追踪树查看该次授信实际执行的节点](project-usage/project-usage-credit-order-trace.png)

下图是这版策略的完整布局。沿左侧从上向下查看七项准入检查，每行右侧是对应的拒绝出口。通过全部检查后，沿底部的额度、期数和定价节点继续执行。七个拒绝出口和通过结果各自接入左侧的公共竖线，再从主干中部经约半个节点宽的水平箭线进入“授信结论分层”。每个拒绝标签位于对应分支线段的中点。

![在授信准入策略设计器中对照完整决策流](project-usage/project-usage-credit-strategy-flow.png)

打开详情的 **调用与费用**，按执行流水核对调用记录。Discover 中的 40 条外数记录覆盖不同层级的审计明细。统计供应商请求次数时，按逻辑调用和尝试分别核对。

![从同一执行的调用与费用页查看关联明细](project-usage/project-usage-credit-order-calls.png)

## 查询其他历史记录

- **有申请号**时使用 `order_no` 精确匹配。配套服务主动沿用同一业务号时，其独立规则执行也能出现在结果中。多个项目复用业务号时，再筛选具体项目或根执行。
- **只有追踪号**时，可按 `root_trace_id` 找到根执行及其有依据关联的调用，按 `trace_id` 定位单条执行，或按 `experiment_trace_id` 查询已记录的实验分组链路。对缺少根标识的旧执行行，可以同时匹配 `trace_id` 和 `root_trace_id`（用 OR 连接）。
- **查看时间范围**。预设订单视图覆盖历史数据。若手动缩小过时间范围，需将目标订单所在日期包含在内。这里的两张 Discover 截图以 UTC 显示索引时间；个人浏览器的显示时区可能不同，订单和追踪标识相同。
- **历史补齐进度**。在运行指标 `logSearch` 中核对 `kibanaStatus=READY`、`schemaReady=true`，并等待 `orderProjectionPending` 和执行、调用的待投递数归零。只有已留存的审计事实可以关联。早期独立事件若未留存订单号，也没有可核实的根追踪关系，可按原有字段单独检索。

[首次导入衡枢真信](deployment.html#credit-demo)后，历史记录为空。按[授信调用示例](java-service-integration.html#example)发起申请，按本次 `request_id` 和 `traceId` 查询。新库的记录数会随实际执行路径和日志配置变化。

## 复现文档截图

两张 Discover 截图来自保留上述历史订单的隔离演示库。设置 `KIBANA_DOCS_URL` 为可访问的 Kibana 基址，并通过环境注入个人只读账号 `KIBANA_DOCS_USERNAME` 和 `KIBANA_DOCS_PASSWORD`。在 `rule-engine-web` 运行以下命令，测试会从登录页进入预设会话，核对两次查询的行数，然后更新截图与采集清单。

```bash
npx playwright test tests/e2e/docs-kibana-order.spec.js
```
