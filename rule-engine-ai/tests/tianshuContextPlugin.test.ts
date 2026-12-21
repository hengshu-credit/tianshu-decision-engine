import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const root = join(dirname(fileURLToPath(import.meta.url)), '..', 'plugins', 'dsh-tianshu-context')

test('天枢上下文插件是可默认启用的 DSH Web bundle', async () => {
  const manifest = JSON.parse(await readFile(join(root, 'package.json'), 'utf8')) as {
    name: string
    dsh?: { bundle?: { patch?: string }, client?: { platform?: string, immediately?: boolean } }
  }
  const patch = await readFile(join(root, 'cordis.patch.yml'), 'utf8')
  const client = await readFile(join(root, 'client.js'), 'utf8')
  const host = await readFile(join(root, 'index.js'), 'utf8')

  assert.equal(manifest.name, 'dsh-tianshu-context')
  assert.equal(manifest.dsh?.bundle?.patch, './cordis.patch.yml')
  assert.equal(manifest.dsh?.client?.platform, 'web')
  assert.equal(manifest.dsh?.client?.immediately, true)
  assert.match(patch, /id: dsh-tianshu-context/)
  assert.match(patch, /name: dsh-tianshu-context/)
  assert.match(client, /conversation\.input\.left/)
  assert.match(client, /tianshu-dsh-context/)
  assert.match(client, /insertQuote/)
  assert.match(client, /theme-sync/)
  assert.match(client, /aria-selected='true'/)
  assert.match(client, /选择天枢页面/)
  assert.match(client, /已打开的页签/)
  assert.match(client, /常用页面/)
  assert.match(client, /aria-haspopup.*dialog/)
  assert.match(client, /createPortal\(dialog, document\.body/)
  assert.match(client, /height: '100dvh'/)
  assert.match(client, /begin-pick', sessionId, page\?\.fullPath/)
  assert.match(client, /tianshu-pick/)
  assert.match(client, /tianshu-page/)
  assert.match(client, /tianshu-dsh-send/)
  assert.match(client, /编辑并重发/)
  assert.match(client, /setDraft\?\.\(next\)/)
  assert.match(client, /submit\?\.\(\)/)
  assert.match(client, /conversation\.input\.left/)
  assert.match(client, /conversation\.chat\.user-actions/)
  assert.match(client, /draftStoragePrefix/)
  assert.match(client, /saveComposerDraft\(sessionId\)/)
  assert.match(client, /restoreComposerDraft\(inputActions, sessionId\)/)
  assert.match(client, /recoverSavedResponses\(inputActions, sessionId\)/)
  assert.match(client, /font-variation-settings/)
  assert.match(client, /html\.tianshu-dsh-context body \*/)
  assert.match(client, /dsw-alias-brand-primary/)
  assert.match(client, /postMessage\(\{ channel, type, requestId, sessionId, \.\.\.payload \}, '\*'\)/)
  assert.doesNotMatch(client, /天枢主题|ThemeDialog|themeStorageKey|styleStorageKey/)
  assert.match(host, /tianshu_engine_catalog/)
  assert.match(host, /tianshu_engine/)
  assert.match(host, /bridge\('query'/)
})
