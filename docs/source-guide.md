# 天枢决策引擎源码导读与二次开发

第一次接手，建议先运行一张只有一行的决策表，观察变量改名、条件命中和输出。再用控制台发布一条返回固定数字的脚本，把编辑时的画布、审批中的修订和生产使用的制品对照起来。

| 现在要做的事 | 从这里开始 |
| --- | --- |
| 在 IDE 里看一次决策如何计算 | [内存示例](#trial) |
| 从空环境跑通前后端 | [启动和浏览器验收](#start) |
| 找一个按钮对应的接口、类和数据 | [设计器调用链](#path) · [九类模型](#models) |
| 对接业务系统、排查线上结果 | [执行入口](#execute) · [定位问题](#diagnose) |
| 增加字段、运算或规则类型 | [二次开发](#extend) · [回归与交接](#checks) |

<a id="trial"></a>

## 1. 用一张决策表读懂计算过程

在仓库根目录用 JDK 17 和 Maven 运行。首次构建需要能取得 Maven 依赖，示例不需要 MySQL、Redis、SFTP 或控制台账户。

```sh
mvn -pl rule-engine-core -am test
```

打开 [DecisionTableWalkthroughTest.java](../rule-engine-core/src/test/java/com/hengshucredit/rule/core/compiler/DecisionTableWalkthroughTest.java)。可以在 IDE 直接执行这两个测试。只想运行这个类时，先完成下一节的全模块安装，再执行 `mvn -pl rule-engine-core test "-Dtest=DecisionTableWalkthroughTest"`。

| 断点 | 观察什么 | 为什么 |
| --- | --- | --- |
| [DecisionTableCompiler.doCompile](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/DecisionTableCompiler.java) | `rules[0]` 的条件是分数大于等于阈值，动作写出 `decision` | 画布的 JSON 描述配置，执行器接收编译后的脚本 |
| [OperandCompiler.compile](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/OperandCompiler.java) → [VarContext.resolveVar](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/VarContext.java) | 画布旧名为 `oldScore`，`VARIABLE:17` 解析为 `creditScore`，`CONSTANT:17` 解析为数字表达式 `600` | 资源可以改名，不同类型也可能有相同主键 |
| [QLExpressEngine.prepare / execute](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/engine/QLExpressEngine.java) | 两次执行使用同一脚本句柄，每次使用独立输入 | 可复用的是本引擎准备的脚本，请求值和结果各自独立 |
| 示例中的 `decision` 方法 | 传入 `600` 得到 `{"decision":"PASS"}`，传入 `599` 仍有 `decision` 键，值为 `null` | 未命中也是正常执行，不能按输出是否为空判断执行成败 |

第二个测试移除了 `VARIABLE:17`，保留了同名的另一个变量和同号常量。编译必须失败并指出失效引用。对新操作数做改造时，可从这组正反例开始验证。

<a id="start"></a>

## 2. 从源码启动并完成第一次发布

在独立开发库操作。服务端启动会检查并升级当前连接的库。使用 JDK 17、Maven 3.6+ 和符合 [package.json](../rule-engine-web/package.json) 要求的 Node.js，准备 MySQL 8.0.17+ 和 Redis。

1. 复制 [服务端模板](../.env.server.example) 为根目录 `.env.server`，按实际环境设置 `MYSQL_*`、`REDIS_*`、`RULE_AUTH_MASTER_KEY` 和默认文件仓 `ENGINE_SFTP_*`。在宿主机运行 Maven 时，地址应从本机可达。模板的示例值不要当作部署凭据。
2. 在根目录执行 `mvn clean install -DskipTests`。控制台独立构建，后端 JAR 不包含前端页面。
3. 启动已配置的独立 SFTP。使用随包实现时，在 `rule-engine-server/` 运行下面的命令，文件名以本次构建为准。先配置独立的服务口令和监听地址。将可信启动日志中 `SFTP host fingerprint` 后完整的 `SHA256:…` 填入 `ENGINE_SFTP_HOST_FINGERPRINT`。使用已有文件仓时向维护人员核对指纹，详见 [SFTP 部署](../docker/README.md#启动独立-sftp)。
4. 在另一个终端进入 `rule-engine-server/` 执行 `mvn spring-boot:run`。默认端口下检查 [后端就绪状态](http://127.0.0.1:8080/actuator/health/readiness)，期待 `status` 为 `UP`。
5. 在 `rule-engine-web/` 先执行 `npm ci`，再执行 `npm run dev`。访问 [控制台](http://127.0.0.1:9090/)。修改端口后核对 `VITE_PORT` 和 `VITE_DEV_PROXY`。空库在首次访问时通过页面创建管理员。

```sh
# 第 3 步，在 rule-engine-server 目录内启动随包文件服务，保持此进程运行
java -jar target/rule-engine-server-1.0.0-SNAPSHOT.jar --engine-sftp-server
```

### 不依赖外部业务数据的验收案例

使用有相应权限的测试账户。在浏览器开发者工具中按 `/api/rule/definition` 过滤请求，所有写操作都从页面发起。

| 页面操作 | 预期结果 |
| --- | --- |
| 规则列表 → 新建规则 → 全局，填入未占用的编码和名称，选择 QL脚本，点击“创建并继续配置” | 进入脚本设计器，地址中的 ID 是规则定义主键 |
| 输入 `return 42;`，点击“编译” | 看到检查通过，网络中没有创建草稿的请求 |
| 点击“保存”，再改为 `return 43;`，保存时选“覆盖当前草稿” | 两次响应的 `revision.id` 一致，第二次 `lockVersion` 增加 1 |
| 点击“测试”，用 `{}` 执行 | 输出为 `43`，`executionIdentity.sourceType` 为 `REVISION` |
| 点击“发布”，新增正式版本，填写变更说明并提交 | 取得 `approvalRequestId`，所选修订进入评审，尚未生效 |
| 通过“查看审批”进入审批单，由授权审批人核对并“通过并生效”。从规则列表重新打开设计器并测试该生产版本 | 输出仍为 `43`，来源为 `VERSION`，可核对执行修订及制品摘要 |

这个脚本只返回常量。换成业务规则前请先核对外数、数据库、SFTP、名单写入和计费策略。**控制台试算可能触发真实业务调用和写入。**

<a id="path"></a>

## 3. 沿着设计器按钮找代码

[工作台入口](../rule-engine-web/src/main.js) 装载路由和权限指令。[路由表](../rule-engine-web/src/router/index.js) 将 `designer/…/:id` 指向具体页面。公共[操作栏](../rule-engine-web/src/components/rule/RuleDesignerActionBar.vue) 发出事件，[草稿混入](../rule-engine-web/src/mixins/ruleDraftMixin.js) 协调来源、表单和请求，[规则 API](../rule-engine-web/src/api/definition.js) 统一拼接路径。[请求拦截器](../rule-engine-web/src/api/request.js) 补上 `/api` 并保留平台响应外层，页面从 `response.data` 取业务结果。

下表中的路径均相对于 `/api/rule/definition`，`{id}` 表示规则定义主键。

| 操作和前端方法 | HTTP | 进入服务端后关注的代码 |
| --- | --- | --- |
| 打开或切换版本 `refreshViewedRevision` | `GET /{id}/revisions`、`GET /{id}/published-versions` | [RuleVersionBindingService.publishedVersions](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleVersionBindingService.java) 返回快照、业务版本和代次。页面明确选择来源后，加载失败时不应悄悄改读其他版本 |
| 装载选择器 `loadDesignerReferenceCatalog` | `GET /{id}/reference-catalog` | [RuleReferenceCatalogService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleReferenceCatalogService.java) 提供来源身份和引用目录。[varPickerMixin](../rule-engine-web/src/mixins/varPickerMixin.js) 选择当前或冻结元数据，目录不可用时阻止编辑 |
| 检查、编译 `compileDesignerDraft` | `POST /{id}/designer/compile` | [RuleDesignerController](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleDesignerController.java) → [RuleDesignerService.submitCompile](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleDesignerService.java) → [预检分析](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/artifact/RulePreflightValidationService.java) → [compileSyntaxPreview](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleCompileService.java)。临时修订只在内存中参与分析 |
| 保存 `saveDraftModel` | `POST /{id}/designer/drafts` | `RuleDesignerService.save` 核对来源、重试标识和锁版本。[RuleDraftService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleDraftService.java) 写草稿，更新工作区内容和字段。允许保存待修复的配置 |
| 试算 [DesignerTestDialog.execute](../rule-engine-web/src/components/common/DesignerTestDialog.vue) | `POST /execute` | [RuleDefinitionController.execute](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleDefinitionController.java) → [RuleTestTargetResolver.resolve](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleTestTargetResolver.java) → [RuleExecuteService.testExecuteTarget](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleExecuteService.java)。先锁定测试来源，再决定读取当前依赖还是冻结制品 |
| 送审 `handlePublish` | `POST /{id}/designer/publish` | [RuleVersionController.publish](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleVersionController.java) → [RuleGovernanceSubmissionService.submitDesigner](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleGovernanceSubmissionService.java)。重新核对修订、固定用例和版本依赖，将审批单绑定到选中的修订 |
| 审批通过并生效 | 审批管理页面处理 | [规则审批适配器](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/governance/RuleGovernedResourceAdapter.java) 调用 [RuleLifecycleService.approve / publish](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleLifecycleService.java)。审批构建制品，发布激活快照并写入待投递记录，[RulePublishOutboxService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RulePublishOutboxService.java) 负责发送和重试 |

### 哪些值可以继续传给下一步

假设规则定义 ID 为 `30`，以下是传给前端 API 的对象示例。示例省略了提示和异常处理，实际页面复用 `ruleDraftMixin`。发起调用前应替换为当前会话取得的 ID 和锁版本。

```js
const modelJson = JSON.stringify({ script: 'return 43;', scriptVarRefs: [] })

// 初次保存不带目标修订。requestId 只在原样重试这次写入时复用。
const create = { modelJson, saveMode: 'NEW', requestId: 'guide-save-01' }

// 假设首次响应的 data.revision 为 { id: '81', lockVersion: 1 }。
const overwrite = {
  modelJson: JSON.stringify({ script: 'return 44;', scriptVarRefs: [] }),
  saveMode: 'OVERWRITE', requestId: 'guide-save-02',
  sourceType: 'REVISION', sourceId: '81', revisionId: '81', lockVersion: 1
}

// 使用覆盖保存后返回的新锁版本试算，不附加页面上可能又被修改的 modelJson。
const trial = {
  definitionId: '30', params: {},
  executionSource: { sourceType: 'REVISION', sourceId: '81', lockVersion: 2 }
}
```

- **编译**带 `Prefer: wait=1` 时最多先等一秒。若任务仍在等待或运行，先等 `/designer/compile/{taskId}/completion` 的提示，再查 `/designer/compile/{taskId}`。三层判断分别是任务 `status`、`result.compileSuccess` 和 `result.preflightReport.valid`。任务完成仍可能有语法错误，脚本生成成功也可能缺少依赖。
- **保存**可附带 `compileTaskId`，前提是同一规则、同一份 `modelJson` 原文且任务成功结束。前端指纹用于提示未保存，服务端校验原文摘要。只改 JSON 空白也可能需要重新编译。锁冲突时保留用户编辑并重新核对差异。
- **版本**列表若返回 `{id: "91", version: 3, bindingId: "72", generation: 4}`，打开 v3 快照用 `VERSION` 和 `91`。跟随业务版本测试用 `BUSINESS_VERSION` 和 `72`。覆盖发布时传 `targetVersionId: "72"` 和 `targetGeneration: 4`，同时带上待送审草稿的 `revisionId`、`lockVersion` 与 `publishMode: "OVERWRITE"`。覆盖会创建新快照并增加代次。
- **未保存预览**传 `executionSource: {sourceType: "PREVIEW", baseSourceType: "REVISION", baseSourceId: "81"}`，同时在请求外层传入 `modelJson` 和 `modelType`。响应归属由 [requireExecutionIdentity](../rule-engine-web/src/utils/ruleTestExecutionSource.js) 核对。

<a id="models"></a>

## 4. 九类模型从哪里改

页面将编辑状态序列化为 `modelJson`。服务端 [RuleCompileService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleCompileService.java) 按模型类型选择 [RuleCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/RuleCompiler.java)。表中链接直接指向两端源码。

| 模型 | 类型 | 编辑页面 | 编译器 | 优先查看 |
| --- | --- | --- | --- | --- |
| 决策表 | `TABLE` | [DecisionTable](../rule-engine-web/src/views/designer/DecisionTable.vue) | [DecisionTableCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/DecisionTableCompiler.java) | 命中策略、条件树和每行赋值 |
| 决策树 | `TREE` | [DecisionTree](../rule-engine-web/src/views/designer/DecisionTree.vue) | [DecisionTreeCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/DecisionTreeCompiler.java) | 父子分支与结束节点 |
| 决策流 | `FLOW` | [DecisionFlow](../rule-engine-web/src/views/designer/DecisionFlow.vue) | [DecisionFlowCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/DecisionFlowCompiler.java) | 节点、连线、分支汇合及调用动作 |
| 规则集 | `RULE_SET` | [RuleSet](../rule-engine-web/src/views/designer/RuleSet.vue) | [RuleSetCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/RuleSetCompiler.java) | 规则优先级、执行模式和动作 |
| 交叉表 | `CROSS` | [CrossTable](../rule-engine-web/src/views/designer/CrossTable.vue) | [CrossTableCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/CrossTableCompiler.java) | 行列匹配与结果单元格 |
| 评分卡 | `SCORE` | [Scorecard](../rule-engine-web/src/views/designer/Scorecard.vue) | [ScorecardCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/ScorecardCompiler.java) | 初始分、评分项与权重 |
| 复杂交叉表 | `CROSS_ADV` | [AdvancedCrossTable](../rule-engine-web/src/views/designer/AdvancedCrossTable.vue) | [AdvancedCrossTableCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/AdvancedCrossTableCompiler.java) | 多维分段和结果映射 |
| 复杂评分卡 | `SCORE_ADV` | [AdvancedScorecard](../rule-engine-web/src/views/designer/AdvancedScorecard.vue) | [AdvancedScorecardCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/AdvancedScorecardCompiler.java) | 维度组、阈值和等级区间 |
| QL 脚本 | `SCRIPT` | [ScriptEditor](../rule-engine-web/src/views/designer/ScriptEditor.vue) | [ScriptPassthroughCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/ScriptPassthroughCompiler.java) | 脚本原文、scriptVarRefs、常量内联和返回值 |

条件与动作可能共享同一个操作数。遇到“选择器中能看到、执行时取不到”的问题，先查看 [createReferenceOperand](../rule-engine-web/src/utils/operand.js) 生成的节点。例如 `{"kind":"REFERENCE","refType":"VARIABLE","refId":17,"code":"creditScore","valueType":"NUMBER"}`。旧设计项常用 `_varId` 和 `_refType`，脚本引用用 `scriptVarRefs[].varId` 和 `refType`。保持对应协议原样，避免对业务编码或导入字段名做大小写转换。

<a id="execute"></a>

## 5. 一笔业务请求如何执行

| 调用位置 | 入口 | 参数如何传 |
| --- | --- | --- |
| 业务系统直接调用 Server | [RuleSyncController](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/sync/RuleSyncController.java) 的 `POST /api/rule/sync/execute/{ruleCode}` | 使用获授权的业务凭据。路径传规则编码，JSON 传 `{"params":{"creditScore":600},"traceEnabled":false,"clientAppName":"order-service"}` |
| Java SDK 远程执行 | [RuleEngineClient.execute](../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/RuleEngineClient.java) + `serverSideExecution(true)` | `client.execute("SCORE_DEMO", Map.of("creditScore", 600))`，SDK 负责包裹 `params` 并发起 HTTP 请求 |
| Java SDK 本地计算 | 同一客户端 + `serverSideExecution(false)` | 传入规则需要的完整参数。本地模式需要 Redis 订阅和可用的同步接口。若规则标记需要服务端能力，将返回本地不支持的异常 |
| 独立 Runtime 的 sdk 模式 | [RuntimeController](../rule-engine-runtime/src/main/java/com/hengshucredit/rule/runtime/RuntimeController.java) 的 `POST /api/rule/execute/{ruleCode}` | 请求体同 Server，使用 Runtime 独立接入令牌，交给进程内 SDK 执行 |
| 自定义开放接口 | [OpenRuleController](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/open/OpenRuleController.java) | 启用并发布后，按项目「API」导出的请求和响应映射调用，字段以项目约定为准 |

`SCORE_DEMO` 仅示意业务系统已接入的规则编码。内存示例不会在服务器创建它。无参 HTTP 请求也需传 `{"params":{}}`。例如调用第二节的脚本，路径末段改用你创建的编码，并按实际项目配置授权。接入配置见 [Java 服务接入](java-service-integration.md)、[平台请求响应约定](platform-api-contract.md) 和 [可靠投递](reliable-rule-delivery.md)。

### 服务端断点顺序

1. [RuleExecutionRequest.fromBody](../rule-engine-model/src/main/java/com/hengshucredit/rule/model/RuleExecutionRequest.java) 读取请求外层。控制台会话、项目访问身份和 `clientAppName` 各有用途，应用名不决定项目授权。
2. [RuleExecuteService.executePublishedWithSnapshot](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleExecuteService.java) 选定执行项目与发布记录。带制品的规则从 [ArtifactRuntimeSnapshotService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/artifact/ArtifactRuntimeSnapshotService.java) 取得冻结脚本、字段和函数。排查旧版本时从本次 `revisionId` 与 `artifactDigest` 出发。
3. [ExecutionParameterBinder](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExecutionParameterBinder.java) 绑定输入。[RuleVariableExecutionContext](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleVariableExecutionContext.java) 决定哪些来源需要立即取值、哪些等到读取字段时再取。实时依赖看 [VariableSourceResolver.resolveInto](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/VariableSourceResolver.java)，冻结依赖看同类的 `resolveIntoSnapshot`。
4. [RuleExecutionSession](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleExecutionSession.java) 记录原始输入、运行中变量和子规则调用栈。[RuntimeContextBridge](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/engine/RuntimeContextBridge.java) 使内置函数能访问当前请求。新增异步工作时要在提交线程捕获上下文，在工作线程安装并关闭，避免线程池复用时遗留上次身份或追踪信息。
5. 引擎执行后，[RuleResult](../rule-engine-model/src/main/java/com/hengshucredit/rule/model/dto/RuleResult.java) 保存业务结果、状态与追踪号。[ApiResponse.ok](../rule-engine-model/src/main/java/com/hengshucredit/rule/model/ApiResponse.java) 会读取领域结果的状态。先判断执行是否成功，再解释业务结果。日志和计费写入见 [DecisionExecutionPersistence](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/DecisionExecutionPersistence.java)。

本地 SDK 从 [L1MemoryCache](../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/cache/L1MemoryCache.java) 获取已准备的脚本。缓存未命中时，同一编码的并发调用共享加载请求。全量同步要在 HTTP 请求前记录本地缓存修订号，合并期间到达的发布或撤销推送。项目订阅用真实的 `projectCode`，登录凭证和环境配置不要放入业务请求或日志。

<a id="extend"></a>

## 6. 二次开发从哪一层开始

### 给条件编辑器增加一个运算

1. 先在 [操作数工具](../rule-engine-web/src/utils/operand.js)、[条件常量](../rule-engine-web/src/constants/conditionOperators.js) 和 [OperandCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/OperandCompiler.java) 查找已有表示。若只是增加一种录入方式，优先生成已有结构。
2. 如果必须新增结构，写出最小有效 JSON 和一个无效输入。核对 [设计器 JSON 解析](../rule-engine-web/src/utils/designerModelJson.js) 能否保留大整数 ID，选择、保存、重开后引用能否对上。业务常量与脚本文本不应套用 ID 转换。
3. 检查 [RuleFieldAnalyzer](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleFieldAnalyzer.java)、[RuleReferenceIntegrityService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleReferenceIntegrityService.java) 和 [RuleDependencyClosureService](../rule-engine-server/src/main/java/com/hengshucredit/rule/server/artifact/RuleDependencyClosureService.java) 是否都能遍历新节点。表达式能执行但依赖未进入制品时，发布后可能出现不同结果。
4. 在 [ConditionOperandCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/ConditionOperandCompiler.java) 或 [ActionOperandCompiler](../rule-engine-core/src/main/java/com/hengshucredit/rule/core/compiler/ActionOperandCompiler.java) 复用已有转换。让错误带上模型路径，页面用 `data-validation-path` 或图节点定位。覆盖空值、缺少字段、边界值、重命名、失效 ID 和旧版模型。
5. 先运行 `OperandCompilerTest`、`DecisionTableWalkthroughTest` 与 `tests/unit/utils/operand.spec.js`，再通过页面完成保存、重新打开、试算、审批和正式版本复测。若需新增运行时函数，核对服务端与 SDK 函数注册和旧客户端能力。

### 改页面、加来源或扩展模型

| 需求 | 复用入口与必须验证的边界 |
| --- | --- |
| 只改设计器交互 | 页面负责装载和序列化。复用 `ruleDraftMixin` 的变更跟踪、版本切换和提交逻辑。慢请求返回时，核对页面来源和指纹。检查离开确认、取消切版和保存中再次编辑 |
| 增加取数来源 | 从 `VariableSourceResolver` 和 [外部来源执行说明](external-source-execution.md) 入手，明确项目权限、超时、缓存和审计归属。验证未经过的分支不会误取数，重试不会重复收费，冻结版本仍能定位依赖。仅服务端支持的能力须同步核对 SDK 本地执行限制 |
| 新增一种规则模型 | 先对照第四节同类页面和编译器，再核对路由、创建表单、模型类型、字段与引用分析、编译注册、制品、导入导出和 [追踪树](../rule-engine-web/src/components/common/TraceTree.vue)。使用旧数据重开并验证服务端和支持该模型的 SDK |
| 增加管理端接口 | 前端统一通过 `api/request.js`，服务端先核对功能权限、项目及目标资源范围，再访问数据。检查受限账号的列表、详情和写入权限，异步请求也要保留发起身份。参阅 [操作审计](console-operation-audit.md) |
| 修改库表 | 从 [schema.sql](../rule-engine-server/src/main/resources/sql/schema.sql) 统一维护目标结构和中文表、列注释。分别验证空库和旧库启动、历史值兼容及全库注释，避免在业务入口临时建表 |

<a id="diagnose"></a>

## 7. 常见问题先查什么

| 现象 | 首先核对 |
| --- | --- |
| 应用启动在文件仓初始化处失败 | 从运行 server 的机器核对 SFTP 地址、服务账号、口令、目录权限和可信主机指纹 |
| 编译成功但禁止发布 | 展开预检报告的 `errors`、`warnings` 和固定用例摘要，核对当前修订、依赖摘要与锁版本 |
| 输入相同，试算与线上结果不同 | 比较 `executionIdentity`、实际项目、修订、制品摘要和输入中“缺失”与“显式 null”的区别。不要用当前画布解释旧执行 |
| 草稿保存报冲突 | 在响应诊断中区分 `DRAFT_LOCK_CONFLICT`、`REQUEST_ID_REUSED` 和 `COMPILE_TASK_STALE`。分别重新核对草稿、检查重试内容或重新编译 |
| 服务端已更新，SDK 仍用旧脚本 | 确认本地或远程模式，核对业务版本绑定和代次，再查发布待投递记录、Redis 频道及心跳全量同步 |
| 超时后拿不准能否重试 | 先用根 `traceId` 查订单状态，结合幂等键和外数 `callId` 查证。区分等待、结果未知和限流，避免换新订单号重复提交 |

<a id="checks"></a>

## 8. 回归与交接

在仓库根目录执行 `mvn clean install -DskipTests`，按第二节检查服务就绪，再执行 `mvn test`。在 `rule-engine-web/` 启动开发服务验证页面，结束后停止进程，再执行以下命令。

```sh
npm run lint
npm test
npm run build
npx playwright test tests/e2e/designer-actions-versioning.spec.js tests/e2e/designer-pages.spec.js tests/e2e/execution-issue-location.spec.js
```

首次执行浏览器测试需准备 Playwright 对应的 Chromium，可用 `npx playwright install chromium`。上述浏览器测试用构建产物和模拟接口覆盖九类设计器操作。第二节的真实环境步骤另行验证权限、事务、审批和制品读取。

交接时保留源码版本、构建命令、依赖锁文件、[项目许可证](../LICENSE)、[声明](../NOTICE) 和 [第三方组件说明](../THIRD_PARTY_LICENSES.md)。将真实环境文件、密钥和业务数据与源码分开管理。记录测试通过、跳过和未覆盖范围。生产部署、容量验证和恢复演练按目标环境另行验收，具体见 [部署手册](deployment.md) 和 [发布打包](release-packaging.md)。
