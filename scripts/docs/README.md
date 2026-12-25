# 系统截图复现

截图清单在 [capture-manifest.json](../../docs/project-usage/capture-manifest.json)。每个分组记录采集时间、画面来源和文件名。授信项目组使用本地演示服务的真实记录；平台管理、主题、数据对象和九种设计器的独立教学样例使用固定文档 API 数据。九种模型先由本地 QLExpress 编译执行，核对预期输出后再把执行追踪交给当前前端展示。

## 构建与采集

在仓库根目录使用 JDK 17、Maven 和前端支持的 Node.js 版本，先安装依赖及浏览器：

```powershell
npm --prefix rule-engine-web ci
npm --prefix rule-engine-web exec -- playwright install chromium
```

使用本机 Chrome 时可设置 `$env:PLAYWRIGHT_CHANNEL='chrome'`，省去 Chromium 下载。下列命令构建当前 Vue 生产包、编译执行九种示例，然后采集示例和平台管理页：

```powershell
npm --prefix rule-engine-web run docs:screenshots
```

## 衡枢真信授信项目

在已经恢复演示库、可从浏览器正常登录的本地实例上运行。数据库需要包含 `HENGSHUCREDIT` 的 `CREDIT_ADMISSION` 已发布规则、`MAIN_A`、`HS_API_COURT`、`CREDIT_LIMIT_30_70` 及其历史订单和分流记录。恢复文档所用的原始演示库时，订单号为 `21fddad4-401b-4aab-8c89-bf5dd000cd1d`，主执行流水为 `DFP000220261128162431738338LAGJK0U0D`。采集运行状态页还需要后端已配置 Kibana 的订单 Discover 入口。

将 `DOCS_DEMO_URL` 设为已启动的本地演示控制台或 server 的回环地址。通过当前账号访问凭据库，或在下列 PowerShell 提示中输入授权的控制台凭据：

```powershell
$env:DOCS_DEMO_URL = Read-Host '本地演示服务 URL'
$env:DOCS_CREDIT_TRACE = 'DFP000220261128162431738338LAGJK0U0D'
$consoleCredential = Get-Credential -Message '本地演示控制台'
$env:E2E_USERNAME = $consoleCredential.UserName
$env:E2E_PASSWORD = $consoleCredential.GetNetworkCredential().Password
try {
    npm --prefix rule-engine-web run docs:screenshots
} finally {
    Remove-Item Env:E2E_USERNAME, Env:E2E_PASSWORD
}
```

已有当前构建时，可在相同环境下运行 `node scripts/docs/capture-credit.cjs`，或在末尾附加一个分组名 `catalog`、`strategy`、`test`、`analysis`、`calls`、`order`、`runtime`。浏览器在实际服务的源下加载本次构建的静态文件，所有业务请求使用正常登录的会话。采集脚本按项目编码进入工作台，再从界面选择规则、实验、外数接口和历史流水。输入输出图单独截取日志详情卡片，保留模拟订单号，并遮盖进件个人字段和外数原始报文。授信决策流按原始字号采集全部节点和连线，点击原图可查看完整 33 个节点。其他画面使用 2560 × 1440 视口。

使用新导入的衡枢真信样例时，可单独运行 `node scripts/docs/capture-credit.cjs modules`。该组通过控制台展示项目看板、征信 SFTP 数据源、授信固定用例、系统对外结果码和台账编辑器。账号需有相应查看权限和台账编辑权限。文章仅在新建页面输入合成示例，不保存、不发布。无需历史演示库或分流扩展。要复现看板中的三笔进件，先完成[开放接口两种场景](../../docs/java-service-integration.html#example)，再使用文中的独立申请号执行一次 SDK 通过样例。使用采集账号按[数据看板说明](../../docs/index.html#dashboard)为衡枢真信配置期数和金额的输出字段。

核对授信离线用例时，在同一登录环境执行 `node scripts/docs/capture-credit.cjs offline`。脚本从控制台载入原始 PASS 固定用例并执行离线校验，核对六个输出字段后只截取结果面板，不需要历史订单。

只更新授信策略流原图时，运行 `node scripts/docs/capture-credit.cjs strategy-flow`。只更新血缘图时，运行 `node scripts/docs/capture-credit.cjs lineage`。血缘截图选择三个下游节点并展开“对齐与分布”，展示八种排列操作。这两个分组均可直接使用已登录账号的凭据采集，无需提供历史流水号。

## Kibana 订单视图

设置 `KIBANA_DOCS_URL` 为本地 Kibana 入口（包括配置的基础路径），并在当前进程提供个人只读账号的 `KIBANA_DOCS_USERNAME`、`KIBANA_DOCS_PASSWORD`。在 `rule-engine-web` 目录执行：

```powershell
npx playwright test tests/e2e/docs-kibana-order.spec.js --workers=1
```

该用例登录 Discover，打开保存的订单视图，分别按订单号和订单号加根流水查询，校验原始演示快照中的 56 条、48 条命中后写入两张截图。示例编译中间产物位于 `rule-engine-core/target/docs/`，最终图与清单保存在 `docs/project-usage/`。
