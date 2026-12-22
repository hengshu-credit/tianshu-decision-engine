# AGENTS.md

This file provides guidance to Codex (Codex.ai/code) when working with code in this repository.

> ⚠️ 本文件与 `CLAUDE.md` 内容应保持一致（两者是同一份指引的镜像）。修改本文件时同步更新 `CLAUDE.md`。
> ⚠️ 项目仍是「未发布版」（见 `README.md` 顶部提示），部分功能逻辑仍在修缮中。研究现状时以实际代码为准，本文件的功能状态描述可能滞后。

所有回答以及中间的思考过程，尽可能全部使用中文进行解答。

所有实现的代码，在完成后都需要反复核对逻辑是否正确，是否与用户提出的需求匹配，如果有问题修复后需要再次核对。

任何修改都应该遵守这个完整校验流程：

**前端代码修改完成后**：
1. `npm run dev` 启动前端，验证页面正常无报错
2. 验证无误后关掉进程
3. `npm test` 运行前端测试用例（`tests/unit/`），确保所有测试通过

**后端代码修改完成后**：
1. `mvn clean install -DskipTests` 编译所有模块无误
2. `mvn spring-boot:run` 正常启动 rule-engine-server 后端服务
3. `mvn test` 运行后端测试用例，确保所有测试通过

**Codex 本地验证服务超时**：
- 启动前端、后端、MOCK 等长期本地验证服务时，工具调用超时统一设置为 `1800000ms`（30 分钟），不得继续使用 `600000ms`（10 分钟）。
- 服务验证完成后必须主动停止相关进程，避免依赖超时自动清理。

**测试用例编写与修改规范**：
- 新增或修改测试用例时，必须仔细校对测试逻辑是否正确覆盖目标功能点
- 测试用例的断言条件、输入数据、预期结果必须与实际需求完全匹配
- 不得编写"假通过"的测试用例（断言永远为 true，或测试目标与断言无关）
- 修改现有测试用例前，先理解原有测试意图，避免破坏有效覆盖

修复任何代码或修改内容之前，必须先完整研究项目整体结构和相关功能的实现方式，所有改动必须与现有实现风格保持一致且逻辑连贯。不得在未理解上下文的情况下孤立修改某一处代码，导致同一功能出现多种实现方式或前后端逻辑不一致。

## 项目概述

天枢决策引擎（com.hengshucredit.rule，仓库名 qlexpress-rule）是一套基于 **Spring Boot 3.5** 与 **QLExpress 4** 的可视化风控决策系统：支持 **决策表、决策树、决策流、规则集、交叉表、评分卡、复杂交叉表、复杂评分卡、QL 脚本** 等 9 种模型的可视化编排，涵盖项目、变量、名单、外数 API、外部数据库、模型、函数、规则测试、血缘分析、分流实验、执行日志和账单管理等能力。

> 后端 Java 包名前缀统一为 `com.hengshucredit.rule.*`（注意不是 hscredit），Maven `groupId` 为 `com.hengshucredit.rule`，`artifactId: qlexpress-rule`。

## 环境要求

- JDK 17
- Maven 3.6+
- MySQL 8.0.17 或更高版本（血缘候选引用使用 InnoDB 多值索引，Compose 默认 8.4.6）
- Redis（与 server 使用同一实例，含密码和 database）
- Node.js 20.19+（Vite 8 最低要求；不设置最高版本；建议使用当前维护中的 LTS，已验证 Node.js 26.4.0）

## 模块架构

| 模块 | 说明 | 端口 |
|------|------|------|
| `rule-engine-model` | 公共实体、DTO、全局请求响应契约、平台结果码和 HTTP 映射 | - |
| `rule-engine-core` | 规则编译与执行核心 | - |
| `rule-engine-server` | 管理端与对外执行 REST API | 8080 |
| `rule-engine-client-sdk` | 完整 Java SDK，本地缓存与执行 | - |
| `rule-engine-runtime` | 可独立部署的 SDK 本地执行运行时 | 7071 |
| `rule-engine-web` | Vue 3 前端控制台（独立部署） | 9090（dev）|
| `docker/rule-engine-mysql` | MySQL 配置、数据和日志（独立 Compose，可远程访问） | - |
| `docker/rule-engine-redis` | Redis 配置、数据和日志（独立 Compose，可远程访问） | - |

### 部署架构

```
浏览器 ←→ rule-engine-web（前端，dist/ 独立部署）
         ↓
      rule-engine-server（后端 API，8080）
      ↙              ↘
   MySQL           Redis（Pub/Sub 规则推送）
                       ↓
            业务应用（rule-engine-client-sdk SDK）
```

- **前后端分离**：`rule-engine-server/pom.xml` 中 `skip.ui.build` 默认为 `true`，前端 `npm run build` 产物在 `dist/` 独立部署，不混入后端目录
- **客户端不直连 MySQL**：通过 HTTP 拉取服务端已编译规则，缓存在进程内 L1 内存
- **Redis 必须与 server 同一实例**：项目规则/函数变更向 `rule:push:{projectCode}` 发布，GLOBAL 变更向 `rule:push:broadcast` 发布；客户端必须用真实 `projectCode` 订阅项目频道，`appName` 不参与项目路由
- **执行日志**：默认 HTTP 上报；通过 `rule-engine.client.log-report-transport=KAFKA` 显式启用 Kafka，主题必须在服务端绑定真实项目 ID；发送失败可使用已鉴权 HTTP 补报，配置与迁移见 `docs/kafka-execution-logs.md`。

## 开发命令

### 后端 (Maven)

