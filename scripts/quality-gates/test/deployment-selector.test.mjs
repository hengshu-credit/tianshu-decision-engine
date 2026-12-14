import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, existsSync, mkdtempSync, rmSync, writeFileSync, readdirSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import * as packager from '../../package-deployment.mjs'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const zip = 'tianshu-deployment-20261214T010203000Z.zip'
function plan(choices = {}, name = zip, destination = '/opt/tianshu') {
  const html = readFileSync(join(root, 'docs/deployment-selector.html'), 'utf8')
  const script = html.match(/<script id="plan">([\s\S]*?)<\/script>/)[1]
  return vm.runInNewContext(script + '\nplanDeployment', {})(choices, name, destination)
}
function render(files, extra = {}) {
  const args = ['compose', '--env-file', '.env.server.example', ...files.flatMap(name => ['-f', 'docker/' + name]), 'config', '--format', 'json']
  return JSON.parse(execFileSync('docker', args, { cwd: root, env: { ...process.env,
    MYSQL_HOST: 'mysql.remote', REDIS_HOST: 'redis.remote', ENGINE_SFTP_HOST: 'sftp.remote',
    ENGINE_SFTP_PASSWORD: 'test-only', ...extra }, encoding: 'utf8' }))
}

test('标准发布入口附带可离线阅读的选择页，包名取本次实际文件名', () => {
  const dir = mkdtempSync(join(tmpdir(), 'ts-plan-'))
  try {
    packager.writeDeploymentSelector(root, dir, zip)
    const html = readFileSync(join(dir, 'DEPLOY.html'), 'utf8')
    assert.equal(readFileSync(join(dir, 'docs/deployment-selector.html'), 'utf8'), html)
    packager.writeDeploymentReadme(root, dir)
    assert.ok(readFileSync(join(dir, 'README-DEPLOY.md'), 'utf8').includes('(docs/deployment.html#deployment-selector)'))
    assert.doesNotMatch(html, /tianshu-deployment-VERSION\.zip/)
    assert.ok(html.includes(zip))
    assert.doesNotMatch(html, /prepare-install|--local|start core|<script[^>]+src=/)
    assert.ok(!packager.entryScripts.includes('prepare-install.sh'))
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

test('外部依赖只提供连接项，不产生本机依赖、额外目录、构建或启动命令', () => {
  const selected = plan({ es: 'external', kafka: 'external', clamd: 'external', kibana: 'external' })
  assert.equal(selected.services.join(','), 'server,web')
  assert.doesNotMatch(selected.files.join(' '), /compose\.(full|mysql|redis|kafka|clamd|sftp|kibana|elasticsearch|python|client)|rule-engine-(mysql|redis|sftp)|python-runtime/)
  assert.doesNotMatch(selected.commands, /bootstrap|authorization|start core|--build|network create|\bmkdir\b/)
  assert.match(selected.env, /ELASTICSEARCH_MANAGED_BOOTSTRAP=false/)
  assert.doesNotMatch(selected.env, /MYSQL_ROOT_PASSWORD|ELASTICSEARCH_BOOTSTRAP_PASSWORD|KAFKA_ADVERTISED_HOST/)
  assert.equal(selected.commands.split('\n').filter(line => line.includes(' up ')).length, 2)
  const model = render(['docker-compose.server.yml'])
  assert.deepEqual(Object.keys(model.services).sort(), ['server', 'web'])
  assert.deepEqual(Object.keys(model.volumes).sort(), ['model-files', 'server-logs'])
  assert.equal(model.services.server.environment.MYSQL_HOST, 'mysql.remote')
})

test('本机仅选 SFTP 时复用网络和外部数据库，不引入 MySQL、Redis 和其他服务', () => {
  const selected = plan({ sftp: 'local' })
  assert.equal(selected.services.join(','), 'sftp,server,web')
  assert.match(selected.commands, /network create tianshu-server-engine/)
  assert.match(selected.env, /ENGINE_NETWORK_EXTERNAL=true/)
  assert.ok(selected.commands.indexOf('logs --no-color sftp') < selected.commands.indexOf('--wait server'))
  assert.doesNotMatch(selected.files.join(' '), /compose\.(mysql|redis|kafka|elasticsearch)/)
  const app = render(['docker-compose.server.yml'], { ENGINE_NETWORK_EXTERNAL: 'true' })
  const storage = render(['docker-compose.sftp.yml', 'docker-compose.sftp.engine-network.yml'])
  assert.equal(app.networks['rule-engine'].external, true)
  assert.equal(app.networks['rule-engine'].name, storage.networks.engine.name)
  assert.equal(storage.services.sftp.environment.MYSQL_HOST, 'mysql.remote')
})

test('外部 Python 仅增加应用连接与现有共享挂载，缺失的宿主机路径不得自动创建', () => {
  const selected = plan({ python: 'external' })
  assert.equal(selected.services.join(','), 'server,web')
  assert.ok(selected.files.includes('docker/compose.python-external.yml'))
  assert.doesNotMatch(selected.commands, /python-runtime|--build/)
  const app = render(['docker-compose.server.yml', 'compose.python-external.yml'], {
    RULE_PYTHON_ENDPOINTS: 'runtime.remote:50051', PYTHON_MANAGEMENT_TOKEN: 'a'.repeat(32), PYTHON_EXECUTION_TOKEN: 'b'.repeat(32),
    PYTHON_SHARED_EXCHANGE_DIR: '/srv/exchange', PYTHON_CLIENT_TLS_DIR: '/srv/client-tls',
  })
  assert.deepEqual(Object.keys(app.services).sort(), ['server', 'web'])
  assert.equal(app.services.server.environment.RULE_PYTHON_ENDPOINTS, 'runtime.remote:50051')
  for (const path of ['/exchange', '/tls']) {
    const mount = app.services.server.volumes.find(row => row.target === path)
    assert.equal(mount.type, 'bind')
    assert.notEqual(mount.bind?.create_host_path, true)
  }
  assert.equal(app.services.server.volumes.find(row => row.target === '/tls').read_only, true)
})

test('选择方案禁止把不可信包名或目录插入命令', () => {
  for (const name of ['../release.zip', 'test.zip;echo bad', '-args.zip', 'x$(bad).zip']) assert.throws(() => plan({}, name))
  for (const dir of ['/', '/root', 'foo', '/opt/../bad', '/opt/test;bad', '/opt/a\nb']) assert.throws(() => plan({}, zip, dir))
})

test('所有可选本机服务均靠显式点选，命令和解压清单可以独立审阅', () => {
  for (const [key, service] of Object.entries({ mysql: 'mysql', redis: 'redis', kafka: 'kafka', sftp: 'sftp',
    es: 'elasticsearch', clamd: 'upload-clamd', python: 'python-runtime', sdk: 'runtime-sdk', kibana: 'kibana' })) {
    const selected = plan({ [key]: 'local', ...(key === 'kibana' ? { es: 'external' } : {}) })
    assert.deepEqual([...selected.services].sort(), [service, 'server', 'web'].sort())
    const commands = selected.commands.split('\n').filter(line => line.includes(' up '))
    assert.equal(commands.length, 3)
    for (const command of commands) {
      assert.match(command, /^docker compose --env-file \.env\.(server|client) -f docker\//)
      assert.ok(command.includes('--no-deps'))
      for (const match of command.matchAll(/-f (\S+)/g)) assert.ok(selected.files.includes(match[1]), match[1])
    }
    for (const path of selected.files) {
      if (!path.startsWith('docker/runtime/') && !['BUILD-INFO.txt', 'SHA256SUMS.txt', 'README-DEPLOY.md', 'DEPLOY.html'].includes(path)) {
        assert.ok(existsSync(join(root, ['install-release.sh','deploy.py','compose-down.sh'].includes(path) ? 'scripts' : '', path)), path)
      }
    }
  }
})

test('真实 ZIP 可先列清单，再只解压应用，拒绝覆盖已有目录', () => {
  const temp = mkdtempSync(join(tmpdir(), 'ts-select-'))
  const bash = process.platform === 'win32' ? 'C:/Program Files/Git/bin/bash.exe' : 'bash'
  try {
    const dir = execFileSync(bash, ['-c', 'pwd -P'], { cwd: temp, encoding: 'utf8' }).trim() + '/site'
    const selected = plan({}, zip, dir)
    const files = [...selected.files.map(path => path.replace('*', 'index.html')), 'docker/docker-compose.mysql.yml',
      'docker/rule-engine-mysql/data/private', 'docker/docker-compose.redis.yml', 'docker/docker-compose.sftp.yml', '.env.server', '.env.client']
    execFileSync(process.platform === 'win32' ? 'python' : 'python3', ['-c',
      'import sys, zipfile, json\nwith zipfile.ZipFile(sys.argv[1], "w") as z:\n for path in json.loads(sys.argv[2]): z.writestr(path, "sample")', zip, JSON.stringify(files)], { cwd: temp })
    const run = command => execFileSync(bash, ['-ec', command], { cwd: temp, stdio: 'pipe', encoding: 'utf8' })
    run('sha256sum ' + zip + ' > ' + zip + '.sha256')
    assert.ok(run(selected.inspect).includes('docker/runtime/server.jar'))
    assert.equal(existsSync(join(temp, 'site')), false)
    run(selected.extract)
    assert.deepEqual(readdirSync(join(temp, 'site/docker')).sort(), ['docker-compose.server.yml', 'nginx', 'runtime'])
    assert.equal(existsSync(join(temp, 'site/.env.server')), false)
    writeFileSync(join(temp, 'site/.env.server'), 'original')
    assert.throws(() => run(selected.extract))
    assert.equal(readFileSync(join(temp, 'site/.env.server'), 'utf8'), 'original')
    writeFileSync(join(temp, zip + '.sha256'), '0'.repeat(64) + '  ' + zip + '\n')
    assert.throws(() => run(plan({}, zip, dir + '-bad').extract))
    assert.ok(!existsSync(join(temp, 'site-bad')))
  } finally { rmSync(temp, { recursive: true, force: true }) }
})

test('同机 SDK 复用应用网络和已有 Redis，不单独部署一套数据库', () => {
  const selected = plan({ sdk: 'local' })
  assert.match(selected.sdkEnv, /ENGINE_NETWORK_EXTERNAL=true/)
  assert.match(selected.sdkEnv, /RUNTIME_RULE_SERVER_URL=http:\/\/web:8080/)
  assert.match(selected.sdkEnv, /REDIS_HOST=\n/)
  assert.match(plan({ sdk: 'local', redis: 'local' }).sdkEnv, /REDIS_HOST=redis/)
  assert.doesNotMatch(selected.commands, /cat .env.client.example/)
  const sdk = render(['docker-compose.client.yml'], {
    ENGINE_NETWORK_EXTERNAL: 'true', ENGINE_NETWORK: 'tianshu-server-engine', DEPLOY_PROJECT: 'tianshu-client',
    SDK_ACCESS_TOKEN: 'testing', RUNTIME_CORS_ALLOWED_ORIGINS: 'http://127.0.0.1:9090', RUNTIME_RULE_SERVER_URL: 'http://web:8080',
  })
  assert.equal(sdk.networks['rule-engine'].external, true)
  assert.deepEqual(Object.keys(sdk.services), ['runtime-sdk'])
})

test('手册首页和上传指南都能进入内嵌清单，下载版复用同一份离线工具', () => {
  const read = name => readFileSync(join(root, 'docs', name), 'utf8')
  const target = 'deployment.html#deployment-selector'
  for (const name of ['index.html', 'server-upload.html', 'README.md', 'deployment-quickstart.md']) {
    assert.ok(read(name).includes(target), name)
  }
  const tutorial = read('deployment.html')
  assert.ok(tutorial.includes('href="#deployment-selector"'))
  assert.equal(tutorial.match(/id="deployment-selector"/g)?.length, 1)
  assert.match(tutorial, /<iframe[^>]*src="deployment-selector\.html\?embed=1"/)
  assert.match(tutorial, /<a href="deployment-selector\.html" download="DEPLOY.html"/)
  assert.doesNotMatch(read('deployment-selector.html'), /<script[^>]+src=|<link[^>]+stylesheet/)
  assert.ok(read('deployment.md').includes('deployment-selector.html'))
})

test('状态和日志只覆盖本机服务，同一组 Compose 的 server 与 web 合并显示', () => {
  const selected = plan({ mysql: 'external', redis: 'external', sftp: 'external', kafka: 'external', python: 'external' })
  const prefix = 'docker compose --env-file .env.server -f docker/docker-compose.server.yml -f docker/compose.python-external.yml'
  assert.deepEqual([...selected.monitor('status')], [prefix + ' ps --all server web'])
  assert.deepEqual([...selected.monitor('recent')], [prefix + ' logs --timestamps --tail 200 server web'])
  assert.deepEqual([...selected.monitor('follow', 'server')], [prefix + ' logs --follow --timestamps --tail 100 server'])
  assert.deepEqual([...selected.monitor('stats')], [prefix + ' stats --no-stream server', prefix + ' stats --no-stream web'])
  assert.deepEqual([...selected.monitor('status', 'mysql')], [])
  assert.throws(() => selected.monitor('up'))
})

test('各组件监控精确复用环境文件、Compose 覆盖和 profile，持续跟踪按栈分别复制', () => {
  const selected = plan(Object.fromEntries(['mysql','redis','sftp','es','kafka','kibana','clamd','python','sdk'].map(key => [key,'local'])))
  assert.equal(selected.services.length, 11)
  const all = selected.monitor('follow')
  assert.equal(all.length, 9)
  assert.ok(all.some(line => line.endsWith('--profile python-runtime logs --follow --timestamps --tail 100 python-runtime server web')))
  assert.ok(all.some(line => line.includes('-f docker/docker-compose.sftp.yml -f docker/docker-compose.sftp.engine-network.yml logs --follow')))
  assert.ok(all.every(line => !line.includes('\n') && !line.includes('&&')))
  for (const service of selected.services) {
    const start = selected.commands.split('\n').find(line => line.includes(' up ') && line.endsWith(' ' + service))
    const prefix = start.split(' up ')[0]
    for (const mode of ['status', 'stats', 'recent', 'follow']) {
      const rows = selected.monitor(mode, service)
      assert.equal(rows.length, 1)
      assert.ok(rows[0].startsWith(prefix + ' '))
      assert.ok(rows[0].endsWith(' ' + service))
      assert.doesNotMatch(rows[0], / (up|down|stop|restart|build|run|rm) /)
    }
    const shared = selected.monitor('status', service, true)
    const env = service === 'runtime-sdk' ? 'client' : 'server'
    assert.ok(shared[0].startsWith('docker compose --env-file config/.env.' + env + ' -f docker/'))
  }
  assert.ok(!selected.commands.includes('config/.env.'))
})
