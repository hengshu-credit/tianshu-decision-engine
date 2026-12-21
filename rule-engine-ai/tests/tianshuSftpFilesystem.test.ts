import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { createServer } from 'node:http'
import { Context } from '@deepseek-ai/cordis'
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

test('原生文件系统把工作根映射到个人 SFTP /ai', async () => {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-sftp-fs-'))
  const previous = {
    home: process.env.HOME,
    userProfile: process.env.USERPROFILE,
    url: process.env.TIANSHU_AI_NATIVE_SFTP_URL,
    token: process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN,
  }
  const dirs = new Set(['project'])
  const files = new Map([['ai/a.txt', Buffer.from('abc')]])
  const server = createServer(async (request, response) => {
    let text = ''
    for await (const chunk of request) text += chunk
    assert.equal(request.headers['x-tianshu-ai-bridge-token'], 'test-token')
    const body = JSON.parse(text) as { path: string, bytes?: string, expected?: string }
    response.setHeader('content-type', 'application/json')
    assert.match(body.path, /^ai(?:\/|$)/u)
    let data
    if (request.url === '/list') {
      const prefix = body.path + '/'
      const entries = body.path === 'ai' ? Array.from(dirs) : []
      data = {
        entries,
        files: Array.from(files).filter(([path]) => path.startsWith(prefix) && !path.slice(prefix.length).includes('/'))
          .map(([path, content]) => ({ name: path.slice(prefix.length), size: content.length })),
      }
    } else if (request.url === '/change') {
      assert.equal(body.path, 'ai/attachments')
      dirs.add('attachments')
    } else if (request.url === '/write') {
      if (files.has(body.path)) assert.match(body.expected || '', /^[a-f0-9]{64}$/)
      files.set(body.path, Buffer.from(body.bytes || '', 'base64'))
    } else {
      assert.equal(request.url, '/bytes')
      data = { bytes: files.get(body.path)?.toString('base64') }
    }
    response.end(JSON.stringify({ success: true, data }))
  })
  try {
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    const address = server.address()
    assert.ok(address && typeof address === 'object')
    process.env.HOME = root
    process.env.USERPROFILE = root
    process.env.TIANSHU_AI_NATIVE_SFTP_URL = `http://127.0.0.1:${address.port}`
    process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = 'test-token'
    const { default: SftpFileSystem } = await import(`../packages/tianshu-sftp-filesystem/index.mjs?test=${Date.now()}`)
    const ctx = new Context()
    const fs = new SftpFileSystem(ctx)
    const workspace = await fs.resolve(root)
    assert.equal(fs.processPath(workspace), root)
    assert.equal(fs.processPath(await fs.resolve('/ai')), root)
    const entries = await fs.listDir(workspace)
    assert.deepEqual(entries.map(entry => entry.name), ['a.txt', 'project'])
    const target = entries[0].target
    assert.equal(target.displayPath, '/ai/a.txt')
    assert.equal(fs.processPath(target), '/ai/a.txt')
    assert.equal(fs.processPathFromHostPath(join(root, 'a.txt')), '/ai/a.txt')
    assert.equal(fs.processPathFromHostPath(join(root, '..', 'profiles', 'credentials')), undefined)
    assert.equal(await fs.readText(target), 'abc')
    await assert.rejects(fs.resolve('../profiles/config'), { code: 'FS_PERMISSION_DENIED' })
    await assert.rejects(fs.resolve('/etc/passwd'), { code: 'FS_PERMISSION_DENIED' })
    await assert.rejects(fs.writeText(target, 'xyz', undefined, undefined, { mode: 'read-only' }), { code: 'FS_SANDBOX_DENIED' })
    const observed = await fs.stat(target)
    files.set('ai/a.txt', Buffer.from('xyz'))
    await assert.rejects(fs.editText(target, { oldString: 'xyz', newString: 'a' }, observed), { code: 'FS_STALE_VERSION' })
    const edit = await fs.editText(target, { oldString: 'xyz', newString: '$&' }, await fs.stat(target))
    assert.deepEqual(Object.keys(edit).sort(), ['after', 'before', 'version'])
    assert.equal(edit.after, '$&')
    const patched = await fs.patchText(target, [{ oldLines: ['$&'], newLines: ['abc'], isEndOfFile: true }], edit)
    assert.equal(patched.after, 'abc\n')
    const image = await fs.resolve('image.bin')
    await fs.writeBytes(image, Buffer.from([255, 0, 128]), { kind: 'createIfAbsent' })
    assert.deepEqual(await fs.readByteRange(image, { offset: 1, length: 2 }), Buffer.from([0, 128]))
    await assert.rejects(fs.readText(image), { code: 'FS_NOT_TEXT' })
    const { default: Shell } = await import('../packages/tianshu-sftp-filesystem/shell.mjs')
    const shell = new Shell(ctx)
    const command = async (argv: string[]) => {
      const handle = shell.spawn({ argv, cwd: root, stdio: { stdout: { maxBytes: 4000 }, stderr: { maxBytes: 4000 } } })
      await handle.done
      return handle.collected.stdout.readFrom(0).text
    }
    assert.equal(await command(['bash', '-c', 'echo hi > note.txt; pwd; cat note.txt']), '/ai\nhi\n')
    assert.equal(files.get('ai/note.txt')?.toString(), 'hi\n')
    // 终端控制器走交互式入口，验证回显之外的执行结果来自同一个账户工作区。
    const terminal = await shell.spawnTerminal({ argv: ['bash', '-i'], cwd: root, cols: 80, rows: 24 })
    let output = ''
    terminal.output.on('data', chunk => { output += chunk })
    await terminal.write('pwd; cat note.txt\rexit\r')
    assert.equal((await terminal.done).exitCode, 0)
    assert.match(output, /\r\n\/ai\r\nhi\r\n/)
    await command(['tianshu-sftp', 'read-only', 'bash', '-c', 'echo no > note.txt'])
    assert.equal(files.get('ai/note.txt')?.toString(), 'hi\n')
    assert.doesNotMatch(await command(['bash', '-c', 'env']), /test-token|TIANSHU_AI_NATIVE|DSH_HOME/)
    assert.match(await command(['rg', '--no-config', '--files', '--glob=*.txt']), /note\.txt/)
    assert.match(await command(['rg', '--no-config', '--json', '--regexp=hi']), /"type":"match"/)
    const search = shell.spawn({ argv: ['rg', '--files', '--null', '--sort=path', '--path-separator=/'], cwd: '/ai',
      stdio: { stdout: 'pipe', stderr: { maxBytes: 4000 } } })
    let listing = ''
    for await (const chunk of search.stdout) listing += chunk
    assert.equal((await search.done).exitCode, 0)
    assert.ok(listing.split('\0').includes('note.txt'))
    const { default: Attachments } = await import('../packages/tianshu-sftp-filesystem/attachments.mjs')
    const store = new Attachments(ctx, {})
    const attachment = await store.saveFile({ name: 'report.txt', data: Buffer.from('sample') })
    const duplicate = await store.saveFileStream({ name: 'report.txt', data: [Buffer.from('sam'), Buffer.from('ple')] })
    assert.deepEqual(duplicate, attachment)
    assert.match(store.fileHostPath(attachment), /[\\/]ai[\\/]|[\\/]attachments[\\/]/)
    const key = 'ai/attachments/' + attachment.attachmentId.slice(7) + '.txt'
    assert.equal(files.get(key)?.toString(), 'sample')
    const second = await store.saveFile({ name: 'report.txt', data: Buffer.from('second') })
    assert.notEqual(second.attachmentId, attachment.attachmentId)
    files.set(key, Buffer.from('change'))
    await assert.rejects(store.verified(attachment), /已变化/)
    const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
    const screenshot = await store.saveImage({ data: png, name: 'screen.png', mediaType: 'image/png' })
    assert.equal(screenshot.width, 1)
    const uploaded = files.get('ai/attachments/' + screenshot.attachmentId.slice(7) + '.' + screenshot.mediaType.split('/')[1])
    assert.ok(uploaded)
    assert.equal(screenshot.attachmentId, 'sha256:' + createHash('sha256').update(uploaded).digest('hex'))
    assert.deepEqual((await store.readImage(screenshot)).data, uploaded)
  } finally {
    await new Promise<void>(resolve => server.close(() => resolve()))
    await rm(root, { recursive: true, force: true })
    if (previous.home === undefined) delete process.env.HOME
    else process.env.HOME = previous.home
    if (previous.userProfile === undefined) delete process.env.USERPROFILE
    else process.env.USERPROFILE = previous.userProfile
    if (previous.url === undefined) delete process.env.TIANSHU_AI_NATIVE_SFTP_URL
    else process.env.TIANSHU_AI_NATIVE_SFTP_URL = previous.url
    if (previous.token === undefined) delete process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN
    else process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = previous.token
  }
})

test('升级账户即使已有历史会话也会登记一次 ai，保留旧记录且不把 profile 当作工作区', async t => {
  const { Service } = await import('@deepseek-ai/cordis')
  const { default: WorkspaceRegistry } = await import('@deepseek-ai/dsh-workspace')
  const { default: Workspaces } = await import('../packages/tianshu-sftp-filesystem/workspace.mjs')
  const { root } = await import('../packages/tianshu-sftp-filesystem/index.mjs')
  const records = [{ path: join(root, '..', 'profiles'), sessionIds: ['legacy'] }]
  t.mock.method(WorkspaceRegistry.prototype, Service.init, async () => {})
  t.mock.method(WorkspaceRegistry.prototype, 'list', () => [...records])
  const create = t.mock.method(WorkspaceRegistry.prototype, 'create', async (path: string) => {
    const workspace = { path, sessionIds: [] }
    records.push(workspace)
    return workspace
  })
  for (let i = 0; i < 2; i++) {
    const registry = Object.create(Workspaces.prototype)
    await registry[Service.init]()
    assert.deepEqual(registry.list().map((item: {path: string}) => item.path), [root])
  }
  assert.equal(create.mock.callCount(), 1)
  assert.deepEqual(records[0].sessionIds, ['legacy'])
})
