<template>
  <section class="batch-trace" :aria-label="logView ? '日志调用路径汇总' : '本批调用路径汇总'">
    <div class="trace-toolbar">
      <div class="trace-scope"><slot name="scope"><b>批量执行追踪树</b></slot></div>
      <div class="trace-actions">
        <help-popover label="统计口径" :width="380">
          根执行按笔去重，子规则的重复调用逐次计数。不同路径涉及的笔数可能重叠。<br />
          命中率只计算已明确判定的记录，跳过和未记录均不计入分母。横线表示数据缺失或没有可用分母。<br />
          导出包含所有路径，不受树中搜索和折叠影响。
          <template v-if="!gaps && !summary.incomplete"><br />{{ coverageText }}</template>
        </help-popover>
        <button v-if="roots.length" type="button" @click="downloadSummary(index)"><Download />导出统计</button>
      </div>
    </div>
    <div class="trace-overview">
      <div v-for="card in cards" :key="card.label">
        <span><i class="trace-icon" :class="card.tone"><component :is="card.icon" /></i>{{ card.label + ' ' }}</span>
        <strong>{{ card.value }} <small v-if="card.unit">{{ card.unit }}</small></strong>
        <small :class="{ failed: card.alert }">{{ card.note }}</small>
      </div>
    </div>
    <div v-if="gaps || summary.incomplete" class="trace-guidance">
      <span>{{ coverageText }}</span>
      <span v-if="summary.incomplete" class="failed">部分路径未能完整解析，请以已记录的节点为准。</span>
    </div>
    <div v-if="current" class="trace-split">
      <aside class="trace-nav">
        <div class="trace-heading">
          <strong>调用路径</strong>
          <button type="button" :disabled="!!search" @click="toggleAll">{{ allExpanded ? '全部收起' : '全部展开' }}</button>
        </div>
        <el-input v-model="search" :prefix-icon="Search" clearable placeholder="搜索子规则、节点或条件" aria-label="搜索调用路径" />
        <div class="tree-caption"><span>执行节点</span><span>调用 / 命中次数</span></div>
        <nav ref="pathList" class="path-list" aria-label="调用路径">
          <div v-for="{node, depth} in visible" :key="node.pathId" class="tree-row"
            :class="{ selected: node.pathId === current.pathId }" :style="{ '--depth': Math.min(depth, 10) }">
            <button v-if="node.children?.length" type="button" :disabled="!!search" class="twisty"
              :aria-expanded="!!search || expanded.has(node.pathId)" :aria-label="'切换展开 ' + label(node)"
              @click="toggle(node.pathId)"><ArrowRight /></button>
            <span v-else class="indent" />
            <button type="button" class="node-select" :title="description(node)" :data-path="node.pathId"
              :aria-current="node.pathId === current.pathId" @click="choose(node)">
              <i class="trace-icon" :class="tone(node)"><component :is="icons[node.modelType] || icons[node.kind] || CircleCheck" /></i>
              <span class="node-name">{{ label(node) }}</span>
              <small v-if="revision(node)">{{ revision(node).replace('修订 ', 'r') }}</small>
              <small v-if="node.focused" class="match">所选</small>
              <i v-if="node.failed > 0" class="failure-dot" :aria-label="'失败 ' + node.failed + ' 次'" />
              <b :class="{ muted: treeCount(node) === 0 }">{{ fmt(treeCount(node)) }}</b>
            </button>
          </div>
          <p v-if="!visible.length" class="trace-note">没有匹配的调用路径 <button type="button" @click="search = ''">清空搜索</button></p>
        </nav>
        <div class="trace-key">
          <span><i />规则调用</span><span><i />条件命中</span><span><i class="failure-dot" />含失败</span>
        </div>
        <p class="trace-note">同一子规则按调用路径与修订分别统计。</p>
      </aside>
      <section class="trace-detail">
        <div class="trace-heading">
          <nav class="breadcrumb" aria-label="当前调用层级">
            <template v-for="entry in ancestors" :key="entry.pathId">
              <button type="button" @click="choose(entry)">{{ label(entry) }}</button><ArrowRight />
            </template>
            <span>{{ label(current) }}</span>
          </nav>
          <button v-if="logView && matches.length" class="match" type="button" @click="nextMatch">
            {{ matches.length > 1 ? '下一处匹配（共 ' + matches.length + ' 处）' : '定位所选规则' }}<ArrowRight />
          </button>
          <small v-else-if="logView">原始追踪缺少对应节点</small>
        </div>
        <div class="node-title">
          <strong>{{ label(current) }}</strong><span class="node-kind">{{ typeName(current) }}</span>
          <span v-if="revision(owner)">{{ revision(owner) }}</span>
          <span v-if="owner.site && owner.site !== 'root'">位置 {{ owner.site }}</span>
          <span v-if="current.kind === 'branch' && current.targetName">去向 {{ current.targetName }}</span>
          <details v-if="owner.ruleId || owner.artifactDigest || owner.modelDigest" class="identity">
            <summary>版本信息</summary>
            <span v-if="owner.ruleId">{{ owner.modelType === 'EXPERIMENT' ? '实验' : '规则' }} #{{ owner.ruleId }} </span>
            <span v-if="owner.artifactDigest">制品 {{ owner.artifactDigest }}</span>
            <span v-else-if="owner.modelDigest">模型摘要 {{ owner.modelDigest }}</span>
          </details>
        </div>
        <div class="node-metrics">
          <span>调用 <b>{{ fmt(current.calls) }}</b> 次</span><span>涉及 <b>{{ fmt(current.rootCount) }}</b> 笔根执行</span>
          <template v-if="isCall(current)">
            <span>成功 <b>{{ fmt(current.success) }}</b></span><span :class="{ failed: current.failed > 0 }">失败 <b>{{ fmt(current.failed) }}</b></span>
          </template>
          <template v-if="current.durationSamples">
            <span>平均耗时 <b>{{ ms(current.avgMs) }}</b></span><span>P95 <b>{{ ms(current.p95Ms) }}</b></span>
            <span>P99 <b>{{ ms(current.p99Ms) }}</b></span><span>耗时样本 {{ fmt(current.durationSamples) }}</span>
          </template>
        </div>
        <div v-if="current.calls > current.rootCount && current.rootCount != null" class="trace-note">同一笔根执行在此路径可多次调用，已按笔去重。</div>
        <template v-if="logView && activity">
          <div class="trace-tabs" role="group" aria-label="节点分析">
            <button v-for="tab in ['节点汇总','时段趋势','执行明细']" :key="tab" type="button" :aria-pressed="section === tab" @click="section = tab">{{ tab }}</button>
          </div>
          <trace-activity v-if="section !== '节点汇总'" :activity="activity" :node="current" :section="section" @detail="emit('detail', $event)" />
        </template>
        <trace-report v-if="!activity || section === '节点汇总'" :key="current.pathId" :node="current" :model="owner.modelType" :mode="mode" @choose="choose" />
      </section>
    </div>
    <p v-else class="trace-note">{{ root.executions === 0 ? '没有执行记录' : '有执行记录，但无可分析追踪。' }}</p>
  </section>