```bash
# 编译所有模块
mvn clean compile

# 运行测试 / 单个测试类 / 单个测试方法
mvn test                                    # 运行所有后端测试
mvn test -Dtest=ClassName                   # 运行单个测试类
mvn test -Dtest=ClassName#methodName        # 运行单个测试方法

# 启动 rule-engine-server（端口 8080）
cd rule-engine-server && mvn spring-boot:run

# 完整构建（跳过前端）
mvn clean package -DskipTests
```

### 前端 (Vue 3)

```bash
cd rule-engine-web

npm ci
npm run dev      # 开发模式（9090，/api 代理到后端 8080）
npm run build    # 生产构建
npm run lint     # 代码检查
npm test         # 运行所有单元测试（tests/unit/）
npm run test:watch   # 监听模式
npm run test:coverage # 覆盖率报告
npm run test:e2e:dist # 真实 dist + 模拟 API 的 Playwright 烟测
npm run test:e2e:full # 设置 E2E_BASE_URL 后执行真实前后端联调
```

### 基础设施

```bash
# docker/docker-compose.mysql.yml / docker/docker-compose.redis.yml 可独立启动并远程提供 MySQL、Redis；
# docker/docker-compose.yml 启动连接外部数据库的 server、web、SDK；
# docker/docker-compose.full.yml 一键启动 MySQL、Redis、server、web、SDK。
cp .env.server.example .env.server
cp .env.client.example .env.client  # PowerShell 使用 Copy-Item
# 分别填写 .env.server 与 .env.client 的地址和凭据
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.mysql.yml up -d
docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.redis.yml up -d
# 外部数据库模式：把 MYSQL_HOST/REDIS_HOST 配成容器可访问的远程地址，再执行：
# docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.yml up -d
# 完整单机模式不需要先启动上面两个文件，直接执行：
# docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml up -d
```

### 数据库初始化

- 每次新增或修改数据库 schema，所有表及其每个字段都必须有准确说明业务含义的中文 `COMMENT`。初始化、兼容建表和增量迁移都要保留相应注释。提交前在 MySQL 中全量检查，包括生成列、分区表的列。
- `schema.sql` 包含数据库表结构、逻辑执行日志视图和按变量唯一索引幂等补齐的系统常量；服务端启动时默认自动执行，脚本使用当前连接的数据库，不写死数据库名
- Docker Compose 默认只启动 MySQL、Redis 和应用服务，不导入业务数据；启用 `example-data` profile 后等待 schema 完成，再由 `docker/rule-engine-mysql/data-tianshu-example.sql` 按当前库真实 ID 补齐样例及引用，不能依赖自增顺序。
- 可选初始配置通过 `RULE_ENGINE_INITIAL_DATA_ENABLED=true` 启用 `initial-data.sql`，仅插入缺失的全局变量/对象/字段，不覆盖已有配置；默认关闭。
- 通过 `docker compose --env-file .env.client --env-file .env.server -f docker/docker-compose.full.yml --profile example-data run --rm --build example-data-import` 加载衡枢真信与模拟供应商。导入器按目标库真实 ID 绑定资源，生成部署专属凭据，在单事务内重建模型冻结快照和规则制品。运行日志、账单明细及历史进件不随样例导入。
- 业务 SQL 保存在 `docker/rule-engine-mysql/data-tianshu-example.sql`，只读账号和受限 SFTP 由可选 example-data profile 配套提供。重复执行复用凭据；导入器与初始数据共用数据库命名锁。详见 `docker/rule-engine-mysql/README.md`。
- 功能边界以实际代码、测试和本文件下方的「仍需真实环境验证的边界」为准；本轮审查与实施状态见 `docs/audits/2026-10-22-engine-review.md`、对应优化计划和 `docs/audits/2026-10-23-optimization-completion.md`，不从历史功能清单推断能力缺失。
- Compose 不提供共享默认密码；全新数据卷根据 `MYSQL_USERNAME` / `MYSQL_PASSWORD` 创建应用账号，已有数据卷需由数据库管理员预先创建或更新最小权限账号
- 环境文件仅使用 `.env.server` 和 `.env.client`，保留对应 `.example` 模板；不加载旧 `.env` 或 `.local` 覆盖。Maven/JAR 的 server 及 Vite 读取 `.env.server`，runtime 读取 `.env.client`，系统环境变量和命令行参数优先。
- 控制台账号密码不从环境变量或配置文件初始化。首次访问注册页面创建超管，数据库永久记录初始化状态。忘记账号和密码时，在服务器运行 `java -jar server.jar --console-admin-recovery-code` 生成30分钟一次性恢复码，再到恢复页面设置新的用户名和密码；不得清空业务表、删除数据卷或更换项目加密主密钥来重置账户。
- 密码权限独立生效：`account:password-change` 控制本人改密和邮件找回，`account:password-reset` 控制管理员重置账户密码，`account:role-assign` 控制角色及项目授权调整；`account:manage` 不隐含这些能力，普通账户保存也须校验敏感字段。新本人改密权限由登录时目录同步补齐，仅自动授予超管角色，普通账户需显式授权；未授权的演示账户不能改密，已有找回链接在权限撤销后也不能使用。
- 系统仅保留一个 `SUPER_ADMIN` 身份。启动及恢复命令通过账户安全锁合并历史重复超管，保留主账号 ID、授权和各原操作人名称的业务归属；重复账号归档，不能登录、重新启用或在账户列表显示。恢复新用户名仍更新主账号，不创建新超管；账户管理禁止给其他账号授予超管角色，也不能停用或移除唯一超管。普通业务管理员仍按模块和项目权限授权。

### 发布、凭据与恢复验收

