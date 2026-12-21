import SubprocessRuntime, { SubprocessExecutableNotFoundError } from '@deepseek-ai/dsh-subprocess'
import { Bash, MountableFs } from 'just-bash'
import { AsyncLocalStorage } from 'node:async_hooks'
import { PassThrough } from 'node:stream'
import { createInterface } from 'node:readline'
import { basename, posix } from 'node:path'
import { localPath, root } from './index.mjs'

// 终端和模型命令共用同一个虚拟挂载点。只将 /ai 挂到远端，不传递宿主 PATH、环境变量或凭据。
function mount(fs, policy, signal) {
  // Cordis 服务代理及 HTTP 客户端在宿主异步上下文中运行，解释器仅拿到固定的文件操作。
  const dispatch = AsyncLocalStorage.snapshot()
  const target = path => fs.resolve(posix.resolve('/', path).slice(1) || '.', { cwd: root, signal })
  const read = async path => fs.readBytes(await target(path), signal)
  const writable = () => {
    if (policy.mode === 'read-only') throw Error('SFTP 只读')
  }
  const noLinks = async () => { throw Error('SFTP 不支持链接或修改系统属性') }
  const encoding = options => typeof options === 'string' ? options : options?.encoding || 'utf8'
  const volume = {
    resolvePath: posix.resolve,
    getAllPaths: () => [],
    async realpath(path) { await target(path); return posix.resolve('/', path) },
    async exists(path) { return Boolean(await fs.info(await target(path), signal)) },
    async stat(path) {
      const info = await fs.info(await target(path), signal)
      if (!info) throw Object.assign(Error('ENOENT: ' + path), { code: 'ENOENT' })
      const dir = info.type === 'directory'
      return { isFile: !dir, isDirectory: dir, isSymbolicLink: false, size: info.size || 0,
        mode: dir ? 0o755 : 0o644, mtime: new Date(info.modified || 0) }
    },
    async lstat(path) { return this.stat(path) },
    async readdir(path) { return (await fs.listDir(await target(path), signal)).map(row => row.name) },
    async readdirWithFileTypes(path) {
      return (await fs.listDir(await target(path), signal)).map(row => ({
        name: row.name, isDirectory: row.type === 'directory', isFile: row.type === 'file', isSymbolicLink: false,
      }))
    },
    readFileBuffer: read,
    async readFile(path, options) { return (await read(path)).toString(encoding(options)) },
    async writeFile(path, content, options) {
      writable()
      await fs.writeBytes(await target(path), Buffer.from(content, encoding(options)), undefined, signal, policy)
    },
    async appendFile(path, content, options) {
      writable()
      const file = await target(path)
      const before = await fs.previous(file, undefined, signal, policy)
      await fs.save(file, Buffer.concat([before || Buffer.alloc(0), Buffer.from(content, encoding(options))]), before, signal)
    },
    async mkdir(path, options) {
      writable()
      if (options?.recursive && path !== '/') {
        await this.mkdir(posix.dirname(path), options)
        if (await this.exists(path)) return
      }
      if (path !== '/') await fs.mkdir(await target(path), signal, policy)
    },
    async rm(path) { writable(); await fs.deleteFile(await target(path), undefined, signal, policy) },
    async mv(from, to) { writable(); await fs.moveFile(await target(from), await target(to), {}, signal, policy) },
    async cp(from, to) { writable(); await this.writeFile(to, await read(from)) },
    chmod: noLinks, link: noLinks, symlink: noLinks, readlink: noLinks, utimes: noLinks,
  }
  return Object.fromEntries(Object.entries(volume).map(([key, operation]) => [
    key, (...args) => dispatch(() => operation.apply(volume, args)),
  ]))
}

function environment(fs, spec) {
  const cwd = localPath(spec.cwd)
  const [first, ...rest] = spec.argv
  const [mode, ...argv] = first === 'tianshu-sftp' ? rest : ['danger-full-access', ...spec.argv]
  const controller = new AbortController()
  const signal = spec.signal ? AbortSignal.any([spec.signal, controller.signal]) : controller.signal
  const mounted = mount(fs, { mode, workspaceRoot: cwd.target }, signal)
  const shell = new Bash({
    fs: new MountableFs({ mounts: [{ mountPoint: '/ai', filesystem: mounted }] }),
    cwd: posix.join('/ai', cwd.suffix), env: { HOME: '/ai' },
  })
  return { shell, argv, signal, controller }
}

