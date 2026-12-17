# 天枢决策引擎前端操作手册

开发人员请阅[源码导读与二次开发](source-guide.md)，从可单步运行的决策表示例进入前后端调用链。

`index.html` 是面向业务配置人员的前端控制台操作手册，复用 `docs/project-usage/` 下的真实页面截图，不依赖外部 CDN。当前页面按 17 个一级入口整理，重点展示九类规则的设计器与表达式追踪树、外数供应商/API/调用追踪、分流实验/分流追踪树，以及审批、离线迁移和账户权限。功能演示图统一按 2560 × 1440（2K）视口采集。

## 离线部署清单

从首页「部署与接入」进入[离线部署清单](deployment.html#deployment-selector)。也可以在部署教程顶部点击「离线部署清单」。选择需要在本机运行的服务，即可查看目录、挂载、配置模板和逐项命令。使用外部依赖时保留「外部已有」。浏览器会自动记住部署方式、项目名、安装目录、服务选择和两份环境文件的普通配置。再次打开时自动恢复，点击「恢复默认」可清除本地记录。

新安装默认使用统一 Compose 项目 `tianshu`。在「环境配置」中选择服务、核对必填项，按需生成 32 位随机编码。批量填充会分别生成每个新凭据，并保留已填写的值。下载 `compose.yaml`、`env.server` 和可选的 `env.client`，再按「部署步骤」放到指定位置。密码、令牌、密钥和可能含凭据的 Kafka JSON 仅留在当前页面及你导出的环境文件中，请妥善保管。保留原 docker 目录结构。旧安装选择「分项目」核对原命令，日常升级不改变项目归属。详见[部署教程](deployment-quickstart.md#新安装使用统一项目)。

在「本机服务」中选择全部或单个组件，可复制运行状态、CPU 和内存用量、最近日志或实时跟踪命令。按实际配置选择安装根目录或 `config/`。启动、停止和重启命令仅可为单个本机服务生成，外部服务请到对应平台查看。

点击「下载离线版」保存为 `DEPLOY.html`，或[单独打开清单](deployment-selector.html)。在线手册使用通用包名，操作时请替换为实际 ZIP 文件名。随发布包提供的清单已预填本版文件名。

## 本地预览

新增台账功能的文章、版本、时间线、素材权限与安全检测配置见 [台账记录](ledger-records.md)。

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

