import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))

test('独立和示例扫描器均限制并发、CPU 和内存，并保留大文件扫描及超限告警', () => {
  for (const [service, files] of [
    ['upload-clamd', ['docker-compose.clamd.yml']],
    ['example-clamd', ['docker-compose.full.yml', 'credit-example.compose.yml', 'credit-example-antivirus.compose.yml']]
  ]) {
    const args = ['compose', '--env-file', '.env.client.example', '--env-file', '.env.server.example',
      '-p', 'tianshu-scanner-contract', ...files.flatMap(file => ['-f', 'docker/' + file]),
      '--profile', 'example-data', 'config', '--format', 'json']
    const config = JSON.parse(execFileSync('docker', args, { cwd: root, encoding: 'utf8' })).services[service]
    assert.equal(Number(config.cpus), 1.5, service)
    assert.equal(Number(config.mem_limit), 3 * 1024 ** 3, service)
    assert.equal(Number(config.memswap_limit), Number(config.mem_limit), service)
    const env = config.environment
    assert.equal(env.CLAMD_CONF_MaxThreads, '1', service)
    assert.equal(env.CLAMD_CONF_MaxQueue, '4', service)
    assert.equal(env.CLAMD_CONF_ConcurrentDatabaseReload, 'no', service)
    assert.equal(env.CLAMD_CONF_StreamMaxLength, '1536M', service)
    assert.equal(env.CLAMD_CONF_MaxFileSize, '1536M', service)
    assert.equal(env.CLAMD_CONF_MaxScanSize, '3072M', service)
    assert.equal(env.CLAMD_CONF_MaxScanTime, '600000', service)
    assert.equal(env.CLAMD_CONF_AlertExceedsMax, 'yes', service)
  }
})
