# 控制台操作日志

打开账户页会读取账户列表、角色列表、权限目录和项目候选。打开规则详情会分别读取基本信息、设计、修订和时间线。每次业务请求记录自己的接口，浏览器的页面访问单独记录。同一账户连续、全部元数据相同的请求合并为一个区间。列表按进入时间排序，并发请求的完成顺序可能不同。

详情展示请求实际携带的 User-Agent、Accept-Language、Sec-CH-UA、Sec-CH-UA-Platform 和 Sec-CH-UA-Mobile。旧记录保留采集时的 IP，浏览器头按该次请求实际可用的值展示。

## 经 Nginx Proxy Manager 部署

NPM 继续负责 HTTPS。先从现场代理日志确认两段连接的直接对端。外层 `config/.env.server` 的 `WEB_TRUSTED_PROXY` 指向独占的 NPM 对端，`WEB_REAL_IP_HEADER` 对应 NPM 写入的地址头。web Nginx 解析地址后向 server 传递已核实的客户端地址。server 的 `RULE_AUTH_TRUSTED_PROXY_CIDRS` 只填写直连 web 代理的地址，支持独占 IPv4 /32、IPv6 /128，多个值用逗号分隔。

共享 Docker NAT 网关可能同时承载直连流量。该情况下先建立可区分的独占代理入口；仅凭日志里出现的内网地址无法确认其可信。未配置可信对端时按真实连接地址记录。

日常发布会保留安装目录外层的 Compose 和 Nginx。升级前核对运行容器实际挂载的 `docker/nginx/default.conf`、`docker/nginx/proxy.conf` 和生效 Compose，把上述环境变量接入对应 web/server 服务。核对 web 配置会清除外部 Forwarded 并用解析后的地址重写 X-Forwarded-For。重建相应服务后，从实际浏览器登录、切换页面，再于操作日志详情对照出口地址和浏览器头。直连时也应核对记录的对端。
