import SessionReferenceResolver from '@deepseek-ai/dsh-session-reference'
import { localPath } from './index.mjs'

// 不更改历史记录。只将当前工作区能够解析的目录作为虚拟路径显示在原生 @ 菜单。
export default class SessionReferences extends SessionReferenceResolver {
  async listCandidates(...args) {
    const rows = await super.listCandidates(...args)
    return rows.map(({ cwd, ...item }) => {
      if (!cwd) return item
      try {
        const { suffix } = localPath(cwd)
        if (suffix === 'Documents/deepseek-harness/default-workspace') return item
        return { ...item, cwd: suffix ? '/ai/' + suffix : '/ai' }
      } catch { return item }
    })
  }
}
