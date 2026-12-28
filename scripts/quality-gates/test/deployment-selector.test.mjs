import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync, readdirSync } from 'node:fs'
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
  return vm.runInNewContext(script + '\nplanDeployment', {})(choices, name, destination, 'split')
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
        const tools = ['install-release.sh','deploy.py','deployment_report.py','cluster_probe.py','cluster.py','compose-down.sh']
        assert.ok(existsSync(join(root, tools.includes(path) ? 'scripts' : '', path)), path)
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

function unified(choices, project = 'tianshu') {
  const html = readFileSync(join(root, 'docs/deployment-selector.html'), 'utf8')
  const script = html.match(/<script id="plan">([\s\S]*?)<\/script>/)[1]
  const make = vm.runInNewContext(script + '\nplanDeployment', {})
  return project === 'tianshu' ? make(choices, zip, '/opt/tianshu') : make(choices, zip, '/opt/tianshu', 'unified', project)
}

function checkUnified(selected) {
  assert.ok(selected.composeYaml)
  const dir = mkdtempSync(join(tmpdir(), 'ts-unified-'))
  try {
    mkdirSync(join(dir, 'docker'))
    // 旧目录遗留的 .env 不应替代 --env-file 提供的本次部署配置。
    writeFileSync(join(dir, 'docker/.env'), 'SERVER_LOG_LEVEL=DEBUG\nRULE_KAFKA_GROUP_ID=unexpected\n')
    for (const file of selected.files.filter(f => f.endsWith('.yml') || f === 'docker/build.env')) {
      writeFileSync(join(dir, file), readFileSync(join(root, file)))
    }
    writeFileSync(join(dir, 'docker/compose.yaml'), selected.composeYaml)
    const fake = text => text.replace(/^([A-Z_0-9]+)=$/gm, '$1=fixture')
    writeFileSync(join(dir, '.env.server'), fake(selected.env))
    if (selected.sdkEnv) writeFileSync(join(dir, '.env.client'), fake(selected.sdkEnv))
    const prefix = selected.monitor('status')[0].split(' ps ')[0]
    const cmd = prefix.split(' ')
    assert.equal(cmd.shift(), 'docker')
    assert.ok(cmd.includes('docker/compose.yaml'))
    const env = { ...process.env, PYTHON_CLIENT_TLS_DIR: '/test/certs', PYTHON_SHARED_EXCHANGE_DIR: '/test/share' }
    for (const key of ['COMPOSE_PROJECT_NAME', 'COMPOSE_PROFILES', 'DEPLOY_PROJECT', 'ENGINE_NETWORK']) delete env[key]
    const result = JSON.parse(execFileSync('docker', [...cmd, 'config', '--format', 'json'], { cwd: dir, env, encoding: 'utf8' }))
    assert.deepEqual(Object.keys(result.services).sort(), [...selected.services].sort())
    if (selected.creditImport) {
      const demo = JSON.parse(execFileSync('docker', [...cmd, '--profile', 'example-data', 'config', '--format', 'json'], { cwd: dir, env, encoding: 'utf8' }))
      const importer = demo.services['example-data-import']
      assert.equal(importer.environment.MYSQL_HOST, 'mysql')
      assert.equal(importer.environment.REDIS_HOST, 'redis')
      assert.equal(importer.environment.ENGINE_SFTP_HOST, result.services.server.environment.ENGINE_SFTP_HOST)
      assert.equal(importer.environment.UPLOAD_ANTIVIRUS_HOST, result.services.server.environment.UPLOAD_ANTIVIRUS_HOST)
      assert.equal(demo.services['example-supplier'].environment.EXAMPLE_ENGINE_URL, 'http://server:8080')
      assert.equal(demo.services['example-supplier'].ports, undefined)
      assert.equal(importer.depends_on['example-supplier'].condition, 'service_started')
      assert.equal(demo.services['example-supplier'].depends_on['example-provision'].condition, 'service_completed_successfully')
      if (selected.isolated) {
        assert.equal(selected.creditImport, prefix + ' --profile example-data run --rm --pull never example-data-import')
        assert.equal(demo.services['example-supplier'].image, 'tianshu-credit-example:20261214T010203000Z')
        for (const service of Object.values(demo.services)) {
          assert.equal(service.pull_policy, 'never')
          assert.equal(service.build, undefined)
        }
      } else {
        assert.equal(selected.creditImport, prefix + ' --profile example-data build example-supplier &&\n' +
          prefix + ' --profile example-data run --rm example-data-import')
      }
    }
    assert.notEqual(result.services.server.environment.RULE_KAFKA_GROUP_ID, 'unexpected')
    // 更新入口会临时通过标准输入叠加探测容器，必须能看到 include 引入的应用网络。
    const probe = { services: { 'tianshu-connection-probe': { image:'scratch', networks:['rule-engine'] } } }
    execFileSync('docker', [...cmd, '-f', '-', 'config', '--quiet'], { cwd: dir, env, input: JSON.stringify(probe) })
    for (const service of selected.services) {
      assert.ok(result.services[service].networks['rule-engine'] !== undefined, service)
      assert.ok(selected.commands.includes(prefix + ' up -d --no-deps --wait '))
      assert.equal(selected.monitor('status', service)[0], prefix + ' ps --all ' + service)
    }
    assert.equal(selected.monitor('follow').length, 1)
    assert.equal(selected.monitor('recent').length, 1)
    assert.equal(selected.monitor('stats').length, selected.services.length)
    assert.ok(!selected.commands.includes('network create'))
    assert.equal(selected.monitor('restart','server')[0], prefix + ' restart server')
    assert.equal(selected.monitor('stop','web')[0], prefix + ' stop web')
    assert.equal(selected.monitor('start','web')[0], prefix + ' start web')
    assert.throws(() => selected.monitor('stop'))
    assert.doesNotMatch(selected.commands, /down -v|--remove-orphans/)
    return result
  } finally { rmSync(dir, { recursive: true, force: true }) }
}

