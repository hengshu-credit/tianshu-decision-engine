import WorkspaceRegistry from '@deepseek-ai/dsh-workspace'
import { localPath, root } from './index.mjs'

function visible(workspace) {
  if (!workspace) return false
  try { return localPath(workspace.path).suffix !== 'Documents/deepseek-harness/default-workspace' } catch { return false }
}

// 复用官方的持久化与会话关联。旧 profile 曾被注册为项目，不能再次投影到浏览器。
export default class SftpWorkspaces extends WorkspaceRegistry {
  async initializeDefault() {
    const first = await super.initializeDefault(async () => root)
    if (visible(first)) return first
    return this.list().find(row => row.path === root) || this.create(root)
  }

  async create(path, title) {
    const entry = await super.create(localPath(path).target, title)
    if (!visible(entry)) throw Error('项目目录不在 SFTP 工作区内')
    return entry
  }

  list() { return super.list().filter(visible) }
  get(id) {
    const entry = super.get(id)
    return visible(entry) ? entry : undefined
  }
  async resolveByPath(path) {
    const entry = await super.resolveByPath(localPath(path).target)
    return visible(entry) ? entry : undefined
  }
}