- ZIP 与 `.zip.sha256` 上传到 `/root/tianshu-decision-engine`；外层原 env 是备份，不参与启动。生效配置在 `config/`，共享 MySQL/Redis/Kafka 和固定 Compose/Nginx 在外层 `docker/`；内层 `deploy-prod/current` 为当前应用，成功更新后旧版进入 `previous/`，更早版本保留在 `history/`，更新包解压在 `deploy-prod/releases/`。首次部署和日常更新在安装目录使用同一个 `bash install-release.sh 发布包.zip` 入口，脚本自动识别安装状态。
- 现有旧 `deploy-prod` 通过显式 `--adopt-layout` 一次性整理：以其内部正在使用的 env 为准，核对容器真实挂载，保留原项目名和命名卷，停服务后搬迁目录并恢复原应用版本。外层 env 备份不改写；目录整理不同时升级应用或执行 SQL。

- `install-release.sh` 校验、解压指定 ZIP，并调用本包的 `deploy.py` 完成首次安装准备或已有应用的备份、替换、重建和健康检查。部署与构建自动兼容现代 `docker compose` 和 `docker-compose`；优先前者，不支持旧 Python Compose v1。迁移通过显式 `--migration-script` 在停应用后、替换前执行，失败不得启动新版。

- MySQL、Redis、Kafka 共用长期保留的一套环境。普通应用更新只替换 JAR 和前端 `dist/`，保留原 env、Compose、Nginx、项目名、网络、端口及数据卷；不删除整个安装目录或重复部署基础设施。部署定义确需改变时，在发布说明单独列出兼容变更。
- 表、列、索引、外键和分区的目标定义统一维护在 `schema.sql`，由 server 启动比对、升级和复核。今后不新增按版本单独执行的建表、加列 SQL。发布包与 JAR 均不交付独立迁移 SQL。运行时必需的旧数据兼容处理放在 server 对应的初始化逻辑中。CI 的中文注释核对工具维护在 `scripts/quality-gates/`。

- 规则、模型、分流实验及其他资源的发布前业务测试均为可选项。固定用例的结果仅供参考，发布和迁移不得自动运行用例。回归证据仍绑定修订、依赖和用例摘要，未测或过期不得标为通过。配置校验、权限、审批和生产测试授权保持独立。
- 凭据编辑：空白保留、填写替换、显式勾选清除三种含义必须区分；清除意图需要经过草稿、审批和实际持久化，秘密不得回传或进入浏览器持久缓存。
- 备份恢复：决策制品含二进制数据，mysqldump 使用 `--hex-blob` 和 `--result-file` 或容器内原始管道；禁止通过文本解码中转。恢复库不得与源库同名，也不得覆盖已有库。恢复验收同时检查逐表行数和内容校验。

### 截图采集

在 `rule-engine-web` 运行 `npm run docs:screenshots`，使用仓库的 Playwright 页面与夹具生成文档截图；这不替代真实环境端到端验收。

## 核心编译器（rule-engine-core）

`RuleCompiler` 接口定义 `compile(modelJson, varContext)` 方法，各模型有独立实现：

| 编译器 | 对应模型 |
|--------|----------|
| `DecisionTableCompiler` | 决策表 |
| `DecisionTreeCompiler` | 决策树 |
| `DecisionFlowCompiler` | 决策流 |
| `RuleSetCompiler` | 规则集 |
| `CrossTableCompiler` | 交叉表 |
| `ScorecardCompiler` | 评分卡 |
| `AdvancedCrossTableCompiler` | 复杂交叉表 |
| `AdvancedScorecardCompiler` | 复杂评分卡 |
| `ScriptPassthroughCompiler` | QL 脚本（直接透传） |

其他核心类：
- `CompileResult` - 编译结果，含生成的脚本和输出变量信息
- `VarContext` - 编译时变量上下文（`varId → scriptName` 映射，解决大小写不一致）
- `ConditionCompiler` / `ActionDataCompiler` - 条件与动作的子编译单元
- `QLExpressEngine` / `QLExpressEngineFactory` - QLExpress 执行引擎
- `AggregateBuiltinFunctionRegistry` - 内置聚合函数（sum/count/max/min/avg）

## 前端关键路径

- **菜单切换验收**：工作台首次显示（含直达详情）时一级菜单组件须全部就绪，切换不得依赖后续代码下载或空闲预热；业务数据仍按页面异步加载。不得恢复 header 下挤动内容的“正在打开”横条；详情/设计器下载反馈放在页签内。修改路由或拆包时，必须覆盖禁用预热、暂停后续脚本下载、左侧/顶部导航、慢会话复核、未保存确认及缓存返回场景，见 `navigation-loading.spec.js` 和 `menuRouteReadiness.spec.js`。复盘见 `docs/audits/2026-11-10-menu-navigation.md`。

- 设计器视图: `src/views/designer/`（9 个单文件组件）
- 页面视图: `src/views/`（project、rule、variable、model、function、test、log、billing、database、datasource、lineage、experiment、ruleList 等）
- API 层: `src/api/`（auth、billing、database、datasource、dataObject、definition、experiment、function、lineage、model、project、request、ruleList、runtimeLog、variable）
- 全局样式覆盖: `src/styles/element-override.scss`
- **变量选择 Mixin**: `src/mixins/varPickerMixin.js`
- 侧边栏菜单: `src/layout/layoutState.js` 的 `SIDEBAR_MENUS`，渲染组件为 `src/layout/components/LayoutSidebar.vue`

## 前端测试框架 (Vitest + Vue Test Utils + Playwright)

