import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { parse } from 'yaml'
import { repairPnpmStore } from '../src/pnpmStore.ts'

async function withProfile(run: (profile: string, store: string) => Promise<void>) {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-pnpm-store-test-'))
  const profile = join(root, 'profile')
  const store = join(root, 'store')
  try {
    await mkdir(join(profile, 'node_modules'), { recursive: true })
    await mkdir(store)
    await run(profile, store)
  } finally {
    await rm(root, { recursive: true, force: true })
  }
}

test('把 node_modules 记录的 store 持久写入 profile workspace，并保留其他配置', async () => {
  await withProfile(async (profile, store) => {
    await writeFile(join(profile, 'node_modules', '.modules.yaml'), `storeDir: ${store}\n`)
    await writeFile(join(profile, 'pnpm-workspace.yaml'), 'allowBuilds:\n  dsh-plugin: true\n')

    assert.equal(await repairPnpmStore(profile), store)
    const workspace = await readFile(join(profile, 'pnpm-workspace.yaml'), 'utf8')
    assert.ok(workspace.includes(`storeDir: '${store}'`), workspace)
    assert.match(workspace, /^allowBuilds:\r?\n  dsh-plugin: true$/m)
    assert.equal(parse(workspace).storeDir, store)
  })
})

test('重复执行保持幂等，并把已有的错误双引号路径修正为单引号', async () => {
  await withProfile(async (profile, store) => {
    await writeFile(join(profile, 'node_modules', '.modules.yaml'), `storeDir: ${store}\n`)
    await writeFile(join(profile, 'pnpm-workspace.yaml'), 'storeDir: "C:\\old\\store"\n')

    assert.equal(await repairPnpmStore(profile), store)
    const first = await readFile(join(profile, 'pnpm-workspace.yaml'), 'utf8')
    assert.equal(await repairPnpmStore(profile), store)
    assert.equal(await readFile(join(profile, 'pnpm-workspace.yaml'), 'utf8'), first)
    assert.equal(parse(first).storeDir, store)
    assert.match(first, /^storeDir: '.*'$/m)
  })
})

test('记录的 store 已不存在时不把 profile 固定到空目录', async () => {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-pnpm-store-missing-test-'))
  const profile = join(root, 'profile')
  const missing = join(root, 'deleted-store')
  try {
    await mkdir(join(profile, 'node_modules'), { recursive: true })
    await writeFile(join(profile, 'node_modules', '.modules.yaml'), `storeDir: ${missing}\n`)
    const workspacePath = join(profile, 'pnpm-workspace.yaml')
    await writeFile(workspacePath, 'allowBuilds:\n  dsh-plugin: true\n')

    assert.equal(await repairPnpmStore(profile), undefined)
    assert.equal(await readFile(workspacePath, 'utf8'), 'allowBuilds:\n  dsh-plugin: true\n')
  } finally {
    await rm(root, { recursive: true, force: true })
  }
})

test('没有现有 node_modules 记录时不创建 workspace 配置', async () => {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-pnpm-store-empty-test-'))
  try {
    const profile = join(root, 'profile')
    await mkdir(profile, { recursive: true })
    assert.equal(await repairPnpmStore(profile), undefined)
    await assert.rejects(() => readFile(join(profile, 'pnpm-workspace.yaml'), 'utf8'), { code: 'ENOENT' })
  } finally {
    await rm(root, { recursive: true, force: true })
  }
})
