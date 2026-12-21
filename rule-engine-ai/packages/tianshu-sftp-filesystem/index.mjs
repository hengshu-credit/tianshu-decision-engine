import { FileSystem, FsError, FsTargetKey, FsVersion } from '@deepseek-ai/dsh-fs'
import { applyHunks } from '@deepseek-ai/dsh-fs-patch'
import { createHash } from 'node:crypto'
import { homedir } from 'node:os'
import { isAbsolute, relative, resolve, sep } from 'node:path'
import { pathToFileURL } from 'node:url'

export const root = resolve(process.env.TIANSHU_AI_WORKSPACE || homedir())
const bridgeUrl = String(process.env.TIANSHU_AI_NATIVE_SFTP_URL || '').replace(/\/+$/u, '')
const bridgeToken = String(process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN || '')
const maxBytes = 10 << 20

function error(message, code = 'FS_IO_ERROR') {
  return new FsError(message, code)
}

export function localPath(value, cwd = root) {
  if (typeof cwd === 'string' && (cwd === '/ai' || cwd.startsWith('/ai/'))) cwd = resolve(root, cwd.slice(4))
  if (typeof value === 'string' && (value === '/ai' || value.startsWith('/ai/'))) value = resolve(root, value.slice(4))
  if (typeof value !== 'string' || value.includes('\0')) throw error('SFTP 路径无效', 'FS_PERMISSION_DENIED')
  const target = resolve(cwd || root, value || '.')
  const suffix = relative(root, target)
  if (suffix === '..' || suffix.startsWith(`..${sep}`) || isAbsolute(suffix)) throw error('文件路径必须位于个人 SFTP /ai 工作区内', 'FS_PERMISSION_DENIED')
  return { target, suffix: suffix.split(sep).join('/') }
}

function remotePath(suffix) {
  return suffix ? `ai/${suffix}` : 'ai'
}

function targetFor(local) {
  const remote = remotePath(local.suffix)
  return { targetKey: FsTargetKey(`sftp:${remote}`), displayPath: '/' + remote }
}

function remoteOf(target) {
  const value = String(target.targetKey)
  if (value !== 'sftp:' + remotePath(localPath(target.displayPath).suffix)) throw error('SFTP 文件目标无效', 'FS_PERMISSION_DENIED')
  return value.slice(5)
}

function versionOf(bytes) {
  return FsVersion(createHash('sha256').update(bytes).digest('hex'))
}

async function bridge(operation, payload, signal) {
  if (!bridgeUrl || !bridgeToken) throw error('SFTP 文件桥接未就绪', 'FS_IO_ERROR')
  let response
  try {
    response = await fetch(`${bridgeUrl}/${operation}`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-tianshu-ai-bridge-token': bridgeToken },
      body: JSON.stringify(payload),
      signal,
    })
  } catch (failure) {
    if (signal?.aborted) throw failure
    throw error(failure instanceof Error ? failure.message : 'SFTP 文件桥接失败')
  }
  let body = null
  try { body = await response.json() } catch { /* 统一转换为文件系统错误。 */ }
  if (!response.ok || !body?.success) {
    const message = body?.detail || body?.message || `SFTP 文件桥接返回 HTTP ${response.status}`
    const code = /版本已变化/u.test(message) ? 'FS_STALE_VERSION'
      : /权限|无权|只读|拒绝/u.test(message) ? 'FS_PERMISSION_DENIED'
      : /不存在|不可读取/u.test(message) ? 'FS_NOT_FOUND'
      : /已存在/u.test(message) ? 'FS_ALREADY_EXISTS' : 'FS_IO_ERROR'
    throw error(message, code)
  }
  return body?.data || {}
}

function assertWritable(target, policy) {
  if (remoteOf(target) === 'ai') throw error('不能修改工作区根目录', 'FS_PERMISSION_DENIED')
  if (policy?.mode === 'workspace-write' && policy.workspaceRoot) {
    const parent = remotePath(localPath(policy.workspaceRoot).suffix)
    if (!remoteOf(target).startsWith(parent + '/')) throw error('路径不在当前项目内', 'FS_SANDBOX_DENIED')
  }
  if (policy?.mode === 'read-only') throw error('只读模式不能修改个人 SFTP /ai 文件', 'FS_SANDBOX_DENIED')
}

export default class TianshuSftpFileSystem extends FileSystem {
  static inject = ['sandboxPolicy']

  constructor(ctx) {
    super(ctx)
    this.defaultMode = ctx.get('sandboxPolicy')?.defaultMode ?? 'workspace-write'
  }

  get sandboxMode() { return this.defaultMode }