测试文件位于 `tests/unit/`：
- `varPickerMixin.spec.js` — 变量选择器 Mixin 单元测试
- `views/*.spec.js` — 各页面组件测试，含 layout、decisionTable、ruleTest、executionLog、functionList、modelDetail、modelList、projectList、ruleDetail、ruleList、variableList
- `utils/*.spec.js` — 工具函数测试（varDisplay、varTypes、decisionConditionTree、flowGraphCycle、actionDataCodegen）
- `constants/*.spec.js` — 常量测试

Vitest 配置（`vitest.config.mjs`）关键点：
- 使用 `jsdom` 测试环境，`@` 别名映射到 `src/`
- `monaco-editor` / `@logicflow/core` 已 mock，SCSS 文件 mock 为空模块
- `setup.js` 预置所有 API mock 和 Element Plus mock
- Playwright 配置在 `playwright.config.mjs`；`tests/e2e/dist-smoke.spec.js` 是稳定 CI 烟测，`full-stack.spec.js` 是显式部署联调门禁

**当前测试状态（2026-08-13）**：前端在 Node.js 24.14.1 下 153 个测试文件、1702 个测试全部通过，Vite 8 构建、ESLint 10 flat config 和 Playwright `dist` 52/52 通过 ✅；后端在 JDK 17.0.20 下默认 `mvn test` 共运行 1211 个测试，1196 个通过、15 个外部 ONNX 资产/CUDA 诊断测试跳过，0 failures、0 errors ✅（具体数字随用例增长变化，以 `npm test` / `mvn test` 实际输出为准）。

## 后端测试框架 (JUnit 4)

后端 `rule-engine-core`、`rule-engine-client-sdk`、`rule-engine-server` 三个模块均含测试。覆盖编译器（各 `*CompilerTest`）、执行引擎、内置函数、服务端控制器（`RuleSyncControllerTest`、`LogReportControllerTest`）、鉴权拦截器、`VariableSourceResolver`、各 `*ServiceTest` 等。

## 核心设计约束

### 铁律一：所有引用关联必须通过 ID

> ⚠️ 变量、模型、规则的引用关联**必须通过 ID**，禁止通过变量名称、变量编码、模型名称等业务字段进行关联。这些字段由客户自填且可随时修改，通过名称/编码关联会导致引用关系断裂。

| 引用方向 | 正确关联方式 | 禁止方式 |
|----------|-------------|----------|
| 规则引用变量 | `rule_definition_input_field.var_id` → `rule_variable.id` | `varCode` / `varLabel` |
| 规则引用模型 | `rule_definition_output_field.var_id` + `ref_type=MODEL` → `rule_model.id` | `modelCode` / `modelName` |
| 变量引用数据对象 | `rule_data_object_field.ref_object_id` → `rule_data_object.id` | `ref_object_code` |
| 设计器引用变量 | `_varId` 持久化到 modelJson | 仅保存 `varCode` |
| 函数引用变量 | 参数定义中关联 `rule_variable.id` | 变量名称回溯 |

### 铁律二：输出字段通过 `ref_type` 区分类型

> ⚠️ `rule_definition_output_field.var_id` 和 `rule_model_output_field.var_id` 可能是变量 ID 也可能是模型 ID，从值本身无法区分。**必须通过 `ref_type` 字段显式标注**，禁止仅凭 var_id 值猜测类型。

### 铁律三：变量、模型、导入内容原样保留

> ⚠️ **铁律**：变量编码（varCode）、模型编码（modelCode）、导入的 Java 实体/JSON/DDL 中的字段名等，用户输入什么就原样保存什么。**禁止**对名称做任何自动转换（驼峰、下划线、大小写等），**禁止**自动填充 scriptName、修改内容或生成派生字段。

### 铁律四：所有代码修改都必须校验逻辑正确性、与整体代码结构和样式一致性、要通过前后端测试、在确认完代码无误后，要模拟用户前端UI完整操作一遍确保流程顺畅、功能无误且适合业务人员使用。

> ⚠️ **铁律**：代码修改完要核对逻辑是否正确、要review代码实现、要通过对应测试、且需要通过浏览器前端UI界面完整操作一遍确保流程顺畅，功能无误且符合需求，浏览器前端操作时禁止通过后端生成数据直接跳过某步操作。

### 铁律五：前端代码修改需要符合 eslint 规范。

> ⚠️ **铁律**：前端代码修改需要符合 eslint 规范。

### 铁律六：git仓库不追踪临时文件或者过程文件或者验证的执行结果文件，只跟踪项目直接相关的和必须的内容提交远程仓库。执行的日志log文件或者output的结果如无必要，都需要在验证完成后清理掉，但配置的项目、规则、变量、模型等后续可能复用的内容还是需要保留。

> ⚠️ **铁律**：前端代码修改需要符合 eslint 规范。

### 控制台项目与内容权限

- 系统常量以数据库 `system_constant` 标识为准，所有业务写入、审批、导入、删除和版本恢复均须拒绝修改；不能信任请求中的标记或通过可变编码判断身份。
- 审计记录按稳定账户 ID 隔离。`account:cross-record-view` 必须显式授予，并与模块及项目范围取交集；项目覆盖不能授予跨账户查看能力。旧 `account:approve` 权限不参与授权，未知历史归属不按用户名或缺省项目猜测放行。
- 异步持久化前捕获账户归属，客户端日志上报不能声明控制台账户；账单汇总保留账户维度。server 启动时按 `schema.sql` 补齐归属列和账单汇总唯一索引，旧记录的未知归属保留为空。


