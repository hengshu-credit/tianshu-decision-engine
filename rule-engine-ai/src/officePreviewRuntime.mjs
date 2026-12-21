import { createHash } from 'node:crypto'
import { constants } from 'node:fs'
import { open, readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { dirname, join } from 'node:path'
import { discoverRuntime } from '@deepseek-ai/libreoffice-kit'

// Windows 中转的 Linux 依赖可能丢失执行位。仅在安装/镜像检查时处理官方转换程序，
// 不接受文档传来的路径，也不对依赖目录递归授权。
export async function ensureOfficeExecutable(root) {
  const executable = 'bin/dsoffice'
  const file = await open(join(root, executable), constants.O_RDONLY | constants.O_NOFOLLOW)
  try {
    const stat = await file.stat()
    if (!stat.isFile()) throw Error('Office 转换程序必须为普通文件')
    if (stat.mode & 0o111) return false
    const manifest = JSON.parse(await readFile(join(root, 'prebuilds.json'), 'utf8'))
    const digest = createHash('sha256')
    for await (const chunk of file.createReadStream({ autoClose: false })) digest.update(chunk)
    if (manifest.engine?.executable !== executable || digest.digest('hex') !== manifest.files?.[executable])
      throw Error('Office 转换程序与安装清单不一致，请重新安装依赖')
    // 为原本可读的用户补执行位，避免扩大私有安装的访问范围或保留组/其他用户写权限。
    await file.chmod((stat.mode & 0o644) | ((stat.mode & 0o444) >> 2))
    return true
  } finally {
    await file.close()
  }
}

if (import.meta.main) {
  if (process.platform === 'linux' && ['x64', 'arm64'].includes(process.arch) && process.report.getReport().header.glibcVersionRuntime) {
    const fromKit = createRequire(import.meta.resolve('@deepseek-ai/libreoffice-kit'))
    const name = '@deepseek-ai/libreoffice-kit-linux-' + process.arch + '-glibc'
    const root = dirname(fromKit.resolve(name + '/package.json'))
    if (await ensureOfficeExecutable(root)) console.log('已恢复 Office 转换程序的执行权限')
  }
  const runtime = await discoverRuntime()
  console.log('Harness Office 预览引擎', runtime.version, runtime.backend)
}