</template>
<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { Aim, ArrowRight, CircleCheck, Cpu, DataAnalysis, Document, Download, FolderOpened, Grid, Guide, Histogram,
  Operation, Search, SetUp, Share, Tickets, Timer, View, Warning } from '@element-plus/icons-vue'
import HelpPopover from '@/components/common/HelpPopover.vue'
import { description, downloadSummary, fmt, isCall, label, ms, rate, revision, treeCount, typeName } from './trace/format'
import TraceReport from './trace/TraceReport.vue'
import TraceActivity from './trace/TraceActivity.vue'
import { cellContext } from './trace/matrix'

const props = defineProps({ summary: { type: Object, required: true }, logView: Boolean, mode: String })
const emit = defineEmits(['detail'])
const root = computed(() => props.summary.root || {})
const coverage = computed(() => props.summary.coverage || {})
const coverageText = computed(() => {
  const c = coverage.value
  return `无追踪 ${fmt(c.noTrace)} · 截断 ${fmt(c.truncated)} · 解析失败 ${fmt(c.invalid)} · 待提取 ${fmt(c.pending)}`
})
const gaps = computed(() => ['noTrace','truncated','invalid','pending'].some(key => coverage.value[key] > 0))
const roots = computed(() => props.summary.rootPaths || [])
const icons = { FLOW: Share, TREE: Share, RULE_SET: Tickets, TABLE: Grid, CROSS: Grid, CROSS_ADV: Grid,
  SCORE: Histogram, SCORE_ADV: DataAnalysis, SCRIPT: Document, EXPERIMENT: Guide, gate: Operation, module: Cpu,
  group: FolderOpened, conditionGroup: FolderOpened, unknown: Warning, action: SetUp, branch: Guide,
  dimension: Aim, stage: FolderOpened, variant: Share }