test('统一清单默认只有应用，既有外部连接不会带入本地服务和卷', () => {
  const selected = unified({ python:'external', es:'external', kafka:'external', clamd:'external', kibana:'external' })
  const model = checkUnified(selected)
  assert.equal(model.name, 'tianshu')
  assert.equal(model.networks['rule-engine'].name, 'tianshu-engine')
  assert.deepEqual(Object.keys(model.volumes).sort(), ['model-files','server-logs'])
  assert.deepEqual(Object.keys(model.services).sort(), ['server','web'])
  assert.equal(model.services.server.environment.RULE_PYTHON_ENDPOINTS, 'fixture')
  assert.match(selected.monitor('status')[0], /--env-file \.env.server -f docker\/compose.yaml ps --all server web$/)
  assert.doesNotMatch(selected.commands, /authorization|bootstrap|\.env\.client/)
  assert.equal(selected.sdkEnv, '')
})

test('衡枢真信只在独立勾选后生成演示依赖和单独导入命令，正常启动不写入样例', () => {
  const base = { mysql: 'local', redis: 'local', sftp: 'local', clamd: 'local' }
  const normal = unified(base)
  assert.doesNotMatch(normal.composeYaml + normal.extract, /example-supplier|data-tianshu-example/)
  const choices = { ...base, credit: 'local' }
  for (const clamd of ['local', 'external']) {
    const demo = unified({ ...choices, clamd })
    assert.match(demo.creditImport, /--profile example-data run --rm example-data-import/)
    assert.doesNotMatch(demo.commands + demo.upgrade, /example-data|example-supplier/)
    for (const path of ['data-tianshu-example.sql', 'example/Dockerfile', 'example/sshd_config']) {
      assert.ok(demo.files.includes('docker/rule-engine-mysql/' + path))
      assert.ok(existsSync(join(root, 'docker/rule-engine-mysql', path)))
    }
    checkUnified(demo)
  }
  assert.throws(() => plan(choices), /统一项目/)
  for (const [key, mode] of [['mysql', 'external'], ['redis', 'external'], ['clamd', 'off']]) {
    assert.throws(() => unified({ ...choices, [key]: mode }), /衡枢真信/)
  }
})

test('仅本机 SFTP 与外部数据库共享同一应用网络，保持原制品路径', () => {
  const selected = unified({sftp:'local'}, 'ts_site-1')
  const model = checkUnified(selected)
  assert.deepEqual(Object.keys(model.services).sort(), ['server','sftp','web'])
  assert.equal(model.name, 'ts_site-1')
  assert.equal(model.services.sftp.environment.MYSQL_HOST, 'fixture')
  assert.equal(model.services.server.environment.ENGINE_SFTP_HOST, 'sftp')
  assert.equal(model.volumes['sftp-data'].name, 'ts_site-1_sftp-data')
  assert.match(model.services.sftp.volumes.find(v=>v.target==='/app/server.jar').source, /docker[\\/]rule-engine-sftp[\\/]server.jar$/)
  assert.doesNotMatch(selected.files.join(' '), /sftp.engine-network|compose.mysql|compose.redis/)
  assert.ok(selected.commands.indexOf('logs --no-color sftp') < selected.commands.indexOf('--wait server'))
})

