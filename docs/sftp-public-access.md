# 天枢 SFTP 公网接入

外部上传方使用 SSH/SFTP 客户端连接“域名 + TCP 端口”。例如 `sftp.hengshucredit.com:2222`。域名仅为示例，需解析到实际的公网入口。天枢 Web 和 Kibana Discover 可以继续使用原来的 HTTPS 域名和路径。

## 在天枢网页中管理文件

登录控制台，进入 **SFTP 管理 → 文件管理**，或在数据源行点击 **浏览文件**。浏览器使用现有控制台会话，服务端负责连接 SFTP。只使用网页客户端时，用户电脑无需安装软件，也无需从公网连接 SSH 端口。

左侧目录直接列出 **我的文件**、可访问的项目名称和外部 SFTP 名称。点击名称切换位置，点击箭头展开或收起子目录。右侧顶部显示当前位置、读写权限和路径，搜索只在当前目录内生效。窄屏点击 **目录** 可展开列表。切换到 **查询日志** 后，点击 **文件管理** 可回到刚才浏览的目录。

文件区支持三种视图。**列表视图**显示名称、大小、修改时间和操作，**网格视图**适合快速浏览文件，**层级列视图**按 Mac Finder 风格从根目录向右展开子目录，适合连续定位多级路径。层级列中的文件夹会打开下一列，文件仍可预览、下载或选择。

| 文件位置 | 能看到的内容 | 所需授权 |
| --- | --- | --- |
| 我的文件 | 当前账户的上传目录，模型、Python 包内文件和素材导入从这里选取 | 已开通内置账户，全局 `builtin-sftp:download` |
| 项目名称 | 本人在该项目中的目录，变量选择器自动带上 `u账户ID/` 前缀 | 已开通内置账户，项目范围内的 `builtin-sftp:download` |
| 外部连接名称 | 已生效且启用的数据源根目录，未配置根目录时从远程登录目录开始 | 数据源所属范围内的 `sftp:view` 和 `sftp:download` |

内置账户只有在读写模式且具备相应范围的 `builtin-sftp:upload` 时才能修改文件。外部文件新增和移动需同时具备 `sftp:upload` 与 `sftp-file:edit`，删除另需 `sftp-file:delete`，实际操作还受远端账号权限限制。可在 **服务配置 → 上传账户** 检查内置账户状态。机构凭据的独立交件目录不会显示在个人或项目目录中。

点击文件名可预览图片、PDF 和常见文本，点击更多操作可复制路径、移动、改名或删除。目录仅支持删除空目录。批量拖入文件时逐个上传，请使用不同的文件名。上传需通过服务端 ClamAV 扫描，未配置或不可用时会拒绝写入。

网页客户端单目录最多列出 5000 项，单文件传输上限为 64 MiB，外部数据源配置更小时采用其限制。预览上限为 10 MiB，文本显示前 512 KiB。选择文件后，规则执行、模型和素材导入仍会执行各自的格式及大小校验。

## 方式一 · 直接发布 SFTP 端口

适用于公网地址或边界 NAT 可将流量送到存储主机的环境。Docker 发布包默认绑定 `127.0.0.1`。在**存储主机生效的** `.env.server` 中设置：

~~~dotenv
ENGINE_SFTP_BIND_ADDRESS=0.0.0.0
ENGINE_SFTP_PORT=2222
~~~

`0.0.0.0` 监听宿主机全部 IPv4 接口。多网卡环境可改成实际接收入站流量的本机地址。云主机经公网 NAT 时通常是其私网网卡地址。客户端通过公网地址连接，引擎仍可按部署方式使用 `sftp:2222`（共享 Docker 网络）、宿主机回环（同机 JAR 且监听覆盖回环）或存储主机内网地址。

在原安装目录按原项目名、原卷和原覆盖文件重建 SFTP。下例对应[三种部署方式速查](deployment-quickstart.md)的共享网络配置。已整理布局将 `.env.server` 替换为 `config/.env.server`。如果原部署仅使用主 Compose 文件，省略第二个 `-f`。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml up -d --wait sftp
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml port sftp 2222
~~~

预期映射为 `0.0.0.0:2222` 或指定接口的 `IP:2222`。在云安全组或边界防火墙允许合作方出口 IP 访问 TCP 2222；如有 NAT，配置“公网 TCP 2222 → 存储主机 TCP 2222”。对外需要用其他端口时，例如 22222，可在边界设置“TCP 22222 → TCP 2222”，引擎的内部端口继续填 2222。包内 SFTP 容器固定监听 2222，共用 Docker 网络的业务容器也会读取 ENGINE_SFTP_PORT；将公网端口填到这里会让业务容器连错端口。

## 方式二 · 通过现有 Nginx Proxy Manager 转发

适用于公网 IP 位于 NPM 网关的环境。SFTP 使用 NPM 的 **Streams → Add Stream**，走独立 TCP 端口；HTTP Proxy Host 的 Custom Location 用于 Web 路径。此例使用公网 `22222` 和 SFTP 容器 `2222`。

