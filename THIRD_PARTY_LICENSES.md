# 第三方许可证与开源交付说明

本文记录天枢决策引擎直接引入、且会影响发布方式的第三方组件。完整依赖树仍应在每次发布时通过 Maven 与 npm 锁文件生成 SBOM 并复核；本文不是法律意见。

## JPMML Evaluator Metro 1.7.7

- Maven 坐标：`org.jpmml:pmml-evaluator-metro:1.7.7`
- 许可证：GNU Affero General Public License version 3（AGPL-3.0）
- 许可证全文：[licenses/JPMML-EVALUATOR-AGPL-3.0.txt](licenses/JPMML-EVALUATOR-AGPL-3.0.txt)
- 上游源码：https://github.com/jpmml/jpmml-evaluator
- Maven Central：https://central.sonatype.com/artifact/org.jpmml/pmml-evaluator-metro/1.7.7

本项目选择以 AGPL 开源交付方式使用 JPMML，不采购商业许可证。JPMML 上游代码未在本仓库内修改；本项目仅在调用层适配其公开 API。

### Corresponding Source 交付要求

对外提供包含 JPMML 的可执行制品或网络服务时，发布负责人必须同时：

1. 提供本仓库对应发布版本的完整源代码、构建脚本、依赖锁文件、配置模板和本文件，不得只交付二进制包。
2. 保留 Apache-2.0 项目声明、JPMML 的 AGPL-3.0 声明及许可证全文，并清楚标识各自适用范围。
3. 向通过网络与该程序交互的用户提供明显、可访问的 Corresponding Source 获取入口；下载内容必须与正在运行的版本一致。
4. 若修改 JPMML 或其构建方式，连同修改内容、补丁和重建所需材料一并提供。
5. 发布前由合规负责人复核 AGPL 第 13 条等义务；不能满足开源交付条件时，不得发布包含 JPMML 的制品或服务，应改用已获授权的商业许可或替代实现。

### 重建方式

在 JDK 17 与 Maven 3.6+ 环境中，从交付的源码根目录执行：

```bash
mvn clean package -DskipTests
```

前端需使用 Node.js 20.19+ 单独构建：

```bash
cd rule-engine-web
npm ci
npm run build
```

精确依赖版本由根 `pom.xml`、各模块 `pom.xml` 以及 `rule-engine-web/package-lock.json` 共同锁定。

## ONNX Runtime 1.26.0

- Maven 坐标：`com.microsoft.onnxruntime:onnxruntime:1.26.0`
- 许可证：MIT
- 上游源码：https://github.com/microsoft/onnxruntime

ONNX Runtime 与 JPMML 的许可证不同；启用 `onnx-gpu` Maven profile 时还必须单独核对 CUDA、cuDNN 和运行环境许可。

## Python 模型归档

