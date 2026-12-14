# 天枢实现索引及界面测量记录

2026-12-14 · [评估结论](2026-12-14-engine-assessment.md) · [需求与排期](2026-12-14-product-plan.md)

## 真实登录后的一级菜单巡检

隔离环境，Chromium，默认主题。顺序点击每个菜单，在 1366 × 768 和 520 × 768 各取一帧。按可见的 .uiue-filter-toolbar 记录 clientHeight，单位为 CSS 像素。横线表示没有命中该选择器，例如变量页使用自有工具栏。前后两轮间有少量测试数据增加，宽度不变。文档横向溢出以根节点 scrollWidth 减去视口宽度判断，表内滚动允许。页面成功打开不代表所有写操作已验收。

| 菜单 | 入口 | 宽屏改后 | 窄屏改前 | 窄屏改后 | 改后整页横向溢出（宽／窄） |
|---|---|---:|---:|---:|---:|
| 数据看板 | `/dashboard` | 83 | 212 | 212 | 0／0 |
| 项目管理 | `/project` | 97 | 286 | 217 | 0／0 |
| 规则管理 | `/rule` | 144 | 471 | 261 | 0／0 |
| 变量管理 | `/variable` | — | — | — | 0／0 |
| 名单管理 | `/list` | 98 | 378 | 218 | 0／0 |
| 外数管理 | `/datasource` | 144 | 425 | 260 | 0／0 |
| 数据库管理 | `/database` | 144 | 425 | 260 | 0／0 |
| SFTP管理 | `/sftp` | 97 | 286 | 175 | 0／0 |
| 模型管理 | `/model` | 98 | 425 | 261 | 0／0 |
| 函数管理 | `/function` | 98 | 379 | 218 | 0／0 |
| 规则测试 | `/test` | — | — | — | 0／0 |
| 血缘分析 | `/lineage` | — | — | — | 0／0 |
| 分流实验 | `/experiment` | 98 | 286 | 176 | 0／0 |
| 执行日志 | `/log` | 189 | 608 | 344 | 0／0 |
| 账单管理 | `/billing` | 98 | 378 | 218 | 0／0 |
| 审批管理 | `/approval` | 51 | 239 | 175 | 0／0 |
| 台账记录 | `/ledger` | 96 | 330 | 258 | 0／0 |
| 离线迁移 | `/transfer` | — | — | — | 0／0 |
| 账户管理 | `/account` | 50 | 238 | 174 | 0／0 |
| 系统配置 | `/system/settings` | — | — | — | 0／0 |

两轮未捕获的页面异常 0 次，巡检采集窗口内 /api/ 的 HTTP 4xx 或 5xx 共 0 次。未计入 HTTP 200 响应体内的业务错误。初次开发模式巡检发现变量批量导入指令告警，修复后重新巡检未再新增同类告警。

## 路由和视图

按 router/index.js 中绑定视图的静态命名路由统计，共 56 项。src/views 共 69 个 Vue 文件。列出重复入口和子组件，数字来自原文件行数及模板标签出现次数。表单项包含条件分支与弹窗，不能据此推算用户一次必填的字段数。

