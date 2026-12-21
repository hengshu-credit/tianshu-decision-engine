import LocalFileReferenceService from '@deepseek-ai/dsh-file-reference-local'

// 保留原生 @ 语法和提示，候选按输入的子目录实时查询，不在本地建立账户文件索引。
export default class SftpReferences extends LocalFileReferenceService {
  static inject = [...LocalFileReferenceService.inject, 'fs']

  async list(agent, query, signal) {
    const cwd = await this.ctx.workingDirectory.ensure(agent, signal)
    const split = query.lastIndexOf('/') + 1
    const prefix = query.slice(0, split)
    const search = query.slice(split).toLowerCase()
    const parent = await this.ctx.fs.resolve(prefix || '.', { cwd, signal })
    const entries = await this.ctx.fs.listDir(parent, signal)
    return entries.filter(item => item.name.toLowerCase().includes(search))
      .map(item => ({ path: prefix + item.name, kind: item.type }))
  }
}
