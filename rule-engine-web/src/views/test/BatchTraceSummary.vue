<template>
  <section class="batch-trace" :aria-label="logView ? '日志调用路径汇总' : '本批调用路径汇总'">
    <div class="trace-overview">
      <div v-for="card in cards" :key="card.label">
        <span>{{ card.label }}</span>
        <strong>{{ card.value }}</strong>
        <small>{{ card.note }}</small>
      </div>
    </div>
    <p v-if="summary.incomplete" class="trace-note">部分调用路径未能完整解析。下方只展示有记录的节点，不能据此判定其他路径未命中。</p>
    <details class="trace-note">
      <summary>统计口径 · 无追踪 {{ fmt(coverage.noTrace) }} · 截断 {{ fmt(coverage.truncated) }} · 解析失败 {{ fmt(coverage.invalid) }} · 待提取 {{ fmt(coverage.pending) }}</summary>
      根执行按订单去重，同一笔多次调用逐次计数。命中率只统计判定为真或假的次数，跳过和未记录均不计入分母。
      失败表示执行异常。节点统计只使用已记录的路径，不重跑订单。
    </details>
    <div v-if="logView && roots.length" class="trace-focus">
      <span>概览按涉及的根执行去重，所选规则的调用次数按路径和版本分别统计。</span>
      <button v-if="matches.length" type="button" @click="nextMatch">
        {{ matches.length > 1 ? '下一处匹配（共 ' + matches.length + ' 处）' : '定位所选规则' }}
      </button>
      <span v-else>原始追踪缺少对应节点，保留可还原的调用路径。</span>
    </div>
    <div v-if="current" class="trace-split">
      <aside>
        <div class="trace-heading">
          <strong>调用路径</strong>
          <button type="button" :disabled="!!search" @click="toggleAll">{{ allExpanded ? '全部收起' : '全部展开' }}</button>
        </div>
        <el-input v-model="search" clearable size="small" placeholder="搜索规则、节点或条件" aria-label="搜索调用路径" />
        <nav ref="pathList" class="path-list" aria-label="调用路径">
          <div v-for="entry in visible" :key="entry.node.pathId" class="tree-row"
            :class="{ selected: entry.node.pathId === current.pathId }" :style="{ paddingInlineStart: Math.min(entry.depth, 10) * 12 + 'px' }">
            <button v-if="entry.node.children?.length" type="button" :disabled="!!search"
              :aria-expanded="!!search || expanded.has(entry.node.pathId)" :aria-label="'切换展开 ' + entry.node.name"
              @click="toggle(entry.node.pathId)">{{ search || expanded.has(entry.node.pathId) ? '▾' : '▸' }}</button>
            <span v-else class="indent" />
            <button type="button" class="node-select" :title="entry.node.name" :data-path="entry.node.pathId"
              :aria-current="entry.node.pathId === current.pathId" @click="choose(entry.node)">
              <span>{{ entry.node.name || typeName(entry.node) }} <small v-if="entry.node.revisionId">修订 {{ entry.node.revisionId }}</small><small v-if="entry.node.focused" class="match">所选</small></span>
              <b :class="{ failed: entry.node.failed > 0 }">{{ treeCount(entry.node) }}</b>
            </button>
          </div>
          <p v-if="!visible.length" class="trace-note">没有匹配的调用路径</p>
        </nav>
      </aside>
      <section class="trace-detail">
        <nav class="breadcrumb" aria-label="当前调用层级">
          <template v-for="entry in ancestors" :key="entry.pathId">
            <button type="button" @click="choose(entry)">{{ entry.name || typeName(entry) }}</button><span>›</span>
          </template>
          <strong>{{ current.name || typeName(current) }}</strong>
        </nav>
        <div class="metrics">
          <el-tag size="small">{{ typeName(current) }}</el-tag>
          <span v-if="current.ruleId">规则 #{{ current.ruleId }}</span>
          <span v-if="current.ruleVersion != null">v{{ current.ruleVersion }}</span>
          <span v-if="current.revisionId">修订 {{ current.revisionId }}</span>
          <span v-if="current.artifactDigest" :title="current.artifactDigest">制品 {{ current.artifactDigest.slice(0, 10) }}</span>
          <span v-if="current.site">位置 {{ current.site }}</span>
          <span v-if="current.kind === 'branch' && current.targetName">去向 {{ current.targetName }}<template v-if="current.targetId != null"> · #{{ current.targetId }}</template></span>
        </div>
        <div class="metrics">
          <b>调用 {{ fmt(current.calls) }} 次</b><b>涉及 {{ fmt(current.rootCount) }} 笔</b>
          <template v-if="isCall(current)">
            <span>成功 {{ fmt(current.success) }}</span><span :class="{ failed: current.failed > 0 }">失败 {{ fmt(current.failed) }}</span>
          </template>
        </div>
        <div v-if="current.durationSamples" class="metrics">
          <span>耗时样本 {{ fmt(current.durationSamples) }}</span><span>平均 {{ ms(current.avgMs) }}</span>
          <span>P95 {{ ms(current.p95Ms) }}</span><span>P99 {{ ms(current.p99Ms) }}</span>
        </div>
        <div v-if="current.evaluated > 0 || current.unknown || current.skip" class="metrics">
          <span>判定 {{ fmt(current.evaluated) }}</span><span>命中 {{ current.evaluated ? fmt(current.hit) : '—' }}</span>
          <span>未命中 {{ current.evaluated ? fmt(current.miss) : '—' }}</span><span>跳过 {{ fmt(current.skip) }}</span>
          <span>未记录 {{ fmt(current.unknown) }}</span><span>命中率 {{ rate(current.hit, current.evaluated) }}</span>
          <span>命中涉及 {{ fmt(current.hitRoots) }} 笔</span>
        </div>
        <p v-if="current.kind === 'unknown'" class="trace-note">来源节点未记录，以下调用不归入已知分支。</p>
        <p v-if="current.calls > current.rootCount && current.rootCount != null" class="trace-note">同一笔订单在该路径有重复调用。</p>

        <div class="trace-heading"><strong>{{ heading }}</strong><small>点击名称查看下一级</small></div>
        <div v-if="score" class="score-summary">
          <div class="metrics">
            <span>计分样本 <b>{{ fmt(current.scoreCount) }}</b></span>
            <span>平均得分<b>{{ fmt(current.avgScore) }}</b></span>
            <span>中位数 <b>{{ fmt(current.scoreMedian) }}</b></span>
            <span>P95 分值 <b>{{ fmt(current.scoreP95) }}</b></span>
          </div>
          <div v-for="bin in current.scoreBins" :key="bin.label" class="bin">
            <span>{{ bin.label }}</span><meter min="0" :max="current.scoreCount || 1" :value="bin.count" /><b>{{ fmt(bin.count) }} 次</b>
          </div>
        </div>
        <div v-if="matrix && grid.rows.length" class="table-scroll">
          <table class="matrix">
            <thead><tr><th>行 / 列</th><th v-for="label in grid.columns" :key="label">{{ label }}</th></tr></thead>
            <tbody>
              <tr v-for="[row, cells] in grid.rows" :key="row">
                <th>{{ row }}</th>
                <td v-for="col in grid.columns" :key="col">
                  <button v-if="cells.has(col)" type="button" @click="choose(cells.get(col))">{{ fmt(cells.get(col).hit ?? cells.get(col).calls) }} 次</button>
                  <template v-else>—</template>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else-if="matrix" class="trace-note">未记录可定位的行列坐标，不按结果值推算落格。</p>
        <div v-if="flow && children.length" class="flow-steps">
          <button v-for="item in children" :key="item.pathId" type="button" @click="choose(item)">
            {{ item.name }}<br /><b>{{ treeCount(item) }}</b>
          </button>
        </div>
        <div v-if="children.length" class="table-scroll">
          <table class="trace-table">
            <thead><tr><th>节点</th><th v-for="col in columns" :key="col.label">{{ col.label }}</th></tr></thead>
            <tbody>
              <tr v-for="item in children" :key="item.pathId">
                <td><button type="button" @click="choose(item)">{{ item.name || typeName(item) }}</button>
                  <small>{{ typeName(item) }}{{ item.revisionId ? ' · 修订 ' + item.revisionId : '' }}</small>
                </td>
                <td v-for="col in columns" :key="col.label" :class="{ failed: col.key === 'failed' && item.failed > 0 }">
                  {{ col.format ? col.format(item) : fmt(item[col.key]) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else class="trace-note">未记录下级节点。</p>
        <p class="trace-note">“—”表示未记录或没有可用分母。各路径的订单可能重叠，涉及笔数不可相加。</p>
      </section>
    </div>
    <p v-else class="trace-note">{{ root.executions === 0 ? '没有执行记录' : '有执行记录，但无可分析追踪。' }}</p>
  </section>
</template>
<script setup>
import { computed, nextTick, ref, watch } from 'vue'

const props = defineProps({ summary: { type: Object, required: true }, logView: Boolean })
const root = computed(() => props.summary.root || {})
const coverage = computed(() => props.summary.coverage || {})
const roots = computed(() => props.summary.rootPaths || [])
const names = {
  FLOW: '决策流', TREE: '决策树', RULE_SET: '规则集', TABLE: '决策表', CROSS: '交叉表', CROSS_ADV: '复杂交叉表',
  SCORE: '评分卡', SCORE_ADV: '复杂评分卡', SCRIPT: 'QL 脚本', EXPERIMENT: '分流实验',
  rule: '规则', result: '汇总判定', module: '模块', gate: '判断', branch: '分支', item: '规则项', condition: '条件',
  conditionGroup: '条件组', action: '动作', line: '表达式', dimension: '维度', group: '维度组', band: '档位',
  cell: '单元格', stage: '阶段', variant: '分流组', unknown: '来源节点未记录',
}
const reports = {
  TREE: '叶子与分支', FLOW: '路径分布', RULE_SET: '规则项统计', TABLE: '决策行统计', CROSS: '落格分布',
  CROSS_ADV: '多级落格分布', SCORE: '评分分布', SCORE_ADV: '评分分布与各档贡献', SCRIPT: '脚本执行分布', EXPERIMENT: '分组分布',
}
const typeName = node => (node.kind === 'rule' && names[node.modelType]) || names[node.kind] || '未记录类型'
const isRouteStage = node => node?.kind === 'stage' && node.site === 'ROUTE'
const isCall = node => ['rule', 'module', 'variant'].includes(node.kind) || isRouteStage(node)
const fmt = value => value == null ? '—' : Number(value).toLocaleString('zh-CN', { maximumFractionDigits: 4 })
const ms = value => value == null ? '—' : fmt(value) + ' ms'
const rate = (value, base) => value == null || !(base > 0) ? '—' : Number((100 * value / base).toFixed(2)) + '%'
const treeCount = node => node.evaluated > 0 && node.hit != null && node.kind !== 'rule' ? '命中 ' + fmt(node.hit) : fmt(node.calls) + ' 次'
const cards = computed(() => {
  const r = root.value, c = coverage.value
  const known = r.success == null || r.failed == null ? null : r.success + r.failed
  return [
    { label: '根执行', value: fmt(r.executions) + ' 笔', note: '子规则调用 ' + fmt(r.childCalls) + ' 次' },
    { label: '执行成功率', value: rate(r.success, known), note: '失败 ' + fmt(r.failed) + ' 笔' },
    { label: '追踪覆盖率', value: rate(c.ready, r.executions), note: '可分析 ' + fmt(c.ready) + ' 笔' },
    { label: '根耗时 P95', value: ms(r.p95Ms), note: '平均 ' + ms(r.avgMs) },
  ]
})

// 路径由服务端按实际调用点与版本拆分，不能再按名称或规则 ID 合并。
const index = computed(() => {
  const map = new Map()
  const pending = roots.value.map(node => ({ node, depth: 0, parent: null })).reverse()
  while (pending.length) {
    const entry = pending.pop()
    const { node, depth } = entry
    if (map.has(node.pathId)) continue
    map.set(node.pathId, entry)
    const list = node.children || []
    for (let i = list.length - 1; i >= 0; i--) pending.push({ node: list[i], depth: depth + 1, parent: entry })
  }
  return map
})
const search = ref(''), selected = ref(null), expanded = ref(new Set())
const pathList = ref(null)
const matches = computed(() => [...index.value.values()].filter(entry => entry.node.focused))
const current = computed(() => index.value.get(selected.value)?.node)
const ancestors = computed(() => {
  const list = []
  for (let entry = index.value.get(selected.value)?.parent; entry; entry = entry.parent) list.unshift(entry.node)
  return list
})
watch(roots, list => {
  search.value = ''
  expanded.value = new Set(list.map(node => node.pathId))
  const first = matches.value[0]?.node || list[0]
  if (first) choose(first)
  else selected.value = null
}, { immediate: true })
function nextMatch() {
  const i = matches.value.findIndex(e => e.node === current.value)
  search.value = ''
  choose(matches.value[(i + 1) % matches.value.length].node)
}
const visible = computed(() => {
  const entries = Array.from(index.value.values())
  const query = search.value.trim().toLowerCase()
  const shown = new Set()
  if (query) {
    for (const entry of entries) {
      if (![entry.node.name, typeName(entry.node), entry.node.site].join(' ').toLowerCase().includes(query)) continue
      for (let item = entry; item; item = item.parent) shown.add(item.node.pathId)
    }
  } else {
    for (const entry of entries) {
      const id = entry.parent?.node.pathId
      if (!entry.parent || (shown.has(id) && expanded.value.has(id))) shown.add(entry.node.pathId)
    }
  }
  return entries.filter(entry => shown.has(entry.node.pathId))
})
function toggle(id) {
  if (expanded.value.has(id)) expanded.value.delete(id)
  else expanded.value.add(id)
}
const allExpanded = computed(() => Array.from(index.value.values()).every(({ node }) => !node.children?.length || expanded.value.has(node.pathId)))
function toggleAll() { expanded.value = allExpanded.value ? new Set() : new Set(index.value.keys()) }
function choose(node) {
  selected.value = node.pathId
  for (const parent of ancestors.value) expanded.value.add(parent.pathId)
  expanded.value.add(node.pathId)
  nextTick(() => {
    const list = pathList.value
    const active = list?.querySelector('[aria-current="true"]')
    if (!active) return
    const box = active.getBoundingClientRect(), bounds = list.getBoundingClientRect()
    if (box.top < bounds.top || box.bottom > bounds.bottom) list.scrollTop += box.top - bounds.top - 32
  })
}
const children = computed(() => current.value?.children || [])
const model = computed(() => current.value?.modelType || [...ancestors.value].reverse().find(node => node.modelType)?.modelType)
const heading = computed(() => current.value?.kind === 'rule' ? reports[model.value] || '下级执行' : ({
  stage: isRouteStage(current.value) ? '分流条件执行' : '分组分布', group: '维度贡献', dimension: '各档命中', item: '条件与动作', gate: '分支去向',
})[current.value?.kind] || '下级执行')
const score = computed(() => ['SCORE', 'SCORE_ADV'].includes(model.value)
  && ['rule', 'group', 'dimension', 'band'].includes(current.value?.kind))
const matrix = computed(() => current.value?.kind === 'rule' && ['CROSS', 'CROSS_ADV'].includes(model.value))
const flow = computed(() => ['rule', 'gate'].includes(current.value?.kind) && ['TREE', 'FLOW'].includes(model.value))
const grid = computed(() => {
  const rows = new Map(), columns = new Set()
  for (const item of children.value) {
    if (item.kind !== 'cell' || item.rowLabel == null || item.columnLabel == null) continue
    if (!rows.has(item.rowLabel)) rows.set(item.rowLabel, new Map())
    rows.get(item.rowLabel).set(item.columnLabel, item)
    columns.add(item.columnLabel)
  }
  return { rows: Array.from(rows.entries()), columns: [...columns] }
})
const columns = computed(() => {
  const script = model.value === 'SCRIPT'
  const groups = current.value?.kind === 'stage' && !isRouteStage(current.value)
  const result = [{ key: 'calls', label: '次数' }, { key: 'rootCount', label: '涉及笔数' }]
  if (groups) result.push({ label: '配置比例', format: row => row.ratio == null ? '—' : fmt(row.ratio) + '%' },
    { label: '实际入组率', format: row => row.site == null ? '—' : rate(row.calls, current.value.calls) })
  if (['RULE_SET', 'TABLE', 'SCRIPT'].includes(model.value) || score.value ||
      children.value.some(item => item.evaluated > 0 || item.skip || item.unknown)) {
    result.push({ key: 'evaluated', label: '判定' }, { label: script ? '真' : '命中', format: row => row.evaluated ? fmt(row.hit) : '—' },
      { label: script ? '假' : '未命中', format: row => row.evaluated ? fmt(row.miss) : '—' }, { key: 'skip', label: '跳过' }, { key: 'unknown', label: '未记录' },
      { label: '命中率', format: row => rate(row.hit, row.evaluated) }, { key: 'hitRoots', label: '命中笔数' })
  }
  if (score.value) result.push({ key: 'scoreCount', label: '计分样本' }, { key: 'scoreSum', label: '累计分' }, { key: 'avgScore', label: '平均贡献' })
  if (children.value.some(isCall)) {
    result.push({ key: 'failed', label: '失败', format: row => isCall(row) ? fmt(row.failed) : '—' },
      { label: '平均耗时', format: row => ms(row.avgMs) }, { label: 'P95', format: row => ms(row.p95Ms) })
  }
  return result
})
</script>
<style scoped>
.batch-trace { font-size: 13px; color: var(--tianshu-text-primary); font-variant-numeric: tabular-nums; }
.trace-overview { display: grid; grid-template-columns: repeat(auto-fit, minmax(136px, 1fr)); gap: 8px; }
.trace-overview > div { background: var(--tianshu-bg-soft); padding: 12px; border-radius: 6px; display: grid; gap: 4px; }
.trace-overview strong { font-size: 20px; }
.trace-note, small { font-size: 12px; color: var(--tianshu-text-secondary); line-height: 1.6; }
.trace-note { margin: 12px 0; }
.trace-note summary { cursor: pointer; }
.trace-focus { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 12px; margin-bottom: 12px; color: var(--tianshu-text-secondary); font-size: 12px; }
.match { margin-left: 6px; color: var(--tianshu-primary-text); }
.breadcrumb { padding: 10px 12px; border-left: 3px solid var(--el-color-primary); border-radius: 0; background: var(--tianshu-bg-soft); }
.trace-split { display: grid; grid-template-columns: minmax(210px, 28%) minmax(0, 1fr); gap: 16px; }
.trace-split aside { min-width: 0; padding-right: 12px; border-right: 1px solid var(--tianshu-border-subtle); }
.trace-heading, .breadcrumb, .metrics, .bin, .flow-steps { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 12px; margin-bottom: 12px; overflow-wrap: anywhere; }
.trace-heading { justify-content: space-between; }
.metrics { color: var(--tianshu-text-secondary); font-size: 12px; }
.metrics b { color: var(--tianshu-text-primary); }
.failed { color: var(--tianshu-danger-text); }
button { font: inherit; border: 0; background: transparent; cursor: pointer; color: var(--tianshu-primary-text); padding: 4px; text-align: left; }
button:hover { text-decoration: underline; }
.path-list { margin-top: 8px; max-height: 420px; overflow: auto; }
.tree-row, .node-select { display: flex; align-items: center; }
.tree-row { min-width: 190px; border-radius: 4px; }
.tree-row.selected, .tree-row:hover { background: var(--tianshu-info-bg); }
.tree-row:not(.selected) button { color: var(--tianshu-text-secondary); }
.indent { width: 16px; }
.node-select { flex: 1; gap: 8px; justify-content: space-between; min-height: 32px; overflow-wrap: anywhere; }
.node-select b { white-space: nowrap; font-size: 12px; }
.flow-steps { border-inline-start: 2px solid var(--tianshu-border-subtle); padding-left: 8px; }
.flow-steps button { border: 1px solid var(--tianshu-border-subtle); padding: 8px; border-radius: 6px; }
.bin meter { flex: 1; }
.table-scroll { overflow: auto; max-height: 340px; margin-bottom: 12px; }
table { min-width: 100%; border-collapse: separate; border-spacing: 0; font-size: 12px; white-space: nowrap; }
td, th { padding: 8px; border-bottom: 1px solid var(--tianshu-border-subtle); text-align: right; background: var(--tianshu-bg-surface); }
th { position: sticky; top: 0; background: var(--tianshu-bg-soft); z-index: 1; }
td:first-child, th:first-child { position: sticky; left: 0; text-align: left; white-space: normal; overflow-wrap: anywhere; min-width: 120px; max-width: 200px; }
th:first-child { z-index: 2; }
td small { display: block; }
@container (max-width: 800px) {
  .trace-split { grid-template-columns: minmax(0, 1fr); }
  .trace-split aside { border: 0; padding-right: 0; }
  .path-list { max-height: 200px; }
}
</style>