| 视图源码 | 入口或父视图 | 行数 | 表单项 | 弹窗 |
|---|---|---:|---:|---:|
| [AdminRecovery](../../rule-engine-web/src/views/AdminRecovery.vue) | `/admin-recovery` | 60 | 4 | 0 |
| [ForgotPassword](../../rule-engine-web/src/views/ForgotPassword.vue) | `/forgot-password` | 53 | 1 | 0 |
| [Login](../../rule-engine-web/src/views/Login.vue) | `/login` | 386 | 3 | 0 |
| [NoPermission](../../rule-engine-web/src/views/NoPermission.vue) | `/no-permission` | 38 | 0 | 0 |
| [PasswordReset](../../rule-engine-web/src/views/PasswordReset.vue) | `/password-reset` | 60 | 2 | 0 |
| [Register](../../rule-engine-web/src/views/Register.vue) | `/register` | 144 | 5 | 0 |
| [AccountListToolbar](../../rule-engine-web/src/views/account/AccountListToolbar.vue) | 子组件 · account | 54 | 4 | 0 |
| [AccountManagement](../../rule-engine-web/src/views/account/AccountManagement.vue) | `/account` | 1042 | 16 | 4 |
| [AccountProfile](../../rule-engine-web/src/views/account/AccountProfile.vue) | `/account/profile` | 138 | 7 | 0 |
| [AccountScopeFields](../../rule-engine-web/src/views/account/AccountScopeFields.vue) | 子组件 · account | 38 | 3 | 0 |
| [OperationLogs](../../rule-engine-web/src/views/account/OperationLogs.vue) | 子组件 · account | 123 | 0 | 1 |
| [ApprovalActionDialog](../../rule-engine-web/src/views/approval/ApprovalActionDialog.vue) | 子组件 · approval | 84 | 2 | 1 |
| [ApprovalDetail](../../rule-engine-web/src/views/approval/ApprovalDetail.vue) | `/approval/:id` | 1544 | 0 | 1 |
| [ApprovalList](../../rule-engine-web/src/views/approval/ApprovalList.vue) | `/approval` | 483 | 5 | 0 |
| [BillingList](../../rule-engine-web/src/views/billing/BillingList.vue) | `/billing` | 1788 | 40 | 2 |
| [DashboardEntry](../../rule-engine-web/src/views/dashboard/DashboardEntry.vue) | `/dashboard` | 31 | 0 | 0 |
| [DashboardHome](../../rule-engine-web/src/views/dashboard/DashboardHome.vue) | 子组件 · dashboard | 1134 | 5 | 0 |
| [DashboardSettings](../../rule-engine-web/src/views/dashboard/DashboardSettings.vue) | `/dashboard/settings` | 566 | 11 | 0 |
| [DatabaseDetail](../../rule-engine-web/src/views/database/DatabaseDetail.vue) | `/database/new`、`/database/:id` | 1014 | 28 | 0 |
| [DatabaseList](../../rule-engine-web/src/views/database/DatabaseList.vue) | `/database` | 1024 | 12 | 1 |
| [ApiDetail](../../rule-engine-web/src/views/datasource/ApiDetail.vue) | `/datasource/api/new`、`/datasource/api/:id` | 2843 | 78 | 0 |
| [DatasourceDetail](../../rule-engine-web/src/views/datasource/DatasourceDetail.vue) | `/datasource/source/new`、`/datasource/source/:id` | 517 | 12 | 0 |
| [DatasourceList](../../rule-engine-web/src/views/datasource/DatasourceList.vue) | `/datasource` | 1083 | 20 | 2 |
| [ApiExecutionEditor](../../rule-engine-web/src/views/datasource/components/ApiExecutionEditor.vue) | 子组件 · datasource | 271 | 35 | 2 |
| [AdvancedCrossTable](../../rule-engine-web/src/views/designer/AdvancedCrossTable.vue) | `/designer/cross-adv/:id` | 1452 | 0 | 0 |
| [AdvancedScorecard](../../rule-engine-web/src/views/designer/AdvancedScorecard.vue) | `/designer/score-adv/:id` | 1418 | 0 | 0 |
| [CrossTable](../../rule-engine-web/src/views/designer/CrossTable.vue) | `/designer/cross/:id` | 1001 | 0 | 0 |
| [DecisionFlow](../../rule-engine-web/src/views/designer/DecisionFlow.vue) | `/designer/flow/:id` | 949 | 2 | 0 |
| [DecisionTable](../../rule-engine-web/src/views/designer/DecisionTable.vue) | `/designer/table/:id` | 1049 | 0 | 0 |
| [DecisionTree](../../rule-engine-web/src/views/designer/DecisionTree.vue) | `/designer/tree/:id` | 937 | 2 | 0 |
| [RuleSet](../../rule-engine-web/src/views/designer/RuleSet.vue) | `/designer/ruleset/:id` | 1138 | 0 | 2 |
| [Scorecard](../../rule-engine-web/src/views/designer/Scorecard.vue) | `/designer/score/:id` | 1193 | 0 | 0 |
| [ScriptEditor](../../rule-engine-web/src/views/designer/ScriptEditor.vue) | `/designer/script/:id` | 1038 | 0 | 1 |
| [ExperimentDetail](../../rule-engine-web/src/views/experiment/ExperimentDetail.vue) | `/experiment/new`、`/experiment/detail/:experimentId` | 2111 | 14 | 0 |
| [ExperimentList](../../rule-engine-web/src/views/experiment/ExperimentList.vue) | `/experiment` | 1406 | 7 | 1 |
| [GroupActionForm](../../rule-engine-web/src/views/experiment/GroupActionForm.vue) | 子组件 · experiment | 134 | 1 | 0 |
| [ExpressionEditorPage](../../rule-engine-web/src/views/expression/ExpressionEditorPage.vue) | `/designer/expression/:ruleId/:sessionId`、`/expression/:sessionId` | 630 | 1 | 1 |
| [FunctionList](../../rule-engine-web/src/views/function/FunctionList.vue) | `/function` | 1389 | 20 | 2 |
| [LedgerEditor](../../rule-engine-web/src/views/ledger/LedgerEditor.vue) | `/ledger/articles/new`、`/ledger/articles/:id/edit` | 119 | 5 | 2 |
| [LedgerHome](../../rule-engine-web/src/views/ledger/LedgerHome.vue) | `/ledger` | 40 | 0 | 0 |
| [LedgerReader](../../rule-engine-web/src/views/ledger/LedgerReader.vue) | `/ledger/articles/:id` | 29 | 0 | 0 |
| [LineageGraph](../../rule-engine-web/src/views/lineage/LineageGraph.vue) | `/lineage` | 1799 | 4 | 0 |
| [ExecutionLog](../../rule-engine-web/src/views/log/ExecutionLog.vue) | `/log` | 1560 | 16 | 0 |
| [ModelDetail](../../rule-engine-web/src/views/model/ModelDetail.vue) | `/model/:id` | 2854 | 0 | 2 |
| [ModelFieldCount](../../rule-engine-web/src/views/model/ModelFieldCount.vue) | 子组件 · model | 43 | 0 | 0 |
| [ModelList](../../rule-engine-web/src/views/model/ModelList.vue) | `/model` | 1743 | 50 | 3 |
| [PythonEnvironmentList](../../rule-engine-web/src/views/model/PythonEnvironmentList.vue) | 子组件 · model | 285 | 7 | 2 |
| [ProjectAuthDialog](../../rule-engine-web/src/views/project/ProjectAuthDialog.vue) | 子组件 · project | 1528 | 32 | 4 |
| [ProjectDetail](../../rule-engine-web/src/views/project/ProjectDetail.vue) | `/project/:id` | 888 | 15 | 2 |
| [ProjectList](../../rule-engine-web/src/views/project/ProjectList.vue) | `/project` | 523 | 9 | 1 |
| [RuleDetail](../../rule-engine-web/src/views/rule/RuleDetail.vue) | `/rule/:id` | 4028 | 8 | 3 |
| [RuleList](../../rule-engine-web/src/views/rule/RuleList.vue) | `/rule` | 695 | 15 | 1 |
| [ListDetail](../../rule-engine-web/src/views/ruleList/ListDetail.vue) | `/list/:id` | 828 | 15 | 1 |
| [ListLibrary](../../rule-engine-web/src/views/ruleList/ListLibrary.vue) | `/list` | 532 | 13 | 1 |
| [EngineSftpSettings](../../rule-engine-web/src/views/sftp/EngineSftpSettings.vue) | 子组件 · sftp | 227 | 5 | 2 |
| [SftpDatasourceList](../../rule-engine-web/src/views/sftp/SftpDatasourceList.vue) | `/sftp` | 250 | 28 | 1 |
| [SftpQueryLog](../../rule-engine-web/src/views/sftp/SftpQueryLog.vue) | `/sftp/logs` | 145 | 4 | 1 |
| [FontSettings](../../rule-engine-web/src/views/system/FontSettings.vue) | 子组件 · system | 123 | 5 | 0 |
| [SystemSettings](../../rule-engine-web/src/views/system/SystemSettings.vue) | `/system/settings` | 361 | 15 | 1 |
| [WatermarkSettings](../../rule-engine-web/src/views/system/WatermarkSettings.vue) | 子组件 · system | 65 | 4 | 0 |
| [RuleTest](../../rule-engine-web/src/views/test/RuleTest.vue) | `/test` | 2440 | 4 | 2 |
| [OfflineTransfer](../../rule-engine-web/src/views/transfer/OfflineTransfer.vue) | `/transfer` | 1205 | 5 | 2 |
| [VariableList](../../rule-engine-web/src/views/variable/VariableList.vue) | `/variable` | 6244 | 96 | 12 |
| [DerivedVariableEditor](../../rule-engine-web/src/views/variable/components/DerivedVariableEditor.vue) | 子组件 · variable | 230 | 17 | 0 |
| [HistoryFilters](../../rule-engine-web/src/views/variable/components/HistoryFilters.vue) | 子组件 · variable | 38 | 0 | 0 |
| [LazyFieldTable](../../rule-engine-web/src/views/variable/components/LazyFieldTable.vue) | 子组件 · variable | 232 | 0 | 0 |
| [VariableImportHelp](../../rule-engine-web/src/views/variable/components/VariableImportHelp.vue) | 子组件 · variable | 61 | 0 | 0 |
| [VariableSourceSelector](../../rule-engine-web/src/views/variable/components/VariableSourceSelector.vue) | 子组件 · variable | 130 | 0 | 0 |
| [VariableToolbarActions](../../rule-engine-web/src/views/variable/components/VariableToolbarActions.vue) | 子组件 · variable | 118 | 0 | 0 |