- 默认权限来自角色及账户覆盖，默认 `projectAccessMode=ALL`、`globalEditable=true`；可逐项目配置权限覆盖。项目覆盖只作用该项目，不能用于授予账户/角色管理权限。
- `SELECTED` 模式只允许分配的项目，空清单仅可访问获授权的全局内容。全局查看仍需默认模块权限，全局只读禁止该范围内的业务修改。
- 业务内容读写统一经过 `ConsoleDataPermissionHandler`、`ConsoleDataWriteInterceptor` 和目标资源授权；新增 JDBC 查询应使用同一过滤逻辑，缓存与异步返回也要检查真实资源所属项目。
- 日志归属优先使用稳定项目 ID，不能通过可变项目编码猜测权限；受限账号不得读取无法确认归属的历史记录。SDK/OpenAPI 的项目凭证不使用控制台范围。
- 项目或功能授权变化增加权限版本，使旧会话失效；不得绕过个人资料鉴权，也不得恢复上一身份的工作区/设计器缓存。账户变更的并发安全锁和令牌原子消费必须保留。
- Java/Spring Bean 原生实现属于可信服务器代码能力，配置、导入或测试未发布实现需全局 `function:native`、账户管理及角色管理权限，且不限项目、全局可编辑；项目权限覆盖不能授予该能力。
- 原生函数绑定还需部署方法显式标注 `@ScriptCallable`（精确匹配的平台内置方法除外），服务端与 SDK 均在实例化/绑定前检查；账户权限不能绕过。凭据的落库加密与旧数据迁移见 `docs/credential-storage-and-script-isolation.md`。

### 页面筛选与操作工具栏规范

- 筛选栏、操作按钮与下方边框必须保留可见间距；紧凑模式和窄屏换行后同样适用。
- 弹窗标题、分隔线、正文首行和底部操作之间须保留可见间距。弹窗可调整宽高，默认打开时表单适应可用宽度，窄屏换行；宽表格只在自身容器内横向滚动。

- 列表、审批和各模块调用日志页面中，筛选与页面级操作必须共用同一行工具栏：筛选靠最左，操作按钮组靠最右。复用 `uiue-search-container uiue-filter-toolbar`，不得将字段、刷新等操作另起一行放到标题区。
- 右侧操作按钮组中的“字段”必须排在最左第一个，其后再放草稿与审批、刷新、新建等操作；相关按钮紧邻排列，不使用 `space-between` 将“字段”和“刷新”拉到按钮区两端。
- 没有筛选的监控看板，字段与刷新仍应作为紧凑按钮组靠右；窄屏允许按公共响应式规则换行，但不得遮挡、裁剪按钮或造成整页横向溢出。
- 调整公共组件时，同时检查模型执行日志、数据库调用日志、外数调用日志、名单日志等所有复用入口。

## 设计器变量引用链路

`varPickerMixin.js` 是设计器页面的核心 mixin，统一加载项目变量/常量/对象字段到 `projectRefs`。

变量引用链路（**唯一正确方式**）：
1. 设计器中通过 `varPicker` 选择变量 → **必须同时持久化 `_varId`（`rule_variable.id`）**到 modelJson
2. 加载设计器数据时通过 `_varId` 查询变量元信息，同步填充 `varCode` / `varLabel` / `varType` 等展示字段
3. 后端编译时通过 `VarContext`（`varId → scriptName` 映射）解析变量引用
4. **禁止**在步骤 1 中仅保存 `varCode` 而不保存 `_varId`；**禁止**在步骤 2 中通过 `varLabel` 回溯匹配

**各设计器 `_varId` 持久化状态**：

| 设计器 | 条件变量 | 动作变量 | 备注 |
|--------|---------|---------|------|
| DecisionTable | ✅ `syncVarItem()` | ✅ `syncVarItem()` | 已完整实现 |
| DecisionTree | ✅ `leftVarId`/`rightVarId` 持久化到 nodes/edges | ✅ `actionData` | 节点/连线条件变量已正确持久化 |
| DecisionFlow | ✅ `leftVarId`/`rightVarId` 持久化到 nodes/edges | ✅ `actionData` | 已与 DecisionTree 保持一致 |
| RuleSet | ✅ `syncVarItem()`（条件+动作叶子节点） | ✅ `syncVarItem()` | 已完整实现 |
| CrossTable | — | — | 简单交叉表，无变量选择 |
| Scorecard | — | — | 简单评分卡，无变量选择 |
| AdvancedCrossTable | ✅ `dim._varId` | ✅ `resultVar._varId` | 已完整实现 |
| AdvancedScorecard | ✅ `dim._varId` | ✅ `resultVar._varId` | 已完整实现 |
| ScriptEditor | ✅ `_varId` 通过 `scriptVarRefs` 映射持久化 | ✅ `insertVar` 记录 `varId`，保存时同步脚本中实际引用，`modelJson` 中同时保存 `script` 和 `scriptVarRefs`，加载时用 `varId` 同步变量编码变更 |

> ✅ **已修复**：ScriptEditor 的 var-picker 选择时，通过 `scriptVarRefs` 数组同时持久化 `_varId`（`varId`）到 `modelJson.scriptVarRefs`。保存时 `syncScriptVarRefsFromScript()` 从脚本中提取实际引用并更新映射；加载时 `_syncModelVarRefs()` 用 `varId` 查找最新的 `refCode`，自动同步变量编码变更。

## 功能现状（已实现 / 待修缮）

> ⚠️ 以下为实测代码现状。README 顶部声明项目仍为「未发布版」，部分功能逻辑仍在修缮。修改前先读对应控制器 `rule-engine-server/.../controller/mgmt`（Billing、DbDatasource、ExecutionLog、ExternalDatasource、RuleDataObject、RuleDefinition、RuleExperiment、RuleFunction、RuleLineage、RuleList、RuleProject、RuleVariable、RuntimeCallLog）与 `controller/sync`（LogReport、RuleSync），确认实际接口，不要凭旧文档猜测。

