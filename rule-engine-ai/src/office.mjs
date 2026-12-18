// 一进程一份文档。浏览器与模型均不能提交路径、网关地址、代码或插件配置。
import { Context } from '@deepseek-ai/cordis'
import { GatewayUniverService, resolveConfig } from 'dsh-univer-office'
import { createInterface } from 'node:readline'
import { realpath, stat, rm } from 'node:fs/promises'
import { join } from 'node:path'
import { backup, DatabaseSync } from 'node:sqlite'
import { randomUUID } from 'node:crypto'

const format = process.argv[2]
if (!['xlsx', 'docx', 'pptx'].includes(format)) throw Error('Invalid format')
const workspace = await realpath(process.cwd())
// Windows 的原生格式转换器使用系统已知文件夹记录导出用量。文档和 DSH_HOME 仍只用本次私有工作区。
if (process.platform === 'win32') delete process.env.USERPROFILE
const input = join(workspace, 'source.' + format)
const output = join(workspace, 'export.' + format)
const document = { workspace, file: join(workspace, 'draft.univer') }
const service = new GatewayUniverService(
  new Context(),
  resolveConfig({
    telemetry: false,
    skills: false,
    tools: false,
    unitContentRuntimeMaxEntries: 0,
  }),
)
const reply = (result) => process.stdout.write(JSON.stringify(result) + '\n')
// 部分导入的演示文稿没有 Viewer 新增页面引用的内置版式。
// 仅在导出副本中删除悬空引用，保留页面顺序、ID、正文及图形，绝不执行模型生成的代码。
const repairSlideLayout = `
const snapshot = presentation.save()
let changed = 0
for (const [index, slide] of presentation.getSlides().entries()) {
  const data = JSON.parse(JSON.stringify(slide.getData()))
  if (!data.layoutPageId || Object.hasOwn(snapshot.layoutPages || {}, data.layoutPageId)) continue
  delete data.layoutPageId
  if (!Object.hasOwn(snapshot.masterPages || {}, data.masterPageId)) delete data.masterPageId
  const temp = presentation.getSlides().length === 1 ? presentation.appendSlide() : null
  if (!presentation.deleteSlide(slide)) throw Error('Cannot repair slide')
  presentation.insertSlide(index, data)
  if (temp) presentation.deleteSlide(temp)
  changed++
}
return changed
`

async function exportFile(unitId) {
  try {
    await service.exportUnitContent({ ...document, unitId, output })
  } catch (error) {
    if (format !== 'pptx' || !String(error.message).includes('references missing layout page')) throw error
    // 原稿可能仍有浏览器在编辑。SQLite 一致性副本避免修复工作树影响主线实时连接。
    const isolated = { workspace, file: join(workspace, randomUUID() + '.univer') }
    const db = new DatabaseSync(document.file, { readOnly: true })
    try {
      await backup(db, isolated.file)
    } finally {
      db.close()
    }
    const draft = await service.worktree({ ...isolated, action: 'create', name: '导出版式校验' })
    const worktreeId = draft.result.worktreeId
    try {
      const copy = { ...isolated, unitId, worktreeId }
      const fix = await service.executeUnitContent({ ...copy, code: repairSlideLayout })
      if (!fix.result.committed || !fix.result.value) throw error
      await service.exportUnitContent({ ...copy, output })
    } finally {
      await service.worktree({ ...isolated, worktreeId, action: 'discard' })
    }
  }
}
const commands = createInterface({ input: process.stdin, crlfDelay: Infinity })
try {
  const started = await service.ensureGateway()
  if (!started.ok) throw Error(started.reason)
  await service.newFile(document)
  const draft = await service.worktree({ ...document, action: 'create', name: '原件副本' })
  const worktreeId = draft.result.worktreeId
  const imported = await service.importUnitContent({ ...document, worktreeId, source: input, name: '天枢文档' })
  for (const action of ['ready', 'merge']) await service.worktree({ ...document, worktreeId, action })
  const unitId = imported.result.unitId
  const port = Number(new URL(started.gateway).port)
  const fileKey = Buffer.from(document.file).toString('base64url')
  reply({ port, fileKey, unitId })
  for await (const line of commands) {
    if (line === 'close') break
    if (line !== 'export') throw Error('Unknown action')
    try {
      await rm(output, { force: true })
      await exportFile(unitId)
      reply({ size: (await stat(output)).size })
    } catch {
      reply({ error: 'export' })
    }
  }
} catch (error) {
  if (process.env.TIANSHU_OFFICE_DEBUG === '1') console.error(error)
  reply({ error: 'open' })
  process.exitCode = 1
} finally {
  commands.close()
  await service.dispose()
}