const tone = n => n.kind === 'rule' || n.kind === 'module' ? 'purple'
  : ['gate', 'unknown'].includes(n.kind) ? 'orange' : n.evaluated != null || n.kind === 'group' ? 'green' : 'blue'
const section = ref('节点汇总')
const cards = computed(() => {
  const r = root.value, c = coverage.value
  const known = r.success == null || r.failed == null ? null : r.success + r.failed
  return [
    { label: '根执行', icon: Histogram, value: fmt(r.executions), unit: '笔', note: props.logView ? '所选范围内去重' : '本批已完成' },
    { label: '执行成功率', icon: CircleCheck, tone: 'green', value: rate(r.success, known), note: '失败 ' + fmt(r.failed) + ' 笔', alert: r.failed > 0 },
    { label: '追踪覆盖率', icon: View, value: rate(c.ready, r.executions), note: '可分析 ' + fmt(c.ready) + ' 笔' },
    { label: '子规则调用', icon: FolderOpened, value: fmt(r.childCalls), unit: '次', note: '含各层重复调用' },
    { label: 'P95 耗时', icon: Timer, tone: 'orange', value: fmt(r.p95Ms), unit: 'ms', note: '平均 ' + ms(r.avgMs) },
  ]
})

// 路径由服务端按实际调用点与版本拆分，不能再按名称或规则 ID 合并。
const index = computed(() => {
  const map = new Map()
  const pending = roots.value.map(node => ({ node, depth: 0, parent: null })).reverse()
  while (pending.length) {
    const entry = pending.pop()
    if (entry.node.kind === 'cell' && entry.parent) entry.node = cellContext(entry.node, entry.parent.node)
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
  for (const { node, depth } of index.value.values()) {
    if (depth <= 2 && ['gate','branch','stage','variant'].includes(node.kind)) expanded.value.add(node.pathId)
  }
  const first = matches.value[0]?.node || list[0]
  if (first) choose(first)
  else selected.value = null
}, { immediate: true })
function nextMatch() {
  const i = matches.value.findIndex(e => e.node === current.value)
  search.value = ''
  choose(matches.value[(i + 1) % matches.value.length].node)
}
function predicateWords(clause) {
  if (!clause) return []
  if (clause.children) return clause.children.flatMap(predicateWords)
  const fields = [clause.field,clause.rightField].filter(Boolean)
  return [clause.threshold, ...fields.flatMap(field => [field.label,field.code,field.varLabel,field.varCode])]
}
const visible = computed(() => {
  const entries = Array.from(index.value.values())
  const query = search.value.trim().toLowerCase()
  const shown = new Set()
  if (query) {
    for (const entry of entries) {
      const n = entry.node
      const words = [n.name, typeName(n), n.site, revision(n), n.coordinate, n.identifier, ...(n.axes || []),
        ...predicateWords(n.predicate), ...(n.conditions || []).flatMap(predicateWords)]
      if (!words.join(' ').toLowerCase().includes(query)) continue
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
  search.value = ''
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

const owner = computed(() => [current.value, ...ancestors.value.slice().reverse()].find(n => n?.kind === 'rule') || current.value)
const activity = computed(() => props.logView && props.summary.activity?.[current.value?.pathId])
watch(current, () => { section.value = '节点汇总' })
</script>
<style lang="scss" src="./trace/summary.scss"></style>