test('同机全部组件统一命令、卷和应用网络，授权任务仅按需启动', () => {
  const selected = unified(Object.fromEntries(['mysql','redis','sftp','es','kafka','kibana','clamd','python','sdk'].map(key=>[key,'local'])))
  const model = checkUnified(selected)
  assert.equal(selected.services.length, 11)
  assert.equal(model.name, 'tianshu')
  assert.equal(model.services.server.environment.MYSQL_HOST,'mysql')
  assert.equal(model.services.server.environment.REDIS_HOST,'redis')
  assert.equal(model.services['runtime-sdk'].environment.RULE_SERVER_URL,'http://web:8080')
  assert.equal(model.services['runtime-sdk'].environment.REDIS_HOST,'redis')
  assert.doesNotMatch(selected.sdkEnv, /^(?:REDIS_|APP_BIND_ADDRESS=)/m)
  assert.equal(model.networks['python-bus'].internal,true)
  assert.match(model.services['python-runtime'].build.context, /docker[\\/]runtime[\\/]python-runtime$/)
  assert.equal(model.services['python-runtime'].environment.UV_OFFLINE, undefined)
  assert.equal(model.services['upload-clamd'].environment.CLAMAV_NO_FRESHCLAMD, 'false')
  assert.equal(model.services['upload-clamd'].image, 'clamav/clamav:1.4')
  assert.equal(model.volumes['kafka-data'].name,'tianshu_kafka-data')
  assert.match(selected.monitor('status')[0], /^docker compose --env-file \.env\.client --env-file \.env\.server -f docker\/compose.yaml --profile python-runtime ps --all /)
  assert.match(selected.monitor('follow','',true)[0], /--env-file config\/\.env\.client --env-file config\/\.env\.server/)
  assert.ok(selected.commands.includes('run --rm --no-deps es-authorization'))
  assert.ok(selected.commands.includes('run --rm --no-deps kibana-bootstrap'))
  assert.ok(!selected.composeYaml.includes('fixture'))
  assert.equal(selected.commands.split('\n').filter(line=>line.includes(' up ')).length,11)
  assert.doesNotMatch(selected.commands, / -f docker\/docker-compose\./)
})

test('断网部署在启动扫描前预检实际签名卷，Python 只使用导入的镜像和本地依赖', () => {
  const selected = unified({ delivery:'offline', python:'local', clamd:'local' })
  const model = checkUnified(selected)
  const runtime = model.services['python-runtime']
  assert.equal(runtime.environment.UV_OFFLINE, '1')
  assert.equal(runtime.build, undefined)
  assert.equal(runtime.pull_policy, 'never')
  assert.equal(model.services['upload-clamd'].environment.CLAMAV_NO_FRESHCLAMD, 'true')
  assert.equal(model.services['upload-clamd'].image, 'tianshu-clamav:20261214T010203000Z')
  for (const {commands} of [selected, plan({ delivery:'offline', clamd:'local' })]) {
    assert.match(commands, /run --rm --no-deps --pull never --entrypoint sh upload-clamd .*main\.cvd.*daily.*bytecode/)
    assert.ok(commands.indexOf('main.cvd') < commands.indexOf('--wait-timeout 900 upload-clamd'))
    assert.match(commands, /&&\ndocker compose .*up .*--pull never --wait-timeout 900 upload-clamd/)
  }
})

test('本机 Kibana 连接外部 ES，不引入管理任务或 ES 文件挂载', () => {
  const selected = unified({es:'external', kibana:'local'})
  const model = checkUnified(selected)
  assert.deepEqual(Object.keys(model.services).sort(), ['kibana','server','web'])
  assert.doesNotMatch(selected.composeYaml, /service: (?:es-authorization|kibana-bootstrap)|docker-compose.elasticsearch/)
  assert.doesNotMatch(selected.commands, / run |bootstrap/)
  assert.match(selected.env,/KIBANA_SERVICE_ACCOUNT_TOKEN=/)
})

