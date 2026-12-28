# Java 业务服务接入决策引擎

先在[隔离环境导入衡枢真信](deployment.html#credit-demo)，再选一种接口发送合成申请。只想试通 HTTP 时可直接跳到[授信请求示例](java-service-integration.html#example)。

## 1. 确定规则范围与执行位置

在“项目管理”找到衡枢真信（`HENGSHUCREDIT`），从“API”下载字段和鉴权说明。在该行“鉴权”中找到 `CREDIT_HTTP`，由有权查看完整值的人员将 API Key 注入业务服务。确认 `CREDIT_ADMISSION` 已发布。示例使用服务根地址 `RULE_SERVER_URL`（不带 `/api` 和末尾斜杠）和本次安装的 `CREDIT_API_KEY`。

| 接入方式 | 适用场景 | 请求与结果 |
| --- | --- | --- |
| 项目 OpenAPI | 对接已发布的请求和响应映射 | 按契约直接提交 JSON，读取 `data.result` 等业务字段 |
| 标准 Server API | 调用已发布的规则，保留标准执行结构 | 将业务字段放在 `params`，读取 `data.result` 对象中的业务字段 |
| Java SDK 服务端执行 | 在 Java 服务中封装标准调用 | 传入 Map 或 DTO，读取 `RuleResult.getResult()` |
| Java SDK 本地执行 | 入参和本地函数足够的纯计算规则 | 本地缓存脚本，使用 Redis 订阅变更 |

**授信样例选择服务端执行。** 法院接口、只读查询、名单、SFTP 取件和主 A 卡都由引擎处理。直接调用 HTTP 和 SDK 服务端模式均无须部署独立 runtime，业务应用也无须连接引擎 MySQL 或订阅 Redis。

项目凭据使用本项目授权。合作机构在“项目管理 → 全局项目鉴权”按凭据选择仅全局、全局及指定项目或全局及全部项目。跨项目同步规则和函数另用受信任客户端的 Ed25519 身份。详见[机构授权范围](institution-auth.md)。

## 2. 引入 SDK

在 JDK 17、Spring Boot 3 的 Web 服务中增加依赖：

```xml
<dependency>
    <groupId>com.hengshucredit.rule</groupId>
    <artifactId>rule-engine-client-sdk</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
</dependency>
```

SDK 尚未发布公共 Maven 仓库。先在引擎源码根目录执行 `mvn clean install -DskipTests` 安装本地依赖，或由团队提供内部 Maven 仓库。Web 依赖版本由业务项目的 Spring Boot parent / BOM 管理。

## 3. 配置 Java 服务

将以下内容放入业务服务的 `application.yml`。`CREDIT_PROJECT_ID` 取自本次安装的项目详情，不能沿用其他环境的 ID。

```yaml
rule-engine:
  client:
    server-url: ${RULE_SERVER_URL}
    app-name: credit-service
    project-id: ${CREDIT_PROJECT_ID}
    project-code: HENGSHUCREDIT
    auth-type: API_KEY
    api-key: ${CREDIT_API_KEY}
    api-key-placement: HEADER
    api-key-parameter-name: X-Rule-Api-Key
    server-side-execution: true
    http-timeout-ms: 30000
    trace-enabled: false
    log-report-enabled: false
```

SDK 默认先用项目 API Key 换取短期令牌。`app-name` 只标识业务应用。SDK 默认超时为 3000 毫秒，样例改为 30000 毫秒，现场需结合供应商响应、轮询和网关超时调整。其他凭据类型和签名见[部署与接入](deployment.html#sdk)。

### 本地纯计算才需要的配置

仅对可独立执行的规则切换到 `server-side-execution: false`（SDK 默认值），并在同一配置文件顶层增加以下连接。Redis 实例、密码和 database 与 server 一致。

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST}
      port: ${REDIS_PORT:6379}
      password: ${REDIS_PASSWORD}
      database: ${REDIS_DATABASE:0}
```

本地模式启动时同步规则及函数。项目客户端按真实 `project-code` 订阅项目频道和全局广播，`project-id` 用于函数同步。切换至服务端模式后不下载规则、不订阅推送。分流实验与跨请求执行状态只在服务端模式可用。

新版服务端随可本地执行的规则下发入参类型和生效的字段校验项。SDK 按声明转换再校验，失败时返回入参校验错误，脚本不会执行。例如整数入参 `age` 传入字符串“20”，计算 `age + 1` 得到 21。校验项调整后可调用 `client.refreshRule(ruleCode)` 立即刷新，或等待下次全量同步。旧服务端未下发契约时沿用旧行为，需同步升级服务端和 SDK。

### 全局规则访问（Ed25519）

仅在需要全量同步时使用。通过受控的密钥管理流程生成密钥对，把公钥放入服务端配置，私钥仅注入客户端。JDK 17 中可以调用仓库提供的工具生成密钥对。

```java
var pair = com.hengshucredit.rule.model.security.GlobalAccessSignature.generateKeyPair();
// 将 pair.privateKey() 交给客户端密钥存储，避免输出到日志。
var publicKey = pair.publicKey();
```

服务端配置公钥及其标识。

```dotenv
RULE_GLOBAL_ACCESS_ENABLED=true
RULE_GLOBAL_ACCESS_KEY_ID=default
RULE_GLOBAL_ACCESS_PUBLIC_KEY=<publicKey>
```

本地同步客户端示例，应用负责启动和关闭客户端。

```java
RuleEngineClient client = RuleEngineClient.builder()
        .serverUrl(serverUrl)
        .globalKeyAuth("default", privateKey)
        .connectionFactory(redis)
        .build();
client.start();
```

本地全量同步时省略 `project-code`，SDK 的 `/sync/all` 和 `/sync/functions/all` 会同步全部已发布规则与启用函数，并订阅所有规则推送。全量同步不会让本地客户端执行外数或 SFTP 取件，含这些依赖的规则仍需使用服务端执行模式。签名包含 HTTP 方法、原始路径、原始查询串、请求体摘要、时间戳和随机 nonce，服务端会校验时间窗并拒绝 nonce 重放。

独立运行时在全局模式下首次完整同步规则和函数后才报告就绪。有效的空目录也算同步成功。短暂断网时保留已装载的快照。Java 接入可用 `client.getLastSuccessfulSyncMs()` 检查最后成功时间，零表示尚未完成。只读同步使用独立连接池，空闲 5 秒后回收连接，避免下轮心跳复用已断开的连接。同步 GET 在收到响应头前断连时会重新认证并重试一次。执行、恢复与订单提交的 POST 不会因此重放。

客户端在全量刷新时先准备函数目录和规则快照，两者均成功后才一起启用。任一请求或预解析失败，仍使用上一组成功结果。刷新期间收到函数增删推送时，本轮全量结果会被丢弃，等待下一轮校准。旧协议下每个已选定的脚本会使用选择时的远端函数目录，同一请求内按 ID 重复调用的子规则也会复用首次选择。带冻结函数的制品继续使用自身绑定。

这项保证适用于客户端全量结果的切换。服务端仍通过两个独立接口提供规则和函数，单条回源、手动刷新单条规则及 Redis 的规则和函数推送各自生效。需要精确复现发布时依赖的业务，应使用带冻结函数的制品。

## 4. 暴露业务接口并处理结果

在 Spring 扫描路径下放置以下类，业务入口固定调用授信准入策略。用第 6 节的合成 JSON 调用 `POST /api/decision`，将 `request_id` 另设为 `SDK-PASS-001`，`device_id` 设为 `sdk-device-1`，避免与另一入口的订单冲突。SDK 参数直接传业务字段。

```java
import com.hengshucredit.rule.client.RuleEngineClient;
import com.hengshucredit.rule.model.dto.RuleResult;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/decision")
public class DecisionController {
    private final RuleEngineClient client;

    public DecisionController(RuleEngineClient client) {
        this.client = client;
    }

    @PostMapping
    public ResponseEntity<?> decide(@RequestBody Map<String, Object> params) {
        RuleResult execution = client.execute("CREDIT_ADMISSION", params);
        if (!execution.isSuccess() || !(execution.getResult() instanceof Map<?, ?> output)
                || !("0".equals(output.get("result")) || "1".equals(output.get("result")))) {
            return ResponseEntity.status(502).build();
        }
        return ResponseEntity.ok(new Decision(output.get("result"), output.get("credit_limit"),
                output.get("credit_period"), output.get("priced_rate"), execution.getTraceId()));
    }

    public record Decision(Object result, Object creditLimit, Object creditPeriod,
                           Object pricedRate, String traceId) {}
}
```

`isSuccess()` 表示执行成功。业务结论在 `getResult()` 返回的字段中。正常授信样例还会返回 `main_a_score=594.02` 和 `multi_score=550`，上述业务接口只选取结论、额度、期数、定价和追踪号。

示例演示字段提取。上线前为业务接口增加调用鉴权、输入校验与统一异常处理。捕获 SDK 抛出的 `RuleHttpException` 等异常，区分等待、冲突、限流与失败，保存追踪号，状态未知时不得默认放行。避免将原始执行对象、个人输入和追踪明细直接返回前端。

### 外数原始报文关联

规则中的 API 外数变量结果会带有统一的 `externalCall` 信息：`externalCall.callId` 是一次逻辑调用的稳定关联键，`externalCall.request.rawBody`、`externalCall.rawResponseBody` 是供应商请求体和原始响应体，`rawRequestAvailable` / `rawResponseAvailable` 标明对应报文是否实际存在。`externalCall.traceSteps` 还按顺序记录规则入参、API 请求拼装、脱敏鉴权、外部请求、响应处理、字段映射和 API 变量实际赋值。顶层也提供同名 `callId`、`rawRequestBody`、`rawResponseBody`，只在授权范围内查看报文，业务日志优先记录关联键。

需要在规则执行结束后补查报文时，使用同一项目令牌调用：

```text
GET /api/rule/runtime/external-calls/{callId}
```

该接口只返回调用所属项目的报文；缓存命中没有真实的供应商请求，`rawRequestAvailable=false` 属于正常情况，响应仍可通过 `callId` 关联。

控制台可分别设置请求与响应的报文保存方式。仅原始报文、仅分析副本及双份留存的配置和 Base64 解码示例见[外数 API 报文留存](api-execution-unification.md#大报文保存方式)。实时请求、业务映射及规则执行均沿用既有契约。

## 5. 日志追踪开关

| 配置 | 默认值 | 作用 |
| --- | --- | --- |
| `trace-enabled` | `true` | 控制本地及服务端执行的表达式追踪；关闭后不返回表达式 `traces`，仍保留 `traceId` |
| `log-report-enabled` | `true` | 控制 SDK **本地执行**日志上报；关闭后 HTTP、Kafka、自定义 reporter 均不接收日志 |

两个开关独立：关闭追踪但保留上报时，可保留基础执行日志；开启追踪但关闭上报时，可在 Java 服务读取追踪而不从 SDK 上报。服务端执行不重复从客户端上报日志。服务端基础执行日志、鉴权审计、外数日志及计费不受 `log-report-enabled` 控制；两个开关都关闭不等于平台不留任何日志。

本地上报默认使用有界 HTTP 异步队列。启用上报且有自定义 `ExecutionLogReporter` 时使用自定义实现；使用内置 Kafka 通道必须显式配置 `log-report-transport: KAFKA`，不会因宿主存在 `KafkaTemplate` 自动切换。Kafka 配置、项目隔离、失败补报与旧版迁移见 [Kafka 执行日志上报](kafka-execution-logs.md)。日志上报失败不应改变决策结果。程序化 Builder 支持 `.traceEnabled(false).logReportEnabled(false)`；即使显式传入 reporter，关闭上报仍然生效。

服务端按鉴权项目或 Kafka 主题绑定的项目登记本地执行日志，并按核验过的规则定义填写根规则 ID。全局身份调用时使用规则归属项目。可按项目和规则筛选新上报的记录，旧记录中缺失的 ID 不会根据编码回填。

## 6. 直接调用 Server API

### 衡枢真信开放接口

以下 Bash 示例仅用于导入样例的隔离环境。将 `RULE_SERVER_URL` 设置为可达的服务根地址，例如本机 `http://127.0.0.1:8080`。用本次部署的 `CREDIT_HTTP` 密钥设置 `CREDIT_API_KEY`。下列字段均为合成数据。

```bash
curl -i -X POST "${RULE_SERVER_URL}/api/rule/openapi/CREDIT_ADMISSION" \
  -H 'Content-Type: application/json' \
  -H 'X-Auth-Code: CREDIT_HTTP' \
  -H "X-Rule-Api-Key: ${CREDIT_API_KEY}" \
  --data-binary @- <<'JSON'
{
  "request_id": "DEMO-PASS",
  "name": "合成申请人",
  "idcard_no": "110105199002030718",
  "mobile_no": "13862097542",
  "idcard_expiry_date": "长期",
  "contact": {
    "mobile_no": "13928046173"
  },
  "device_id": "sample-device-1",
  "gps_latitude": 28.489,
  "gps_longitude": 101.351
}
JSON
```

只改变上面 JSON 的 `request_id` 即可对照两条路径。两笔都可以返回 HTTP 200 和 `success=true`。记录各自的 `traceId`，先判断执行状态，再读取业务结果。

| 申请号 | data.result | credit_limit | credit_period | priced_rate |
| --- | --- | --- | --- | --- |
| `DEMO-PASS` | `"0"` 通过 | 20000 | 12 | 16 |
| `DEMO-COURT-REJECT` | `"1"` 法院拒绝 | 0 | 0 | 0 |

执行结果与已发布的业务响应映射有关。默认平台成功码为字符串 `"000000"`，系统配置可映射对外结果码。进入[执行日志](index.html#executions)，按本次根流水查“调用与费用”，对比 `HS_API_COURT` 与后续主 A 卡、征信取件记录。启用 Kibana 后可按[订单历史示例](kibana-order-history.html)查询。

### 标准执行、状态查询与重试

- **标准执行**使用 `POST /api/rule/sync/execute/CREDIT_ADMISSION`，与 SDK 服务端模式一致。请求体形如 `{"clientAppName":"credit-service","traceEnabled":false,"params":{}}`。将上面的完整业务对象填入 `params`，使用新的申请号和设备号。凭据按项目配置传入，样例使用 `X-Rule-Api-Key`。此时业务结论在 `data.result.result`。
- **分流实验**使用 `POST /api/rule/runtime/experiment/execute/{experimentCode}` 或 `executeExperiment`。需先部署并启用目标实验。基础授信样例不含 `CREDIT_LIMIT_30_70`。
- **查单与恢复**使用原授权调用 `GET /api/rule/runtime/executions/{traceId}` 或 `getExecutionStatus`。仅对可恢复的等待状态使用 `POST /api/rule/runtime/executions/{traceId}/resume` 或 `resumeExecution`，传回原业务入参。
- **异步接单**使用 `POST /api/rule/sync/orders/{ruleCode}` 并传 `Idempotency-Key`。需要本地持久回执时见[可靠投递](reliable-rule-delivery.md)。已受理或查询成功都需继续检查订单状态。

HTTP 401/403 时核对凭据和范围，404 时检查项目、关联与发布状态，409 时检查幂等键。相同订单重试须保持调用身份、入口和原请求一致。跨接口演示请换新的申请号。超时后先按已有追踪号查单，避免重复取数和计费。

## 7. 一个 Java 服务连接多个项目

不要修改共享客户端的项目或凭据来处理不同请求。为每个项目声明独立的 Spring Bean，通过 `@Qualifier` 在业务服务中选择；凭据从服务端配置读取，不接受业务请求直接传入。下面的方法可按不同 Bean 名重复声明：

```java
@Bean(name = "creditRuleClient", initMethod = "start", destroyMethod = "close")
RuleEngineClient creditRuleClient(Environment env) {
    return RuleEngineClient.builder()
            .serverUrl(env.getRequiredProperty("RULE_SERVER_URL"))
            .appName("credit-service")
            .projectId(Long.parseLong(env.getRequiredProperty("CREDIT_PROJECT_ID")))
            .projectCode(env.getRequiredProperty("CREDIT_PROJECT_CODE"))
            .apiKeyAuth("X-Rule-Api-Key", env.getRequiredProperty("CREDIT_API_KEY"), "HEADER")
            .serverSideExecution(true)
            .httpTimeoutMs(30000)
            .traceEnabled(false)
            .logReportEnabled(false)
            .build();
}
```

该方法放入 `@Configuration` 类，导入 `org.springframework.context.annotation.Bean`、`org.springframework.core.env.Environment` 和 SDK 类。手动声明客户端后自动配置不会再创建默认客户端。上例使用服务端执行。若改为本地纯计算，每个实例有独立缓存、函数和订阅，需分别注入与对应引擎匹配的 Redis 连接工厂。

