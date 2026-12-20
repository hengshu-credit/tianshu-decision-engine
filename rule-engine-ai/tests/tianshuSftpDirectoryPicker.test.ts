import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'

test('官方目录选择器默认读取 ai 并把新建文件夹提交到 ai', async () => {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-sftp-picker-'))
  const previous = {
    home: process.env.HOME,
    userProfile: process.env.USERPROFILE,
    url: process.env.TIANSHU_AI_NATIVE_SFTP_URL,
    token: process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN,
  }
  const calls: Array<{ path: string, body: Record<string, string> }> = []
  const server = createServer(async (request, response) => {
    let text = ''
    for await (const chunk of request) text += chunk
    const body = text ? JSON.parse(text) as Record<string, string> : {}
    calls.push({ path: request.url || '', body })
    response.setHeader('content-type', 'application/json')
    response.end(JSON.stringify({
      success: true,
      data: request.url?.endsWith('/list') ? { entries: ['项目A'] } : { path: `${body.path}/${body.name}` },
    }))
  })
  try {
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    const address = server.address()
    assert.ok(address && typeof address === 'object')
    process.env.HOME = root
    process.env.USERPROFILE = root
    process.env.TIANSHU_AI_NATIVE_SFTP_URL = `http://127.0.0.1:${address.port}`
    process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = 'test-token'
    const { default: Picker } = await import(`../packages/tianshu-sftp-directory-picker/index.mjs?test=${Date.now()}`)
    const picker = new Picker(new Context())
    const capability = picker.capability()
    const listing = await capability.list()
    assert.deepEqual(listing.entries.map(entry => entry.name), ['项目A'])
    await capability.createDirectory(listing.path, '项目B')
    assert.deepEqual(calls.map(call => call.body.path), ['ai', 'ai'])
    assert.equal(calls[1].body.name, '项目B')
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
