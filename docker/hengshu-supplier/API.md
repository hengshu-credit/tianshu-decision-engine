# 衡枢供应商 HTTP 接口

容器服务名为 `hengshu-supplier`，HTTP 端口 28084。输出为 JSON。示例使用合成数据；受理单和凭据按机构隔离。内网外接入时使用受保护链路或 HTTPS 网关。

## 普通外数

七个数据查询端点均接受 POST，原始业务 JSON 包含字符串 `name`、`idcard_no`、`mobile_no` 和 `request_id`。用 `X-Supplier-Tenant` 指定机构，省略时使用 `demo`。查询使用相同 `Idempotency-Key`、机构、API 和业务输入会返回同一 `X-Supplier-Receipt` 回执；同键改参返回冲突。

| 衡枢真信 API | 路径 | 调用方式 | 主要结果字段 |
| --- | --- | --- | --- |
| HS_API_COURT | /data/court | Basic，账号 court_client | court.dishonest、court.enforced |
| HS_API_BLACK | /data/black | 固定 Bearer Token | hitLevel |
| HS_API_OVERDUE | /data/late | X-Supplier-Key | statistics.history_max_days |
| HS_INCOME | /data/income | POST /oauth/token，以 client_credentials 换取短期 Bearer | payroll.monthlyIncome |
| HS_CREDIT | /data/credit | POST /credit/login，以账号密码换取 Cookie | creditRecord.rating |
| HS_API_MULTI | /data/multi | HMAC-SHA256，时间戳、随机数和请求签名 | months.m1、m3、m6、m12 |
| HS_API_FRAUD | /data/fraud | 供应商公钥加密业务 JSON，机构私钥签名，服务端先验签再解密 | risk.fraudScore |

加密/签名封装的机构、请求号、时间戳、随机数和密文摘要共同参与验签。私钥和明文业务体均不进入公开迁移包。实际可复用的请求签名脚本随项目提供，独立 HTTP 示例见 `tests/check_ordinary.py`。

## 人行模拟征信

1. **鉴权**。向 `POST /pboc/auth` 发送 HTTP Basic。使用本机构导出的 `pboc_username`、`pboc`。成功同步返回 `access_token`、`token_type=Bearer`、`expires_in=300`（秒）。后续请求在 Authorization 头传 Bearer token。
2. **申请**。两份文件先用机构 SFTP 账号交件。向 `POST /pboc/apply` 发送下方 JSON。同步返回 `{"code":"ACCEPTED","serial":"…"}`，后台才开始提取材料。业务请求号在机构内唯一，重复请求返回原受理号；参数变化返回 HTTP 409。可附带 `live_photo_sha256`、`id_photo_sha256`、`authorization_sha256`、`guarantee_sha256` 固定客户端认可的文件内容。
3. **状态与计费**。轮询 `GET /pboc/status?serial=受理号`。处理中返回 PENDING。材料校验完毕返回 READY、`reportFound`、`billable` 和 `receiptId`。终态收费结果已持久化。包内天枢配置再读取一次相同终态回执作为非轮询计费点。材料错误返回 ERROR 和原因，结束流程。持有原机构凭据可用 `GET /pboc/status?request_id=原请求号` 对账，包括提交响应在网络中丢失的情况。
4. **报告**。查得报告时轮询 `GET /pboc/report?serial=受理号`。首次请求启动交付等待，PENDING 表示报告还在生成，READY 返回 `serial`、`reportId`、字符串 `reportVersion` 和结构化 `report`，REPORT_FAILED 结束取报。未查得时跳过第 4、5 步，终态回执中已有只读 SFTP 结果路径。
5. **评分**。向 `POST /model/score` 提交第 4 步原样返回的 `serial`、`reportId`、`reportVersion`、`report`，另加 `modelVersion="PBOC_DEMO_V1"`。服务端复核报告内容、归属和版本，再同步返回 `score`、`modelVersion`、`missingFields` 和可读的 SFTP `report_path`。已查得但缺少特征时保留空分和缺失字段清单。

~~~json
{
  "request_id": "DEMO-PBOC-PASS-001",
  "name": "合成申请人",
  "idcard_no": "SYNTHETIC-001",
  "mobile_no": "DEMO-TEL-001",
  "live_photo_url": "http://hengshu-supplier:28084/fixtures/live.jpg",
  "id_photo_url": "http://hengshu-supplier:28084/fixtures/id.jpg",
  "authorization_path": "samples/authorization.pdf",
  "guarantee_path": "samples/guarantee.pdf"
}
~~~

PDF 路径相对于本机构的 `/inbox`。申请中提交 URL 与文件名，后台实际读取图片和两份不同内容的 PDF，并保存每份材料的长度和摘要。可将照片内容版本写在 URL 末尾，例如 `#sha256=<64位十六进制摘要>`；供应商去掉片段发起 GET，并核对下载内容。无摘要的相同 URL 重提复用第一次受理的材料快照。材料有变动时应使用新的进件号及版本化引用。缺件、无法读取或摘要校验失败均有可查的错误终态。相同机构在服务重建后可重新鉴权、按原受理号继续。

模型制品 `src/main/resources/pboc-model-v1.json` 随镜像加载。合成报告的最大逾期天数、逾期账户数和坏账标志三个特征决定独立征信分；既有主 A 卡使用自己的模型及 PDO 参数。取报告或评分失败时仍可按受理号查询第 3 步已确认的收费事实。天枢旧版本按原逻辑调用去重；提交是否发出不明而引擎转人工时，先按原业务请求号查单。
