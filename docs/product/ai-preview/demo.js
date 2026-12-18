import { effortLabel, effortFor } from '@/assistant/modelOptions.mjs'
import { computed, reactive, watch } from 'vue'
import { excelFile } from '../billing-preview/workbook.js'
import { compare, intent, rate } from './policy.mjs'
import { initialProviders, availableModels } from './connections.mjs'
import { sample } from './engine/context.mjs'

export const destinations = {
  condition: '定位拒绝条件',
  designer: '打开决策流',
  test: '进入规则测试',
  lifecycle: '查看发布准备',
  model: '打开模型详情',
  variable: '查看来源变量',
  log: '查看执行日志',
}
const actionMap = {
  '/rule': 'designer',
  '/condition': 'condition',
  '/model': 'model',
  '/log': 'log',
  '/variable': 'variable',
  '/test': 'test',
  '/approval': 'lifecycle',
  '/lifecycle': 'lifecycle',
}
const skills = ['策略影响分析', '执行日志诊断', '边界测试', '评审报告']
const skillMap = { compare: 0, log: 1, debug: 1, test: 2, report: 3 }
const messages = {
  compare: ['1,280 笔样例中新增拒绝 36 笔，通过率下降 2.81 个百分点。', 'condition'],
  condition: ['请在「低分拒绝」连线的条件表达式中调整右操作数。修改后使用设计器的检查、测试和保存。', 'condition'],
  explain: [
    '样例草稿先处理缺失评分，再判断反欺诈评分是否小于 450。等于 450 走默认通过分支，空值转人工复核。',
    'condition',
  ],
  model: ['字段名称、类型和变量映射由模型详情维护。请在原页面核对输入和输出字段。', 'model'],
  variable: ['反欺诈评分对应字段 fraudScore。请在项目的变量列表核对来源和类型。', 'variable'],
  lifecycle: ['请在规则生命周期中核对修订、依赖和回归证据。送审与生效状态以天枢为准。', 'lifecycle'],
  debug: ['先查看天枢的发布准备和检查结果。离线样例没有服务端回执，无法判断是否保存成功。', 'lifecycle'],
  test: ['请在天枢的测试窗口分别验证边界前后、恰好等于阈值和空值四种输入。此处不代替引擎给出测试结果。', 'test'],
  log: ['示例记录 ' + sample.traceId + ' 的评分为 325，业务结果为拒绝。可在天枢执行日志中核对输入和输出。', 'log'],
  report: ['评审表引用两份固定样例结果，可填写意见后导出。'],
  help: ['可以问「解释判断节点」「打开模型详情」「打开执行日志」或「生成评审报告」。'],
  invalid: ['请核对评分取值范围。修改条件请进入对应规则。', 'condition'],
}

