import { cpSync, createReadStream, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { runInNewContext } from 'node:vm'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const sourceManifest = '.release-source-files.json'
const normalizedPath = value => process.platform === 'win32' ? path.resolve(value).toLowerCase() : path.resolve(value)

export function composeInvocation(composeFile, envFile, args, platform = process.platform, run = spawnSync) {
  for (const [command, prefix] of [[platform === 'win32' ? 'docker.exe' : 'docker', ['compose']],
    [platform === 'win32' ? 'docker-compose.exe' : 'docker-compose', []]]) {
    const version = run(command, [...prefix, 'version', '--short'], { encoding: 'utf8' })
    if (!version.error && version.status === 0 && Number(version.stdout.trim().replace(/^v/, '').split('.')[0]) >= 2) {
      return { command, args: [...prefix, '--project-name', 'tianshu-build', '--env-file', envFile, '-f', composeFile, ...args] }
    }
  }
  throw new Error('需要现代 Compose v2+：docker compose 或 docker-compose，不支持旧 Python Compose v1')
}

export function releaseSourceFiles(directory) {
  // --show-prefix 避免 Windows TEMP 短路径与 Git 返回的长路径不一致。
  const gitRoot = spawnSync('git', ['rev-parse', '--show-prefix'], { cwd: directory, encoding: 'utf8' })
  let files
  if (gitRoot.status === 0 && gitRoot.stdout.trim() === '') {
    const git = spawnSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard'], { cwd: directory, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 })
    if (git.status !== 0) throw new Error('无法读取交付源码清单')
    files = git.stdout.split('\0').filter(Boolean)
  } else {
    if (!existsSync(path.join(directory, sourceManifest))) throw new Error('请在 Git 源码检出目录或发布包的 source/ 目录运行')
    files = JSON.parse(readFileSync(path.join(directory, sourceManifest), 'utf8'))
  }
  return [...new Set(files)].filter(file => {
    if (typeof file !== 'string' || path.posix.isAbsolute(file) || path.win32.isAbsolute(file)
      || file.includes('\\') || file.split('/').includes('..')) throw new Error('源码清单包含非法相对路径')
    if (file.split('/').some(part => part.startsWith('.env') && !part.endsWith('.example'))) return false
    if (file.split('/').some(part => part.startsWith('pytest-of-') || part === '.pytest_cache')) return false
    if (/^(?:rule-engine-python\/\.mt-[^/]+\/|env\.(?:server|client)$|tianshu-offline-.*\.zip(?:\.sha256)?$)/.test(path.posix.normalize(file))) return false
    if (/^(?:ai-config\/|tianshu-deployment-[\w-]+-images\/|offline-plan\.json$)/.test(path.posix.normalize(file))) return false
    if (path.posix.normalize(file).startsWith('rule-engine-server/src/main/resources/sql/migrations/')) return false
    if (/^(?:rule-engine-server\/)?data\/python-exchange\//.test(path.posix.normalize(file))) return false
    if (/^docker\/rule-engine-elasticsearch\/(data|logs|snapshots)\//.test(path.posix.normalize(file))) return false
    return existsSync(path.join(directory, file)) && statSync(path.join(directory, file)).isFile()
  }).sort()
}

export function testDescription(withTests, skipJavaBuild) {
  if (!withTests) return '跳过测试；可用 --with-tests 开启'
  return skipJavaBuild ? '前端 lint 和单元测试；复用 Java 产物，未运行后端测试' : '后端测试、前端 lint 和单元测试'
}

export const entryScripts = ['install-release.sh', 'compose-down.sh']
const deploymentTools = ['deploy.py', 'deployment_report.py', 'cluster.py', 'cluster_probe.py', 'offline-images.py']

export function writeDeploymentSelector(sourceRoot, stageRoot, archiveName, offline = false, platform = 'linux/amd64') {
  if (!/^tianshu-deployment-[a-z0-9_-]+\.zip$/i.test(archiveName)) throw new Error('发布包名称无效')
  const html = readFileSync(path.join(sourceRoot, 'docs/deployment-selector.html'), 'utf8')
  let rendered = html.replace('tianshu-deployment-VERSION.zip', archiveName)
  if (offline) rendered = rendered
    .replace('<option value="offline">完全断网', '<option value="offline" selected>完全断网')
    .replace('<option value="' + platform + '">', '<option value="' + platform + '" selected>')
  mkdirSync(path.join(stageRoot, 'docs'), { recursive: true })
  writeFileSync(path.join(stageRoot, 'DEPLOY.html'), rendered)
  writeFileSync(path.join(stageRoot, 'docs/deployment-selector.html'), rendered)
}

export function writeDeploymentReadme(sourceRoot, stageRoot) {
  // 入口路径使用 ASCII，兼容对 ZIP UTF-8 文件名支持不一致的解压工具。
  writeFileSync(path.join(stageRoot, 'README-DEPLOY.md'), readFileSync(path.join(sourceRoot, 'docs', 'server-upload.md'), 'utf8')
    .replace(/\]\(([\w-]+\.(?:md|html))(?=[)#])/g, '](docs/$1')
    .replaceAll('(../docker/', '(docker/'))
}

// 清单和打包共用同一份服务选择逻辑。全量归档可以按目标机的无凭据计划选择导入。
export function fullOfflinePlan(html, archive, platform) {
  const planSource = html.match(/<script id="plan">([\s\S]*?)<\/script>/)?.[1]
  if (!planSource) throw new Error('缺少部署清单生成器')
  const { planDeployment, deliveryManifest } = runInNewContext(planSource + '\n;({planDeployment, deliveryManifest})', {})
  const local = Object.fromEntries('mysql redis sftp kafka es kibana clamd python sdk credit ai'.split(' ').map(key => [key, 'local']))
  return deliveryManifest(planDeployment({ ...local, delivery:'offline', platform }, archive, '/opt/tianshu'))
}

function buildOfflineImages(sourceRoot, stamp, platform) {
  const images = [
    ['tianshu-clamav', 'docker/clamav-offline.Dockerfile', 'docker', ['--no-cache',
      '--build-arg', 'CLAMAV_IMAGE=' + (process.env.PACKAGE_CLAMAV_IMAGE || 'clamav/clamav:1.4')]],
    ['tianshu-python-runtime', 'rule-engine-python/Dockerfile', 'rule-engine-python'],
    ['tianshu-credit-example', 'docker/rule-engine-mysql/example/Dockerfile', 'docker/rule-engine-mysql/example'],
    ['tianshu-ai-server', 'docker/ai-runtime.Dockerfile', '.'],
  ]
  for (const [name, file, context, options = []] of images) {
    const args = ['build', '--platform', platform, '--tag', name + ':' + stamp, ...options, '--file', file, context]
    const build = spawnSync('docker', args, { cwd:sourceRoot, stdio:'inherit' })
    if (build.status !== 0) throw build.error || new Error('预制镜像失败：' + name)
  }
}

async function sha256(file) {
  const hash = createHash('sha256')
  for await (const chunk of createReadStream(file)) hash.update(chunk)
  return hash.digest('hex')
}

export async function copyKycExample(root, stageRoot) {
  const kycSample = path.join('docker', 'rule-engine-mysql', 'kyc-example', '衡枢KYC-三项人脸规则.zip')
  if (existsSync(path.join(root, kycSample))) {
    if (await sha256(path.join(root, kycSample)) !== '7ef5659681583e0007760d8d5b29a4712a1892d6e841cb7743251a6bc895a7b4') {
      throw new Error('衡枢 KYC 样例包摘要不匹配')
    }
    const target = path.join(stageRoot, kycSample)
    mkdirSync(path.dirname(target), { recursive: true })
    cpSync(path.join(root, kycSample), target)
  }
}

function listFiles(directory) {
  return readdirSync(directory, { withFileTypes: true }).flatMap(entry => {
    const file = path.join(directory, entry.name)
    return entry.isDirectory() ? listFiles(file) : [file]
  }).sort()
}

async function main() {
  if (process.argv.includes('--help')) {
    console.log('--offline 使用联网准备机上的 Docker 和 Python 3.10+，构建同版 Python、AI、模拟供应商及所有默认依赖的断网镜像目录与完整运输包。')
    console.log('用法：node scripts/package-deployment.mjs [--with-tests] [--with-python-image]\nWindows: ./scripts/package-deployment.ps1\nmacOS/Linux: sh scripts/package-deployment.sh\n需要 Node.js 20.19+、Docker Linux 容器和现代 docker compose 或 docker-compose。\n输出 output/ 下的 ZIP、.zip.sha256、离线清单 DEPLOY.html、install-release.sh 和 compose-down.sh。\n--with-python-image 同时交付本版 Python Runtime 的离线镜像 TAR 和 SHA256。')
    return
  }
  for (const arg of process.argv.slice(2)) {
    if (!['--with-tests', '--with-python-image', '--offline'].includes(arg)) throw new Error(`未知参数：${arg}`)
  }
  const offline = process.argv.includes('--offline')
  const withTests = process.argv.includes('--with-tests') || process.env.PACKAGE_RUN_TESTS === 'true'
  const withPythonImage = process.argv.includes('--with-python-image')
  const skipJavaBuild = process.env.PACKAGE_SKIP_JAVA === 'true'
  const outputRoot = path.join(root, 'output')
  const stamp = new Date().toISOString().replace(/[-:.]/g, '')
  const archiveName = `tianshu-deployment-${stamp}`
  const stageRoot = path.join(outputRoot, archiveName)
  const sourceRoot = path.join(stageRoot, 'source')
  const runtimeRoot = path.join(stageRoot, 'docker', 'runtime')
  const configRoot = process.env.PACKAGE_CONFIG_DIR ? path.resolve(process.env.PACKAGE_CONFIG_DIR) : null
  if (offline && configRoot) throw new Error('断网交付请单独保管配置，不支持附带私有环境文件。')
  const mavenImage = process.env.PACKAGE_MAVEN_IMAGE || 'maven:3.9.9-eclipse-temurin-17'
  const nodeImage = process.env.PACKAGE_NODE_IMAGE || 'node:26-bookworm'
  const buildPlatform = process.env.PACKAGE_PLATFORM || 'linux/amd64'
  if (!['linux/amd64', 'linux/arm64'].includes(buildPlatform)) throw new Error('PACKAGE_PLATFORM 仅支持 linux/amd64 或 linux/arm64')
  const invocation = composeInvocation(path.join(root, 'docker', 'docker-compose.build.yml'), path.join(root, 'docker', 'build.env'), [])
  if (configRoot) for (const name of ['.env.server', '.env.client']) {
    if (!statSync(path.join(configRoot, name)).isFile()) throw new Error(`配置目录缺少 ${name}`)
  }
  // 构建与交付使用同一份源码快照，不复制本地缓存、开发产物或环境凭据。
  const files = releaseSourceFiles(root)
  mkdirSync(sourceRoot, { recursive: true })
  for (const file of files) {
    const target = path.join(sourceRoot, file)
    mkdirSync(path.dirname(target), { recursive: true })
    cpSync(path.join(root, file), target)
  }
  writeFileSync(path.join(sourceRoot, sourceManifest), JSON.stringify(files, null, 2) + '\n')
  for (const name of ['.env.server.example', '.env.client.example', 'README.md', 'LICENSE', 'NOTICE', 'THIRD_PARTY_LICENSES.md', 'docker', 'licenses', 'docs']) {
    cpSync(path.join(sourceRoot, name), path.join(stageRoot, name), { recursive: true })
  }
  await copyKycExample(root, stageRoot)
  // 从本次源码快照复制可选 Runtime，安装时由部署方选择是否启用。
  cpSync(path.join(sourceRoot, 'rule-engine-python'), path.join(runtimeRoot, 'python-runtime'), { recursive: true })
  const pythonImage = `tianshu-python-runtime:${stamp}`
  const pythonArchive = path.join(outputRoot, `${archiveName}-python-runtime.tar`)
  if (offline) buildOfflineImages(sourceRoot, stamp, buildPlatform)
  if (withPythonImage) {
    const docker = process.platform === 'win32' ? 'docker.exe' : 'docker'
    for (const args of [
      ...(offline ? [] : [['build', '--platform', buildPlatform, '--tag', pythonImage, path.join(runtimeRoot, 'python-runtime')]]),
      ['image', 'save', '--output', pythonArchive, pythonImage],
    ]) {
      const result = spawnSync(docker, args, { cwd: root, stdio: 'inherit' })
      if (result.error) throw result.error
      if (result.status !== 0) throw new Error(`Python Runtime 离线镜像构建或导出失败，退出码：${result.status ?? 'unknown'}`)
    }
    writeFileSync(`${pythonArchive}.sha256`, `${await sha256(pythonArchive)}  ${path.basename(pythonArchive)}\n`)
  }
  for (const tool of deploymentTools) cpSync(path.join(sourceRoot, 'scripts', tool), path.join(stageRoot, tool))
  writeDeploymentSelector(sourceRoot, stageRoot, `${archiveName}.zip`, offline, buildPlatform)
  for (const script of entryScripts) cpSync(path.join(sourceRoot, 'scripts', script), path.join(stageRoot, script))
  writeDeploymentReadme(sourceRoot, stageRoot)
  if (configRoot) for (const name of ['.env.server', '.env.client']) cpSync(path.join(configRoot, name), path.join(stageRoot, name))
  mkdirSync(runtimeRoot, { recursive: true })
  const env = { ...process.env, PACKAGE_SOURCE_DIR: sourceRoot.replaceAll('\\', '/'),
    PACKAGE_ARTIFACT_DIR: runtimeRoot.replaceAll('\\', '/'), PACKAGE_OUTPUT_DIR: outputRoot.replaceAll('\\', '/'),
    PACKAGE_PLATFORM: buildPlatform, PACKAGE_BUILD_IMAGE: mavenImage }
  const owner = `${process.getuid?.() ?? 0}:${process.getgid?.() ?? 0}`
  function runBuild(image, command) {
    const args = [...invocation.args, 'run', '--rm', '--no-deps', '-T', 'builder', ...command]
    console.log(`\n> ${invocation.command}${invocation.args[0] === 'compose' ? ' compose' : ''} --project-name tianshu-build ... run --rm --no-deps -T builder (${image})`)
    const result = spawnSync(invocation.command, args, { cwd: root, env: { ...env, PACKAGE_BUILD_IMAGE: image }, stdio: 'inherit' })
    if (result.error) throw result.error
    if (result.status !== 0) throw new Error(`Docker Compose 构建失败，退出码：${result.status ?? 'unknown'}`)
  }
  const copySource = 'mkdir -p /tmp/tianshu-source && cp -a /source/. /tmp/tianshu-source/ && cd /tmp/tianshu-source'
  if (skipJavaBuild) {
    for (const [module, name] of [['rule-engine-server', 'server.jar'], ['rule-engine-runtime', 'runtime.jar']]) {
      const jars = readdirSync(path.join(root, module, 'target')).filter(name => name.endsWith('.jar') && !name.endsWith('-sources.jar') && !name.endsWith('-javadoc.jar'))
      if (jars.length !== 1) throw new Error(`复用 Java 产物要求 ${module}/target 中恰好一个可执行 JAR`)
      cpSync(path.join(root, module, 'target', jars[0]), path.join(runtimeRoot, name))
    }
  } else {
    runBuild(mavenImage, ['sh', '-ec', `${copySource} && mvn -B -P!onnx-gpu clean package -DskipTests -Donnxruntime.artifactId=onnxruntime${withTests ? ' && mvn -B -P!onnx-gpu test -Donnxruntime.artifactId=onnxruntime' : ''} && cp rule-engine-server/target/rule-engine-server-*.jar /artifacts/server.jar && cp rule-engine-runtime/target/rule-engine-runtime-*.jar /artifacts/runtime.jar && chown -R ${owner} /artifacts`])
  }
  runBuild(nodeImage, ['sh', '-ec', `${copySource} && cd rule-engine-web && npm ci --no-audit --no-fund && npm run build${withTests ? ' && npm run lint && npm test' : ''} && cp -a dist /artifacts/dist && chown -R ${owner} /artifacts`])
  for (const name of ['server.jar', 'runtime.jar', 'dist/index.html']) if (!existsSync(path.join(runtimeRoot, name))) throw new Error(`缺少构建产物 ${name}`)
  const git = spawnSync('git', ['rev-parse', 'HEAD'], { cwd: root, encoding: 'utf8' })
  const status = spawnSync('git', ['status', '--porcelain'], { cwd: root, encoding: 'utf8' })
  writeFileSync(path.join(stageRoot, 'BUILD-INFO.txt'), [
    `构建时间：${new Date().toISOString()}`, `基础提交：${git.status === 0 ? git.stdout.trim() : 'source archive'}`,
    `工作区修改：${status.status === 0 ? (status.stdout.trim() ? '有' : '无') : '无 Git 元数据'}；精确构建源码见 source/`,
    `构建模式：Docker Compose（${testDescription(withTests, skipJavaBuild)}）`,
    `Java 产物：${skipJavaBuild ? '复用已有 target，未重新构建' : '本次 Docker Maven CPU 构建'}`,
    `构建平台：${buildPlatform}`, `构建镜像：${mavenImage} / ${nodeImage}`,
    `Python Runtime 离线镜像：${withPythonImage ? `${path.basename(pythonArchive)}（PYTHON_RUNTIME_IMAGE=${pythonImage}）` : offline ? 'PYTHON_RUNTIME_IMAGE=' + pythonImage : '未构建'}`,
    ...(offline ? [`离线交付：${archiveName}-images/ 和 offline-images.py，CLAMAV_IMAGE=tianshu-clamav:${stamp}，AI_SERVER_IMAGE=tianshu-ai-server:${stamp}，供应商 tianshu-credit-example:${stamp}`] : []),
    `配置：${configRoot ? '附带指定配置；升级保留服务器现有配置' : '仅含示例模板，不含本机凭据'}`,
    `首次本机快速部署：bash install-release.sh ${archiveName}.zip --quickstart。自选组件打开 DEPLOY.html。多机配置见 docs/deployment-cluster.md。`,
    `已有安装日常更新在原目录执行 bash install-release.sh ${archiveName}.zip，详细说明见 README-DEPLOY.md。`,
    '逐项启动服务请使用部署清单中的 docker compose 命令。外部依赖仅填写连接参数。',
    '目录布局：外层 config/docker 管理生效配置和共享服务，deploy-prod/current 为当前应用，previous 保留上一版。',
    '旧 deploy-prod 首次使用 --adopt-layout 整理；外层原 env 仅为备份，不参与启动。普通更新不重启共享基础设施。',
    '数据库结构由 server 启动时按 schema.sql 比对、升级和复核，结果见 [SchemaUpgrade] 日志。'
  ].join('\n') + '\n')
  const sums = []
  for (const file of listFiles(stageRoot)) sums.push(`${await sha256(file)}  ${path.relative(stageRoot, file).split(path.sep).join('/')}`)
  writeFileSync(path.join(stageRoot, 'SHA256SUMS.txt'), sums.join('\n') + '\n')
  runBuild(mavenImage, ['sh', '-ec', `jar --create --no-manifest --file /output/${archiveName}.zip -C /output/${archiveName} . && chown ${owner} /output/${archiveName}.zip`])
  const archive = path.join(outputRoot, `${archiveName}.zip`)
  const digest = await sha256(archive)
  writeFileSync(`${archive}.sha256`, `${digest}  ${path.basename(archive)}\n`)
  const entry = path.join(outputRoot, 'install-release.sh')
  for (const script of [...entryScripts, ...deploymentTools, 'DEPLOY.html']) cpSync(path.join(stageRoot, script), path.join(outputRoot, script))
  if (offline) {
    const manifest = fullOfflinePlan(readFileSync(path.join(stageRoot,'DEPLOY.html'),'utf8'), path.basename(archive), buildPlatform)
    const planName = archiveName + '-all.json'
    writeFileSync(path.join(outputRoot,planName), JSON.stringify(manifest, null, 2) + '\n')
    const bundle = archiveName + '-images'
    const python = process.platform === 'win32' ? 'python' : 'python3'
    const args = ['--plan', planName, '--bundle', bundle]
    for (const command of [['offline-images.py', 'export'], [path.join(sourceRoot, 'scripts/package-offline-delivery.py')]]) {
      const result = spawnSync(python, ['-B', '-X', 'utf8', ...command, ...args], { cwd: outputRoot, stdio: 'inherit' })
      if (result.status !== 0) throw result.error || new Error('离线归档不完整，请核对镜像导出与交付校验结果。')
    }
    console.log('镜像目录：' + path.join(outputRoot,bundle) + '\n脚本 SHA256：' + await sha256(path.join(outputRoot, 'offline-images.py')))
  }
  console.log(`\n部署包：${archive}\nSHA256：${digest}\n校验文件：${archive}.sha256\n首次部署清单：${path.join(outputRoot, 'DEPLOY.html')}\n更新入口：${entry}\n停止入口：${path.join(outputRoot, 'compose-down.sh')}\n已有安装更新时执行 bash install-release.sh ${path.basename(archive)}`)
  if (withPythonImage) console.log(`Python Runtime 离线镜像：${pythonArchive}\n校验文件：${pythonArchive}.sha256\nPYTHON_RUNTIME_IMAGE=${pythonImage}`)
}

if (process.argv[1] && normalizedPath(process.argv[1]) === normalizedPath(fileURLToPath(import.meta.url))) {
  main().catch(error => { console.error(error.message); process.exitCode = 1 })
}
