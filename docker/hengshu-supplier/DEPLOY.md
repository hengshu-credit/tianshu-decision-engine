# 衡枢供应商部署与交件

这个 Linux amd64 容器同时提供 MySQL 8.4、SFTP 和 HTTP。天枢只需要访问容器的三个端口。下列 Linux 命令在能看到 `docker/docker-compose.hengshu-supplier.yml` 的交付目录中执行。

## 首次部署

解压交付 ZIP 后，在解压目录加载镜像、复制配置模板。首次安装只需一份 `deploy.env`。

```bash
docker image load -i hengshu-supplier-1.0-linux-amd64.tar
cp docker/hengshu-supplier/deploy.env.example docker/hengshu-supplier/deploy.env
```

| 服务 | 容器端口 | 默认宿主机地址 | 用途 |
| --- | ---: | --- | --- |
| HTTP | 28084 | 127.0.0.1:28084 | 外数接口、合成照片和健康检查 |
| SFTP | 22084 | 127.0.0.1:22084 | 机构交件、天枢读取报告 |
| MySQL | 3306 | 127.0.0.1:23306 | 查询 `hengshu_demo` 合成业务样本 |

旧的 `example-supplier` 可能已经占用 28084 和 22084。这种情况下，在 `deploy.env` 中填写以下值；同一 Docker 网络上的客户端仍使用表中的容器端口。

```dotenv
SUPPLIER_HTTP_PORT=38084
SUPPLIER_SFTP_PORT=32084
SUPPLIER_MYSQL_PORT=33306
```

与天枢共机时，在已部署 server 所用的 Compose 目录执行其正常的 `docker compose … config` 命令，读取输出中 `networks.rule-engine.name` 的实际值。将它写入供应商的 `deploy.env`。下例采用默认 server 网络名。

```dotenv
SUPPLIER_NETWORK=tianshu-server-engine
SUPPLIER_NETWORK_EXTERNAL=true
```

已加载交付的 `hengshu-supplier:1.0` 离线镜像时，用一条命令启动；首次启动会创建业务库、专属密码和密钥。源码部署用同一条命令，将 `--no-build` 换成 `--build`。

```bash
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml up -d --no-build --wait
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml ps
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml exec -T hengshu-supplier /app/health.sh
```

`healthy` 表示 HTTP 处理了探针，状态库返回了 `SELECT 1`，材料读取账号也通过主机密钥校验登录 SFTP 并读取了本机构的目录信息。共网的天枢节点使用 `hengshu-supplier` 解析供应商地址。跨主机部署须将绑定地址改为指定的可信网络接口，使用部署方提供的受保护传输链路与可达地址。

服务就绪后，按下文上传两份样例 PDF，再按[衡枢真信项目接入](integration/README.md)绑定现场凭据。两个目录使用相同的七参函数。已有项目仅需升级函数时，使用 `scoreByBadRatePdo-7.zip`。

## 机构和连接凭据

安装默认建立 `demo`。如需增加机构，可在同一文件将 `SUPPLIER_TENANTS` 设置为 `demo,partner-a` 后重新执行启动命令。机构 ID 以小写字母开头，最多 32 个字符，可含小写字母、数字和短横线。每家机构各有独立的交件目录、报告目录、账号密码和 RSA 密钥。

在受控的本地目录导出本套安装的绑定文件。它包含天枢所需的普通接口凭据、客户签名私钥、供应商加密公钥、两套 SFTP 账号与主机公钥。默认机构另有合成业务库的只读账号密码。导出其他机构时替换末尾的 `demo`。

```bash
umask 077
mkdir -p private-supplier
chmod 700 private-supplier
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml exec -T hengshu-supplier /app/export-bindings demo > private-supplier/demo.json
```

| 使用方 | 绑定字段 | 访问范围 |
| --- | --- | --- |
| `HS_DEMO_INTERNAL_RO` | `db_host`、`db_port`、`db_database`、`db_username`、`db_ro` | 默认机构的合成业务库，包括还款计划和投诉记录 |
| 天枢 `HS_PBOC_SFTP` | `sftp_host`、`sftp_port`、`sftp_username`、`sftp_password`、`sftp_known_hosts` | 只读本机构 `/reports` |
| 机构交件客户端 | `sftp_upload_username`、`sftp_upload_password`、`sftp_host_key` | 上传到本机构 `/inbox` |
| HTTP 外数配置 | `http_url`、各接口专属凭据、`pboc_username`、`pboc` | 机构自身的接口、受理单和回执 |

