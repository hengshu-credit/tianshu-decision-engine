# Windows、macOS、Linux 生成发布包

三个系统使用同一份 `scripts/package-deployment.mjs`，Windows 提供 PowerShell 入口，macOS/Linux 提供 POSIX Shell 入口。宿主机安装 Node.js 20.19+、Git（源码检出时）和可运行 Linux 容器的 Docker，支持 `docker compose` 或 `docker-compose`，自动优先选择前者。要求现代 Compose v2+（也支持 v5），不支持旧 Python Compose v1。

Windows/macOS 可使用 Docker Desktop，Linux 可使用 Docker Engine 与现代 Compose。Docker 需要能拉取 Maven、Node 和运行镜像；首次构建需访问 Maven/npm 仓库。无需在宿主机安装 Java、Maven 或 npm 项目依赖。

## 构建

可选 Python Runtime 的启用、所需卷和升级方式见 [Python 模型包部署](python-model-packages.md)。

在源码根目录执行，正式交付建议带 `--with-tests`：

Windows PowerShell：

```powershell
.\scripts\package-deployment.ps1 --with-tests
```

macOS / Linux：

```sh
sh scripts/package-deployment.sh --with-tests
```

三端也可直接运行，Windows 若限制 PowerShell 脚本执行，可使用此入口，无需修改系统策略：

```sh
node scripts/package-deployment.mjs --with-tests
```

`--help` 显示用法；省略 `--with-tests` 仅构建。入口允许从其他目录使用脚本绝对路径调用，路径可包含空格。构建容器由自动探测到的 Compose 命令启动，完成后自动移除；只保留 Maven/npm 缓存卷。构建目录与应用服务隔离，不停止现有应用，不覆盖工作区的 `target`、`rule-engine-web/dist`、`docker/runtime`。

需要在镜像仓库不可达的部署机启用 Python Runtime 时，在联网构建机追加 `--with-python-image`。构建入口从同一源码快照按 `PACKAGE_PLATFORM` 生成可选的 `tianshu-deployment-版本-python-runtime.tar`、对应 SHA256，并在应用包的 `BUILD-INFO.txt` 中写明 `PYTHON_RUNTIME_IMAGE`。部署机校验并导入镜像后按离线方式启动。已有经校验的本地镜像可重复使用。 [镜像导入和启用步骤](python-model-packages.md#镜像仓库不可达)

默认使用 `linux/amd64` 构建，适用于当前 x86-64 Linux 服务器；Apple Silicon 构建此目标需要 Docker 的 amd64 仿真支持。这里的“三端”指构建宿主机，产物部署到 Linux 容器，不是 Windows/macOS 原生可执行程序。需要原生 ARM 构建时可设置 `PACKAGE_PLATFORM=linux/arm64`，并在对应目标上验证模型运行库。本次实测环境为 Windows + Linux amd64 Docker；macOS 和原生 ARM 未实机验收。

## 输出与配置

`output/` 中生成时间戳目录、同名 ZIP、`.zip.sha256` 及配套脚本。首次部署打开同目录的 `DEPLOY.html`，手动选择文件和本机服务。选择页预填实际 ZIP 文件名，可直接离线打开。已有服务器用 `install-release.sh` 更新。[按步骤安装或更新](deployment-quickstart.md)

- `docker/runtime/server.jar`、`runtime.jar`（CPU ONNX）及 `dist/`。
- 应用 Compose、Nginx/Kafka 配置和两份 `.env.*.example` 模板。
- `install-release.sh` 是首次部署和更新的统一入口，内容与 ZIP 旁的脚本一致。它校验并解压 ZIP，调用包内的 `deploy.py` 完成部署和健康检查。
- `README-DEPLOY.md`、完整文档、许可证、`BUILD-INFO.txt`。
- server 内置的 `schema.sql` 提供数据库目标结构，启动时升级结果记录到 `[SchemaUpgrade]` 日志。
- 与构建一致的 `source/` 和逐文件 `SHA256SUMS.txt`。

部署入口文档只使用 ASCII 文件名，中文正文仍按 UTF-8 保存。统一入口使用 Python 标准库将包解压到独立目录；旧包中文入口文件名乱码时，也可用该方式重新解压恢复原名，不改写或跳过 SHA256 校验。

历史包保留，不自动删除。默认不包含本机 `.env.server` / `.env.client`、数据库数据或日志。构建前冻结源码清单，再使用同一份快照编译和交付。解压后的 `source/` 含 `.release-source-files.json`，无需初始化 Git 即可使用相同入口重建；新增源码文件时需更新该清单，或将源码纳入 Git 管理。

可选环境变量：

| 变量 | 含义 |
|---|---|
| `PACKAGE_CONFIG_DIR` | 显式携带指定目录的 `.env.server` 和 `.env.client`；默认不携带凭据。包含凭据的 ZIP 仅供私下交付 |
| `PACKAGE_RUN_TESTS=true` | 等同 `--with-tests` |
| `PACKAGE_TEST_WORKERS` | 容器内 Vitest 的并发进程数，默认 8。内存较小的构建机可降低此值；全部用例、超时和断言保持原设置 |
| `PACKAGE_MAVEN_IMAGE` / `PACKAGE_NODE_IMAGE` | 覆盖构建镜像，默认 `maven:3.9.9-eclipse-temurin-17` / `node:26-bookworm` |
| `PACKAGE_PLATFORM` | 默认 `linux/amd64`，可选 `linux/arm64` |
| `PACKAGE_SKIP_JAVA=true` | 仅在明确需要复用本地可执行 JAR 时使用，不重建或测试后端；本次正式包不使用 |

Windows 用 `$env:PACKAGE_CONFIG_DIR = 'E:\private\production'`；macOS/Linux 用 `export PACKAGE_CONFIG_DIR='/private/production'`，然后执行相同构建入口。既有服务器升级始终保留原配置与主密钥。

ZIP 校验：Windows 用 `Get-FileHash -Algorithm SHA256 包文件名.zip`；macOS 用 `shasum -a 256 -c 包文件名.zip.sha256`；Linux 用 `sha256sum -c 包文件名.zip.sha256`。解压后 Linux 运行 `sha256sum -c SHA256SUMS.txt` 验证包内所有文件。

ZIP 和同名 `.zip.sha256` 上传到 `/root/tianshu-decision-engine`，更新时解压到 `deploy-prod/releases/`；生效配置放在外层 `config/`，共享服务在外层 `docker/`，应用在 `deploy-prod/current/`，成功更新前的应用留在 `previous/`，更早的留在 `history/`，不要把 `/root` 当部署目录。服务器安装、升级、备份、启动、状态和回退按 [部署说明](server-upload.md) 执行，旧 deploy-prod 首次用 `--adopt-layout` 整理，外层原 env 备份保持原样；之后在安装目录运行 `bash install-release.sh 发布包.zip`，自动兼容两种现代 Compose 命令。MySQL、Redis、Kafka 共用长期保留的一套环境；普通更新只替换 JAR 和前端 `dist/`，保留原 env、Compose、Nginx 配置及数据卷，不重新安装基础设施。
