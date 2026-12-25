# AI 工作台断网部署

在同版 `DEPLOY.html` 中选择「AI 工作台」，下载部署配置和 `offline-plan.json`。模型服务须在内网单独提供，支持 OpenAI Chat Completions、OpenAI Responses 或 Anthropic Messages 之一。使用未带现场配置的标准发布包，镜像不含模型权重或现场密钥。

## 联网准备机

选用与目标机架构一致的 Linux Docker 和 BuildKit。使用同一版本的 ZIP、校验文件和镜像计划，在空的准备目录中执行下列命令。将 `archive` 替换为实际 ZIP 名，平台与计划保持一致。已有同版预制镜像时跳过构建，先核对其标签和平台。

```sh
set -eu
archive=tianshu-deployment-VERSION.zip
platform=linux/amd64
sha256sum -c "$archive.sha256"
unzip -q "$archive" 'source/*' 'BUILD-INFO.txt'
version=${archive#tianshu-deployment-}
image=tianshu-ai-server:${version%.zip}
docker build --platform "$platform" -f source/docker/ai-runtime.Dockerfile -t "$image" source
docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Id}}' "$image"
```

校验失败须停止。保留完整 `source/`，包括 Dockerfile 同目录的 `ai-runtime.Dockerfile.dockerignore` 和 `ai-runtime/`。构建机需要访问基础镜像仓库和 npm。构建使用两份锁文件，最终镜像基于 Temurin 17 JRE，含 Node.js 24.24.0、pnpm、Harness 和两项首次启动所需的插件。构建末段禁用网络，校验 Office 原生引擎，转换一份 DOCX 为 PDF，并用空账户检查插件、内网模型配置和再次启动时保留用户设置。ARM64 应在目标架构的机器上另做转换验收。

确保 `AI_SERVER_IMAGE`、计划里的标签和构建标签完全相同。备齐其他组件后，按清单运行 `offline-images.py export`，将镜像归档、清单、校验材料及同版发布包一起转入隔离网。隔离机按清单执行 `import` 和 `check`，无需安装 Node、下载插件或现场构建。保留 JRE 原标签供 SFTP、SDK 或其他选中的 Java 服务使用。

## 隔离机配置

1. 按部署清单解压文件。以安装根目录为当前目录，首次建立配置时运行以下命令。已有配置请直接检查，保留站点设置。

   ```sh
   install -d -m 0700 ai-config
   test ! -e ai-config/ai.json && install -m 0600 docker/ai.config.example.json ai-config/ai.json
   vi ai-config/ai.json
   vi .env.server
   chmod 0600 .env.server
   ```

2. 在 `ai-config/ai.json` 中把 `baseUrl` 替换成容器能解析并访问的内网 HTTPS 地址，例如 `https://inference.corp.example/v1`，把 `model` 替换成网关实际模型 ID。保留 `tools` 数组。协议 `api` 使用 `openai-completions`、`openai-responses` 或 `anthropic-messages`。多个模型的 `id` 必须互异，原生页面将首个可用模型设为默认。该覆盖文件支持共用一个内网网关令牌。
3. 保留示例中的 `keyEnv` 名称 `TIANSHU_AI_DEEPSEEK_KEY`，这是 Java 原生子进程允许传入的变量名。仅在隔离机的受控 `.env.server` 填入该变量的值，也可由启动环境注入。空值会禁用依赖它的模型。不要在 JSON、构建参数、脚本、页面或交付包中放入令牌。限制 Docker 和环境文件的读取权限，检查服务时使用 `config --services`，避免打印完整配置。
4. 按现场负载为 JVM、每个活跃账户的 Node 进程和并发文档转换预留内存。可从每副本 `SERVER_MEMORY_LIMIT=4g`、`SERVER_CPU_LIMIT=2` 开始试运行，在目标并发下观察实际占用。默认代理下的新安装建议设置 `SERVER_REPLICAS=1`，多副本限制见下文。