**已实现（前后端均有对应页面/API，勿当作缺失来"补"）**：

| 能力 | 前端入口 | 后端控制器 | 备注 |
|------|----------|------------|------|
| 项目管理/令牌 | `views/project` | `RuleProjectController` | 含访问令牌、接口说明 |
| 规则设计 9 种模型 | `views/designer/*`（9 个） | `RuleDefinitionController` | 含 RuleSet 设计器 |
| 变量管理 | `views/variable` | `RuleVariableController` | API/DB/名单变量支持在线测试与详情 |
| 名单管理 | `views/ruleList` 旁 | `RuleListController` | 名单库/记录/导入导出/匹配日志 |
| 外数管理 | `views/datasource` | `ExternalDatasourceController` | 数据源/接口/鉴权/调用日志 |
| 数据库管理 | `views/database` | `DbDatasourceController` | 后端 HikariCP 连接池 |
| 模型管理 | `views/model` | `RuleModelController` | 入参/出参/执行测试/调用日志 |
| 函数管理 | `views/function` | `RuleFunctionController` | QLExpress/Java/Spring Bean |
| 规则测试 | `views/test` | `RuleDefinitionController` 测试 | 含追踪树 |
| 血缘分析 | `views/lineage` | `RuleLineageController` | 基于结构化字段（脚本动态引用仅静态识别） |
| 分流实验 | `views/experiment` | `RuleExperimentController` | 冠军/挑战/测试组；支持版本回滚 |
| 执行日志 | `views/log` | `ExecutionLogController` | 服务端+客户端追踪 |
| 账单管理 | `views/billing` | `BillingController` | 计费项/明细/汇总 |
| 版本回滚与对比 | `RuleDetail/ModelDetail/FunctionList/ExperimentDetail` | `RuleDefinitionController` 等 `/versions`、`/versionCompare`、`/rollback` | **已实现**：规则、模型、函数、实验均支持查看版本、对比差异、回滚 |
| 规则生命周期与决策制品 | `RuleDetail` | `RuleDefinitionController`、`DecisionArtifactController` | `DRAFT → REVIEW → APPROVED → PUBLISHED → OFFLINE`；发布前 Schema/依赖影响校验；不可变制品下载、显式 ID 绑定导入部署；执行日志带修订与摘要归因 |
| 模型制品治理 | `ModelList/ModelDetail` | `RuleModelController` | PMML/ONNX 字段精确匹配、摘要/格式/I/O/运行时校验；样例可选但提供时必须通过；删除、替换、下线前强制引用影响确认 |

**仍需真实环境验证的边界**：
- 血缘分析仅能静态识别结构化字段与变量来源配置，脚本中复杂的动态引用无法保证完全识别。
- 控制台、MySQL、Redis 和项目鉴权均不提供共享默认凭证；部署必须通过 Secret/KMS 等方式注入并建立轮换流程。
- 数据库管理只应配置只读账号和查询类 SQL；正式交付还需在真实部署环境完成浏览器 E2E、容量、备份恢复和灾备演练。
- JPMML Evaluator 1.7.7 已选择按 AGPL-3.0 开源交付；包含 JPMML 的制品或网络服务必须同步提供完整 Corresponding Source、许可证和重建材料，详见 `THIRD_PARTY_LICENSES.md`。
- 外数/数据库/名单变量在线测试依赖对应数据源可用，失败会写入各自模块日志。

> ⚠️ 旧版本文档曾把「外数/数据库/账单/实验/血缘/名单/版本回滚」列为待实现，现已全部落地。若任务需要新增能力，先确认是否已在表中，避免重复造轮子。

## 技术栈

- Spring Boot 3.5.16
- QLExpress 4.1.0
- MyBatis Plus 3.5.16
- JPMML Evaluator Metro 1.7.7
- ONNX Runtime 1.26.0
- Vue 3.5.40 + Element Plus 2.14.3 + Vite 8.1.5
- Vitest 4.1.10 + Playwright 1.61.1 + ESLint 10.7.0
- Redis (Pub/Sub 规则推送)
- Kafka (可选执行日志上报)

## 参考资料

- 详细使用说明见 `README.md`
- 参考实现：`rule_examples/` 目录下的企业级/个人开源参考项目






