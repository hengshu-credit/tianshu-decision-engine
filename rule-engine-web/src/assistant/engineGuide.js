export const actionNames = {
  read: '授权查询',
  inspect: '原生查询',
  draft: '配置草稿',
  create: '创建资源',
  submit: '送交审批',
  review: '审批决定',
  check: '保存预检报告',
  live: '生产联调',
  trial: '模型试算',
  test: '离线试算',
  export: '导出文件',
  import: '迁移审批',
}
export const automatic = (s) => s.permissionMode === 'danger-full-access' && !s.planning
export const isQuery = (tool) => ['read', 'inspect'].includes(tool?.mode)
export function canUseTool(s, tool) {
  if (!tool || s.settings.disabledTools.includes(tool.id)) return false
  // 外部 MCP 只能调用已声明只读的工具，调用时还会重查服务目录。
  if (!tool.engine) return true
  return s.settings.builtinMcp && Object.hasOwn(actionNames, tool.mode) &&
    (isQuery(tool) || (!s.planning && ['workspace-write', 'danger-full-access'].includes(s.permissionMode)))
}
export function proposalTools(s, skill) {
  if (!s.settings.builtinMcp) return []
  if (!skill) return s.tools.filter((t) => t.engine && canUseTool(s, t))
  if (!skill.startsWith('builtin/') || s.settings.disabledSkills.includes(skill)) return []
  const spec = s.builtins.find((b) => 'builtin/' + b.id === skill)
  if (!spec) return []
  if (spec.id === 'engine-guide') return s.tools.filter((t) => t.engine && canUseTool(s, t))
  // 与 EngineGuide.prompt 一致，仅接受本次技能下发的工具。
  const names = new Set([...(spec.tools || []), 'inspect_navigation', 'skill_guide', 'inspect_resources', 'inspect_revisions',
    'inspect_drafts', 'resource_find', 'resource_lineage', 'inspect_preflight', 'approval_diff', 'prepare_submit', 'prepare_ledger'])
  return s.tools.filter((t) => t.engine && names.has(t.tool) && canUseTool(s, t))
}

// 最长业务词优先，避免“规则”抢占“规则稳定性”或“规则执行分析”。
export function matchGuide(skills, question) {
  const q = question.toLowerCase().replace(/\s+/g, '')
  const candidates = []
  const engineGuideBroadTerms = new Set(['天枢', '引擎', '配置', '修改', '创建', '新建', '规则', '教程', '如何使用', '如何工作'])
  for (const skill of skills) {
    if (!skill.key.startsWith('builtin/')) continue
    const terms = [
      ...(skill.keywords || [skill.name]),
      ...({
        project: ['项目'],
        boundary: ['边界用例', '测试请求', '测试数据', '生成示例', '测试入参'],
        'rule-design': ['新建一条规则', '配置规则', '规则阈值', '改阈值', '规则草稿', '评分规则', '规则设计器'],
        diagnosis: ['执行记录', '瓶颈', '慢节点'],
        access: ['分配权限', '账号授权'],
        billing: ['计价方案', '账单分析'],
        migration: ['导入导出'],
        ledger: ['记录变更'],
        'explain-result': ['表达式追踪树', '实际结果', '为何拒绝'],
      }[skill.id] || []),
    ]
    let hits = [...new Set(terms.map((t) => t.toLowerCase()))].filter((t) => t !== '为什么' && q.includes(t))
    if (skill.id === 'engine-guide') {
      if (!/(天枢|引擎)/.test(q)) continue
      hits = hits.filter((hit) => !engineGuideBroadTerms.has(hit))
    }
    if (!hits.length) continue
    if (!hits.some((hit) => hit.length >= 3 || q.length > hit.length + 1)) continue
    const priority =
      skill.id === 'model-bind' && /字段表|模型字段|模型绑定|入参配置|自动配置|绑定输入|上传模型/.test(q)
        ? 45
        : skill.id === 'python-debug' && /bug|故障|修复|代码|异常|traceback/.test(q)
          ? 55
          : skill.id === 'python-setup' && /入口|环境|验分/.test(q)
            ? 35
            : skill.id === 'review' && /批准|审批通过|驳回|通过审批|发布审批|提交发布/.test(q)
              ? 45
              : 0
    const engineGuidePriority = skill.id === 'engine-guide' ? 20 : 0
    const value =
      priority +
      engineGuidePriority +
      hits.reduce((total, hit) => total + hit.length * 10, 0) +
      hits.length -
      (skill.id === 'project' && hits.length === 1 && hits[0] === '项目' ? 12 : 0)
    candidates.push({ key: skill.key, value })
  }
  candidates.sort((left, right) => right.value - left.value)
  const [winner, second] = candidates
  if (!winner || winner.value < 20 || (second && winner.value - second.value < 8)) return ''
  return winner.key
}
export function parseProposal(text, tools) {
  if (typeof text !== 'string') return null
  const matches = [...text.matchAll(/^```tianshu-action[ \t]*\r?\n([\s\S]+?)\r?\n```[ \t]*$/gm)]
  if (matches.length !== 1 || matches[0][1].length > 48000) return null
  try {
    const packet = JSON.parse(matches[0][1])
    const tool = tools.find((t) => t.engine && t.tool === packet.tool)
    if (!tool || !packet.arguments || Array.isArray(packet.arguments) || typeof packet.arguments !== 'object')
      return null
    return {
      tool: tool.tool,
      args: packet.arguments,
      answer: text.replace(matches[0][0], '').trim() || '请核对下方操作，尚未执行。',
    }
  } catch {
    return null
  }
}
export function argumentTemplate(tool, context) {
  const args = JSON.parse(
    JSON.stringify(tool.example || Object.fromEntries((tool.fields || []).map((k) => [k, '']))),
  )
  if (context?.type === 'RULE') {
    if (['release_review', 'rule_summary', 'inspect_compare'].includes(tool.tool)) args.id = context.id
    if (Object.hasOwn(args, 'ruleId')) args.ruleId = context.id
    if (Object.hasOwn(args, 'revisionId') && context.revisionId) args.revisionId = context.revisionId
    if (tool.tool === 'resource_lineage') {
      args.nodeType = 'RULE'
      args.nodeId = context.id
    }
  }
  if (context?.type === 'MODEL' && ['model_summary', 'prepare_model'].includes(tool.tool)) args.id = context.id
  if (context?.type === 'MODEL' && Object.hasOwn(args, 'modelId')) args.modelId = context.id
  return args
}
