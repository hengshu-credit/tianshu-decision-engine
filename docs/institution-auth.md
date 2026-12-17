# 全局项目鉴权

打开 **项目管理 → 全局项目鉴权**，选择机构并新增凭据，或编辑已有凭据。每个真实项目行上的「鉴权」用于管理该项目自己的凭据。合作机构可以独立于项目，也可关联同一个管理项目。每条全局项目凭据分别设置认证方式、项目访问范围、限流、启停和 SFTP 登录。

| 项目访问范围 | 可执行的规则和分流实验 |
| --- | --- |
| 仅全局（默认） | 已发布的全局规则、已启用的全局实验 |
| 全局及指定项目 | 全局资源及所选启用项目的可执行资源，可选择多个项目 |
| 全局及全部项目 | 全局资源及所有启用项目的可执行资源，包含之后新增、启用的项目 |

项目授权关联真实项目 ID。**管理归属项目**只用于归类。历史凭据升级后统一为「仅全局」，包括已经填写管理归属项目的凭据。API 创建或编辑凭据时使用 `projectAccessMode`（`GLOBAL_ONLY`、`SELECTED`、`ALL`）和 `accessProjectIds`；选择指定项目时提交非空 ID 列表。旧调用方编辑时省略两个字段即可保留现有授权。

| 类型 | 规则、实验 HTTP 认证 | 显式开通后的 SFTP 登录 |
| --- | --- | --- |
| Basic | HTTP Basic 用户名、密码 | 同一用户名和密码 |
| API Key | 按配置传入接口密钥，默认请求头 X-Rule-Api-Key | 控制台分配的 SFTP 登录名，密码为同一 API Key |
| HMAC-SHA256 | 使用 Access Key、时间戳、nonce、请求签名 | 用户名为同一 Access Key，密码为原 Secret；SSH 加密传输 |

OpenAPI 契约同样按规则实际归属检查授权；还需该规则已启用并发布开放接口，并传入与实际凭据对应的 X-Auth-Code。执行项目资源时，日志、计费、历史和依赖按本次具体执行项目处理。即使同一凭据获准访问 P 和 Q，P 的规则也不能跨到 Q 读取私有依赖。

**全部项目引擎客户端**使用部署级 Ed25519 密钥。server 配置 `RULE_GLOBAL_ACCESS_ENABLED`、`RULE_GLOBAL_ACCESS_KEY_ID` 和 `RULE_GLOBAL_ACCESS_PUBLIC_KEY`，受信任客户端配置 `RULE_AUTH_TYPE=GLOBAL_KEY`、匹配的 `RULE_GLOBAL_KEY_ID` 及 `RULE_GLOBAL_PRIVATE_KEY`。私钥由客户端保管。机构的「全局及全部项目」授权适用于正式执行接口；SDK 全量规则、函数同步使用专用客户端密钥。[Java 客户端接入](java-service-integration.md)

正式执行入口为 `POST /api/rule/sync/execute/{ruleCode}` 和 `POST /api/rule/runtime/experiment/execute/{experimentCode}`。机构还可在 `POST /api/rule/auth/token` 使用原凭据换发短期 HTTP Bearer Token。SFTP 客户端直接登录，无需调用换票接口。SFTP 同一监听端口要求已开通的登录名唯一，Basic 用户名与 HMAC Access Key 应分别分配。

**调用与订单归属。** 查单和续跑同时校验原始凭据及当前授权。收回某个项目的授权后，该凭据与先前签发的有效 Bearer Token 均不能再查询、接管或续跑该项目的订单。不同机构或不同凭据使用相同进件号时分别建立订单。SFTP 交件目录始终由机构及凭据 ID 隔离。

**管理权限。** 查看脱敏列表需要 `institution-auth:view`。新增、编辑、删除、查看完整值、轮换和启停分别使用同一模块的 `create`、`edit`、`delete`、`reveal`、`rotate` 和 `status` 权限，并要求全局可编辑。指定项目需要逐项目的 `project-auth:grant`，授予全部项目需要全局与全部项目均持有该权限。修改时检查原范围与新范围，查看完整值、轮换、启停和删除也会检查原范围。只有明确开通 SFTP 的凭据可以上传文件。[SFTP 登录与目录说明](institution-sftp.md)

**账户与角色委派。** 受托管理员只能在其管理范围内分配自己持有的权限，不能调整本人授权、修改本人所属角色或代管唯一超管的密码、邮箱与凭据。角色可在全部项目复用，编辑时还会核对原有权限、拟授权限及受影响的成员。管理员修改既有账户的找回邮箱需要密码重置权限，新邮箱由本人重新验证。兼容项目令牌只轮换密钥，停用状态不会改变。

**调用结果。** 开放接口订单通过通用接口查询时，业务结果使用受理时的响应模板和字段映射。记录轨迹与返回轨迹分别生效。旧订单若缺少随单响应契约，通用入口不返回原始快照，仍可使用有效的原 HTTP 回执核实。对外实验调用通过实验追踪号查询和恢复，仅返回生产业务结果及必要状态。分组的解析参数、轨迹、测试结果和子单详情留在服务端。使用这些字段的客户端需先调整。

**升级顺序。** 先备份 MySQL，并保留原主密钥、SFTP 数据卷与主机密钥。正常发布新版 server，启动时会自动升级表结构，再把同版 server.jar 更新到存储主机的 SFTP_SERVER_JAR 稳定路径并重建 SFTP 服务。将新版控制台 dist 与 server 配套部署；多副本场景在各节点均完成升级后向机构发放新凭据。下列命令沿用平铺安装示例；如已有网络覆盖，追加原先的 -f 参数。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml up -d --no-deps --force-recreate --wait sftp
~~~
