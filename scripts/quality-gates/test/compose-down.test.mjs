import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const script = fileURLToPath(new URL('../../compose-down.sh', import.meta.url))

// 用可控的 Linux CLI 模拟旧 Docker 将 Compose 参数误交给顶层解析器的情况。
for (const mode of ['plugin', 'standalone', 'early-v2', 'legacy-only']) {
  test('停机入口和执行范围：' + mode, { skip: process.platform === 'win32' }, () => {
    const cwd = mkdtempSync(path.join(os.tmpdir(), 'compose down '))
    try {
      const file = path.join(cwd, 'docker/docker-compose.full.yml')
      const esFile = path.join(cwd, 'docker/docker-compose.elasticsearch.yml')
      const kibanaFile = path.join(cwd, 'docker/docker-compose.kibana.yml')
      mkdirSync(path.dirname(file))
      const bin = path.join(cwd, 'bin')
      mkdirSync(bin)
      for (const name of [file, esFile, kibanaFile, '.env.client', '.env.server', 'actions']) writeFileSync(path.resolve(cwd, name), '')
      const definitions = { server: file, mysql: file, elasticsearch: esFile, kibana: kibanaFile }
      const labels = Object.entries(definitions).map(([service, configFile]) => JSON.stringify({
        'com.docker.compose.project': configFile === file ? 'installed' : 'installed-' + service,
        'com.docker.compose.service': service,
        'com.docker.compose.project.config_files': configFile,
      })).join('\n')
      writeFileSync(path.join(cwd, 'labels'), labels + '\n')
      writeFileSync(path.join(bin, 'docker'), `#!/bin/sh
case "$1" in
  ps) if [ -f ids ]; then cat ids; else echo 'app db es kibana'; fi; exit 0;;
  inspect) if [ "$3" = '{{.Name}}' ]; then cat pending-name; else cat labels; fi; exit 0;;
  rm) echo "docker $*" >> actions; exit 0;;
  compose) [ "$MODE" = plugin ] || { echo 'See docker --help' >&2; exit 1; }; shift;;
  *) exit 55;;
esac
exec "$PWD/driver" plugin "$@"
`, { mode: 0o755 })
      writeFileSync(path.join(bin, 'docker-compose'), '#!/bin/sh\nexec "$PWD/driver" standalone "$@"\n', { mode: 0o755 })
      writeFileSync(path.join(cwd, 'driver'), `#!/bin/sh
driver=$1; shift
case "$1" in
  version) if [ "$MODE" = legacy-only ]; then echo 1.29.2; else echo v2.29.2; fi;;
  down) if [ "$MODE" = early-v2 ]; then echo 'Usage: down [OPTIONS]'; else echo 'Usage: down [OPTIONS] [SERVICES]'; fi;;
  --project-name)
    project=$2
    case "$project" in installed|installed-elasticsearch|installed-kibana) ;; *) exit 56;; esac
    while [ "$1" != '*' ] && [ "$#" -gt 0 ]; do shift; done
    shift
    if [ "$1" = config ]; then
      if [ "$project" = installed ]; then printf 'server\\nmysql\\n'; else echo "\${project#installed-}"; fi
    else echo "$driver $*" >> actions; fi;;
  *) exit 57;;
esac
`, { mode: 0o755 })
      const run = (...args) => spawnSync('bash', [script, ...args], {
        cwd, encoding: 'utf8', env: { ...process.env, MODE: mode, PATH: bin + ':' + process.env.PATH },
      })
      const preview = run('--dry-run')
      assert.equal(readFileSync(path.join(cwd, 'actions'), 'utf8'), '')
      if (mode === 'legacy-only') {
        assert.notEqual(preview.status, 0)
        assert.match(preview.stderr, /Compose v2\+/)
        return
      }
      assert.equal(preview.status, 0, preview.stderr)
      assert.doesNotMatch(preview.stdout, /elasticsearch|kibana/)
      const all = run('--all', '--dry-run')
      assert.equal(all.status, 0, all.stderr)
      assert.match(all.stdout, /docker-compose\.elasticsearch\.yml.*\belasticsearch\b/)
      assert.match(all.stdout, /docker-compose\.kibana\.yml.*\bkibana\b/)
      assert.match(preview.stdout, mode === 'plugin' ? /^docker compose / : /^docker-compose /)
      const record = path.join(cwd, '.deployment-apps.json')
      assert.throws(() => readFileSync(record), { code: 'ENOENT' })
      const actual = run()
      assert.equal(actual.status, 0, actual.stderr)
      const saved = JSON.parse(readFileSync(record, 'utf8')).projects
      assert.equal(saved.length, 1)
      assert.equal(saved[0].project, 'installed')
      assert.deepEqual(saved[0].services, ['server'])
      assert.deepEqual(saved[0].counts, { server: 1 })
      assert.deepEqual(saved[0].files, ['docker/docker-compose.full.yml'])
      assert.deepEqual(saved[0].env_files, ['.env.client', '.env.server'])
      const driver = mode === 'plugin' ? 'plugin' : 'standalone'
      assert.equal(readFileSync(path.join(cwd, 'actions'), 'utf8'), mode === 'early-v2'
        ? 'standalone stop server\nstandalone rm --force server\n' : driver + ' down --remove-orphans=false server\n')
      // 新项目只停止应用服务，既不删除共享网络，也不触碰同一项目中的数据库。
      const unified = path.join(cwd, 'docker/compose.yaml')
      writeFileSync(unified, 'services:\n  runtime-sdk:\n    extends: {file: docker-compose.client.yml, service: runtime-sdk}\n')
      const combined = ['server', 'mysql'].map(service => JSON.stringify({
        'com.docker.compose.project': 'installed',
        'com.docker.compose.service': service,
        'com.docker.compose.project.config_files': unified
      })).join('\n')
      writeFileSync(path.join(cwd, 'labels'), combined + '\n')
      const single = run('--dry-run')
      assert.equal(single.status, 0, single.stderr)
      assert.match(single.stdout, /\.env\.client.*\.env\.server.*compose\.yaml.*stop server/)
      assert.doesNotMatch(single.stdout, /--profile '\*' down\b|stop mysql|--volumes/)
      assert.match(run('--all', '--dry-run').stdout, /mysql server/)
      writeFileSync(path.join(cwd, 'labels'), labels + '\n')
      const owner = createHash('sha256').update(cwd + '\0installed').digest('hex')
      const pendingId = '1'.repeat(64)
      const helper = { 'com.docker.compose.project': 'installed', 'com.docker.compose.service': 'es-authorization',
        'com.docker.compose.oneoff': 'True', 'com.docker.compose.project.config_files': path.join(cwd, 'releases/new/docker/es-authorization.compose.yml'),
        'com.hengshucredit.tianshu.es-auth-owner': owner }
      writeFileSync(path.join(cwd, 'ids'), 'app db es kibana ' + pendingId)
      writeFileSync(path.join(cwd, 'labels'), labels + '\n' + JSON.stringify(helper) + '\n')
      writeFileSync(path.join(cwd, 'pending-name'), '/tianshu-es-auth-' + owner.slice(0, 24))
      const planned = run('--dry-run')
      assert.equal(planned.status, 0, planned.stderr)
      assert.ok(planned.stdout.includes('docker rm -f ' + pendingId))
      writeFileSync(path.join(cwd, 'actions'), '')
      assert.equal(run().status, 0)
      assert.ok(readFileSync(path.join(cwd, 'actions'), 'utf8').startsWith('docker rm -f ' + pendingId + '\n'))
      writeFileSync(path.join(cwd, 'pending-name'), '/another-container')
      assert.ok(!run('--dry-run').stdout.includes('docker rm -f'))
    } finally {
      rmSync(cwd, { recursive: true, force: true })
    }
  })
}