## 控制器与接口定位

server 和 runtime 的主源码共 56 个以 Controller 命名的文件，含 498 处 Get、Post、Put、Patch、Delete 方法映射。该值不展开路径别名，也不含通用 RequestMapping 方法、过滤器、独立样例服务或 Python RPC。按类名定位实现，协议差异另见评估。

| 控制器 | 模块和类路径前缀 | 方法映射数 |
|---|---|---:|
| [DeliveryController](../../rule-engine-runtime/src/main/java/com/hengshucredit/rule/runtime/DeliveryController.java) | runtime · `/api/rule/orders` | 2 |
| [RuntimeController](../../rule-engine-runtime/src/main/java/com/hengshucredit/rule/runtime/RuntimeController.java) | runtime · `/api/rule` | 1 |
| [RuntimeErrorController](../../rule-engine-runtime/src/main/java/com/hengshucredit/rule/runtime/RuntimeErrorController.java) | runtime · 见方法或注解配置 | 0 |
| [ConsoleOperationLogController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/audit/ConsoleOperationLogController.java) | server · `/api/rule/console` | 3 |
| [PlatformErrorController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/common/PlatformErrorController.java) | server · 见方法或注解配置 | 0 |
| [ConsoleAuthController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/consolelogin/ConsoleAuthController.java) | server · `/api/auth` | 17 |
| [ConsoleThemePreferenceController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/consolelogin/ConsoleThemePreferenceController.java) | server · `/api/auth/console/preferences` | 2 |
| [ExternalApiCallbackController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/ExternalApiCallbackController.java) | server · 见方法或注解配置 | 1 |
| [BillingController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/BillingController.java) | server · `/api/rule/billing` | 12 |
| [ConsoleAccountController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ConsoleAccountController.java) | server · `/api/rule/console/accounts` | 7 |
| [ConsoleRoleController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ConsoleRoleController.java) | server · `/api/rule/console` | 4 |
| [DashboardController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/DashboardController.java) | server · `/api/rule/dashboard` | 8 |
| [DbDatasourceController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/DbDatasourceController.java) | server · `/api/rule/database` | 8 |
| [DecisionArtifactController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/DecisionArtifactController.java) | server · `/api/rule/artifact` | 9 |
| [EngineSftpManagementController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/EngineSftpManagementController.java) | server · `/api/rule/sftp/engine` | 7 |
| [ExecutionLogController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ExecutionLogController.java) | server · `/api/rule/log` | 4 |
| [ExecutionMetricsController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ExecutionMetricsController.java) | server · `/api/rule/ops` | 1 |
| [ExternalDatasourceController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ExternalDatasourceController.java) | server · `/api/rule/datasource` | 23 |
| [FieldPickerVersionController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/FieldPickerVersionController.java) | server · `/api/rule` | 12 |
| [GovernanceApprovalController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/GovernanceApprovalController.java) | server · `/api/rule/governance` | 18 |
| [InstitutionAuthController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/InstitutionAuthController.java) | server · `/api/rule/institution-auth` | 7 |
| [LedgerController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/LedgerController.java) | server · `/api/rule/ledger` | 29 |
| [OfflineResourceTransferController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/OfflineResourceTransferController.java) | server · `/api/rule/transfer` | 16 |
| [ProjectAuthController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ProjectAuthController.java) | server · `/api/rule/project/{projectId:\\d+}/auth` | 12 |
| [ProjectOptionsController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ProjectOptionsController.java) | server · `/api/rule/project/options` | 2 |
| [ResourcePreflightController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ResourcePreflightController.java) | server · `/api/rule/preflight` | 1 |
| [ResourceVersionManagementController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/ResourceVersionManagementController.java) | server · `/api/rule/resource-versions/{type}/{id}` | 5 |
| [RuleApiDocScenarioController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleApiDocScenarioController.java) | server · `/api/rule/definition/{definitionId:\\d+}/api-scenarios` | 11 |
| [RuleDataObjectController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleDataObjectController.java) | server · `/api/rule/dataobject` | 21 |
| [RuleDefinitionController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleDefinitionController.java) | server · `/api/rule/definition` | 50 |
| [RuleDesignerController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleDesignerController.java) | server · `/api/rule/definition` | 6 |
| [RuleExperimentController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleExperimentController.java) | server · `/api/rule/experiment` | 10 |
| [RuleExpressionController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleExpressionController.java) | server · `/api/rule/expression` | 3 |
| [RuleFieldValidationController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleFieldValidationController.java) | server · `/api/rule/field-validation` | 5 |
| [RuleFunctionController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleFunctionController.java) | server · `/api/rule/function` | 15 |
| [RuleLineageController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleLineageController.java) | server · `/api/rule/lineage` | 2 |
| [RuleListController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleListController.java) | server · `/api/rule/list` | 8 |
| [RuleProjectController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleProjectController.java) | server · `/api/rule/project` | 10 |
| [RuleTestSchemaController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleTestSchemaController.java) | server · `/api/rule` | 1 |
| [RuleVariableController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleVariableController.java) | server · `/api/rule/variable` | 21 |
| [RuleVersionController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuleVersionController.java) | server · `/api/rule/definition` | 2 |
| [RuntimeCallLogController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/RuntimeCallLogController.java) | server · `/api/rule/runtime-log` | 5 |
| [SftpDatasourceController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/SftpDatasourceController.java) | server · `/api/rule/sftp` | 10 |
| [TransferTaskController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/mgmt/TransferTaskController.java) | server · `/api/rule/transfer` | 5 |
| [OpenRuleController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/open/OpenRuleController.java) | server · `/api/rule/openapi` | 1 |
| [RuleModelController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/RuleModelController.java) | server · `/api/rule/model` | 30 |
| [LogReportController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/sync/LogReportController.java) | server · `/api/rule/log` | 2 |
| [ProjectAuthTokenController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/sync/ProjectAuthTokenController.java) | server · `/api/rule/auth` | 1 |
| [RuleRuntimeController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/sync/RuleRuntimeController.java) | server · `/api/rule/runtime` | 5 |
| [RuleSyncController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/controller/sync/RuleSyncController.java) | server · `/api/rule/sync` | 9 |
| [PythonEnvironmentController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonEnvironmentController.java) | server · `/api/rule/python-environment` | 9 |
| [PythonPackageController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonPackageController.java) | server · `/api/rule/model` | 9 |
| [PythonSnippetController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonSnippetController.java) | server · `/api/rule/python-snippets` | 4 |
| [SystemCodeMappingSyncController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/system/SystemCodeMappingSyncController.java) | server · 见方法或注解配置 | 1 |
| [SystemSettingsController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/system/SystemSettingsController.java) | server · 见方法或注解配置 | 11 |
| [TestDataController](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/testdata/TestDataController.java) | server · `/api/rule/test-data` | 20 |