  async resolve(path, opts = {}) {
    return targetFor(localPath(path, opts.cwd || root))
  }

  processPath(target) {
    // Harness 用 fs.processPath(resolve(cwd)) 创建会话，再对照注册目录的 realpath 校验。
    // 仅已登记的目录使用空占位路径。文件展示和工具引用仍使用虚拟 /ai。
    const path = localPath(target.displayPath).target
    if (path === root || this.ctx.get('workspaceRegistry')?.list().some(workspace => workspace.path === path))
      return path
    return target.displayPath
  }
  processPathFromHostPath(hostPath) {
    try { return '/' + remotePath(localPath(hostPath).suffix) } catch { return undefined }
  }
  fileUrl(target) { return pathToFileURL(localPath(target.displayPath).target).href }

  contains(parent, child) {
    const a = remoteOf(parent)
    const b = remoteOf(child)
    return b === a || b.startsWith(`${a}/`)
  }

  async listDir(target, signal) {
    const path = remoteOf(target)
    const data = await bridge('list', { path }, signal)
    function entry(name, type, size, modified) {
      if (!name || /[/\\]/u.test(name) || name === '.' || name === '..') throw error('SFTP 文件名无效')
      return { name, type, size, modified, target: targetFor(localPath(name, target.displayPath)) }
    }
    return [
      ...data.entries.map(name => entry(name, 'directory')),
      ...data.files.map(file => entry(file.name, 'file', Number(file.size), file.modified)),
    ].sort((a, b) => a.name.localeCompare(b.name, 'zh-CN', { numeric: true }))
  }

  async info(target, signal) {
    if (remoteOf(target) === 'ai') return { type: 'directory' }
    const parent = await this.resolve('..', { cwd: target.displayPath })
    const entries = await this.listDir(parent, signal)
    return entries.find(row => row.target.targetKey === target.targetKey)
  }

  async stat(target, signal) {
    const info = await this.info(target, signal)
    if (!info) return undefined
    if (info.type === 'directory') return { type: info.type, version: FsVersion('dir') }
    const bytes = await this.readBytes(target, signal)
    return { type: 'file', size: bytes.length, version: versionOf(bytes) }
  }

  async lstat(path, opts = {}, signal) {
    return this.stat(await this.resolve(path, opts), signal)
  }

  async readBytes(target, signal, limit = maxBytes) {
    const data = await bridge('bytes', { path: remoteOf(target) }, signal)
    if (typeof data.bytes !== 'string') throw error('SFTP 文件数据不完整')
    const bytes = Buffer.from(data.bytes, 'base64')
    if (bytes.length > limit) throw error('SFTP 文件超过读取上限', 'FS_TOO_LARGE')
    return bytes
  }

  // 原生 read 的正文和版本来自同一份扫描结果。
  async readRegular(path, options = {}) {
    const target = await this.resolve(path, options)
    const info = await this.info(target, options.signal)
    if (!info) return { status: 'absent', target }
    if (info.type !== 'file') return { status: 'other', target, info }
    const bytes = await this.readBytes(target, options.signal)
    return { status: 'file', target, info: { type: 'file', size: bytes.length, version: versionOf(bytes) }, content: decode(bytes) }
  }

  async readByteRange(target, { offset, length }, signal) {
    const bytes = await this.readBytes(target, signal)
    return bytes.subarray(offset, offset + length)
  }

  async readText(target, signal) {
    return decode(await this.readBytes(target, signal))
  }

  async streamText(target, signal) {
    const content = await this.readText(target, signal)
    return (async function* () { yield content })()
  }

  async previous(target, expected, signal, policy) {
    assertWritable(target, policy || { mode: this.defaultMode })
    const exists = await this.info(target, signal)
    if (expected?.kind === 'createIfAbsent' && exists) throw error('SFTP 文件已存在', 'FS_ALREADY_EXISTS')
    const before = exists ? await this.readBytes(target, signal) : null
    if (expected?.version && (!before || versionOf(before) !== expected.version))
      throw error('SFTP 文件已发生变化，请重新读取', 'FS_STALE_VERSION')
    return before
  }

  async save(target, data, before, signal) {
    const bytes = Buffer.from(data)
    if (bytes.length > maxBytes) throw error('SFTP 文件超过写入上限', 'FS_TOO_LARGE')
    await bridge('write', { path: remoteOf(target), bytes: bytes.toString('base64'), expected: before && versionOf(before) }, signal)
    return { operation: before === null ? 'create' : 'update', version: versionOf(bytes) }
  }

  async writeBytes(target, data, expected, signal, policy) {
    return this.save(target, data, await this.previous(target, expected, signal, policy), signal)
  }