Python Runtime 使用 [py7zr 1.1.4](https://github.com/miurahr/py7zr/tree/v1.1.4)（LGPL-2.1-or-later）读取 7z 文件。发行镜像保留安装包中的许可声明，完整依赖及源码包地址见 [uv.lock](rule-engine-python/uv.lock)。

## Python 模型编辑器

浏览器按需加载 [Ruff](https://github.com/astral-sh/ruff) 的 `@astral-sh/ruff-wasm-web` 格式化 Python 代码，使用 [Lezer Python](https://github.com/lezer-parser/python) 解析当前文件并提供代码提示。版本见前端锁文件。前端部署包附带 [Ruff 许可和第三方声明](rule-engine-web/public/licenses/ruff-wasm-web.txt)、[Lezer Python 许可](rule-engine-web/public/licenses/lezer-python-MIT.txt) 和 [Lezer 公共组件、解析运行时及高亮组件许可](rule-engine-web/public/licenses/lezer-MIT.txt)。

模型包中的其他文本文件使用 [Prettier](https://github.com/prettier/prettier)、[dprint TOML](https://github.com/dprint/dprint-plugin-toml)、[sql-formatter](https://github.com/sql-formatter-org/sql-formatter) 和 [xml-formatter](https://github.com/chrisbottin/xml-formatter) 按需格式化。前端构建会将这些组件和相关运行依赖的 MIT 许可及 Prettier 的第三方声明复制到 `dist/licenses/`。[TOML 插件许可](rule-engine-web/public/licenses/dprint-toml-MIT.txt) 取自插件的 `getLicenseText()`。JSON 与 JSONC 复用下述 jsonc-parser。

## 精确 JSON 测试配置与容量断言

- `jsonc-parser` 3.3.1：MIT，Microsoft维护的JSON AST解析器，上游源码：https://github.com/microsoft/node-jsonc-parser 。本项目启用严格JSON选项，未修改上游代码。
- 用于测试配置保留原始数字、普通业务键和字段结构，以及容量门禁按原文数字验证响应；不替换全局HTTP客户端的JSON行为。
- 版本分别锁定于`rule-engine-web/package-lock.json`和`scripts/quality-gates/package-lock.json`，容量工具可独立安装其一个依赖，无需安装前端。
- 许可证全文随前端独立部署产物复制：[jsonc-parser-MIT.txt](rule-engine-web/public/licenses/jsonc-parser-MIT.txt)。源码交付也包含该文件。

## 数据看板地图与几何处理

- `polygon-clipping` 0.15.7：MIT，https://github.com/mfogel/polygon-clipping ，用于避免境外地图数据覆盖国内来源的中国边界。
- 中国全图/省界：DataV GeoAtlas 公开下载数据；市县数据采用标注天地图来源的固定整理版本，保留整理者 MIT 声明。
- 境外行政区：geoBoundaries gbOpen，CC BY 4.0，页面保留来源链接。
- 具体版本、上游链接、处理方式及地图审核边界见 [地图来源说明](rule-engine-web/public/maps/README.md)；整理数据许可证见 [chinese-geodata-LICENSE.txt](rule-engine-web/public/maps/chinese-geodata-LICENSE.txt)。

## 台账 Markdown 与图片处理

- `vditor` 4.0.1：MIT，用于台账 Markdown 编辑与解析。上游：[Vanessa219/vditor](https://github.com/Vanessa219/vditor)；[许可证全文](rule-engine-web/public/licenses/vditor-MIT.txt)。
- `dompurify` 3.4.17：MPL-2.0 或 Apache-2.0，用于净化 Markdown 渲染结果。保留上游的 [Apache-2.0](rule-engine-web/public/licenses/dompurify-Apache-2.0.txt) 与 [MPL-2.0](rule-engine-web/public/licenses/dompurify-MPL-2.0.txt) 许可文本；上游：[cure53/DOMPurify](https://github.com/cure53/DOMPurify)。
- `diff-match-patch` 1.0.5：Apache-2.0，Vditor 的传递依赖；[许可证全文](rule-engine-web/public/licenses/diff-match-patch-Apache-2.0.txt)。
- `com.twelvemonkeys.imageio:imageio-webp` 3.15.0：BSD，用于服务端 WebP 解码，台账上传不启用 SVG 解码。上游：[haraldk/TwelveMonkeys](https://github.com/haraldk/TwelveMonkeys)；许可证随 Maven 依赖 JAR 保留。

前端许可文本随 `public/licenses/` 复制到独立部署产物。ClamAV 是通过协议连接的外部扫描服务，不包含在本项目构建产物中。


## 账单品牌图片

账单使用 JSVG 2.0.0 把已配置的 SVG Logo 转成可离线查看的 PNG。MIT 许可证随依赖 JAR 的 `META-INF/LICENSE` 提供。[上游项目](https://github.com/weisJ/jsvg)

## Faker 测试数据生成

管理服务使用 Faker v10.6.0 的官方 JavaScript 发行包，Maven 坐标为 `org.mvnpm.at.faker-js:faker:10.6.0`。上游 MIT 许可证随依赖 JAR 提供。服务内使用 GraalJS 23.0.14 执行发行包中的 ES 模块，运行时按需读取本地类路径，不需要安装 Node.js。[Faker 源码与许可证](https://github.com/faker-js/faker/tree/v10.6.0) · [GraalJS 发行元数据](https://repo.maven.apache.org/maven2/org/graalvm/js/js/23.0.14/js-23.0.14.pom)
