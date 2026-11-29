# 宿主机 JAR、Web 与演示项目

从[部署主教程](deployment-quickstart.md)第 1、2 节开始。本页假设安装在 `/opt/tianshu`，已配置 `.env.server`、六项基础服务和 `current -> docker/runtime`。API 运行在宿主机 Java 17 上。下方的容器只提供 Web 静态文件和 HTTP 代理。已有静态站点可直接发布 `current/dist/`，并将 `/api/` 连同完整路径转发到 JAR。

## 1. 用 systemd 启动 Java

以 root 在安装目录执行。若已在前台运行 `java -jar`，先停止该进程。

~~~bash
cd /opt/tianshu
id tianshu >/dev/null 2>&1 || useradd --system --user-group --home-dir /opt/tianshu --shell /usr/sbin/nologin tianshu
install -d -o tianshu -g tianshu -m 0750 data logs
install -d -o root -g tianshu -m 0750 demo-transfer-bindings
chown root:tianshu .env.server
chmod 0640 .env.server
runuser -u tianshu -- test -r current/server.jar
runuser -u tianshu -- test -r .env.server
cat > /etc/systemd/system/tianshu-server.service <<'UNIT'
[Unit]
Description=Tianshu decision engine
After=network-online.target
Wants=network-online.target

[Service]
User=tianshu
WorkingDirectory=/opt/tianshu
ExecStart=/usr/bin/java -jar /opt/tianshu/current/server.jar --rule-engine.transfer.bindings-directory=/opt/tianshu/demo-transfer-bindings
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now tianshu-server.service
curl -fsS --retry 60 --retry-connrefused --retry-delay 2 http://127.0.0.1:8080/actuator/health/readiness
~~~

自定义日志、模型或期刊目录时，给服务用户相应读写权限。首次初始化出错可查看 `journalctl -u tianshu-server.service -n 100 --no-pager`。若为宿主机 JAR 启用 Kafka 日志消费，把主教程中的 Spring 外部配置参数附加到实际 `ExecStart`，执行 `systemctl daemon-reload` 和 `systemctl restart tianshu-server.service`。

## 2. 启动配套静态 Web

以下示例沿用发布包中的静态资源缓存策略、编辑器路径和代理配置。Java 的监听地址需能从本机 Docker 网桥访问。外部访问通过 Web 入口。从同机 NPM 走容器名时，两者需共用 `ENGINE_NETWORK`。按现场可信代理配置 `WEB_TRUSTED_PROXY` 和 `WEB_REAL_IP_HEADER`。

~~~bash
sed 's/server server:8080 resolve /server jar-host:${JAR_API_PORT} /' docker/nginx/default.conf > docker/nginx/jar-web.conf
cat > docker/docker-compose.jar-web.yml <<'YAML'
name: ${DEPLOY_PROJECT:-tianshu}-jar-web
services:
  jar-web:
    image: ${NGINX_IMAGE:-nginx:1.29.1-alpine}
    restart: unless-stopped
    extra_hosts: ["jar-host:host-gateway"]
    environment:
      JAR_API_PORT: "${SERVER_PORT:-8080}"
      WEB_TRUSTED_PROXY: "${WEB_TRUSTED_PROXY:-unix:}"
      WEB_REAL_IP_HEADER: "${WEB_REAL_IP_HEADER:-X-Real-IP}"
      NGINX_ENVSUBST_FILTER: "^(JAR_API_PORT|WEB_TRUSTED_PROXY|WEB_REAL_IP_HEADER)$"
    volumes:
      - ../current/dist:/usr/share/nginx/html:ro
      - ./nginx/jar-web.conf:/etc/nginx/templates/default.conf.template:ro
      - ./nginx/proxy.conf:/etc/nginx/tianshu-proxy.conf:ro
    ports: ["${APP_BIND_ADDRESS:-127.0.0.1}:${FRONTEND_PORT:-9090}:80"]
    networks: [engine]
networks:
  engine:
    external: true
    name: ${ENGINE_NETWORK:?Set ENGINE_NETWORK}
YAML
docker compose --env-file .env.server -f docker/docker-compose.jar-web.yml up -d jar-web
docker compose --env-file .env.server -f docker/docker-compose.jar-web.yml exec -T jar-web wget -qO- http://127.0.0.1:8080/actuator/health/readiness
curl -fsS -o /dev/null -w 'Web HTTP %{http_code}\n' http://127.0.0.1:9090/
~~~

上面两项分别应为 `UP`、`200`。NPM 经共享网络将业务域名转发到 `jar-web:80`，操作端可按主教程首次注册。以后切换 `current` 后执行下面一条，使容器重新挂载新版页面。

~~~bash
docker compose --env-file .env.server -f docker/docker-compose.jar-web.yml up -d --force-recreate jar-web
~~~

## 导入三个演示项目

先按主教程第 4 节校验两个演示 ZIP，将模拟运行包解压到安装根目录。JAR 直接从宿主机读取绑定、访问模拟供应商和演示数据库。下例使用同主机 MySQL，供应商 HTTP/SFTP 映射到回环，供应商通过上一节的 `jar-web` 访问引擎。若使用自己的 Web 入口，将 `EXAMPLE_ENGINE_URL` 改为从供应商容器可达的 API 根地址。

~~~bash
cd /opt/tianshu
cat > .env.demo-jar <<EOF
DEMO_SERVER_JAR=$PWD/current/server.jar
DEMO_ARCHIVE=$PWD/hengshu-credit-routing-cache.project-set.zip
DEMO_BINDINGS_VOLUME=tianshu-demo-jar_bindings
DEMO_MYSQL_HOST=mysql
DEMO_MYSQL_PORT=3306
EXAMPLE_ENGINE_URL=http://jar-web:8080
EOF
cat > demo-runtime/compose.jar.yml <<'YAML'
services:
  demo-bind:
    command: [python, /init/bind.py, /init/project-set.zip, /state/installation.json, /bindings, --mysql, 127.0.0.1, --mysql-port, "${MYSQL_HOST_PORT:-3306}", --supplier, 127.0.0.1]
    volumes: ["../demo-transfer-bindings:/bindings"]
  example-supplier:
    ports: ["127.0.0.1:28084:28084", "127.0.0.1:22084:22084"]
YAML
docker compose --project-name tianshu-demo-jar --env-file .env.server --env-file .env.demo-jar -f demo-runtime/compose.yml -f demo-runtime/compose.jar.yml --profile demo-init run --rm --no-deps -T demo-provision
docker compose --project-name tianshu-demo-jar --env-file .env.server --env-file .env.demo-jar -f demo-runtime/compose.yml -f demo-runtime/compose.jar.yml --profile demo-init run --rm --no-deps -T demo-bind
chgrp tianshu demo-transfer-bindings/*.json
chmod 0640 demo-transfer-bindings/*.json
docker compose --project-name tianshu-demo-jar --env-file .env.server --env-file .env.demo-jar -f demo-runtime/compose.yml -f demo-runtime/compose.jar.yml up -d --build --wait example-supplier
~~~

若 MySQL 在远程，`DEMO_MYSQL_HOST/PORT` 填初始化容器可达的地址。`demo-bind` 的 `--mysql/--mysql-port` 填宿主机 Java 可达的地址。初始化演示只读账号需要相应 MySQL 管理权限。保留模拟运行时的私有卷和进件回执。按主教程第 4 节在控制台预检并导入合集。以后切换 JAR 版本时，若仍使用模拟服务，用上面最后一条命令增加 `--force-recreate` 以重新挂载 JAR。