test('全组件断网安装只消费预制镜像，SDK 鉴权参数传到容器，常驻供应商可独立查看日志', () => {
  const selected = unified({ ...allLocal, delivery:'offline', ai:'local', credit:'local', collector:'local' })
  const credentials = {
    RULE_USERNAME:'test-user', RULE_PASSWORD:'test-password', RULE_API_KEY_PLACEMENT:'QUERY',
    RULE_API_KEY_NAME:'custom', RULE_API_KEY:'key', RULE_ACCESS_KEY:'access', RULE_HMAC_SECRET:'secret',
    RULE_TOKEN_EXCHANGE_ENABLED:'false',
  }
  for (const [key,value] of Object.entries(credentials)) {
    selected.sdkEnv = selected.sdkEnv.replace(new RegExp('^' + key + '=.*$', 'm'), key + '=' + value)
  }
  const result = checkUnified(selected)
  for (const [key,value] of Object.entries(credentials)) assert.equal(result.services['runtime-sdk'].environment[key], value)
  assert.equal(result.services.server.image, 'tianshu-ai-server:20261214T010203000Z')
  assert.match(selected.monitor('recent','example-supplier')[0], /--profile example-data logs .*example-supplier$/)
  assert.ok(selected.files.includes('docker/rule-engine-elasticsearch/service-logs/*'))
  assert.doesNotMatch(selected.commands + selected.creditImport, / --build\b|\bbuild example-supplier/)
})

test('断网环境中私有 ES 证书同时挂入 Java 和 Kibana，GPU 覆盖不恢复现场构建', () => {
  const selected = unified({ delivery:'offline', python:'local', gpu:'local', es:'external', esCA:'local', kibana:'local' })
  selected.env = selected.env.replace('KIBANA_ES_CA_FILE=\n', 'KIBANA_ES_CA_FILE=/test/ca.pem\n')
  const { services } = checkUnified(selected)
  assert.equal(services.server.environment.USE_SYSTEM_CA_CERTS, '1')
  for (const [name, path] of [['server','/certificates/tianshu-es.crt'],['kibana','/usr/share/kibana/config/elasticsearch-ca.pem']]) {
    const mount = services[name].volumes.find(v => v.target === path)
    assert.equal(mount.read_only, true)
    assert.match(mount.source, /ca\.pem$/)
  }
  assert.equal(services['python-runtime'].build, undefined)
  assert.equal(services['python-runtime'].deploy.resources.reservations.devices[0].driver,'nvidia')
})

test('项目名不允许注入命令、路径或不合法的 Compose 名称', () => {
  for (const value of ['abc;exit','../abc','-x','Example','x y','test:demo','']) assert.throws(()=>unified({},value))
})

const allLocal = Object.fromEntries(['mysql','redis','sftp','es','kafka','kibana','clamd','python','sdk'].map(key => [key,'local']))

test('Kibana 内网绑定和独立代理网络随实际拓扑导出，Python 离线更新沿用本机镜像', () => {
  const selection = { es:'local', kibana:'local', python:'local', pythonImage:'offline' }
  const lan = unified({ ...selection, kibanaProxy:'lan' })
  assert.match(lan.env, /^TIANSHU_SERVICE_BIND_IP=$/m)
  lan.env = lan.env.replace('TIANSHU_SERVICE_BIND_IP=', 'TIANSHU_SERVICE_BIND_IP=192.0.2.18')
    .replace('KIBANA_HOST_PORT=8090','KIBANA_HOST_PORT=28092')
  const model = checkUnified(lan)
  assert.deepEqual(model.services.kibana.ports.map(p => p.host_ip).sort(), ['127.0.0.1', '192.0.2.18'])
  assert.ok(model.services.kibana.ports.every(p => String(p.published) === '28092'))
  assert.match(lan.commands, /--no-build --pull never python-runtime/)
  assert.doesNotMatch(lan.commands, /--build /)
  assert.match(lan.upgrade, /--python-offline$/)
  assert.match(lan.commands, /verify es kibana --public$/)
  const npm = unified({ ...selection, kibanaProxy:'npm' })
  assert.match(npm.env, /^NPM_NETWORK=$/m)
  const npmModel = checkUnified(npm)
  assert.ok(npmModel.networks['npm-ingress'].external)
  assert.deepEqual(Object.keys(npmModel.services.kibana.networks).sort(), ['npm-ingress','rule-engine'])
  assert.deepEqual(Object.keys(npmModel.services.elasticsearch.networks), ['rule-engine'])
  for (const [mode, overlay] of [['lan','publish-ports/kibana.yml'], ['npm','docker-compose.kibana.npm-network.yml']]) {
    const split = plan({ ...selection, kibanaProxy:mode })
    assert.ok(split.files.includes('docker/' + overlay))
    assert.ok(split.monitor('status','kibana')[0].includes('-f docker/' + overlay))
    assert.ok(split.commands.includes('-f docker/' + overlay))
    assert.ok(split.files.includes('docker/es-authorization.ca.yml'))
    assert.ok(split.files.includes('docker/docker-compose.kibana.ca.yml'))
  }
  assert.doesNotMatch(unified({ python:'external', pythonImage:'offline' }).upgrade, /--python-offline/)
})

