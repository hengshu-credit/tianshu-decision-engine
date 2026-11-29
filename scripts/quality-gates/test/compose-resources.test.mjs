import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync, readdirSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const topologies = {
  'docker-compose.yml': ['server', 'web'],
  'docker-compose.server.yml': ['server', 'web'],
  'docker-compose.full.yml': ['server', 'mysql', 'redis', 'web', 'kafka'],
  'docker-compose.mysql.yml': ['mysql'],
  'docker-compose.redis.yml': ['redis'],
  'docker-compose.kafka.yml': ['kafka'],
}

test('端口指南、服务及端口覆盖文件使用的参数均可在服务端模板中找到', () => {
  const template = readFileSync(path.join(root, '.env.server.example'), 'utf8')
  const keys = new Set([...template.matchAll(/^(?:#\s*)?([A-Z][A-Z0-9_]+)=/gm)].map(match => match[1]))
  const dir = path.join(root, 'docker', 'publish-ports')
  const guide = readFileSync(path.join(dir, 'README.md'), 'utf8').match(/~~~dotenv\r?\n([\s\S]*?)~~~/)[1]
  const files = [
    ...['sftp', 'elasticsearch', 'elasticvue2', 'elasticvue.npm-network', 'clamd'].map(mode => path.join(root, 'docker', `docker-compose.${mode}.yml`)),
    ...readdirSync(dir).filter(file => file.endsWith('.yml')).map(file => path.join(dir, file))
  ]
  const referenced = new Set([...guide.matchAll(/^([A-Z][A-Z0-9_]+)=/gm)].map(match => match[1]))
  for (const file of files) {
    for (const match of readFileSync(file, 'utf8').matchAll(/(?<!\$)\$\{([A-Z][A-Z0-9_]*)/g)) referenced.add(match[1])
  }
  assert.deepEqual([...referenced].filter(key => !keys.has(key)).sort(), [], '.env.server.example 缺少部署参数')
})

test('自定义的六个宿主机端口与容器内业务连接独立', () => {
  const guide = readFileSync(path.join(root, 'docker/publish-ports/README.md'), 'utf8')
  const block = guide.match(/~~~dotenv\r?\n([\s\S]*?)~~~/)[1]
  const settings = Object.fromEntries(block.trim().split(/\r?\n/).filter(Boolean).map(line => line.split('=')))
  const env = { ...process.env, ...settings, ENGINE_SFTP_PASSWORD: 'render-only', ELASTICSEARCH_BOOTSTRAP_PASSWORD: 'render-only' }
  function render(mode, overlay) {
    const files = ['-f', 'docker/docker-compose.' + mode + '.yml']
    if (overlay) files.push('-f', 'docker/publish-ports/' + mode + '.yml')
    const args = ['compose', '--env-file', '.env.client.example', '--env-file', '.env.server.example', ...files, 'config', '--format', 'json']
    return JSON.parse(execFileSync('docker', args, { cwd: root, env, encoding: 'utf8' })).services
  }
  function ports(service) {
    return service.ports.map(p => [p.host_ip, Number(p.published), Number(p.target)]).sort()
  }
  const ip = settings.TIANSHU_SERVICE_BIND_IP
  for (const mode of ['server', 'full']) {
    const { server, web } = render(mode, false)
    assert.deepEqual(ports(web), [[ip, 28085, 80], [ip, 28086, 8080]].sort())
    assert.equal(server.environment.ENGINE_SFTP_HOST, 'sftp')
    assert.equal(server.environment.ENGINE_SFTP_PORT, '2222')
    assert.equal(server.environment.RULE_SEARCH_URL, 'http://elasticsearch:9200')
    assert.equal(server.environment.UPLOAD_ANTIVIRUS_HOST, 'upload-clamd')
    assert.equal(server.environment.UPLOAD_ANTIVIRUS_PORT, '3310')
  }
  const { sftp } = render('sftp', true)
  assert.deepEqual(ports(sftp), [['0.0.0.0', 28090, 2222]])
  assert.equal(sftp.environment.ENGINE_SFTP_PORT, '2222')
  for (const [service, mode, outside, inside] of [['elasticsearch', 'elasticsearch', 28091, 9200], ['elasticvue', 'elasticvue2', 28092, 8080]]) {
    assert.deepEqual(ports(render(mode, true)[service]), [['127.0.0.1', outside, inside], [ip, outside, inside]].sort())
  }
  assert.deepEqual(ports(render('clamd', true)['upload-clamd']), [[ip, 28093, 3310]])
})

test('ES 主文件及快照覆盖文件使用安装目录的持久化路径', () => {
  const base = ['compose', '--env-file', '.env.server.example', '-f', 'docker/docker-compose.elasticsearch.yml']
  const env = { ...process.env, ELASTICSEARCH_BOOTSTRAP_PASSWORD: 'compose-render-only' }
  for (const snapshots of [false, true]) {
    const files = snapshots ? ['-f', 'docker/docker-compose.elasticsearch.snapshot.yml'] : []
    const config = JSON.parse(execFileSync('docker', [...base, ...files, 'config', '--format', 'json'],
      { cwd: root, env, encoding: 'utf8' }))
    const service = config.services.elasticsearch
    const expected = { '/usr/share/elasticsearch/data': 'data', '/usr/share/elasticsearch/logs': 'logs' }
    if (snapshots) expected['/mnt/tianshu-snapshots'] = 'snapshots'
    assert.equal(service.volumes.length, Object.keys(expected).length)
    for (const mount of service.volumes) {
      assert.equal(mount.type, 'bind')
      assert.equal(path.resolve(mount.source), path.join(root, 'docker', 'rule-engine-elasticsearch', expected[mount.target]))
      // Some Compose v2 releases omit false from rendered JSON. Check the explicit
      // policy in the source mount as well as its effective value after merging.
      const file = expected[mount.target] === 'snapshots' ? files[1] : base.at(-1)
      const block = readFileSync(path.join(root, file), 'utf8').replaceAll('\r\n', '\n').split(/^\s*- type: bind\s*$/m)
        .find(section => section.includes(`target: ${mount.target}\n`))
      assert.match(block ?? '', /^\s*bind:\s*\n\s+create_host_path: false\s*$/m)
      assert.equal(mount.bind?.create_host_path ?? false, false)
    }
    assert.equal(service.environment['path.repo'], snapshots ? '/mnt/tianshu-snapshots' : undefined)
  }
})

test('各部署拓扑将每个服务的 CPU 和内存覆盖传递给 Docker', () => {
  const env = { ...process.env }
  for (const file of Object.keys(topologies)) {
    const yaml = readFileSync(new URL(`../../../docker/${file}`, import.meta.url), 'utf8')
    for (const match of yaml.matchAll(/\$\{([A-Z][A-Z0-9_]*)(?=[:}])/g)) delete env[match[1]]
  }
  const template = readFileSync(new URL('../../../.env.server.example', import.meta.url), 'utf8')
  const expected = new Map()
  // 各服务用不同且区别于示例的值，避免变量串用或仍硬编码时通过。
  for (const [index, name] of ['server', 'mysql', 'redis', 'web', 'kafka'].entries()) {
    const prefix = name.toUpperCase()
    const cpus = index + 1.25
    const mib = 2560 + 64 * index
    for (const key of [`${prefix}_CPU_LIMIT`, `${prefix}_MEMORY_LIMIT`]) {
      assert.match(template, new RegExp(`^${key}=.+$`, 'm'))
    }
    env[`${prefix}_CPU_LIMIT`] = String(cpus)
    env[`${prefix}_MEMORY_LIMIT`] = `${mib}m`
    expected.set(name, { cpus, bytes: mib * 1024 * 1024 })
  }
  for (const [file, names] of Object.entries(topologies)) {
    const json = execFileSync('docker', ['compose', '--env-file', '.env.client.example', '--env-file', '.env.server.example',
      '-p', 'tianshu-resource-contract', '-f', `docker/${file}`, 'config', '--format', 'json'], { cwd: root, env, encoding: 'utf8' })
    const { services } = JSON.parse(json)
    for (const name of names) {
      const service = services[name]
      const { cpus, bytes } = expected.get(name)
      const context = `${file} / ${name}`
      assert.equal(Number(service.cpus), cpus, context)
      assert.equal(Number(service.mem_limit), bytes, context)
      if (name === 'kafka') {
        assert.equal(Number(service.memswap_limit), bytes, context)
      } else {
        assert.equal(Number(service.deploy.resources.limits.cpus), cpus, context)
        assert.equal(Number(service.deploy.resources.limits.memory), bytes, context)
      }
    }
  }
})
