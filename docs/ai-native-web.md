# 官方 DeepSeek Harness Web 接入

天枢 AI 工作台通过 `AiNativeMarket` 启动当前账户的官方 `dsh web` profile，并把官方页面嵌入工作台。首次打开会在该 profile 安装 `dshmarket`。旧版天枢 AI 组件保留在 `AiLegacyPanel.vue`，只作为用户主动选择的临时回退。

## 本地 Docker

本地 Compose 为 server 发布 `18760-18769` 端口。原生页面按账户 ID 选择端口，账户 1 使用 `18761`。`TIANSHU_DSH_NATIVE_BIND_HOST` 需要指向 server 容器可访问的具体地址，`TIANSHU_DSH_NATIVE_PUBLIC_ORIGIN` 留空时返回宿主机回环地址。

## 生产远程访问

生产环境需要让浏览器能够访问官方 Web 地址。建议为原生 Web 端口配置 HTTPS 反向代理，并在 server 环境中设置：

```text
TIANSHU_DSH_NATIVE_BIND_HOST=<server 容器内可绑定的具体 IPv4>
TIANSHU_DSH_NATIVE_PUBLIC_ORIGIN=https://dsh-web.example.com:{port}
```

反向代理需要把 `18760-18769` 的每个端口转发到 server 容器的对应端口，同时允许 HTTP、WebSocket 和较大的静态资源响应。`{port}` 会由后端替换成当前账户的原生 Web 端口。代理域名必须能从远程客户端访问，不能使用 `127.0.0.1`。

## 验收范围

打开 AI 工作台后应能看到官方 Harness 页面。进入“插件”再进入“插件市场”，应能使用发现、主题、收藏、已安装、筛选、分页、搜索和安装确认。原生页面的 API、会话、工作区和插件路由均由官方 `dsh web` 提供。
