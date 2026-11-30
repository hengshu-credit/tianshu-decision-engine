# 衡枢供应商单容器实施计划

采用 subagent-driven-development，单容器内 MySQL 8、SFTP 与 Java HTTP API 使用各自的连接身份。以 docs/superpowers/specs/2026-11-30-hengshu-supplier-design.md 为验收依据。

- [x] 容器、凭据与 SFTP：docker/hengshu-supplier/ 独立构建，docker/docker-compose.hengshu-supplier.yml 一键运行。持久卷保留 MySQL、密钥、交件和报告；真实 SFTP 上传、读回、越权拒绝、健康检查及重建验证。
- [x] 七个同步接口和演示数据库：保留生产兼容包中的输入、输出和样本分支；针对 Basic、固定 Token、API Key、OAuth2、会话、HMAC 和签名加密请求做正例和反例。
- [x] 人行五步：PBOC 鉴权、幂等提交、状态与终态收费回执、报告轮询和同步评分。供应商读照片 URL 和已上传的两份 SFTP 文件，固化结果；并发提交、重启、重复轮询和三组黄金分验收。
- [x] 项目配置：在生产五参 PDO 基线按源 ID 更新八个 API 和关联变量、数据源、固定用例；在引擎第 3 步结束后用非轮询读取相同终态回执进行一次计费。新装用配置包，已有站点用原项目 ID 和正常治理流程切换。
- [x] 集成与交付：独立环境实际运行容器及模拟链路、生成离线镜像和补丁包、记录测试范围，核对文档、原配置和回退入口。生产连接切换须有实际部署地址、持久化凭据和连通性。