1. 在 NPM 自身 Compose 服务原有的 `ports` 列表追加 `"22222:22222/tcp"`，按该 NPM 部署的原 Compose 参数重建代理服务。安全组在 NPM 入口允许合作方出口 IP 访问 TCP 22222。
2. 同一 Docker 主机上，若 NPM 与 SFTP 已共享引擎网络，转发主机可直接填 `sftp`。若 NPM 使用独立网络，可在天枢服务端 env 中新增 `NPM_NETWORK=实际代理网络名`，并使用下面的覆盖文件。在这种方式下，SFTP 的宿主机监听可以保留 `ENGINE_SFTP_BIND_ADDRESS=127.0.0.1`。
3. 在 Stream 中设置 **Incoming Port** 为 `22222`，**Forward Host** 为共享网络中的 SFTP 名称，**Forward Port** 为 `2222`，启用 **TCP Forwarding**，关闭 UDP。下面的覆盖文件为 SFTP 指定了代理侧别名 `tianshu-sftp`，使用该文件时 Forward Host 填 `tianshu-sftp`。
4. 若 NPM 和 SFTP 在不同主机，将 SFTP 绑定到其存储主机可达的私网接口，Forward Host 填该私网 IP，并允许来自 NPM 的 TCP 2222。Docker 服务名只在相应 Docker 网络内可用。经过 TCP 代理时，SFTP 的来源 IP 限速和封禁可能把多个上传方计作同一来源，按来源放行应在公网入口执行。

同机独立网络示例，沿用速查手册里名为 `engine` 的 SFTP 后端网络：

~~~bash
cat > docker/docker-compose.sftp.npm-network.yml <<'YAML'
services:
  sftp:
    networks:
      engine: {}
      npm-ingress:
        aliases: [tianshu-sftp]
networks:
  npm-ingress:
    external: true
    name: ${NPM_NETWORK:?Set NPM_NETWORK to the existing NPM network}
YAML
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml -f docker/docker-compose.sftp.npm-network.yml up -d --wait sftp
~~~

## 开通外部账号并验收

合作机构使用 Basic、API Key 或 HMAC 凭据时，在「项目管理 → 全局项目鉴权」中开通 SFTP，可直接使用标准客户端进行一次 SSH 密码登录。[机构凭据与登录名](institution-sftp.md)

升级后，超级管理员登录时会同步新增权限。普通角色和账户需在账户管理中显式授权。外部数据源的查看、新增、编辑、删除、测试、提交和审批可分别授权。日志列表及文件预览分别要求对应来源的 `sftp:logs` / `sftp:download` 或 `builtin-sftp:logs` / `builtin-sftp:download`。控制台账户登录 SFTP 时，个人目录取全局权限，项目目录取所属项目权限。读取要求 `builtin-sftp:download`，写入要求 `builtin-sftp:upload` 且该上传账户为读写模式。项目覆盖和跨账户记录限制继续生效。

内置服务的上传账户、限流策略、查看与解除封禁分别使用 `system:sftp-accounts`、`system:sftp-policy` 和 `system:sftp-unblock`，均需全局可编辑。模型替换需要所属范围的 `model:edit` 和 `model:replace`，下载含模型原件的决策制品和离线迁移包另需各模型的 `model:download`。

在 **SFTP 管理 → 数据源配置 → 引擎内置 SFTP → 服务配置 → 上传账户** 中，选择获授权的控制台账户，选择账户权限和登录方式。新开通默认使用控制台密码，也可以设置独立密码或登记上传方的单行 OpenSSH 公钥。已有公钥账户继续使用原私钥。个人目录示例登录名为 `u42`，已获项目 17 权限的账户可用 `u42-p17` 进入自己的项目交件目录。在 SFTP 客户端填写上述登录名，认证方式选择密码或公钥。

已开通密码登录的用户修改控制台密码时，可选择以下处理方式。

| 选择 | 本次改密生效后 |
| --- | --- |
| 跟随控制台密码 | 使用新的控制台密码，以后继续同步 |
| 保留当前 SFTP 密码 | 继续使用改密前有效的 SFTP 密码，以后独立管理 |
| 单独设置 | 使用本次填写的独立密码，以后独立管理 |

密码修改、切换登录方式或暂停账户后，已登录的上传方需重新认证。`engine-storage` 和 `ENGINE_SFTP_PASSWORD` 是引擎服务凭据，只保存在部署侧。

从可信存储主机查看并向对方提供主机指纹。首次连接时，请核对客户端显示的 SHA-256 指纹。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.sftp.yml logs --no-color sftp | grep 'SFTP host fingerprint' | tail -1
~~~

用合作方的**外网网络**执行下列命令，替换用户名、域名，公钥账户还需替换私钥路径。直接发布用 2222，NPM 示例用 22222。进入后执行 `pwd`、`ls`；有写入权限的账号可用唯一文件名上传并读回一个测试文件。

~~~bash
# 密码登录，在提示时输入密码
sftp -P 2222 -o PreferredAuthentications=password u42@sftp.hengshucredit.com

# 公钥登录
sftp -o IdentitiesOnly=yes -P 2222 -i ~/.ssh/tianshu_upload u42-p17@sftp.hengshucredit.com
~~~

如果连接超时，沿“DNS → 公网 TCP 放行/NAT → NPM Stream 或宿主机映射”检查；如果已经出现 SSH 主机指纹但登录失败，核对登录名、认证方式、密码或公钥、项目授权，以及控制台中的封禁记录。保留原 SFTP 数据卷，避免重建服务时改变文件和主机身份。