export function createDemo() {
  let serial = 0,
    timer,
    toastTimer
  const ui = reactive({
    catalog: false,
    page: '/ai',
    side: true,
    screen: window.innerWidth,
    chatWidth: 420,
    dialog: '',
    toast: '',
    engine: null,
    engineName: '',
    engineRoute: '',
    engineBusy: false,
    engineMounted: false,
    engineReady: false,
    sessions: [],
    sid: 1,
    busy: null,
    providers: initialProviders(),
    modelKey: '',
    effort: '',
    models: computed(() => availableModels(ui.providers)),
    model: computed(() => {
      const selected = ui.models.find((m) => m.key === ui.modelKey)
      return selected ? selected.name + ' · 思考强度 ' + effortLabel(ui.effort) : '暂无可用模型'
    }),
    servers: [],
    extensions: [],
    attachedSkill: '',
    skills,
    enabled: skills.map(() => true),
    attached: true,
    picking: null,
    configTab: '展示偏好',
    settings: { summary: true, process: true, autoFold: true, usage: true, mcp: true },
    notes: '建议复核评分在 450–499 分的 36 笔申请。',
    report: compare(450, 500),
    rate,
    mobile: computed(() => ui.screen <= 780),
    current: computed(() => ui.sessions.find((s) => s.id === ui.sid)),
    ctx: computed(() => (ui.page === '/engine' ? ui.engineName || '天枢样例' : '首贷准入策略 · 示例草稿 7')),
  })
  function syncModels() {
    if (!ui.models.some((m) => m.key === ui.modelKey)) ui.modelKey = ui.models[0]?.key || ''
  }
  watch(() => ui.modelKey, () => {
    ui.effort = effortFor(ui.models.find((m) => m.key === ui.modelKey))
  }, { flush: 'sync' })
  syncModels()
  function notify(text) {
    clearTimeout(toastTimer)
    ui.toast = text
    toastTimer = setTimeout(() => {
      ui.toast = ''
    }, 3000)
  }
  function workspace() {
    ui.catalog = false
    ui.page = '/ai'
    ui.side = true
    ui.dialog = ''
  }
  function openEngine(action) {
    if (!Object.hasOwn(destinations, action)) return notify('缺少可定位的业务对象')
    if (ui.engineBusy) return notify('请先处理天枢页面的切换提示')
    ui.catalog = false
    ui.dialog = ''
    ui.page = '/engine'
    ui.side = false
    ui.engineBusy = true
    ui.engineMounted = true
    ui.engine = { action, id: ++serial }
  }
  function toggle() {
    if (ui.page === '/ai') {
      if (ui.engineMounted) {
        ui.page = '/engine'
        ui.side = false
      } else openEngine('condition')
    } else ui.side = !ui.side
  }
  function session(title, mode = 'Agent') {
    return { id: ++serial, title, mode, input: '', messages: [], elements: [] }
  }
  function switchTo(s) {
    ui.attachedSkill = ''
    ui.sid = s.id
    ui.side = true
    ui.dialog = ''
  }
  function newChat() {
    const previous = ui.current
    if (previous && !previous.messages.length && !previous.input && !previous.elements.length)
      ui.sessions = ui.sessions.filter((s) => s !== previous)
    const s = session('新会话')
    ui.sessions.unshift(s)
    switchTo(s)
  }
  function card(text, mode) {
    const data = intent(text, mode, 450)
    const skill = skills[skillMap[data.kind]]
    let kind = data.kind
    if (kind === 'compare' && data.threshold !== 500) kind = 'condition'
    const target = kind === 'navigate' ? actionMap[data.target] : messages[kind]?.[1]
    let answer = kind === 'navigate' ? '已找到对应的天枢入口。' : messages[kind]?.[0] || messages.help[0]
    if (kind === 'condition' && data.threshold != null)
      answer = '建议值 ' + data.threshold + ' 分。没有这组阈值的执行结果。' + answer
    if (kind === 'log' && data.target && data.target !== sample.traceId) {
      return {
        id: ++serial,
        text,
        mode,
        model: ui.model,
        kind: 'help',
        steps: [],
        status: 'ready',
        answer: '找不到该追踪号的离线记录，请在对应环境的执行日志中核对。',
      }
    }
    const blocked =
      !ui.attached && !ui.current.elements.length
        ? '请先引用当前页面。'
        : !ui.settings.mcp
          ? '天枢 MCP 已停用。'
          : skill && !ui.enabled[skillMap[data.kind]]
            ? skill + ' 技能已停用。'
            : ''
    const steps =
      kind === 'compare'
        ? ['读取示例修订', '核对样本口径', '对比两组执行结果']
        : ['确认示例对象', '整理依据和入口']
    const msg = {
      id: ++serial,
      text,
      kind,
      mode,
      model: ui.model,
      skill,
      target,
      status: 'ready',
      answer,
      steps,
      tools:
        kind === 'compare'
          ? ['tianshu.rule.read', 'sample.read', 'sample.compare']
          : ['context.read', 'context.resolve'],
      summary:
        kind === 'compare'
          ? '使用同一批申请的两份固定结果，按申请编号核对差异。未修改原配置。'
          : '根据示例对象和操作类型定位到天枢原有页面。',
    }
    if (blocked) return { ...msg, kind: 'blocked', answer: blocked, steps: [], summary: '', target: null }
    if (mode === 'Plan' && kind !== 'help')
      return {
        ...msg,
        kind: 'plan',
        steps: [],
        plan: steps,
        answer: '确认后展示分析或定位原页面。配置由天枢原有操作完成。',
      }
    return msg
  }
  function send(content = ui.current.input, mode = ui.current.mode) {
    const text = content.trim()
    if (!text || ui.busy || ui.picking) return
    ui.dialog = ''
    ui.side = true
    const s = ui.current
    if (text === s.input.trim()) s.input = ''
    if (!s.messages.length) s.title = text.slice(0, 18)
    const m = card(text, mode)
    const selected = ui.extensions.find((skill) => skill.name === ui.attachedSkill && skill.enabled)
    const elements = s.elements.splice(0)
    if (elements.length && !['blocked', 'plan'].includes(m.kind)) {
      const reference = elements.map((r) => r.label).join('、')
      m.summary = '本次引用 ' + elements[0].source + ' 中的 ' + reference + '。仅使用所选元素的脱敏信息。'
      if (['help', 'explain'].includes(m.kind)) {
        m.answer = '已引用「' + reference + '」。这是点选时的页面快照，离线预览不会把它发送给模型。'
        m.target = null
      }
    }
    s.messages.push({ ...m, elements, skillRef: selected?.name, progress: 0, status: 'running' })
    ui.busy = { message: s.messages.at(-1), sid: s.id, paused: false }
    const start = performance.now(),
      origin = ui.page
    timer = setInterval(() => {
      if (ui.busy.paused) return
      const item = ui.busy.message
      if (++item.progress <= item.steps.length) return
      clearInterval(timer)
      item.elapsed = ((performance.now() - start) / 1000).toFixed(1)
      item.status = 'ready'
      ui.busy = null
      if (item.kind === 'navigate' && mode === 'Agent' && s.id === ui.sid && !ui.catalog && ui.page === origin)
        openEngine(item.target)
    }, 490)
  }
  function stop() {
    clearInterval(timer)
    ui.busy.message.status = 'stopped'
    ui.busy = null
  }
  function runPlan(item) {
    item.status = 'accepted'
    ui.current.mode = 'Agent'
    send(item.text, 'Agent')
  }
  function review() {
    ui.dialog = '策略评审表'
  }
  function download() {
    const r = ui.report
    const blob = excelFile([
      {
        name: '策略评审',
        title: '首贷准入策略 · 离线模拟',
        headers: ['指标名称', '调整前', '调整后'],
        rows: [
          ['拒绝阈值', r.base, r.goal],
          ['通过率', rate(r.before[0]), rate(r.after[0])],
          ...['通过', '拒绝', '人工复核'].map((k, i) => [k, r.before[i], r.after[i]]),
          ['评审意见', ui.notes],
        ],
      },
      {
        name: '变更明细',
        title: '结果变化的申请',
        headers: ['申请编号', '评分', '调整前', '调整后'],
        rows: r.changed.map((row) => [row.id, row.score, row.outcomes[r.base], row.outcomes[r.goal]]),
      },
    ])
    const link = document.createElement('a')
    link.href = URL.createObjectURL(blob)
    link.download = '首贷准入策略-' + r.goal + '分-评审表.xlsx'
    link.click()
    setTimeout(() => URL.revokeObjectURL(link.href), 2000)
  }

  const first = session('准入阈值影响分析'),
    second = session('申请拒绝原因追踪', 'Ask'),
    third = session('发布准备检查', 'Debug')
  first.example = 'compare'
  const rich = session('查看内容渲染示例', 'Ask')
  rich.example = 'rendering'
  ui.sessions.push(first, second, third, rich)
  rich.messages.push({
    ...card('用表格、公式和图表说明这次样本的拒绝率。', 'Ask'),
    kind: 'help', target: null, steps: [],
    answer: [
      '### 准入策略样本分析',
      '在 **100 笔合成进件** 中，12 笔被拒绝。',
      '| 结果 | 申请数 | 占比 |','| --- | ---: | ---: |','| 通过 | 88 | 88% |','| 拒绝 | 12 | 12% |',
      '',`$$\\text{拒绝率} = \\frac{12}{100} \\times 100\\% = 12\\%$$`,
      '', '> 示例仅用于检查显示效果。', '',
      '```sql', 'SELECT result, COUNT(*) AS total FROM samples GROUP BY result;', '```', '',
      '```html','<section style="padding:24px;background:#eef3ff;border-radius:16px;color:#343d87"><h2>通过率 88%</h2><progress max="100" value="88"></progress><p>88 笔通过，12 笔拒绝</p></section>', '```', '',
      '```svg', '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 110"><rect width="282" height="26" y="20" fill="#5456d5" rx="5"/><rect width="38" height="26" y="65" fill="#eda046" rx="5"/><text x="5" y="38" fill="white">通过 88</text><text x="46" y="84">拒绝 12</text></svg>', '```','',
      '```mermaid','flowchart LR',' A[申请] --> B{评分达标}',' B -->|是| C[通过]',' B -->|否| D[拒绝]', '```'
    ].join('\n')
  })
  first.messages.push(card('拒绝阈值从 450 提到 500，通过率会怎么变？', 'Agent'))
  second.messages.push(card('为什么这笔申请被拒绝了？', 'Ask'))
  third.messages.push(card('排查保存失败', 'Debug'))
  newChat()
  return Object.assign(ui, {
    workspace,
    openEngine,
    toggle,
    newChat,
    switchTo,
    send,
    runPlan,
    stop,
    review,
    download,
    notify,
    syncModels,
    destinations,
  })
}
