# 客户端可靠投递规则订单

业务系统为每笔订单生成稳定订单号，通过独立 runtime 或嵌入式 Java 客户端提交。拿到本地回执后，可关闭业务连接并按订单号查询。runtime 会将规则编码、请求与处理进度同步提交至本地加密订单库，再向独立部署的天枢 server 发送请求。

## 独立 runtime

在 `.env.client` 配置上游地址、上游身份、运行时接入令牌，以及下列选项。

| 配置 | 含义 |
| --- | --- |
| `SDK_RUNTIME_PROFILE=delivery` | 启用远程订单投递入口。默认的 `sdk` 使用本地纯计算执行入口。 |
| `DELIVERY_STORE_KEY` | 32 字节独立随机密钥的标准 Base64 字符串。可用 `openssl rand -base64 32` 生成，和订单卷分别备份。 |
| `DELIVERY_CALLER_SCOPE` | 运维设置的稳定调用身份标识，例如生产环境的项目和接入方 ID。相同卷只用于同一上游地址、同一业务身份，凭据轮换须维持该身份。 |
| `DELIVERY_HTTP_TIMEOUT_MS` | 每次 HTTP 调用期限，默认 5000 毫秒，上限 10000 毫秒。使用凭据交换时，它也有自己的同长度超时。 |
| `DELIVERY_MAX_AGE_SECONDS` | 从客户端落盘算起的总处理期限，默认 86400 秒，最长 7 天。 |
| `RUNTIME_ORDER_DIR` | 源码或 JAR 的持久目录。仓库的 Compose 文件将命名卷 `runtime-orders` 挂载到 `/data/orders`。 |

每个订单库由一个运行中的实例持有。容器重建沿用原 Compose 项目和原订单卷。扩容时须按业务身份或订单号分区，并让提交与查询进入同一分区。切换上游身份时请使用独立的卷。旧部署保留外层 Compose 定义时，需要为 runtime 同步本次新增的 profile、环境变量和订单卷挂载。仅替换 JAR 无法改变已有容器的挂载。

使用现有 runtime 接入令牌查询或提交，以下示例假设 `RUNTIME_URL` 和 `SDK_ACCESS_TOKEN` 已配置。

```bash
curl -i -X POST "$RUNTIME_URL/api/rule/orders/CreditDecision" \
  -H "Authorization: Bearer $SDK_ACCESS_TOKEN" \
  -H 'Idempotency-Key: loan-20261206-0001' -H 'Content-Type: application/json' \
  --data '{"params":{"applicationAmount":5000},"traceEnabled":false}'

curl -i "$RUNTIME_URL/api/rule/orders/loan-20261206-0001" \
  -H "Authorization: Bearer $SDK_ACCESS_TOKEN"
```

订单号以字母或数字开头，允许字母、数字、点、下划线、波浪线和连字符，共 1 至 128 个字符。同一订单号须使用同一规则编码与相同 JSON 内容，字段顺序可以变化。冲突返回 HTTP 409。HTTP 202 表示客户端已持久受理，业务执行进度在 `data.status`。查询 HTTP 200 表示读取到了订单状态。客户端进程和所有可用持久副本都离线时，业务方须保留原订单号与原始请求。恢复原订单卷后先按原键查询，确认从未接单或仍在同一上游授权与回执保留期内时，方可使用原键提交。连接中断、卷丢失或换卷后的本地 404 都无法确认服务端是否接过订单。

| `data.status` | 业务方处理 |
| --- | --- |
| `QUEUED` | 客户端已落盘，尚未取得上游回执。 |
| `POLLING` / `FETCHING_RESULT` | 已取得上游追踪号。客户端依次查询执行状态和结果，网络故障后仍沿用原追踪号。 |
| `SUCCEEDED` | `data.result` 是完整的规则结果，业务输出在 `data.result.result`。 |
| `FAILED` | 处理结束。查看 `data.detail`，确认原输入与拒绝原因。 |
| `REVIEW` | 自动操作已停止。使用原订单号、`traceId` 和供应商记录核对已发生的动作及费用，明确后再处理。 |

先部署支持专用 `POST /api/rule/sync/orders/{ruleCode}` 的服务端。客户端在订单的原始截止时间内按退避间隔重试，默认间隔由 1 秒增长至 60 秒，并考虑服务端给出的等待时间。上游可能已接单且回执丢失时，客户端继续使用同一地址、同一调用身份、原订单号与原请求重发。服务端从已绑定的原订单读取回执。取得追踪号后，客户端只发 GET。截止时仍缺少确定回执的订单进入 `REVIEW`。

服务端为绑定了 HTTP 订单键的执行记录设置回执保留期，并在完成时续保。配置 `RULE_ENGINE_HTTP_RECEIPT_RETENTION_SECONDS` 默认及最短均为 691200 秒（8 天），覆盖客户端最长 7 天的处理期限。恢复依赖原服务端数据库、有效调用授权和仍在保留期内的记录。更换调用身份、丢失服务端数据或超过保留期时，请先核对原订单。保留本地订单库及密钥供按单查询和对账，终态记录会持续占用本地存储。

成功回执须包含匹配的追踪号、成功标志与业务结果字段。规则可以显式返回 `null`。结果字段缺失、执行状态或平台码与成功结论矛盾、回执追踪号冲突时，客户端进入 `REVIEW`。

本地库将订单号、规则编码、追踪号和完整结果原文的 SHA-256 与结果一起落盘。查询或同键重复提交时，客户端重新校验结果。单条记录缺少校验值、结果损坏或错置时，该订单转为 `REVIEW`，按原订单号对账，其他订单仍可查询。旧订单库自动补齐校验列，旧版已完成且缺少校验值的记录也进入核实。运行中的服务无法读写整库时返回 HTTP 503。

## Java 业务系统

引入 `rule-engine-client-sdk`，并在运行时提供 `com.h2database:h2`（版本沿用本项目的 Spring Boot 依赖管理）。每个持久目录建立一个长生命周期客户端，在应用关闭时调用 `close()`。

```java
var delivery = new ReliableRuleDelivery(
        serverUrl, ClientAuthConfig.legacyToken(projectToken), "prod-project-7-app-2",
        Path.of("/var/lib/orders"), Base64.getDecoder().decode(storageKey),
        Duration.ofHours(24), 5000);

var accepted = delivery.submit("loan-20261206-0001", "CreditDecision",
        Map.of("params", Map.of("applicationAmount", 5000), "traceEnabled", false));
var receipt = delivery.get(accepted.orderKey());
```

复现包含进程强停的本地演练，可将打包好的 runtime JAR 路径传给 `python rule-engine-runtime/src/test/scripts/reliable_delivery_smoke.py`。该脚本使用临时加密库、随机测试凭据和环回 HTTP 夹具。