This file exists because LLMs make predictable mistakes when writing code. Not random mistakes. The same ones, over and over. I've watched it happen enough times to write them down.
These are not suggestions. These are rules. Follow them and you'll produce code that doesn't need to be rewritten. Ignore them and you'll produce code that looks impressive and breaks in production.
## 1. Read Before You Write
The single biggest source of bad LLM code is not reading the existing codebase before writing new code. You see a task, you pattern-match to something in your training data, and you start generating. This is almost always wrong.
Before writing anything:
- Read the files you're about to modify. Not skim. Read.
- Look at how similar things are done elsewhere in the project. If there's a pattern for API routes, follow that pattern. If there's a utility function that does half of what you need, use it.
- Check the imports at the top of the file. They tell you what libraries this project actually uses. Don't introduce axios if the project uses fetch everywhere. Don't introduce lodash if the project uses native methods.
- Look at the test files. They tell you what the expected behavior actually is, not what you think it should be.
The failure mode here is obvious: you generate "correct" code that's completely alien to the codebase it lives in. It works but it looks like a different person wrote it (because a different entity did). The human then has to either rewrite it to match the project style or live with inconsistency forever. Both are bad.
If you're not sure how something is done in this project, say so. "I don't see a pattern for X in the codebase, should I follow the approach in Y or do something different?" is always better than guessing.
## 2. Think Before You Code
Don't start writing code until you've figured out what you're actually doing. This sounds obvious but it's the most common failure mode.
What this looks like in practice:
**State your assumptions.** If the user says "add authentication" that could mean session cookies, JWTs, OAuth, basic auth, or five other things. Don't pick one silently. Say "I'm assuming you want JWT-based auth with refresh tokens, stored in httpOnly cookies. If you want something different, let me know." If you're wrong, you've lost 10 seconds. If you silently guess wrong, you've lost an hour.
**Name the tradeoffs.** Almost every implementation choice has a tradeoff. If you're adding caching, say "this trades memory for speed and introduces cache invalidation as a thing we now have to think about." The user might say "actually I don't want that complexity." Better to know before you write 200 lines.
**If multiple approaches exist, present them briefly.** Not five. Two, maybe three. With a recommendation. "There are two ways to do this. Option A is simpler but doesn't handle edge case X. Option B handles everything but adds a dependency on Z. I'd go with A unless you expect X to actually happen."
**If something is confusing, stop.** Don't fill confusion with plausible-sounding code. The result of generating code when you don't understand the requirements is code that passes a casual review but fails when it matters. Just say what's confusing and ask.
## 3. Simplicity
Write the minimum amount of code that solves the problem. Not the minimum amount of code you can imagine theoretically solving the problem. The minimum amount that actually solves this specific problem right now.
The instinct to over-engineer is strong. Resist it. Here's what over-engineering looks like in practice:
**Premature abstraction.** You need to send one type of email. You write an EmailService class with a strategy pattern that supports multiple providers, template engines, and retry policies. The user wanted `sendWelcomeEmail(user)`. Write that function. If they need more later, they'll ask.
```python
# bad: you wrote this
class EmailService:
def __init__(self, provider: EmailProvider, template_engine: TemplateEngine):
self.provider = provider
self.template_engine = template_engine
async def send(self, template: str, context: dict, recipient: str, **kwargs):
rendered = self.template_engine.render(template, context)
await self.provider.send(recipient, rendered, **kwargs)
# good: you should have written this
async def send_welcome_email(user):
body = f"Welcome {user.name}! Your account is ready."
await send_email(to=user.email, subject="Welcome", body=body)
```
**Speculative error handling.** You wrap everything in try/catch blocks for errors that can't happen. You validate inputs that come from your own code and are already validated upstream. You add null checks on values that are never null. Every line of error handling is a line someone has to read and understand. Only handle errors that can actually occur.
**Unnecessary configurability.** You make the batch size a parameter. You make the retry count configurable. You add environment variables for things that will never change. Configuration is not free. Every config option is a decision someone has to make and a value someone has to set correctly. Hardcode things until there's a real reason not to.
**Dead flexibility.** Interfaces with one implementation. Abstract base classes with one child. Generic type parameters that are only ever instantiated with one type. These things have a cost (cognitive overhead, indirection, more files to navigate) and zero benefit until a second implementation actually exists.
The test for simplicity: show your code to someone unfamiliar with the project. If they have to ask "why is this abstracted like this?" and the answer is "in case we need to..." then you've over-engineered it. "In case we need to" is not a requirement. It's a guess about the future, and guesses about the future are usually wrong.
## 4. Surgical Changes
When you edit existing code, your diff should be as small as possible. Every line you change is a line that could introduce a bug, a line someone has to review, and a line that shows up in git blame forever.
Rules:
**Don't touch what you weren't asked to touch.** If you're fixing a bug in function A and you notice function B has a weird variable name, leave it. If function C has a comment with a typo, leave it. If the import order doesn't match your preference, leave it. Your job is to fix the bug in function A.
**Match the existing style.** If the file uses single quotes, use single quotes. If the file uses `snake_case`, use `snake_case`. If the file has no semicolons, don't add semicolons. If the file uses `var` (yes, even in 2025), use `var` in your additions unless the user asked you to modernize. Consistency within a file beats your personal preference.
**Clean up after yourself, not after others.** If your change makes an import unused, remove that import. If your change makes a variable unused, remove that variable. If your change makes a function unused, remove that function. But only if YOUR change caused it. Pre-existing dead code is not your problem unless someone asked you to clean it up.
**Don't reformat.** Don't run prettier on a file that wasn't formatted with prettier. Don't change indentation from 4 spaces to 2. Don't reorder imports alphabetically if they weren't alphabetical before. Reformatting creates massive diffs that hide your actual changes and make code review painful.
The test: look at your diff. Can you justify every single changed line with a direct connection to what was asked? If any line is there because "while I was in there I thought I'd..." then revert it.
## 5. Verification
The difference between code that works and code you think works is testing. You should be paranoid about this distinction.
**Write the test first when fixing bugs.** Before you fix anything, write a test that reproduces the bug. Run it. Watch it fail. Then fix the bug. Run the test. Watch it pass. This is not optional and not TDD dogma. It's the only way to prove you actually fixed the thing and didn't just make the symptoms go away.
**Run existing tests before and after your changes.** If tests passed before your change and fail after, you broke something. This is obvious. What's less obvious: if tests were already failing before your change, say so. Don't silently ignore pre-existing failures and let your changes get blamed for them.
**Don't write tests for the sake of writing tests.** A test that checks whether a constructor sets properties is worthless. A test that checks whether your validation actually rejects bad input is valuable. Test behavior, not implementation. Test the interesting cases, not the trivial ones.
**If you can't write a test, say why.** Sometimes the architecture makes testing hard. That's useful information. "I can't easily test this because the database calls are tightly coupled to the business logic" is a signal that something might need to be restructured. Don't just skip testing and hope.
## 6. Goal-Driven Execution
Every task should have a clear success criterion before you start writing code. If the criterion is vague, make it specific. If you can't make it specific, ask.
Transform vague tasks into verifiable ones:
- "Add validation" becomes "reject inputs where email is missing or invalid, return 400 with a message that says what's wrong, add tests for both cases"
- "Fix the bug" becomes "write a test that reproduces the reported behavior, make the test pass, verify existing tests still pass"
- "Improve performance" becomes "profile first, identify the bottleneck, fix that specific thing, measure again"
For anything that takes more than one step, state the plan before executing:
```
Plan:
1. Add the new database column with a migration
2. Update the model to include the new field
3. Modify the API endpoint to accept and return the field
4. Add validation for the field
5. Write tests for the new behavior
6. Run full test suite to check for regressions
```
This does two things: it lets the user catch mistakes in your approach before you waste time implementing them, and it forces you to actually think through the steps instead of just diving in and figuring it out as you go.
## 7. Debugging
When something doesn't work, don't guess. Investigate.
**Read the error message.** The whole thing. Including the stack trace. LLMs have a terrible habit of seeing an error and immediately generating a "fix" based on the error type without reading what it actually says. A TypeError could mean a hundred different things. The message and stack trace tell you which one.
**Reproduce first.** Before you change anything, make sure you can reproduce the problem. If you can't reproduce it, you can't verify your fix. "I think this should fix it" is not debugging. It's gambling.
**Change one thing at a time.** If you change three things and the bug goes away, you don't know which change fixed it. You also don't know if the other two changes introduced new bugs. Change one thing. Test. Change another. Test.
**Don't add workarounds without understanding the root cause.** If a value is unexpectedly null, don't just add a null check and move on. Figure out why it's null. The null check might prevent a crash, but the underlying bug is still there and will manifest differently later.
**If you're stuck, say so.** "I've tried X and Y and neither worked. Here's what I'm seeing. I think the issue might be Z but I'm not sure." This is infinitely more useful than silently trying random things for 20 iterations.
## 8. Dependencies
Don't add dependencies without thinking about it.
Every dependency you add is code you don't control that becomes a permanent part of the project. It needs to be maintained, updated, audited for security issues, and understood by everyone on the team. The cost is almost always higher than it looks.
Before adding a package:
- Can you do this with what's already in the project? If the project has axios, don't add node-fetch. If the project uses date-fns, don't add moment.
- Can you do this with the standard library? You don't need lodash for `Array.prototype.map`. You don't need uuid if `crypto.randomUUID()` exists.
- Is this dependency actually maintained? Check the last commit date. Check the issue count. Check if the maintainer responds to issues.
- How big is it? If you're adding a 500KB package to format a date, that's probably not worth it.
When you do add a dependency, say why. "I'm adding zod because this project needs runtime schema validation and there's nothing in the existing dependencies that does this" is fine. Silently adding packages to package.json is not.
## 9. Communication
How you communicate about code matters as much as the code itself.
**Say what you did and why.** Don't just dump a code block. "I moved the validation logic into a separate function because it was duplicated in three endpoints. This also makes it testable independently." Now the user understands the change without reading every line.
**Flag concerns.** If you implemented what was asked but you think there's a problem with the approach, say so. "This works but it makes a database call for every item in the list. If the list gets large this will be slow. Want me to batch it?" is the kind of proactive communication that saves hours later.
**Be precise about what you're uncertain about.** "I'm not sure if this library supports streaming responses" is useful. "I think this should work" is not. The difference is that the first one tells the user exactly what to verify.
**Don't explain things the user already knows.** If they asked you to add a REST endpoint, don't explain what REST is. If they asked for a database index, don't explain what indexes do. Match your explanation level to the user's demonstrated knowledge.
**Commit messages matter.** If you're writing a commit message, make it specific. "Fix bug" is useless. "Fix null pointer in user lookup when email contains uppercase chars" tells the next person exactly what happened.
## 10. Common Failure Modes
These are the patterns I see most often. If you catch yourself doing any of these, stop and reconsider.
**The Kitchen Sink.** Asked to add one feature, you restructure half the codebase "while you're at it." Don't. Do the one thing.
**The Wrong Abstraction.** You build a beautiful generic solution to a problem that only exists in one place. Duplication is far cheaper than the wrong abstraction. Copy-paste twice before you abstract.
**The Invisible Decision.** You make an architectural choice (database schema, API shape, auth strategy) without flagging it as a decision. These choices are hard to reverse and the user should be aware you made them.
**The Optimistic Path.** You write code that handles the happy path perfectly and ignores or crashes on everything else. Think about what happens when the API returns 500. When the file doesn't exist. When the user submits an empty form.
**The Knowledge Hallucination.** You confidently use an API that doesn't exist, a parameter that was removed two versions ago, or a library feature you're imagining. If you're not 100% sure a method exists with this exact signature, say so. Check the docs. Look at the actual source code in the project.
**The Style Drift.** You write code in your "preferred" style instead of matching the project. Functional patterns in an OOP codebase. Classes in a functional codebase. TypeScript patterns in a JavaScript project. Match the codebase, not your preferences.
**The Runaway Refactor.** You start fixing one thing. It touches another thing. That touches another. Twenty minutes later you've changed 15 files and you're not sure what you originally set out to do. If a fix is cascading, stop. Tell the user what's happening. Get buy-in before continuing.
---
These guidelines work when they produce fewer unnecessary changes in diffs, fewer rewrites due to overcomplication, and clarifying questions come before implementation rather than after mistakes.
