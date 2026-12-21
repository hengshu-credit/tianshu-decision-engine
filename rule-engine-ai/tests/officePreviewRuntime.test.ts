import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { chmod, mkdir, mkdtemp, rm, stat, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { ensureOfficeExecutable } from '../src/officePreviewRuntime.mjs'

test('Office 转换程序只在清单一致时修复执行位，并保留私有安装的访问范围',
  { skip: process.platform === 'win32' && 'Windows 不使用 POSIX 执行位' }, async () => {
    const root = await mkdtemp(join(tmpdir(), 'ts-office-mode-'))
    try {
      await mkdir(join(root, 'bin'))
      const executable = 'bin/dsoffice'
      const file = join(root, executable)
      const digest = createHash('sha256').update('fixture').digest('hex')
      await writeFile(join(root, 'prebuilds.json'), JSON.stringify({ engine: { executable }, files: { [executable]: digest } }))
      await writeFile(file, 'other')
      await chmod(file, 0o666)
      await assert.rejects(ensureOfficeExecutable(root), /清单不一致/)
      assert.equal((await stat(file)).mode & 0o777, 0o666)
      await writeFile(file, 'fixture')
      for (const [initial, expected] of [[0o666, 0o755], [0o600, 0o700]]) {
        await chmod(file, initial)
        assert.equal(await ensureOfficeExecutable(root), true)
        assert.equal((await stat(file)).mode & 0o777, expected)
        assert.equal(await ensureOfficeExecutable(root), false)
      }
    } finally {
      await rm(root, { recursive: true, force: true })
    }
  })
