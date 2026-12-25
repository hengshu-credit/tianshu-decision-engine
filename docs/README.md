# 天枢决策引擎前端操作手册

[操作手册首页](index.html)按控制台顺序提供 21 个一级入口。点击模块卡片可直接查看操作步骤。授信演示使用衡枢真信（`HENGSHUCREDIT`）和配套模拟供应商。九类设计器与部分管理页另用教学样例，截图来源见[采集清单](project-usage/capture-manifest.json)。

## 跟做一笔授信

1. 在隔离环境按[部署教程](deployment.html#credit-demo)选择衡枢真信，执行独立的演示导入步骤。已有项目可直接核对授权。
2. 在[规则测试](index.html#credit-test)中直接载入 PASS 用例核对授信额度、期数、定价和两项评分，再切换 EARLY 与 LATE 检查不同拒绝分支。在[Java 与 HTTP 接入指南](java-service-integration.html#example)中用 `CREDIT_HTTP` 分别验证正常授信和法院拒绝。两种入口的请求结构与结果层级见[执行模式对照](java-service-integration.html#mode)。
3. 按本次流水查看调用与费用，核对[征信取件](index.html#sftp)和主 A 卡。用 [AI 工作台](index.html#assistant)辅助复核，整理到[台账记录](ledger-records.md)。平台结果码映射见[系统配置](system-settings.md)。

## 离线部署清单

目标机完全断网时，请先按[断网交付与验收](offline-deployment.md)制作同版镜像目录，再使用 DEPLOY.html 下载不含凭据的镜像清单、导入并核对。

从首页「部署与接入」进入[离线部署清单](deployment.html#deployment-selector)。也可以在部署教程顶部点击「离线部署清单」。选择需要在本机运行的服务，即可查看目录、挂载、配置模板和逐项命令。使用外部依赖时保留「外部已有」。浏览器会自动记住部署方式、项目名、安装目录、服务选择和两份环境文件的普通配置。再次打开时自动恢复，点击「恢复默认」可清除本地记录。

新安装默认使用统一 Compose 项目 `tianshu`。在「环境配置」中选择服务、核对必填项，按需生成 32 位随机编码。批量填充会分别生成每个新凭据，并保留已填写的值。下载 `compose.yaml`、`env.server` 和可选的 `env.client`，再按「部署步骤」放到指定位置。密码、令牌、密钥和可能含凭据的 Kafka JSON 仅留在当前页面及你导出的环境文件中，请妥善保管。保留原 docker 目录结构。旧安装选择「分项目」核对原命令，日常升级不改变项目归属。详见[部署教程](deployment-quickstart.md#新安装使用统一项目)。

在「本机服务」中选择全部或单个组件，可复制运行状态、CPU 和内存用量、最近日志或实时跟踪命令。按实际配置选择安装根目录或 `config/`。启动、停止和重启命令仅可为单个本机服务生成，外部服务请到对应平台查看。

点击「下载离线版」保存为 `DEPLOY.html`，或[单独打开清单](deployment-selector.html)。在线手册使用通用包名，操作时请替换为实际 ZIP 文件名。随发布包提供的清单已预填本版文件名。

## 本地预览

在仓库根目录执行：

```powershell
python -m http.server 4173 --directory docs
```

然后打开 <http://localhost:4173/>。直接双击 HTML 也能阅读，但本地 HTTP 服务更接近 GitHub Pages 的资源路径。

## GitHub Pages

`.github/workflows/pages.yml` 在 `master` 分支的推送通过 CI 后，将该提交的整个 `docs/` 目录发布到 GitHub Pages。部署完成后访问：

<https://hengshu-credit.github.io/tianshu-decision-engine/>

部署参数与教程见 [部署教程](deployment.html)；Server API 和 Java SDK 接入见 [Java 服务接入](java-service-integration.html)。

查找生产凭据、开通 Kibana Discover 账号或恢复控制台超级管理员，请查阅[生产密码与凭据恢复手册](credential-recovery.html)（[Markdown 版](credential-recovery.md)）。

在 Kibana Discover 用订单号查询同一笔授信的执行与调用记录，见 [CREDIT_ADMISSION 订单历史示例](kibana-order-history.html)（[Markdown 版](kibana-order-history.md)）。

工作流使用 GitHub Actions 作为 Pages 构建来源，不需要额外安装 Node.js 或文档生成器。

运行 `npm --prefix rule-engine-web run docs:screenshots` 可重建当前前端与九种规则的独立示例图。设置本地演示服务和授权账号后，同一命令还会通过真实控制台采集授信规则、配套资源及历史订单。Kibana 的两张图由独立的 Discover 浏览器用例生成。参数、分组和截图来源见[系统截图复现](../scripts/docs/README.md)与[采集清单](project-usage/capture-manifest.json)。

