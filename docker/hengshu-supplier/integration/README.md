# 衡枢真信项目接入

本目录适配源项目 ZIP 的 SHA-256 为 `116ec62597935fb080fea3d28e61191a60b0a81dd0450e21e04d3f876e0192c1`。从该基线重建的项目包统一使用七参 `scoreByBadRatePdo`。主 A 卡的 PMML 和七个模型输入沿用原定义。标准分使用基准坏账率 0.1、基准分 600、PDO 50、变化倍数 2、ASC。

## 重建与核对

以下命令均在解压后的交付包根目录运行。重建工具使用 Python 3.9 或以上版本，`source/` 内是原生产五参基线。

```bash
python3 docker/hengshu-supplier/integration/build_project.py source/HENGSHUCREDIT.zip production
python3 docker/hengshu-supplier/integration/build_project.py source/HENGSHUCREDIT.zip fresh --fresh
python3 docker/hengshu-supplier/integration/check_project.py source/HENGSHUCREDIT.zip source/hengshu-credit-and-supplier-pdo5.project-set.zip production fresh
```

每个输出目录包含独立函数升级包 `scoreByBadRatePdo-7.zip`、独立资源包 `HENGSHUCREDIT.zip`、带发布恢复步骤与三条原样例名单的项目合集 `hengshu-supplier.project-set.zip` 和各自的 SHA-256。检查程序逐项读取组件摘要、引用目标、主模型二进制、旧断言、名单和新旧主 A 卡的评分参数，并重复构建比较 ZIP 字节。

如需用本仓库的实际 Java 调用器复验，先在当前机器完成后端 Maven 测试，确保生成本机的 Surefire classpath。启动供应商并完成样例交件、生成绑定后，在仓库根目录执行以下命令，将 HTTP 地址替换为现场映射地址。它逐条执行八个外数接口的固定用例，覆盖收到收费回执后中断并在第二个引擎实例恢复、取报失败及评分失败。测试使用真实 HTTP、鉴权、QL 脚本及轮询，测试计费适配器按次记录。正式账单金额需通过部署的引擎账单页面另行核对。

```bash
read -r member_digest _ < fresh/HENGSHUCREDIT.zip.sha256
python3 docker/hengshu-supplier/integration/check_engine.py fresh/HENGSHUCREDIT.zip "private/transfer/${member_digest}.json" http://127.0.0.1:28084
```

## 全新环境

1. 让供应商与所有引擎 server 位于同一可达网络。模拟机构 `demo` 默认补齐 `samples/authorization.pdf` 与 `samples/guarantee.pdf`。其他机构或关闭 `SUPPLIER_DEMO_MATERIALS` 后按供应商部署说明通过 SFTP 手工交件。从引擎侧检查 HTTP、SFTP 及 SQL 可达性。
2. 用下面的命令从本套安装生成私有绑定。将最后一级 `transfer` 目录以只读方式挂到**每个 server** 的 `/run/secrets/tianshu-transfer`。绑定名取自内层 `HENGSHUCREDIT.zip` 的 SHA-256。挂载文件需允许 server 进程账号读取。已存在的绑定可在相同目录重复生成，脚本保留该子包原有入站 API Key。

```bash
umask 077
mkdir -p private
docker compose --env-file docker/hengshu-supplier/deploy.env -f docker/docker-compose.hengshu-supplier.yml exec -T hengshu-supplier /app/export-bindings demo > private/supplier.json
python3 docker/hengshu-supplier/integration/bind_project.py fresh/HENGSHUCREDIT.zip private/supplier.json private/transfer
```

3. 在配置迁移界面上传七参**项目合集**。目标库仍为五参时，勾选更新已有函数后重新预检，核对差异再导入。预检应识别 `HENGSHUCREDIT`、已关联安装凭据和三个名单样例。完成导入后，按页面的依赖顺序执行草稿回归、提交、审批与发布。核对模型固定输出和规则固定用例的原始预期。
4. 项目 HTTP 调用方使用本安装绑定的 `PROJECT:2 → CREDIT_HTTP → secret`，请求头沿用 `X-Rule-Api-Key`。机构上传账号、私钥、SQL 密码和绑定文件只保留在安装现场。

## 已有生产五参项目

已部署独立供应商、需要将现有项目的 MySQL、SFTP 和外数账号一起切换时，使用[已有项目供应商切换说明](切换已有项目的供应商.md)。生成该用途的项目合集可在 `build_project.py` 命令后追加 `--supplier-cutover`。

只升级 PDO 时，在「离线迁移」上传 `scoreByBadRatePdo-7.zip`，目标范围选「全局」，勾选更新已有函数，重新预检并确认导入。用函数详情核对原 ID 和七个参数，再回归主 A 卡。更新整个项目时，可上传 `hengshu-supplier.project-set.zip`，首次预检后为 `HENGSHUCREDIT` 勾选「更新已有项目」，显式选择现场项目，重新预检并核对更新清单。需要逐字段合并现场定制配置时，也可按以下流程生成差异清单。将部署时导出的 `private-supplier/demo.json` 转成本项目的外数连接配置，保管生成文件。接着传入**现场导出的当前项目资源包**和此前成功导入记录里的 `resourceIdMapping`，生成供复核的字段清单。

```bash
umask 077
python3 docker/hengshu-supplier/integration/bind_project.py production/HENGSHUCREDIT.zip private-supplier/demo.json private/transfer
python3 docker/hengshu-supplier/integration/prepare_existing.py source/HENGSHUCREDIT.zip production/HENGSHUCREDIT.zip site-current.zip import-id-mapping.json review.json
```