`sftp_known_hosts` 已绑定容器服务名及内部端口。客户端使用其他地址时，按实际连接名称、端口和导出中的 `sftp_host_key` 生成对应的 OpenSSH known_hosts 行。可以用 `sftp_host_fingerprint` 与导出的公钥交叉核对。保护完整绑定文件，仅向交件方分发其上传账号及主机公钥。

## 模拟征信的两份样例材料

默认启动时仅为 `demo` 补齐 `/inbox/samples/authorization.pdf` 和 `/inbox/samples/guarantee.pdf`，两份都是镜像自带的合成材料。已有文件保持原样。正常联调可直接使用下方申请路径。若旧申请因这两份固定材料缺失而失败，明确再次提交同一请求号和完全相同的请求内容时，模拟端只对尚未产生回执的该笔申请恢复检查，保留原流水和模型快照。

其他机构、其他路径由交件方上传。需要测试手工交件或缺件时，在首次启动前将 `deploy.env` 中的 `SUPPLIER_DEMO_MATERIALS` 设为 `false`。关闭该选项会停止自动补齐和上述恢复，不会删除已经发布的文件。

### 手工交件

以下命令使用 OpenSSH 的 `sftp` 和 `jq`，从本机通过默认 SFTP 端口 22084 交件。如在 `deploy.env` 改了宿主机端口，下面两处端口一起替换。先从镜像取出两份不同内容的合成 PDF，并写入固定的主机公钥。

```bash
mkdir -p materials
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml cp hengshu-supplier:/app/samples/. ./materials/
jq -r '"[127.0.0.1]:22084 " + .sftp_host_key' private-supplier/demo.json > private-supplier/known_hosts
sftp -o UserKnownHostsFile=private-supplier/known_hosts -o StrictHostKeyChecking=yes -P 22084 demo_upload@127.0.0.1
```

在密码提示处输入该机构的上传密码，随后在 SFTP 会话中执行以下命令。第一次建立 `samples` 目录。每个最终文件名只能发布一次，普通 rename 和 OpenSSH 扩展均会拒绝覆盖。材料有变动时为新进件使用新的子目录或文件名。

```text
mkdir /inbox/samples
put materials/authorization.pdf /inbox/samples/authorization.pdf.part
rename /inbox/samples/authorization.pdf.part /inbox/samples/authorization.pdf
put materials/guarantee.pdf /inbox/samples/guarantee.pdf.part
rename /inbox/samples/guarantee.pdf.part /inbox/samples/guarantee.pdf
bye
```

申请参数 `authorization_path`、`guarantee_path` 分别填 `samples/authorization.pdf` 和 `samples/guarantee.pdf`。供应商用本机构独立的只读账号经 SFTP 打开这两份已发布文件。合成照片使用 `http://hengshu-supplier:28084/fixtures/live.jpg` 与 `http://hengshu-supplier:28084/fixtures/id.jpg`。现场如需使用另一个已获授权的 HTTPS 照片源，在 `SUPPLIER_PHOTO_ORIGINS` 中填写其 origin，多个值用逗号隔开。

## 持久化和重建

| 命名卷 | 容器挂载点 | 内容 |
| --- | --- | --- |
| `supplier-mysql` | `/var/lib/mysql` | 合成业务样本、受理状态、材料摘要、冻结报告、收费回执 |
| `supplier-state` | `/state` | 本套数据库密码、机构凭据、RSA 密钥、SFTP 主机私钥 |
| `supplier-inbox` | `/srv/supplier/inbox` | 按机构划分的交件和临时文件 |
| `supplier-reports` | `/srv/supplier/reports` | 按机构划分的只读兼容报告 |

升级时保持 `-p hengshu-supplier`、四个卷和部署配置的一致性。需要制作文件级一致备份时，先用以下命令停服务，在同一时间点保存四个卷与 `deploy.env`，再启动恢复服务。恢复演练使用独立项目、独立卷和空闲宿主机端口，核对原机构的主机指纹、受理号、报告和回执。

```bash
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml stop
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml up -d --no-build
docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml logs --tail=100 hengshu-supplier
```