  async writeText(target, content, expected, signal, policy) {
    const previous = await this.previous(target, expected, signal, policy)
    const before = previous === null ? null : decode(previous)
    return { ...await this.save(target, content, previous, signal), before, after: content }
  }

  async editText(target, edit, expected, signal, policy) {
    const bytes = await this.previous(target, expected, signal, policy)
    const before = decode(bytes)
    if (!edit.oldString || !before.includes(edit.oldString)) throw error('未找到待替换文本', 'FS_EDIT_NOT_FOUND')
    if (!edit.replaceAll && before.indexOf(edit.oldString) !== before.lastIndexOf(edit.oldString))
      throw error('待替换文本出现多次', 'FS_AMBIGUOUS_EDIT')
    const after = edit.replaceAll ? before.split(edit.oldString).join(edit.newString) : before.replace(edit.oldString, () => edit.newString)
    const { version } = await this.save(target, after, bytes, signal)
    return { version, before, after }
  }

  async patchText(target, hunks, expected, signal, policy) {
    const bytes = await this.previous(target, expected, signal, policy)
    const before = decode(bytes)
    const after = patch(before, hunks)
    const { version } = await this.save(target, after, bytes, signal)
    return { version, before, after }
  }

  async mkdir(target, signal, policy) {
    assertWritable(target, policy)
    await bridge('change', { action: 'mkdir', path: remoteOf(target) }, signal)
  }

  async deleteFile(target, expected, signal, policy) {
    const bytes = await this.previous(target, expected, signal, policy)
    if (!bytes) throw error('文件不存在', 'FS_NOT_FOUND')
    await bridge('change', { action: 'delete', path: remoteOf(target), expected: versionOf(bytes) }, signal)
    return { before: asText(bytes) }
  }

  async moveFile(source, destination, options = {}, signal, policy) {
    assertWritable(destination, policy)
    if (this.contains(source, destination)) throw error('不能把文件移动到自身目录', 'FS_SAME_TARGET')
    const bytes = await this.previous(source, options.expectedSource, signal, policy)
    if (!bytes) throw error('文件不存在', 'FS_NOT_FOUND')
    const sourceBefore = asText(bytes)
    if (!options.hunks?.length && options.expectedDestination?.kind !== 'replaceIfVersion') {
      await bridge('change', { action: 'move', path: remoteOf(source), destination: remoteOf(destination), expected: versionOf(bytes) }, signal)
      return { sourceBefore, destination: { operation: 'create', version: versionOf(bytes), before: null, after: sourceBefore }, sourceDeleted: true }
    }
    const after = patch(decode(bytes), options.hunks || [])
    const result = await this.writeText(destination, after, options.expectedDestination || { kind: 'createIfAbsent' }, signal, policy)
    try {
      await this.deleteFile(source, { version: versionOf(bytes) }, signal, policy)
      return { sourceBefore, destination: result, sourceDeleted: true }
    } catch (failure) {
      return { sourceBefore, destination: result, sourceDeleted: false, sourceFailure: { code: failure.code || 'FS_IO_ERROR', message: failure.message } }
    }
  }

  async watch(target, changed, signal) {
    let previous, busy = false, closed = false
    const check = async () => {
      if (closed || busy || signal.aborted) return
      busy = true
      try {
        const info = await this.info(target, signal)
        const next = info?.type === 'directory'
          ? JSON.stringify((await this.listDir(target, signal)).map(row => [row.name, row.type, row.size, row.modified]))
          : info ? (await this.stat(target, signal)).version : null
        if (!closed && !signal.aborted && previous !== undefined && previous !== next) changed()
        previous = next
      } catch (failure) { if (!signal.aborted) changed(failure) }
      finally { busy = false }
    }
    signal.throwIfAborted()
    const timer = setInterval(check, 5000)
    const close = () => { closed = true; clearInterval(timer) }
    signal.addEventListener('abort', close, { once: true })
    void check()
    return async () => { close(); signal.removeEventListener('abort', close) }
  }
}

function asText(bytes) {
  try { return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes) }
  catch { return null }
}

function decode(bytes) {
  if (!bytes) throw error('文件不存在', 'FS_NOT_FOUND')
  const content = asText(bytes)
  if (content === null) throw error('文件不是 UTF-8 文本', 'FS_NOT_TEXT')
  return content
}

function patch(before, hunks) {
  if (!hunks.length) return before
  const result = applyHunks(before, hunks)
  if (!result.ok) throw error('补丁与当前文件不匹配', 'FS_PATCH_MISMATCH')
  return result.after
}
