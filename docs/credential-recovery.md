# 天枢生产密码与凭据恢复手册

以下命令以 Docker 分离部署、两个 server 副本为例。执行前请核对本安装的目录、Compose 项目名、索引前缀和宿主机端口。

忘记控制台密码，请看[超管应急恢复](#console)。需要登录 Elasticvue，请看[个人 ES 账号开通与改密](#elasticvue)。

<a id="configuration"></a>

## 1. 先找到生效配置

登录天枢所在的 Linux 主机，在同一个 Bash 终端执行。以下命令只显示文件路径、服务名和状态。

~~~bash
cd /root/tianshu-decision-engine
SERVER_ENV=.env.server
CLIENT_ENV=.env.client
if [ -f config/.env.server ]; then SERVER_ENV=config/.env.server; fi
if [ -f config/.env.client ]; then CLIENT_ENV=config/.env.client; fi
ls -l -- "$SERVER_ENV" "$CLIENT_ENV"
docker ps --format 'table {{.Names}}\t{{.Label "com.docker.compose.project"}}\t{{.Label "com.docker.compose.service"}}\t{{.Status}}'
~~~

**怎样查一项密码。** 在仅自己可见的运维终端运行 `view -n "$SERVER_ENV"`，输入斜杠和变量名，例如 `/^ELASTICSEARCH_BOOTSTRAP_PASSWORD=`，回车定位，`:q` 退出。客户端项打开 `"$CLIENT_ENV"`。需要修改时用 `vi "$SERVER_ENV"` 或实际的 Secret 管理工具。只查看被授权的那一项，工单和截图仅保留变量名、服务名、状态码。

**怎样认出生效的那一份。** 共享布局的文件在 `config/`，外层同名文件可能只是备份。平铺布局以现场启动命令实际选用的文件为准；分机部署时，客户端 env 在 runtime 主机。若与运行情况不符，核对服务的启动参数、Compose 覆盖文件和 Secret 注入来源。环境变量或启动参数可以覆盖文件。模板 `.env.*.example` 中的公开值不作生产口令。

**查到配置值后还要验证。** env 中可能是上次部署保存的值。MySQL 和 ES 第一次初始化后各自保存账号状态，单改 env 不会改已有账号。由容器环境传入的值有变更时，应按原 Compose 项目、文件、网络覆盖和副本数重新创建相关服务；普通 restart 会沿用旧容器环境。下面以现场的分离部署举例，full 部署使用原 full 文件，并按原顺序传客户端、服务端 env。

| 你想访问哪里 | 从哪里查或设置 | 忘记后看哪节 |
|---|---|---|
| 天枢控制台 | 超管首次注册，普通用户在个人设置或账户管理改密 | [第 2 节](#console) |
| Elasticvue 网页 | ES 管理员开通的个人只读账号 | [第 3 节](#elasticvue) |
| ES 管理、引擎投递日志 | 管理员 `elastic`；服务端的 `RULE_SEARCH_*` | [第 3 节](#elasticvue) |
| MySQL、Redis、Kafka | 服务端 env 或外部托管服务的密钥管理 | [第 4 节](#infrastructure) |
| 项目、机构 OpenAPI、临时 Token、SDK runtime | 控制台的项目鉴权、客户端 env | [第 5 节](#project-auth) |
| SFTP 交件、引擎内置存储、外部 SFTP | 按使用人和用途区分四种身份 | [第 6 节](#sftp) |
| 外数、外部数据库、SSH 隧道、SMTP、演示供应商 | 上游签发方、对应控制台模块或演示绑定 | [第 7 节](#external-services) |
| 引擎加密主密钥、备份恢复 | 原部署 Secret 或独立密钥备份 | [第 8 节](#master-key) |
| 云服务器 SSH、域名、证书、NPM 管理后台 | 各自的运维账户和恢复渠道 | [第 9 节](#administration) |

<a id="console"></a>

## 2. 天枢控制台登录与超管应急恢复

### 已知旧密码，或普通用户忘记密码

- **首次部署。** 在受控入口打开天枢注册页，设置唯一超级管理员的用户名、显示名、密码，并交接到密码管理器。已经初始化的环境会保留原账号。控制台在 MySQL 中保存 BCrypt 摘要，管理员也无法查看原密码。
- **记得当前密码。** 登录后到“个人设置 → 修改密码”，输入当前密码及两次新密码，然后重新登录。此功能需要本人改密权限 `account:password-change`。
- **普通用户忘记密码。** 在登录页点“忘记密码”，通过本人已验证邮箱中的链接设置新密码。前提是启用了邮件找回、SMTP 可用、账户允许本人改密；链接需使用最新且未过期的一封。查收件箱和垃圾邮件。
- **邮箱收不到或没有自助权限。** 由有权管理该账户且具备 `account:password-reset` 权限的管理员进入“账户管理 → 目标账户 → 重置密码”。核对账户身份再确认，用户用新密码重新登录。普通的账户管理权限并不自动包含改密授权。

### 超管用户名、密码或邮箱都丢了

**操作人需要服务器运维权限。** 在第 1 节确定的原生产实例上执行下面一条。示例项目名为 `tianshu-server`，命令只在一个已有副本中签发恢复码。登录凭据实际更新发生在随后提交恢复页面时。

~~~bash
docker compose --project-name tianshu-server --env-file "$SERVER_ENV" -f docker/docker-compose.server.yml exec -T --index 1 server java -jar /app/app.jar --console-admin-recovery-code
~~~

1. 在自己的终端取得一次性恢复码。有效期 **30 分钟**，只能使用一次，再次签发会使前一个码失效。勿把恢复码贴到工单。
2. 打开 本部署的天枢登录页，点“管理员应急恢复”。输入恢复码、要使用的用户名和新密码并提交。可以设置新用户名，无需知道原用户名或接收邮件。
3. 用新账户信息登录。确认项目、规则、原授权和历史记录仍在。原超管账户 ID 得到保留，旧会话及旧恢复令牌失效。
4. 若提示服务不存在，先回到第 1 节核对原 Compose 项目和副本。若数据库连接失败，先恢复原库连接。已经投产业务的实例突然出现“首次注册”时，先确认是否误连空库。保留数据卷、业务库和原加密主密钥。

**JAR 部署。** 在使用生产 env、原主密钥及原数据库的运行目录，以原服务账号执行 `java -jar server.jar --console-admin-recovery-code`，然后按上面步骤提交。full 部署在原 full Compose 项目中对 `server` 执行同一条 Java 命令。

<a id="elasticvue"></a>

## 3. Elasticvue 与 Elasticsearch 的三种身份

| 谁在使用 | 用户名、凭据在哪里 | 忘记或需要更换 |
|---|---|---|
| 人员登录 Elasticvue 看日志 | 每人独立 ES 账户。页面预填的 `tianshu_reader` 需先由 ES 管理员建立；密码由开通者设置 | 已有账号可交互重置。新账号按下方脚本创建 |
| 管理 ES 用户和角色 | 内置用户 `elastic`。初装密码来自 `ELASTICSEARCH_BOOTSTRAP_PASSWORD`；轮换后查管理员密码库 | 由授权的 ES 运维在现有 ES 容器内运行官方重置工具，交互设新密码，再更新保管记录 |
| 天枢 server 写日志 | `RULE_SEARCH_USERNAME`、`RULE_SEARCH_PASSWORD`；默认前缀下的服务账号名为 `tianshu_logs`。也可用 `RULE_SEARCH_API_KEY` | 在 ES 轮换对应账号或 API Key 后，同步所有 server。非空 API Key 优先于用户名密码 |

**判断是否开通过。** 在天枢服务器执行下面命令，按提示输入 `elastic` 的当前密码。本例从宿主机连接 `127.0.0.1:28091`；浏览器入口是 本部署域名下的 `/es/`。`28092` 用于网页转发。

~~~bash
curl --noproxy '*' -sS -u elastic -o /dev/null -w 'HTTP %{http_code}\n' \
  http://127.0.0.1:28091/_security/user/tianshu_reader
~~~

`200` 表示用户存在，`404` 表示该用户未创建，`401` 表示此次管理员认证失败，`403` 表示当前身份没有查询该用户的权限。HTTP 000 或连接拒绝先查 ES 服务和端口。

### 首次开通个人只读账号

下面使用项目随包的 Python 客户端和四类日志索引名，只给所选前缀的日志读权限与集群监控权限。该账号可读该前缀下**全部项目**的日志正文。需要按项目隔离的人员应使用具有相应授权的天枢控制台，或由 ES 管理员单独配置更细的 ES 权限。每人选独立用户名，示例适合首次开通一个账号。

在安装根目录执行。将第一行的 `tianshu` 换成生效的 `RULE_SEARCH_INDEX_PREFIX`，默认值为 `tianshu`；第二个参数是新用户名。已有同名用户或角色时脚本停止，保留原授权。

~~~bash
python3 - tianshu tianshu_reader <<'PY'
import getpass, re, sys
sys.path.insert(0, 'docker/rule-engine-elasticsearch')
from log_replica_policy import KINDS, client

prefix, user = sys.argv[1:]
if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,62}', prefix) or not re.fullmatch(r'[A-Za-z0-9_-]{1,64}', user):
    raise SystemExit('请核对索引前缀和用户名')
url = 'http://127.0.0.1:28091'
api = client(url, 'elastic', getpass.getpass('elastic 当前密码：'))
role = user + '_log_view'
user_path, role_path = '/_security/user/' + user, '/_security/role/' + role
if api('GET', user_path, optional=True):
    raise SystemExit('用户已存在，请核对并沿用其授权')
names = [f'{prefix}-{kind}-v1-*' for kind in KINDS]
grant = {'cluster': ['monitor'], 'indices': [{'names': names, 'privileges': ['read', 'view_index_metadata', 'monitor']}]}
if api('GET', role_path, optional=True):
    raise SystemExit('同名角色已存在，请由 ES 管理员复核其授权或为新人选用独立账号名')
pw = getpass.getpass('新只读账号密码：')
if len(pw) < 12 or pw != getpass.getpass('确认新密码：'):
    raise SystemExit('新密码需至少 12 个字符且两次一致')
api('PUT', role_path, grant)
api('PUT', user_path, {'password': pw, 'roles': [role]})
if client(url, user, pw)('GET', '/_security/_authenticate')['username'] != user:
    raise SystemExit('账号身份复核失败')
print('可使用此账号登录 Elasticvue：', user)
PY
~~~

**验证。** 打开 Elasticvue，输入上面设置的个人用户名和密码，查看允许的日志索引。也可在服务器运行下列命令，看到 `200` 表示 ES 已验证该身份。

~~~bash
curl --noproxy '*' -sS -u tianshu_reader -o /dev/null -w 'HTTP %{http_code}\n' \
  http://127.0.0.1:28091/_security/_authenticate
~~~

### 已有用户忘记密码

在第 1 节选好的 env 下运行。按现场已有项目名及 Compose 覆盖执行。工具在容器内部访问 ES，未改内部端口的部署使用 `9200`。以下只改选中的账号，输入新密码时终端不回显。

~~~bash
docker compose --env-file "$SERVER_ENV" -f docker/docker-compose.elasticsearch.yml exec elasticsearch \
  /usr/share/elasticsearch/bin/elasticsearch-reset-password -u tianshu_reader -i
~~~

若忘记的是 **ES 管理员**密码，将命令中的 `-u tianshu_reader` 换成 `-u elastic`，并同步管理员保管记录和部署侧的 bootstrap 配置。若忘记的是**引擎写日志账号**，可先从 Secret 中取回原值；确需重置则指定实际服务用户名，再更新 `RULE_SEARCH_PASSWORD`，让所有 server 读取新配置。ES API Key 丢失时签发同等索引范围的新 Key，切换全部调用方并验证投递后撤销旧 Key。外部托管 ES 或身份提供商账户，交由相应管理员按其流程恢复。[Elastic 8.17 官方工具](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/reset-password.html)

**新建引擎日志账号**可使用随包的 `python3 docker/rule-engine-elasticsearch/setup_es_user.py --port 28091 --prefix tianshu --role-only`。它对已存在用户核对原服务密码，不提供覆盖遗忘密码的功能。改密后验证执行日志的“运行状态”和新产生的一笔已授权测试日志是否完成检索投递；Elasticvue 的页面打开只验证网页入口。

<a id="infrastructure"></a>

## 4. MySQL、Redis 和 Kafka

### MySQL 应用账号与 root 管理员

1. **查来源。** 服务器 env 的 `MYSQL_USERNAME`、`MYSQL_PASSWORD` 用于引擎连库，`MYSQL_ROOT_PASSWORD` 用于自建实例初始化。实际库以 `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE` 为准。外部 RDS 从云数据库管理台或 Secret 查授权账号。
2. **忘记应用密码。** 先核对密码库中的最后版本。若必须重设，由 DBA 用自己的管理身份登录原实例，在库内核对目标用户和 Host。MySQL 将同名用户的不同 Host 当作不同账号。下方 SQL 在已认证的 MySQL 管理会话中执行，前两条是只读查询。
3. **运行变更。** 对支持双密码的账号，DBA 可先保留旧密码，换完所有消费者再撤销旧密码。示例中的用户名和 Host 需替换为上一步确认的真实值，并把数据库生成的新密码直接保存至密码管理器；SQL 的返回值含秘密。
4. **同步。** 更新生效的 `MYSQL_PASSWORD`，按原配置重建两个 server、使用同一数据库的内置 SFTP 和其他采用该应用账号的作业。用新连接验证引擎能读取项目、SFTP 能查询授权，再由 DBA 撤销旧密码。此操作不需要重建 MySQL 数据卷。

~~~sql
SELECT CURRENT_USER();
SELECT User, Host FROM mysql.user WHERE User = 'rule_engine_app';
-- DBA 确认目标账号及 Host 后执行，以下示例针对已确认的 % 账号
ALTER USER 'rule_engine_app'@'%' IDENTIFIED BY RANDOM PASSWORD RETAIN CURRENT PASSWORD;
-- 调用方全部切换并验证后，另行执行下一条
-- ALTER USER 'rule_engine_app'@'%' DISCARD OLD PASSWORD;
~~~

**忘记 root。** 优先使用其他获授权的 DBA 或云数据库密码重置入口。自建实例所有管理员凭据都丢失时，先确认容器版本、实际数据挂载和可恢复备份，在维护窗口由数据库负责人按对应版本官方 Unix 恢复流程设置新密码；恢复正常启动参数后用新密码登录并同步 Secret。保留原业务库，不通过重新初始化空库恢复账号。[MySQL 8.4 管理员恢复](https://dev.mysql.com/doc/refman/8.4/en/resetting-permissions.html) · [ALTER USER 与双密码](https://dev.mysql.com/doc/refman/8.4/en/alter-user.html)

### Redis 密码

- **查找、设置。** 项目自建 Redis 使用 `REDIS_PASSWORD` 配置 `requirepass`。服务端和客户端必须连接同一实例，密码及 database 对齐。分机时分别查 server 与 runtime 的生效文件；云 Redis 使用实例账号管理。
- **遗失或轮换。** 密码库和生效配置仍在时沿用已验证的值。原值无法恢复时，在维护窗口为自建实例生成新密码，写入 Redis 启动配置及 server、runtime、其他订阅方各自的 Secret，再按原拓扑重建 Redis 与受影响的客户端。保留 Redis 数据卷；单独改一个客户端会造成认证失败。
- **验证。** 在受信主机用 `redis-cli -h 实际地址 -p 实际端口 --askpass PING`，在提示中输入密码，预期 `PONG`。再验证控制台登录、SDK 规则同步及项目推送。云 Redis 的 TLS 和 ACL 用户名以该实例为准。

### Kafka SASL 密码

- **查找、设置。** 包内 Kafka 对外 SASL 账号在服务端的 `KAFKA_USERNAME`、`KAFKA_PASSWORD`。启动脚本要求密码至少 32 位，仅允许字母、数字、下划线或短横线。首次可为 Kafka 单独使用密码管理器生成随机十六进制值。客户端认证另查 `KAFKA_SERVER_APPLICATION_JSON`、`KAFKA_SDK_APPLICATION_JSON` 或部署注入的 Spring Kafka 配置；这些字段可能含秘密。
- **恢复。** 自建 Kafka 按现网认证监听器安排维护窗口，更新 broker 凭据及实际使用 SASL 的生产者、消费者，再按原文件重建对应进程。使用包内 INTERNAL 明文监听的连接以其真实配置为准。外部托管 Kafka 用供应商的 SASL/SCRAM 或证书管理入口轮换。
- **验证。** 选用确实走 Kafka 的测试调用，检查同一执行记录的生产、消费和按真实项目归属入库。若只验证日志出现在界面，HTTP 补报可能掩盖 Kafka 密码配置错误。

<a id="project-auth"></a>

## 5. 项目、机构、SDK 和 runtime

| 凭据 | 如何查找和设置 | 忘记、轮换后怎么验证 |
|---|---|---|
| 单个项目的 Basic、API Key、HMAC | “项目管理 → 对应项目 → 鉴权”。有管理权限的人员可点“完整值”。Basic 编辑用户名和密码；API Key、HMAC 使用“重置密钥” | 先同步对应调用方。重置后原 API Key 或 HMAC Secret 立即失效，已签发的临时 Token 仍需在“Token 记录”中单独撤销 |
| 机构或全局项目鉴权 | “项目管理 → 全局项目鉴权 → 机构 → 完整值”。管理权限与原凭据授权项目范围共同限制完整值查看 | 编辑或轮换后以该机构验证一笔获准规则；开了 SFTP 的同时测试重新登录。保留原项目授权范围 |
| 临时 Bearer Token | 有权限时在项目鉴权的“Token 记录”查看，由控制台生成或用有效原凭据请求 /api/rule/auth/token | 过期重新换发；遗失且疑似泄露时撤销对应 Token。项目“兼容令牌”在对应凭据行重置，旧值立即失效 |
| 项目级 SDK 出站凭据 | 客户端 `RULE_AUTH_TYPE` 决定使用 `RULE_USERNAME/RULE_PASSWORD`、`RULE_API_KEY`、`RULE_ACCESS_KEY/RULE_HMAC_SECRET`，兼容模式使用 `RUNTIME_PROJECT_ACCESS_TOKEN` | 由原项目鉴权取回或换发，更新客户端 env/Secret 和必要的 Compose environment，验证真实项目规则同步和执行 |
| 全项目 SDK 出站签名 | server 持有 `RULE_GLOBAL_ACCESS_KEY_ID`、`RULE_GLOBAL_ACCESS_PUBLIC_KEY`；受信客户端保管同 ID 的 `RULE_GLOBAL_KEY_ID` 与 `RULE_GLOBAL_PRIVATE_KEY` | 私钥丢失先恢复客户端 Secret 备份。公钥无法推导私钥。无备份时生成新 Ed25519 密钥对，协调 server 与全部受信客户端切换，验证同步；保留原引擎加密主密钥 |
| runtime 入站访问令牌 | `SDK_ACCESS_TOKEN` 在客户端 env 中设置，Compose 映射为 `RUNTIME_ACCESS_TOKEN` | 生成新的独立随机值，更新 runtime 和每个调用 runtime 的业务方。分别验证入站调用和 runtime 向 server 同步 |

全项目 SDK 如需生成新密钥，在受信客户端空的私有目录运行下面命令。新私钥仅交付给获准的客户端；公钥和新 Key ID 给 server。启用时核对 `RULE_GLOBAL_ACCESS_ENABLED`。同一配置只给出一个活动 Key ID，按现场维护窗口协调切换。

~~~bash
KEYDIR=$(mktemp -d "$PWD/sdk-key-XXXXXXXX")
(
  set -e
  umask 077
  openssl genpkey -algorithm Ed25519 -out "$KEYDIR/private.pem"
  openssl pkey -in "$KEYDIR/private.pem" -pubout -outform DER -out "$KEYDIR/public.der"
  openssl pkcs8 -topk8 -nocrypt -in "$KEYDIR/private.pem" -outform DER -out "$KEYDIR/private.der"
  openssl base64 -A -in "$KEYDIR/public.der" -out "$KEYDIR/public.b64"
  openssl base64 -A -in "$KEYDIR/private.der" -out "$KEYDIR/private.b64"
)
~~~

<a id="sftp"></a>

## 6. SFTP 的四种身份与主机指纹

| 场景 | 用户名、密码或私钥在哪里 | 遗失后的操作 |
|---|---|---|
| 引擎节点访问内置 SFTP | 服务端 `ENGINE_SFTP_USERNAME`、`ENGINE_SFTP_PASSWORD`，SFTP 服务和 server 共用对应值 | 更新存储进程与全部 server 的生效配置，沿用原 Compose 覆盖和目录重建，保留文件卷和主机密钥。用引擎的存储连接测试验证 |
| 控制台个人上传账户 | “SFTP 管理 → 数据源配置 → 引擎内置 SFTP → 服务配置 → 上传账户”。管理员登记单行 OpenSSH 公钥，上传人持有私钥和本地私钥口令 | 丢失私钥或其口令，由上传方在可信终端生成新密钥对，管理员为原账户更换公钥。保留原账户和文件权限，用新私钥测试登录 |
| 项目或机构凭据开通 SFTP | 在原鉴权记录勾选“开通 SFTP”，点“完整值”。Basic 用原用户名/密码；API Key 用分配的 SSH 登录别名和完整 Key；HMAC 用 Access Key 和 Secret | 在原鉴权记录修改或轮换，同时更新 HTTP 调用方和 SFTP 客户端。账户变更后重新登录并核对原目录 |
| 引擎连接合作方 SFTP | 在外部 SFTP 数据源填写合作方用户名、密码或私钥及口令，并按其主机密钥配置 known_hosts | 由合作方重设密码，或授权新公钥；在天枢数据源替换相应字段。通过相应审批，再测试目录读取和单个授权文件 |

**主机指纹** `ENGINE_SFTP_HOST_FINGERPRINT` 用来验证连接的是哪台存储服务器。指纹来自受信 SFTP 服务的启动日志，原主机私钥随 SFTP 数据卷保管。指纹突然改变时先与存储负责人核对主机及数据卷；只有确认合法换钥后才向全体用户分发新指纹。示例宿主机发布端口为 `28090`，如经 NPM Streams 对外提供服务，合作方填写实际对外 TCP 端口。

<a id="external-services"></a>

## 7. 外部数据源、邮件和演示供应商

**外数 API、外部数据库、SSH 隧道。** 进入对应的外数管理、数据库管理、SFTP 管理，按项目查找数据源及接口。先查供应商或 DBA 交付的 Secret，再核对天枢保存的是数据源默认鉴权、接口覆盖、请求头/回调认证，还是数据库和 SSH 隧道两套凭据。已保存的秘密在页面通常只显示“已设置”。在上游创建或轮换后，编辑对应字段；留空保留，有输入才替换，提供“清除”勾选的字段要显式操作。按页面完成草稿、提交和审批，用“测试连接”或已授权的只读样例调用验证。离线迁移的项目合集不包含源环境密钥，导入后按目标环境重新绑定。

**SMTP 和邮件找回。** 到“系统配置 → 通知邮箱”，核对通知邮箱账号、SMTP 主机、端口、TLS 模式。到邮箱服务商签发新的 SMTP 授权码，在表单替换、发送测试邮件并实际查收，然后提交审批。留空会保留旧授权码。旧部署的 `CONSOLE_SMTP_USERNAME`、`CONSOLE_SMTP_PASSWORD` 等属于迁移缺省；页面显示被环境覆盖时，修改对应的显式覆盖来源。再核对可信 `CONSOLE_MAIL_BASE_URL` 和登录与安全中的找回开关，以测试账号完成一次邮件找回。SMTP 故障期间，超管仍可使用第 2 节的服务器恢复码。

**衡枢模拟供应商和演示项目。** 独立供应商每个机构有自己的 HTTP 凭据、上传与读取 SFTP 账号、签名材料，默认演示机构另有业务库只读账号。在供应商部署主机上，获授权的管理员使用交付的 `/app/export-bindings` 为指定机构导出绑定。下面以 `demo` 为例，将结果写到新的私有目录，避免在终端显示。绑定文件含私钥，只发放对方需要的字段。

~~~bash
BINDING_DIR=$(mktemp -d "$PWD/supplier-binding-XXXXXXXX")
(
  umask 077
  docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier \
    -f docker/docker-compose.hengshu-supplier.yml exec -T hengshu-supplier \
    /app/export-bindings demo > "$BINDING_DIR/demo.json"
)
~~~

若使用项目的 example-data profile，首次导入会生成安装专属的 API、SFTP 和供应商凭据，保存在安装凭据卷与供应商运行卷。恢复时保留原卷和对应主密钥；重跑导入会复用原凭据。独立供应商还应保留含原机构密钥、数据库密码及 SSH 主机私钥的 `supplier-state` 卷。恢复后核对同一机构、原 SSH 指纹、接口签名及只读业务库访问。

<a id="master-key"></a>

## 8. 引擎加密主密钥与灾难恢复

**`RULE_AUTH_MASTER_KEY` 是既有密文的解密材料。** 首次部署设置本站独立、至少 32 字符的随机秘密，安全保管原值；所有 server 副本使用相同值。受保护的项目凭据、外部数据源秘密、历史敏感载荷等依赖它。控制台登录密码采用 BCrypt，超管恢复码通过第 2 节独立办理。

| 情况 | 恢复动作 |
|---|---|
| 配置文件遗失，但 Secret 或原部署备份仍在 | 由密钥保管人恢复对应环境、对应版本的原值。核对同组 server 的部署 Secret 版本。先在隔离恢复环境用配套数据库验证一条已知凭据能正常使用 |
| 新版启动报未知密钥或密文损坏 | 暂停继续切换，核对是否误用了示例值、其他环境密钥或错误数据库备份。回到可验证的原密钥和对应数据集；保留故障现场、备份及原卷 |
| 所有原密钥副本都遗失 | 无法从 MySQL 密文、用户名或超管恢复码推导原密钥。先穷尽授权的密钥托管和备份渠道；最终不可恢复时，按灾难恢复项目评估历史数据损失，逐项从上游重新签发、重新绑定并验证。单纯设置新值不能恢复历史密文，旧数据校验也可能阻止启动 |

备份需成套登记原 MySQL 备份及恢复点、同版本的主密钥引用、分机 env/Secret、全项目 SDK 密钥对、SFTP 文件卷与主机密钥、可选供应商各卷。密码管理器记录环境、用途、归属人、最后轮换日期和依赖方，交接文档记录引用。演练时使用隔离数据库，核对内容校验、超管登录、原项目凭据真实调用、历史加密字段可读、SFTP 指纹与文件可用。

<a id="administration"></a>

## 9. 域名、NPM、SSH 与证书归谁恢复

| 入口 | 去哪里设置或恢复 |
|---|---|
| Nginx Proxy Manager 管理后台 | 使用 NPM 自身管理员邮箱及密码；已登录时在用户资料更新密码。有第二位 NPM 管理员时由其在用户管理中重置目标账号。唯一管理员失去访问时，由 NPM 实例负责人核对其镜像版本、原数据库及备份，通过该版本支持的管理或恢复流程处理，并验证原 Proxy Host、Streams 和证书仍在。首次初始化变量仅按对应版本的初始化条件生效。[NPM 官方配置](https://nginxproxymanager.com/advanced-config/) |
| NPM Access List / 浏览器先弹出的 HTTP Basic 认证 | 只有该 Proxy Host 配置了访问列表时才有这一层。由 NPM 管理员在对应 Access List 的授权用户处设置新密码，保存并用获授权账号访问。进入 Elasticvue 后，页面的登录表单仍使用个人 ES 账号 |
| Linux、云服务器 SSH 与云控制台 | 查部署方的 SSH 私钥、私钥口令或密码管理器。已授权的另一位系统管理员可重新登记新公钥；失去全部 SSH 管理入口时，主机所有者走云厂商的控制台身份验证与实例恢复流程。区分云账户 MFA、Linux 登录和 MySQL root |
| 域名、DNS API、HTTPS 证书 | 域名和 DNS 登录由注册商或 DNS 服务商恢复；DNS API Token 在原服务商重新签发并更新证书挑战配置。证书和私钥由 NPM/证书管理系统保管，私钥丢失从受保护备份恢复或重新签发并视情况吊销旧证书。验证 HTTPS 与续签 |
| ClamD 扫描服务 | 本项目的 ClamD TCP 服务没有应用登录密码，限制在可信网络。出现扫描连接失败时核对服务状态、可达地址、端口及病毒库 |

<a id="verification"></a>

## 10. 改完后怎么验收

1. **人员登录。** 用新凭据通过实际页面或客户端登录。超管核对原项目和权限，ES 读者查看一个已授权日志索引，机构 SFTP 核对原目录及读写范围。
2. **机器调用。** 核对两个 server、副本外的 SFTP、SDK runtime 和外部调用方，分别验证受影响的路径。Redis 看规则同步，Kafka 看真实消费，ES 看新日志已投递，SMTP 看邮件实际到达。
3. **回收旧凭据。** 等合法调用方切换完毕，按凭据类型撤销旧 Token、日志 API Key 或 MySQL 临时保留的旧密码。疑似泄露时同步核对访问审计。保留原数据卷和可恢复备份。
4. **记录。** 工单只记变更时间、账号或密钥 ID、受影响服务、验证结果及密钥库引用。生产上签发恢复码、重置账号、轮换服务密码都属于实际变更，需由该系统的授权运维执行。
