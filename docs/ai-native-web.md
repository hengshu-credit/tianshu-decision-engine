# 官方 DeepSeek Harness Web 接入

天枢 AI 工作台通过 `AiNativeMarket` 启动当前账户的官方 `dsh web` profile，并把官方页面嵌入工作台。首次打开会在该 profile 安装 `dshmarket`。官方 profile 由天枢启动覆盖层收紧为无宿主 shell、无宿主文件索引和无宿主工作区文件服务的 `chat` preset，不能读取部署机代码或执行宿主命令。

官方页面通过短期桥接令牌调用天枢 SFTP。目录和文件操作每次按当前账户重新校验，可见范围包括个人 `/ai`、获授权项目目录和具备 `sftp:view`、`sftp:download` 的外部 SFTP 数据源。AI 只能读取这些授权范围，创建目录和写入仍限定个人 `/ai`。服务端不会把宿主目录、SFTP 凭据或绝对路径挂载到 DSH 进程。

## 本地 Docker

本地 Compose 为 server 发布 `18760-18769` 端口。原生页面按账户 ID 选择端口，账户 1 使用 `18761`。`TIANSHU_DSH_NATIVE_BIND_HOST` 留空时会自动选择容器的非回环 IPv4 地址。

## 生产远程访问

正式 Compose 和 Nginx 已内置 `/dsh-native/<port>/` 同源转发，天枢接口会根据当前请求自动生成这个地址。生产部署不需要再填写端口或公网地址，远程客户端直接复用天枢的 HTTPS 域名。

如果部署使用了自定义网关，也可以显式指定官方 Web 的公网根地址：

```text
TIANSHU_DSH_NATIVE_BIND_HOST=<server 容器内可绑定的具体 IPv4>
TIANSHU_DSH_NATIVE_PUBLIC_ORIGIN=https://dsh-web.example.com:{port}
```

显式公网根地址适用于独立域名代理。自定义网关需要把 `18760-18769` 的每个端口转发到 server 容器的对应端口，同时允许 HTTP、WebSocket 和较大的静态资源响应。`{port}` 会由后端替换成当前账户的原生 Web 端口。代理域名必须能从远程客户端访问，不能使用 `127.0.0.1`。

## 验收范围

打开 AI 工作台后应能看到官方 Harness 页面。进入“插件”再进入“插件市场”，应能使用发现、主题、收藏、已安装、筛选、分页、搜索和安装确认。原生页面的 API、会话、工作区和插件路由均由官方 `dsh web` 提供。