1. 在迁移日志打开上一次成功的衡枢项目导入结果，取 `resourceIdMapping` 对象，保存为 `import-id-mapping.json`。例如 `"PROJECT:2"` 填**本现场实际目标项目 ID**。没有旧日志时，逐项选中已确认的本项目资源，记录类型与真实 ID。工具校验编码、项目归属和引用，输入清单不确定时保留待映射项。保留当前导出包、已生效资源版本号、规则发布修订和固定用例快照。
2. 先处理 `action=CREATE` 的 4 个项目输入变量和 2 个结果变量。使用清单中的定义和用例创建草稿并审批生效。四个输入变量在项目中保持空默认值。两项派生变量使用目标项目 `pboc_report` 的 ID 和目标 `objGet` 函数 ID。
3. 将生效后的 6 个目标变量 ID 对应填入 `VARIABLE:80` 至 `VARIABLE:85`，再次导出该目标项目并重新生成清单。检查 `pending` 与 `conflicts`。自定义 SQL、执行链或固定用例与源包不一致时，清单显示现场值与建议值，由现场逐项合并。已存在的规则输入、OpenAPI 映射、主模型、版本绑定和现场附加资源均保留。
4. 按 `targetKey` 打开对应资源，通过草稿、提交、审批依次应用数据源、接口、变量、规则修改。用生成的私有绑定填写八个数据源的 `baseUrl/authConfig` 及 MULTI、FRAUD 的 `authApiConfig`。人行数据源选 TOKEN_API，API 选择继承，清理旧 Digest 脚本及其旧秘密配置。数据库的主机、端口、库名、只读用户及 JDBC URL 一并更新。SFTP 在现有资源 ID 上更新主机、端口、报告用户、密码和完整 known_hosts，保持严格主机校验。已有项目的 `CREDIT_HTTP` 入站凭据沿用现场原值。
5. 应用固定用例的入参及预期差异。规则变更清单给出新增的四项输入以及已按实际变量 ID 绑定的 OpenAPI BODY 映射。先重新发布 `ZXZR` 和 `WL_ZXZR`，再回归、发布三条调用方授信规则。用目标 ID 复核主模型固定版本及实验的规则归属，核对 `NBQZ` PASS、授信输出、白名单样例和 30/70 额度分流。保存规则实际修订和回归证据。需要回退时按所留版本先恢复调用链依赖及配置，再回归并发布原修订，保留项目、受理单、账单及项目入站密钥。

### 授信流程与脚本

三条授信流程按基础准入与反欺诈、多头与收入、评分与征信、授信定价组织动作。普通和加额流程中，上一阶段已拒绝时会跳过后续准入与定价，继续生成贷后四项结果。白名单流程保留命中后继续定价的策略。加额版在图上分别展示额度清零、通过件加额和保留结论的分支。

已有项目清单中的 `/content/modelJson/@json` 是完整的可视化流程，包含执行动作、画布节点及连线。工具比对现场图，并按已确认的现场规则、变量、主模型及其冻结输出生成建议。若现场改过图或冻结版本无法确认，清单会列出冲突，保留现场流程供人工合并。贷后复核 QL 规则单独列出脚本文本变更。

## 征信材料与计费验收

调用方需传原有 `request_id`、`name`、`idcard_no`、`mobile_no` 和以下字段。合成文件地址只写入固定测试样本。

| 输入 | 固定测试样本 |
| --- | --- |
| live_photo_url | http://hengshu-supplier:28084/fixtures/live.jpg |
| id_photo_url | http://hengshu-supplier:28084/fixtures/id.jpg |
| authorization_path | samples/authorization.pdf |
| guarantee_path | samples/guarantee.pdf |

如需指定照片内容版本，调用方在现有 `live_photo_url` 或 `id_photo_url` 末尾追加 `#sha256=<文件的64位十六进制SHA-256>`。服务端按原地址读取照片并校验实际字节的摘要。同一请求号和同一无摘要 URL 重试时，只复用首单；即使远端 URL 内容后来变化，也不会重新受理。替换照片时使用新请求号，并填写新照片的摘要。

人行第 1 步通过原生 TOKEN_API 请求 `POST /pboc/auth`，机构 Basic 凭据放在换令牌请求头。后续步骤使用短期 Bearer 令牌。执行链按顺序提交申请、轮询状态、重读同一收费回执、轮询报告、提交模型评分。计费条件只读取 `receipt.response.body.billable`。未查得时跳过报告和评分，最终响应仍有兼容 SFTP 路径。两个派生变量从同一报告文件读取顶层 `score` 和 `modelVersion`。

| 请求号 | 业务结果 | 单次引擎应计费 |
| --- | --- | --- |
| DEMO-PBOC-PASS | 评分 700 | 0.40 |
| DEMO-PBOC-LATE | 评分 665 | 0.40 |
| DEMO-PBOC-EDGE、DEMO-PBOC-REJECT | 坏账标志 1，评分 460 | 0.40 |
| DEMO-PBOC-NULL | 已查得，坏账标志缺失，评分为空 | 0.40 |
| DEMO-PBOC-FREE | 已查得，评分 700 | 0 |
| DEMO-PBOC-NO-HIT | 未查得，报告和评分均为空 | 0.40 |
| DEMO-PBOC-NO-HIT-FREE | 未查得，报告和评分均为空 | 0 |
| DEMO-PBOC-BILLED-FAIL、DEMO-PBOC-SCORE-FAIL | 分别在取报告、评分阶段失败，保留收费回执 | 0.40 |

错误终态不自动变为成功。若样本在交件前被调用，先完成材料上传，再使用带相同场景前缀的新请求号验收。同一受理单的回执在供应商侧唯一；现场引擎按同一次逻辑调用的断点恢复并核对收费，跨逻辑调用另核对业务请求号、受理号、回执 ID 和原账单。
