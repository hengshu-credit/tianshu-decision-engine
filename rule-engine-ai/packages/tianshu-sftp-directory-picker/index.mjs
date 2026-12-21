import DirectoryPicker, { DirectoryPickerError } from '@deepseek-ai/dsh-host-directory-picker'
import { mkdir } from 'node:fs/promises'
import { homedir } from 'node:os'
import { basename, dirname, isAbsolute, relative, resolve, sep } from 'node:path'

const root = resolve(process.env.TIANSHU_AI_WORKSPACE || homedir())
const remoteRoot = 'ai'
const bridgeUrl = String(process.env.TIANSHU_AI_NATIVE_SFTP_URL || '').replace(/\/+$/u, '')
const bridgeToken = String(process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN || '')

function localPath(value) {
  const target = resolve(value || root)
  const suffix = relative(root, target)
  if (suffix === '..' || suffix.startsWith(`..${sep}`) || isAbsolute(suffix)) {
    throw new DirectoryPickerError('directory-unreadable', target, '工作区目录必须位于已授权的 SFTP 工作区内')
  }
  return { target, suffix: suffix.split(sep).join('/') }
}

function remotePath(local) {
  return local ? `${remoteRoot}/${local}` : remoteRoot
}

function crumbs(target) {
  const rows = []
  let current = target
  for (;;) {
    const parent = dirname(current)
    rows.unshift({ name: parent === current ? current : basename(current), path: current, hidden: false })
    if (current === root || parent === current) return rows
    current = parent
  }
}

function failure(code, message, path) {
  return new DirectoryPickerError(code, path, message || '授权 SFTP 工作区操作失败')
}

async function bridge(operation, payload, signal) {
  if (!bridgeUrl || !bridgeToken) throw failure('directory-unreadable', 'SFTP 工作区桥接未就绪', root)
  let response
  try {
    response = await fetch(`${bridgeUrl}/${operation}`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-tianshu-ai-bridge-token': bridgeToken },
      body: JSON.stringify(payload),
      signal,
    })
  } catch (error) {
    if (signal?.aborted) throw error
    throw failure(operation === 'create' ? 'directory-create-failed' : 'directory-unreadable', error?.message, root)
  }
  let body = null
  try { body = await response.json() } catch { /* 统一转为目录错误。 */ }
  if (!response.ok || !body?.success) {
    const message = body?.detail || body?.message || `SFTP 工作区桥接返回 HTTP ${response.status}`
    throw failure(operation === 'create' ? 'directory-create-failed' : 'directory-unreadable', message, root)
  }
  return body?.data || {}
}

class TianshuSftpDirectoryPicker extends DirectoryPicker {
  constructor(ctx) {
    super(ctx)
    ctx.on('webserver/index-inject', table => {
      table.push({ kind: 'global', name: '__DSH_DIRECTORY_PICKER_BACKEND__', value: { kind: 'browse' } })
    })
    this.browse = {
      kind: 'browse',
      list: (path, signal) => this.list(path, signal),
      createDirectory: (path, name) => this.createDirectory(path, name),
    }
  }

  capability() {
    return this.browse
  }

  async list(path, signal) {
    const local = localPath(path)
    const data = await bridge('list', { path: remotePath(local.suffix) }, signal)
    const entries = []
    for (const name of Array.isArray(data.entries) ? data.entries : []) {
      if (typeof name !== 'string' || !name || name === '.' || name === '..' || name.includes('/') || name.includes('\\')) continue
      const child = localPath(resolve(local.target, name)).target
      await mkdir(child, { recursive: true })
      entries.push({ name, path: child, hidden: name.startsWith('.') })
    }
    entries.sort((a, b) => a.name.localeCompare(b.name, 'zh-CN', { numeric: true }))
    return { path: local.target, home: root, crumbs: crumbs(local.target), entries, truncated: false }
  }

  async createDirectory(path, name) {
    const local = localPath(path)
    if (typeof name !== 'string' || name.trim() === '' || name === '.' || name === '..'
      || /[/\\]/u.test(name) || name.startsWith('.')) {
      throw failure('directory-create-failed', '项目文件夹名称无效', local.target)
    }
    await bridge('create', { path: remotePath(local.suffix), name })
    const target = resolve(local.target, name)
    await mkdir(target, { recursive: true })
    return target
  }
}

export default TianshuSftpDirectoryPicker