test('环境文件按部署位置和用途选择参数，覆盖两个示例的全部字段且不带示例密钥', () => {
  const split = plan(allLocal)
  const remote = unified({ python: 'external', es: 'external', kibana: 'local', sdk: 'local' })
  const local = unified(allLocal)
  const withAi = [plan({ ai: 'local' }), unified({ ai: 'local' })]
  for (const selected of withAi) {
    assert.match(selected.env, /^(?:# *)?TIANSHU_DSH_NATIVE_PORT_BASE=18760$/m)
    assert.match(selected.env, /^(?:# *)?TIANSHU_DSH_NATIVE_PORT_COUNT=10$/m)
  }
  for (const selected of [split, local, remote]) assert.doesNotMatch(selected.env, /TIANSHU_DSH_NATIVE_PORT_/)
  for (const [file, texts] of [
    ['server', [split.env, local.env, remote.env, ...withAi.map(selected => selected.env)]],
    ['client', [split.sdkEnv, local.sdkEnv]]
  ]) {
    const template = readFileSync(join(root, '.env.' + file + '.example'), 'utf8')
    const keys = text => [...text.matchAll(/^(?:# *)?([A-Z][A-Z_0-9]+)=/gm)].map(match => match[1])
    const available = new Set(texts.flatMap(keys))
    assert.deepEqual(keys(template).filter(key => !available.has(key)), [])
    for (const text of texts) {
      assert.equal(keys(text).length, new Set(keys(text)).size, '配置键必须唯一')
      for (const [, secret] of template.matchAll(/^[A-Z_]+(?:PASSWORD|TOKEN|MASTER_KEY|PRIVATE_KEY|PUBLIC_KEY)=(.{16,})$/gm)) {
        assert.ok(!text.includes(secret), '不得把公开的示例凭据写入部署文件')
      }
    }
  }
  assert.ok(local.env.indexOf('RULE_AUTH_MASTER_KEY=') < local.env.indexOf('SERVER_CPU_LIMIT='))
  assert.ok(local.env.indexOf('PYTHON_EXECUTION_TOKEN=') < local.env.indexOf('SERVER_CPU_LIMIT='))
  assert.match(local.env, /^REDIS_HOST_PORT=6379$/m)
  assert.match(local.env, /^PYTHON_RUNTIME_MAX_WORKERS=4$/m)
  assert.doesNotMatch(remote.env, /MYSQL_ROOT_PASSWORD|REDIS_MAXMEMORY|PYTHON_CPU_LIMIT|KAFKA_PASSWORD|CLAMAV_IMAGE/)
  assert.match(remote.env, /^KIBANA_SERVICE_ACCOUNT_TOKEN=$/m)
  assert.doesNotMatch(unified({}).env, /PYTHON_MANAGEMENT_TOKEN|KIBANA_PUBLIC_URL|KAFKA_SERVER_APPLICATION_JSON|RULE_SEARCH_PASSWORD/)
})

test('32 位编码只初始化新凭据，客户端复用同机 Redis，外部密码和指纹留空', async () => {
  const { webcrypto } = await import('node:crypto')
  const script = readFileSync(join(root, 'docs/deployment-selector.html'), 'utf8').match(/<script id="plan">([\s\S]*?)<\/script>/)[1]
  const { randomCode, fillSecrets } = vm.runInNewContext(script + '\n;({randomCode, fillSecrets})', { crypto: webcrypto })
  const generated = Array.from({length: 64}, () => randomCode())
  assert.equal(new Set(generated).size, 64)
  assert.ok(generated.every(code => /^[A-Za-z0-9_-]{32}$/.test(code) && new Set(code).size >= 8))
  const values = { RULE_AUTH_MASTER_KEY: 'already-configured' }
  fillSecrets(plan(allLocal), values)
  assert.equal(values.RULE_AUTH_MASTER_KEY, 'already-configured')
  const passwords = ['MYSQL_ROOT_PASSWORD','MYSQL_PASSWORD','REDIS_PASSWORD','ENGINE_SFTP_PASSWORD','KAFKA_PASSWORD',
    'ELASTICSEARCH_BOOTSTRAP_PASSWORD','RULE_SEARCH_PASSWORD','PYTHON_MANAGEMENT_TOKEN','PYTHON_EXECUTION_TOKEN','SDK_ACCESS_TOKEN']
  assert.ok(passwords.every(key => values[key]?.length === 32))
  assert.equal(new Set(passwords.map(key => values[key])).size, passwords.length)
  const external = {}
  fillSecrets(unified({es:'external', python:'external', sdk:'local'}), external)
  assert.deepEqual(Object.keys(external).sort(), ['RULE_AUTH_MASTER_KEY', 'SDK_ACCESS_TOKEN'])
})

test('导出的会话、邮件、日志留存和模型参数可经统一 Compose 传入 server', () => {
  const selected = unified({})
  const changes = {
    SESSION_TIMEOUT:'45m', CONSOLE_SMTP_HOST:'smtp.example.org', CONSOLE_REGISTRATION_ENABLED:'false',
    RULE_LOG_RETENTION_BATCH_SIZE:'321', RULE_MODEL_EXECUTION_PARALLELISM:'3', RULE_EXECUTION_QUEUE_CAPACITY:'77',
  }
  for (const [key, value] of Object.entries(changes)) {
    assert.ok(selected.env.split('\n').some(line => line.startsWith(key + '=')), key)
    selected.env = selected.env.replace(new RegExp('^' + key + '=.*$', 'm'), key + '=' + value)
  }
  const actual = checkUnified(selected).services.server.environment
  for (const [key, value] of Object.entries(changes)) assert.equal(actual[key], value, key)
})

test('本机记录仅含当前可编辑的普通配置，排除凭据、含认证信息的地址及只读派生项', () => {
  const html = readFileSync(join(root, 'docs/deployment-selector.html'), 'utf8')
  const script = html.match(/<script id="plan">([\s\S]*?)<\/script>/)[1]
  const filter = vm.runInNewContext(script + '\nrememberedFields', {})
  const config = plan(allLocal)
  const credentials = Object.fromEntries(config.generate.map(key => [key, 'sensitive']))
  const saved = filter(config.server, {
    ...credentials, RULE_SEARCH_API_KEY: 'sensitive', KIBANA_SETUP_PASSWORD: 'sensitive',
    KAFKA_SERVER_APPLICATION_JSON: '{"password":"sensitive"}', CONSOLE_SMTP_PASSWORD: 'sensitive',
    RULE_SEARCH_URL: 'https://user:sensitive@search.example', KIBANA_PUBLIC_URL: 'https://example.org/es?token=sensitive',
    SERVER_JAVA_TOOL_OPTIONS: '-Ddb.password=sensitive', REDIS_PORT: '26379', DEPLOY_PROJECT: 'wrong',
    SERVER_PORT: '9999', FRONTEND_PORT: '28085', SERVER_REPLICAS: '3', MYSQL_DATABASE: 'site_db',
    RULE_SEARCH_ENABLED: 'false', RULE_LOG_RETENTION_ENABLED: 'invalid', UNKNOWN: 'ignore',
  }, 'env', allLocal)
  assert.deepEqual({ ...saved }, {
    FRONTEND_PORT: '28085', SERVER_REPLICAS: '3', MYSQL_DATABASE: 'site_db', RULE_SEARCH_ENABLED: 'false',
  })
  const client = filter(config.client, {
    ...credentials, REDIS_HOST:'stale', RUNTIME_PROJECT_ACCESS_TOKEN:'sensitive', RULE_GLOBAL_PRIVATE_KEY:'sensitive',
    DELIVERY_STORE_KEY:'sensitive', SDK_RULE_ALLOWED_CODES:'rule_A,rule_B', KAFKA_SDK_APPLICATION_JSON:'sensitive',
  }, 'sdkEnv', allLocal)
  assert.deepEqual({ ...client }, { SDK_RULE_ALLOWED_CODES:'rule_A,rule_B' })
  const external = filter(unified({}).server, {
    REDIS_HOST:'redis.company', REDIS_PORT:'16379', REDIS_MAXMEMORY:'256mb', MYSQL_USERNAME:'app',
    MYSQL_HOST:'bad\nKEY=value', MYSQL_DATABASE:42, RULE_KAFKA_GROUP_ID:'obsolete'
  }, 'env', {})
  assert.deepEqual({ ...external }, { REDIS_HOST:'redis.company', REDIS_PORT:'16379', MYSQL_USERNAME:'app' })
})