## 跨模块实现

入口均按源码定位。以下索引覆盖运行、投递、迁移和恢复相关实现，不代表已连接所有可选服务。

- **请求及结果**　[ExternalCodeMapping](../../rule-engine-model/src/main/java/com/hengshucredit/rule/model/ExternalCodeMapping.java)、[PlatformCode](../../rule-engine-model/src/main/java/com/hengshucredit/rule/model/PlatformCode.java)、[PlatformErrors](../../rule-engine-model/src/main/java/com/hengshucredit/rule/model/PlatformErrors.java)、[RuleExecutionRequest](../../rule-engine-model/src/main/java/com/hengshucredit/rule/model/RuleExecutionRequest.java)、[RuleExecuteRequest](../../rule-engine-model/src/main/java/com/hengshucredit/rule/model/dto/RuleExecuteRequest.java)、[RuleResult](../../rule-engine-model/src/main/java/com/hengshucredit/rule/model/dto/RuleResult.java)、[RuntimeResponseMapping](../../rule-engine-runtime/src/main/java/com/hengshucredit/rule/runtime/RuntimeResponseMapping.java)、[PlatformResponseAdvice](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/common/PlatformResponseAdvice.java)
- **规则执行**　[QLExpressEngine](../../rule-engine-core/src/main/java/com/hengshucredit/rule/core/engine/QLExpressEngine.java)、[RequestContext](../../rule-engine-core/src/main/java/com/hengshucredit/rule/core/engine/RequestContext.java)、[RuntimeContextBridge](../../rule-engine-core/src/main/java/com/hengshucredit/rule/core/engine/RuntimeContextBridge.java)、[ExecutionAdmission](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/config/ExecutionAdmission.java)、[ExecutionLeaseHeartbeat](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExecutionLeaseHeartbeat.java)、[ExecutionOrderLifetime](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExecutionOrderLifetime.java)、[ExecutionQueue](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExecutionQueue.java)、[RequestDeadlineContext](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RequestDeadlineContext.java)、[RuleExecuteService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleExecuteService.java)、[RuleExecutionReplayService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleExecutionReplayService.java)、[RuleIdempotencyService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleIdempotencyService.java)、[SourceResolutionExecutor](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/SourceResolutionExecutor.java)、[VariableResolutionInvocationCache](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/VariableResolutionInvocationCache.java)、[VariableSourceResolver](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/VariableSourceResolver.java)
- **字段及外部依赖**　[DerivedVariableService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/derived/DerivedVariableService.java)、[ElasticHistoryReader](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/derived/ElasticHistoryReader.java)、[DBConnectPools](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/DBConnectPools.java)、[DataObjectSourceResolver](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/DataObjectSourceResolver.java)、[ExternalApiGuardRegistry](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExternalApiGuardRegistry.java)、[ExternalApiInvokeService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExternalApiInvokeService.java)、[ExternalApiResponseCache](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExternalApiResponseCache.java)、[ExternalApiWorkflow](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ExternalApiWorkflow.java)、[FunctionRegistrar](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/FunctionRegistrar.java)、[RuleFieldAnalyzer](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleFieldAnalyzer.java)、[RuleListActionWriter](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleListActionWriter.java)、[SftpFileCache](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/SftpFileCache.java)、[SqlQuerySupport](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/SqlQuerySupport.java)
- **模型**　[PMMLModelExecutor](../../rule-engine-core/src/main/java/com/hengshucredit/rule/core/pmml/PMMLModelExecutor.java)、[ModelArtifactValidator](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/model/ModelArtifactValidator.java)、[ModelExecutionTimeoutExecutor](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ModelExecutionTimeoutExecutor.java)、[ModelFileStore](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/ModelFileStore.java)、[OnnxRuntimeSessionManager](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/onnx/OnnxRuntimeSessionManager.java)、[PythonEnvironmentRegistry](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonEnvironmentRegistry.java)、[PythonPoolReconciler](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonPoolReconciler.java)、[PythonResidencyService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonResidencyService.java)、[PythonRuntimeClient](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/python/PythonRuntimeClient.java)
- **审批与交付**　[DecisionArtifactService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/artifact/DecisionArtifactService.java)、[RuleDependencyClosureService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/artifact/RuleDependencyClosureService.java)、[RulePreflightValidationService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/artifact/RulePreflightValidationService.java)、[GovernanceApprovalService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/governance/GovernanceApprovalService.java)、[GovernanceImpactService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/governance/GovernanceImpactService.java)、[RuleProjectBindingGovernedResourceAdapter](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/governance/RuleProjectBindingGovernedResourceAdapter.java)、[RuleLifecycleService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleLifecycleService.java)、[RuleLineageService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleLineageService.java)、[RulePublishOutboxService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RulePublishOutboxService.java)、[RuleRegressionEvidenceService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleRegressionEvidenceService.java)、[OfflineResourceTransferService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/transfer/OfflineResourceTransferService.java)、[TransferImportPlanService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/transfer/TransferImportPlanService.java)、[TransferPlanPublication](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/transfer/TransferPlanPublication.java)
- **租户与审计**　[ConsoleOperationLogService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/audit/ConsoleOperationLogService.java)、[ProjectAuthBodyFilter](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/auth/ProjectAuthBodyFilter.java)、[ProjectExecutionGuard](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/auth/ProjectExecutionGuard.java)、[ConsoleSessionAuthInterceptor](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/consolelogin/ConsoleSessionAuthInterceptor.java)、[ConsoleAccessGuard](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/security/ConsoleAccessGuard.java)、[ConsoleDataPermissionHandler](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/security/ConsoleDataPermissionHandler.java)、[ConsoleDataWriteInterceptor](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/security/ConsoleDataWriteInterceptor.java)、[ConsoleRecordOwnership](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/security/ConsoleRecordOwnership.java)、[ConsoleResourceAccess](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/security/ConsoleResourceAccess.java)、[LogRetentionService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/LogRetentionService.java)
- **SDK 与运行时**　[ClientRuleRuntimeInvoker](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/ClientRuleRuntimeInvoker.java)、[RuleEngineClient](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/RuleEngineClient.java)、[L1MemoryCache](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/cache/L1MemoryCache.java)、[DeliveryStore](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/delivery/DeliveryStore.java)、[ReliableRuleDelivery](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/delivery/ReliableRuleDelivery.java)、[HttpLogReporter](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/log/HttpLogReporter.java)、[KafkaLogReporter](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/log/KafkaLogReporter.java)、[HttpSyncClient](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/sync/HttpSyncClient.java)、[RedisSubscriber](../../rule-engine-client-sdk/src/main/java/com/hengshucredit/rule/client/sync/RedisSubscriber.java)、[RuleRuntimeApplication](../../rule-engine-runtime/src/main/java/com/hengshucredit/rule/runtime/RuleRuntimeApplication.java)
- **日志、对账与运维**　[KafkaLogConsumer](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/consumer/KafkaLogConsumer.java)、[InfrastructureComponentConnectionReporter](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/health/InfrastructureComponentConnectionReporter.java)、[MysqlSchemaUpgrade](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/schema/MysqlSchemaUpgrade.java)、[LogSearchDelivery](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/search/LogSearchDelivery.java)、[BillingSummaryTaskService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/BillingSummaryTaskService.java)、[DurableExecutionPersistenceJournal](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/DurableExecutionPersistenceJournal.java)、[RuleBillingService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleBillingService.java)、[RuleExecutionPersistenceOutboxService](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/service/RuleExecutionPersistenceOutboxService.java)、[DefaultSftpClient](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/sftp/DefaultSftpClient.java)、[EngineSftpServer](../../rule-engine-server/src/main/java/com/hengshucredit/rule/server/sftp/EngineSftpServer.java)
- **Python 运行服务**　[artifacts](../../rule-engine-python/tianshu_runtime/artifacts.py)、[contract](../../rule-engine-python/tianshu_runtime/contract.py)、[environment_cli](../../rule-engine-python/tianshu_runtime/environment_cli.py)、[environments](../../rule-engine-python/tianshu_runtime/environments.py)、[inspect_source](../../rule-engine-python/tianshu_runtime/inspect_source.py)、[interpreter_store](../../rule-engine-python/tianshu_runtime/interpreter_store.py)、[runtime](../../rule-engine-python/tianshu_runtime/protocol/runtime.proto)、[readiness](../../rule-engine-python/tianshu_runtime/readiness.py)、[residency](../../rule-engine-python/tianshu_runtime/residency.py)、[schema](../../rule-engine-python/tianshu_runtime/schema.py)、[server](../../rule-engine-python/tianshu_runtime/server.py)、[supervisor](../../rule-engine-python/tianshu_runtime/supervisor.py)、[telemetry](../../rule-engine-python/tianshu_runtime/telemetry.py)、[transport](../../rule-engine-python/tianshu_runtime/transport.py)、[wheelhouse](../../rule-engine-python/tianshu_runtime/wheelhouse.py)、[windows_job](../../rule-engine-python/tianshu_runtime/windows_job.py)、[wire](../../rule-engine-python/tianshu_runtime/wire.py)、[worker](../../rule-engine-python/tianshu_runtime/worker.py)
