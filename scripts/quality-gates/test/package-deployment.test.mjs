import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, readdirSync, rmSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { composeInvocation, releaseSourceFiles, testDescription, writeDeploymentReadme } from '../../package-deployment.mjs'

for (const platform of ['win32', 'darwin', 'linux']) for (const plugin of [true, false]) test(`${platform} 自动选择 ${plugin ? 'docker compose' : 'docker-compose'} 并保留含空格路径`, () => {
  const probes = []
  const result = composeInvocation('work space/docker/build.yml', 'work space/docker/build.env', ['run', '--rm', 'builder'], platform, (command, args) => {
    probes.push([command, args])
    return args[0] === 'compose' && !plugin ? { status: 1, stdout: '' } : { status: 0, stdout: 'v5.1.4\n' }
  })
  const executable = plugin ? 'docker' : 'docker-compose'
  assert.equal(result.command, executable + (platform === 'win32' ? '.exe' : ''))
  assert.equal(probes.length, plugin ? 1 : 2)
  assert.deepEqual(result.args, [...(plugin ? ['compose'] : []), '--project-name', 'tianshu-build', '--env-file', 'work space/docker/build.env', '-f', 'work space/docker/build.yml', 'run', '--rm', 'builder'])
})

test('构建拒绝只有旧 Python Compose v1 的环境', () => {
  assert.throws(() => composeInvocation('build.yml', 'build.env', [], 'linux', () => ({ status: 0, stdout: '1.29.2' })), /不支持旧 Python/)
})

test('部署说明使用 ASCII 文件名，保留中文正文并正确链接包内文档', () => {
  const directory = mkdtempSync(path.join(os.tmpdir(), 'tianshu readme '))
  try {
    const source = path.join(directory, 'source')
    mkdirSync(path.join(source, 'docs'), { recursive: true })
    writeFileSync(path.join(source, 'docs/server-upload.md'), '# 部署说明\n[构建](release-packaging.md)\n[设计](blue-green-deployment-design.md)\n[Docker](../docker/README.md)\n[ES](../docker/rule-engine-elasticsearch/README.md)\n[旧版](deployment-flat-legacy.md)\n')
    writeDeploymentReadme(source, directory)
    assert.deepEqual(readdirSync(directory).sort(), ['README-DEPLOY.md', 'source'])
    assert.equal(readFileSync(path.join(directory, 'README-DEPLOY.md'), 'utf8'), '# 部署说明\n[构建](docs/release-packaging.md)\n[设计](docs/blue-green-deployment-design.md)\n[Docker](docker/README.md)\n[ES](docker/rule-engine-elasticsearch/README.md)\n[旧版](docs/deployment-flat-legacy.md)\n')
  } finally { rmSync(directory, { recursive: true, force: true }) }
})

test('Git 工作区包含未提交源码，排除本地配置、忽略目录及已删除文件', () => {
  const directory = mkdtempSync(path.join(os.tmpdir(), 'tianshu source '))
  try {
    assert.equal(spawnSync('git', ['init', '--quiet', directory]).status, 0)
    writeFileSync(path.join(directory, '.gitignore'), 'output/\n')
    writeFileSync(path.join(directory, 'new.js'), 'source')
    writeFileSync(path.join(directory, '.env.server'), 'private')
    writeFileSync(path.join(directory, '.env.server.example'), 'template')
    mkdirSync(path.join(directory, 'output'))
    writeFileSync(path.join(directory, 'output', 'old.zip'), 'ignored')
    assert.deepEqual(releaseSourceFiles(directory), ['.env.server.example', '.gitignore', 'new.js'])
  } finally { rmSync(directory, { recursive: true, force: true }) }
})

test('解压源码无需 .git 可重新打包，拒绝清单路径越界且排除凭据', () => {
  const directory = mkdtempSync(path.join(os.tmpdir(), 'tianshu-source-'))
  try {
    writeFileSync(path.join(directory, 'pom.xml'), '<project/>')
    writeFileSync(path.join(directory, '.env.client'), 'private')
    const es = 'docker/rule-engine-elasticsearch'
    const files = ['pom.xml', '.env.client', es + '/README.md']
    for (const subdir of ['data', 'logs', 'snapshots']) {
      mkdirSync(path.join(directory, es, subdir), { recursive: true })
      const liveFile = es + '/' + subdir + '/private-contents'
      writeFileSync(path.join(directory, liveFile), 'runtime state')
      files.push(liveFile)
    }
    writeFileSync(path.join(directory, es, 'README.md'), 'deployment instructions')
    writeFileSync(path.join(directory, '.release-source-files.json'), JSON.stringify(files))
    assert.deepEqual(releaseSourceFiles(directory), [es + '/README.md', 'pom.xml'])
    for (const entry of ['../private', '/etc/passwd', 'C:/private', '..\\private']) {
      writeFileSync(path.join(directory, '.release-source-files.json'), JSON.stringify([entry]))
      assert.throws(() => releaseSourceFiles(directory), /非法相对路径/)
    }
  } finally { rmSync(directory, { recursive: true, force: true }) }
})

test('复用 Java 制品时构建记录不能声称执行了后端测试', () => {
  assert.match(testDescription(true, true), /未运行后端测试/)
  assert.match(testDescription(true, false), /^后端测试/)
  assert.match(testDescription(false, false), /跳过测试/)
})

test('重新打包排除测试临时环境、运输包和清单下载的明文配置', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'ts-offline-exclusions-'))
  try {
    const paths = ['pytest-of-admin/db.sqlite', 'test/pytest-of-user/log', 'rule-engine-python/.mt-123/job.json',
      'rule-engine-python/.pytest_cache/nodeids', 'env.client', 'env.server', 'tianshu-offline-linux-amd64-test.zip',
      'tianshu-offline-linux-amd64-test.zip.sha256', 'ai-config/ai.json', 'offline-plan.json', 'tests/test_offline.py']
    for (const file of paths) {
      mkdirSync(path.dirname(path.join(dir, file)), { recursive: true })
      writeFileSync(path.join(dir, file), 'fixture')
    }
    writeFileSync(path.join(dir, '.release-source-files.json'), JSON.stringify(paths))
    assert.deepEqual(releaseSourceFiles(dir), ['tests/test_offline.py'])
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

test('发布源码允许两个初始化 SQL，阻止遗留的迁移资源重新进入 JAR', () => {
  const directory = mkdtempSync(path.join(os.tmpdir(), 'tianshu release sql '))
  try {
    const sql = 'rule-engine-server/src/main/resources/sql'
    mkdirSync(path.join(directory, sql, 'migrations'), { recursive: true })
    const files = [sql + '/initial-data.sql', sql + '/schema.sql']
    for (const file of files) writeFileSync(path.join(directory, file), 'SELECT 1;')
    const manifest = path.join(directory, '.release-source-files.json')
    writeFileSync(manifest, JSON.stringify(files))
    assert.deepEqual(releaseSourceFiles(directory), files)
    const legacy = sql + '/migrations/obsolete.sql'
    writeFileSync(path.join(directory, legacy), 'SELECT 2;')
    writeFileSync(manifest, JSON.stringify([...files, legacy]))
    assert.deepEqual(releaseSourceFiles(directory), files)
  } finally { rmSync(directory, { recursive: true, force: true }) }
})