function collected(limit = Number.MAX_SAFE_INTEGER) {
  let bytes = Buffer.alloc(0)
  return {
    set(value) { bytes = Buffer.from(value) },
    readFrom(offset) {
      const end = Math.min(bytes.length, offset + limit)
      return { text: bytes.subarray(offset, end).toString(), nextOffset: end, lossy: end < bytes.length }
    },
  }
}

let nextTerminal = 0
export default class SftpSubprocess extends SubprocessRuntime {
  static inject = ['fs']

  async terminalEnvironment() { return { platform: 'posix', defaultShell: '/bin/bash' } }
  async resolveExecutable(command) {
    if (['bash', '/bin/bash'].includes(command)) return '/bin/bash'
    throw new SubprocessExecutableNotFoundError('SFTP 终端提供 Bash')
  }

  spawn(spec) {
    const { shell, argv, signal, controller } = environment(this.ctx.fs, spec)
    const pipe = spec.stdio.stdout === 'pipe' ? new PassThrough() : undefined
    const stdout = collected(spec.stdio.stdout.maxBytes)
    const stderr = collected(spec.stdio.stderr.maxBytes)
    const done = (async () => {
      try {
        const command = basename(argv[0]).replace(/\.exe$/i, '')
        let result
        if (command === 'rg') {
          const args = argv.slice(1).filter(arg => !['--no-config', '--sort=modified', '--sort=path', '--path-separator=/'].includes(arg))
          result = await shell.exec('rg', { args, signal })
        } else if (command === 'bash' && argv[1] === '-c') {
          result = await shell.exec(argv[2], { signal, stdin: spec.stdio.stdin?.data })
        } else throw Error('此程序未安装在 SFTP 虚拟终端中')
        if (pipe) pipe.write(result.stdout)
        else stdout.set(result.stdout)
        stderr.set(result.stderr)
        return { exitCode: result.exitCode, signal: null }
      } catch (failure) {
        stderr.set(failure.message)
        return { exitCode: 1, signal: signal.aborted ? 'SIGTERM' : null }
      } finally { pipe?.end() }
    })()
    return {
      done, stdout: pipe, collected: { stdout, stderr },
      terminate() { controller.abort() },
      async waitForExit(waitSignal) { await done; return !waitSignal?.aborted },
    }
  }

  async spawnTerminal(spec) {
    const { shell, signal, controller } = environment(this.ctx.fs, spec)
    const input = new PassThrough()
    const output = new PassThrough()
    output.columns = spec.cols
    output.rows = spec.rows
    const terminal = createInterface({ input, output, terminal: true })
    const { promise: done, resolve } = Promise.withResolvers()
    const pid = ++nextTerminal
    let run, revision = 0, queue = Promise.resolve()
    const prompt = () => {
      terminal.setPrompt(shell.getCwd() + ' $ ')
      terminal.prompt()
    }
    terminal.on('close', () => {
      run?.abort()
      output.end()
      resolve({ exitCode: 0, signal: null })
    })
    terminal.on('SIGINT', () => {
      run?.abort()
      output.write('^C\r\n')
      if (!run) prompt()
    })
    signal.addEventListener('abort', () => terminal.close(), { once: true })
    terminal.on('line', line => {
      queue = queue.then(async () => {
        if (signal.aborted || terminal.closed) return
        if (/^\s*exit\s*$/.test(line)) return terminal.close()
        run = new AbortController()
        revision++
        try {
          const result = await shell.exec(line, { signal: AbortSignal.any([signal, run.signal]) })
          if (!terminal.closed) output.write((result.stdout + result.stderr).replace(/\r?\n/g, '\r\n'))
        } catch (failure) {
          if (!terminal.closed) output.write(failure.message + '\r\n')
        } finally {
          run = undefined
          revision++
          if (!terminal.closed) prompt()
        }
      })
    })
    prompt()
    return {
      pid, output, done,
      async write(data) { input.write(data) },
      async resize(cols, rows) { output.columns = cols; output.rows = rows; output.emit('resize') },
      async inspectActivity() { return { state: run ? 'busy' : 'idle', revision } },
      async inspectForeground() { return { processGroupId: pid, inputWaiting: !run } },
      async signalForeground() { terminal.emit('SIGINT'); return pid },
      async terminate() { controller.abort(); await done },
    }
  }
}
