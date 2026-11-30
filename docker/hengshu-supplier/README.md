# 衡枢真信配套供应商

一个 Linux amd64 容器提供合成业务 MySQL、SFTP 交件和八个外数接口。供应商使用独立数据卷和账号。天枢 server 继续连接原有管理库。

## 部署顺序

1. 将离线交付 ZIP 解压到服务器的独立目录，例如 `/opt/hengshu-supplier`。在解压目录中运行以下两条命令。

   ```bash
   docker image load -i hengshu-supplier-1.0-linux-amd64.tar
   cp docker/hengshu-supplier/deploy.env.example docker/hengshu-supplier/deploy.env
   ```

2. 同机部署时，在 `deploy.env` 填入天枢 server 的实际 Docker 网络名，例如 `SUPPLIER_NETWORK=tianshu-server-engine`，并设置 `SUPPLIER_NETWORK_EXTERNAL=true`。如需宿主机端口，检查 HTTP 28084、SFTP 22084、MySQL 23306 是否空闲，在该文件内调整。

3. 启动供应商，等到容器健康。

   ```bash
   docker compose --env-file docker/hengshu-supplier/deploy.env -p hengshu-supplier -f docker/docker-compose.hengshu-supplier.yml up -d --no-build --wait
   ```

4. 按[部署与交件](DEPLOY.md)导出本机专属凭据，用机构上传账号交付征信授权书和委托担保合同。调用方在进件中传入两份 PDF 的相对路径以及活体照、证件照的 URL。

5. 按[项目接入](integration/README.md)配置衡枢真信。已部署现场先看全局函数 `scoreByBadRatePdo` 的参数数量，选择下表对应的配置。每个 server 副本都需要能访问同一套供应商。

| 现场情况 | 使用内容 |
| --- | --- |
| 已有五参衡枢真信项目 | 用 `production/HENGSHUCREDIT.zip` 与现场导出生成差异，按原资源 ID 更新和发布 |
| 空项目、全局函数五参 | 绑定凭据后导入 `production/hengshu-supplier.project-set.zip` |
| 新库、全局函数七参 | 绑定凭据后导入 `fresh/hengshu-supplier.project-set.zip` |

6. 运行 `NBQZ`、授信准入及额度增加版的启用固定用例，再从分流实验送入合成订单。征信 PASS 案例应取得 700 分和一笔 0.40 的征信账单。无报告收费与有报告免费案例的预期值见[项目接入](integration/README.md)。

七个同步外数的鉴权、征信五步报文和模型分计算见[接口说明](API.md)。离线包内 `verification/` 存放本次隔离环境的验收记录。