默认挂载路径为 `docker/../ai-config/ai.json`。如需改变，设置 `AI_CONFIG_FILE` 为现有文件的绝对路径。容器只读挂载到 `/opt/tianshu/ai.json`。若内网网关使用私有 CA，在 `docker/compose.ai.yml` 现有 `server.environment` 增加 `USE_SYSTEM_CA_CERTS: "1"`，在同一服务的 `volumes` 数组追加以下挂载。放入经核验的 PEM 格式 CA 证书，不上传私钥。Temurin 导入 JVM 信任库，原生工作台单独加载此 CA。

```yaml
      - type: bind
        source: ../ai-config/inference-ca.crt
        target: /certificates/tianshu-ai.crt
        read_only: true
        bind: {create_host_path: false}
```

## 启动和验收

统一项目沿用清单生成的 `docker/compose.yaml`。分项目使用清单中包含 `-f docker/compose.ai.yml` 的完整命令。下例适用于外部数据库、外部 Redis 且只有 AI 和离线覆盖文件的独立服务端。

```sh
docker compose --env-file .env.server -f docker/docker-compose.server.yml -f docker/compose.offline.yml -f docker/compose.ai.yml config --services
docker compose --env-file .env.server -f docker/docker-compose.server.yml -f docker/compose.offline.yml -f docker/compose.ai.yml up -d --no-build --pull never --wait server web
docker compose --env-file .env.server -f docker/docker-compose.server.yml -f docker/compose.offline.yml -f docker/compose.ai.yml exec -T server sh -ec 'cd /opt/tianshu/rule-engine-ai && node --version && pnpm --version && node src/officePreviewRuntime.mjs'
```

- 确认 server 和 web 健康。保持公网断开，使用已授予 `account:ai-use` 的新账户重新登录，打开工作台。核对 `/api/rule/ai/` 与 `/dsh-native/1876x/` 同源，原生资源返回 200、WebSocket 返回 101。外层代理应透传原始 Host、协议和升级头，避免记录带临时令牌的查询串。无需向宿主机发布 18760 至 18769 端口。
- 核对默认模型，发送两轮带上下文的问题，在内网网关确认实际模型 ID 和响应。断网时公网登录、在线插件市场下载及公网检索不可用。内网模型不可达时检查 DNS、证书链、协议和授权，不关闭证书验证。
- 启用内置 SFTP，核实主机指纹，开通个人读写账户并授予对应的上传和下载权限。确认 ClamD 及其病毒库可用。上传一份 DOCX，预览页数，再用终端执行 `pwd`，应返回 `/ai`。重开工作台核对个人文件，并用另一账户确认不可读取前一账户文件。可在同版 ZIP 的 `docs/` 中查阅[原生工作台](ai-native-web.md)和[授权说明](ai-assistant.md)。

## 多副本、升级和恢复

该覆盖层保留原有副本数、命令、JAR 挂载、健康检查和网关。默认 Nginx 对 `/api/rule/ai/` 使用登录 Cookie 选择实例，`/dsh-native/` 通过服务名和端口转发，多个副本下可能落到另一实例。已有多副本环境应先让两条路径按同一登录会话转发给同一 server 实例，再验证重连、切换账户和回调。进程端口按账户 ID 末位分配，同一实例还需检查端口冲突。仅共享卷无法迁移运行中的进程。

升级前备份 `ai-config/`、受控环境文件、Redis、SFTP 数据及主机密钥和 `ai-profiles` 命名卷。该卷下的 `ai-profiles/user-<ID>` 保存账户配置与会话，`ai-workspaces/` 是工作区占位目录，个人文件保存在 SFTP 的 `/ai`。恢复时保留卷中符号链接。先导入新包同版镜像，核对生效配置中的 `AI_SERVER_IMAGE` 后按安装清单更新应用。更换模型配置或密钥后重建 server 容器并重新验收。回退时同时恢复匹配的镜像标签、配置和应用版本。
