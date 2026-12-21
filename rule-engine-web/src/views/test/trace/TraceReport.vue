<template>
  <p v-if="node.kind === 'unknown' || node.evidence" class="trace-note">{{ node.evidence || '来源节点未记录，以下调用不归入已知分支。' }}</p>
  <div v-if="node.evaluated || node.unknown || node.skip" class="trace-states">
    <span>判定 <b>{{ fmt(node.evaluated) }}</b></span>
    <span class="success">命中 <b>{{ node.evaluated ? fmt(node.hit) : '—' }}</b></span>
    <span>未命中 <b>{{ node.evaluated ? fmt(node.miss) : '—' }}</b></span>
    <span>跳过 <b>{{ fmt(node.skip) }}</b></span><span>未记录 <b>{{ fmt(node.unknown) }}</b></span>
    <span>命中率 <b>{{ rate(node.hit, node.evaluated) }}</b></span><span>命中涉及 {{ fmt(node.hitRoots) }} 笔</span>
  </div>

  <p v-if="grade && node.site === 'levels'" class="trace-note">未命中任何等级 {{ fmt(node.noHitCalls ?? 0) }} 次</p>
  <div v-if="node.predicate" class="selected-predicate"><trace-predicate :value="node.predicate" /></div>
  <div v-if="node.kind === 'cell'" class="trace-states">
    <span v-for="(part,i) in node.axes" :key="i">{{ part }}</span>
    <span v-if="node.configured != null">配置结果 <b>{{ node.configured }}</b></span>
    <span v-if="node.landed != null">成功落格 <b>{{ fmt(node.landed) }} 次</b></span>
  </div>
  <score-distribution v-if="score" :title="heading" :node="node" @choose="choose" />
  <matrix-distribution v-else-if="matrix" :node="node" :title="heading" :grid="grid" @choose="choose" />
  <template v-else>
    <div class="report-title">
      <strong>{{ heading }}</strong>
      <small v-if="node.hitPolicy">{{ policies[node.hitPolicy] || node.hitPolicy }}</small>
      <small v-else-if="children.length">点击名称查看下一级</small>
    </div>
    <decision-distribution v-if="items.length" :items="items" :node="node" @choose="choose" />
    <path-distribution v-if="graph" :node="node" @choose="choose" />
    <script-distribution v-if="statements.length" :items="statements" @choose="choose" />
    <experiment-distribution v-if="stages.length" :stages="stages" :node="node" :offline="mode === 'OFFLINE'" @choose="choose" />
  </template>

  <template v-if="decisions.length">
    <div v-if="score || matrix || graph" class="report-title"><strong>{{ score ? '其他评分节点' : '节点判定' }}</strong></div>
    <div class="table-scroll">
      <table class="trace-table">
        <thead><tr>
          <th>{{ firstColumn }}</th><th>调用</th><th>涉及笔数</th>
          <template v-if="hasTests"><th>判定</th><th>{{ script ? '为真' : '命中' }}</th><th>{{ script ? '为假' : '未命中' }}</th></template>
          <th>跳过</th><th>未记录</th>
          <template v-if="hasTests"><th>{{ script ? '条件成立率' : '命中率' }}</th><th>命中笔数</th></template>
          <template v-if="score"><th>计分样本</th><th>累计分</th><th>平均贡献</th></template>
        </tr></thead>
        <tbody><tr v-for="row in decisions" :key="row.pathId">
          <td><button type="button" @click="choose(row)">{{ label(row) }}</button><small v-if="row.kind !== 'item' && row.kind !== 'line'">{{ typeName(row) }}</small></td>
          <td>{{ fmt(row.calls) }}</td><td>{{ fmt(row.rootCount) }}</td>
          <template v-if="hasTests">
            <td>{{ fmt(row.evaluated) }}</td><td>{{ row.evaluated ? fmt(row.hit) : '—' }}</td><td>{{ row.evaluated ? fmt(row.miss) : '—' }}</td>
          </template>
          <td>{{ fmt(row.skip) }}</td><td>{{ fmt(row.unknown) }}</td>
          <template v-if="hasTests">
            <td><trace-rate :value="row.hit" :total="row.evaluated" /></td><td>{{ row.evaluated ? fmt(row.hitRoots) : '—' }}</td>
          </template>
          <template v-if="score"><td>{{ fmt(row.scoreCount) }}</td><td>{{ fmt(row.scoreSum) }}</td><td>{{ fmt(row.avgScore) }}</td></template>
        </tr></tbody>
      </table>
    </div>
    <p v-if="hasTests" class="trace-note">{{ script ? '赋值与返回语句只统计执行和跳过。' : '命中率按实际判定次数计算，跳过和未记录不计入分母。' }}各项涉及笔数可能重叠。</p>
  </template>
  <template v-if="calls.length">
    <div class="report-title"><strong>下级调用</strong><small>按调用位置与版本分别统计</small></div>
    <div class="table-scroll">
      <table class="trace-table">
        <thead><tr><th>规则 / 模块</th><th>调用位置</th><th>次数</th><th>涉及笔数</th><th>成功</th><th>失败</th><th>平均耗时</th><th>P95</th></tr></thead>
        <tbody><tr v-for="row in calls" :key="row.pathId">
          <td><button type="button" @click="choose(row)">{{ label(row) }}</button><small>{{ typeName(row) }} {{ revision(row) }}</small></td>
          <td>{{ row.site || '—' }}</td><td>{{ fmt(row.calls) }}</td><td>{{ fmt(row.rootCount) }}</td>
          <td>{{ fmt(row.success) }}</td><td :class="{failed: row.failed}">{{ fmt(row.failed) }}</td><td>{{ ms(row.avgMs) }}</td><td>{{ ms(row.p95Ms) }}</td>
        </tr></tbody>
      </table>
    </div>
  </template>
  <p v-if="!children.length && !score && !matrix" class="trace-note">未记录下级节点。</p>
</template>
<script setup>
import { computed } from 'vue'
import TraceRate from './TraceRate.vue'
import ScoreDistribution from './ScoreDistribution.vue'
import DecisionDistribution from './DecisionDistribution.vue'
import ScriptDistribution from './ScriptDistribution.vue'
import MatrixDistribution from './MatrixDistribution.vue'
import ExperimentDistribution from './ExperimentDistribution.vue'
import PathDistribution from './PathDistribution.vue'
import TracePredicate from './TracePredicate.vue'
import { matrixGrid } from './matrix'
import { fmt, isCall, isRouteStage, label, ms, rate, reports, revision, typeName } from './format'

const props = defineProps({ node: { type: Object, required: true }, model: String, mode: String })
const emit = defineEmits(['choose'])
const choose = row => emit('choose', row)
const children = computed(() => props.node.children || [])
const rule = computed(() => props.node.kind === 'rule')
const grade = computed(() => ['SCORE', 'SCORE_ADV'].includes(props.model) &&
  (props.node.site === 'levels' || /^level-\d+$/.test(props.node.site || '')))
const score = computed(() => !grade.value && ['SCORE', 'SCORE_ADV'].includes(props.model) && ['rule','group','dimension','band'].includes(props.node.kind))
const matrix = computed(() => rule.value && ['CROSS', 'CROSS_ADV'].includes(props.model))
const graph = computed(() => ['rule', 'gate'].includes(props.node.kind) && ['TREE','FLOW'].includes(props.model))
const script = computed(() => props.model === 'SCRIPT')
const policies = { UNIQUE: '唯一命中', FIRST: '首条命中', ALL: '全部命中', COLLECT: '收集全部', SERIAL: '串行 · 首条命中后停止', PARALLEL: '并行 · 统计所有命中项' }
const heading = computed(() => grade.value ? '等级判定' : rule.value ? reports[props.model] || '下级执行' : ({
  stage: isRouteStage(props.node) ? '分流条件执行' : '分组分布', group: '维度贡献', dimension: '各档命中',
  band: '档位贡献', item: '条件与动作', gate: '分支去向',
})[props.node.kind] || '下级执行')
const items = computed(() => rule.value && ['RULE_SET','TABLE'].includes(props.model) ? children.value.filter(n => n.kind === 'item') : [])
const grid = computed(() => matrixGrid(props.node))
const statements = computed(() => script.value && (rule.value || props.node.kind === 'branch')
  ? children.value.filter(n => ['line','gate','action'].includes(n.kind)) : [])
const stages = computed(() => {
  if (props.model !== 'EXPERIMENT') return []
  if (!rule.value) return props.node.kind === 'stage' && !isRouteStage(props.node) ? [props.node] : []
  const order = { ROUTE: 1, PRODUCTION: 2, TEST: 3 }
  return children.value.filter(n => n.kind === 'stage').sort((a,b) => (order[a.site] || 4) - (order[b.site] || 4))
})
const calls = computed(() => children.value.filter(c => isCall(c) && !(stages.value.length && ['variant','stage'].includes(c.kind))))
const decisions = computed(() => children.value.filter(c => {
  if (isCall(c) || c.kind === 'stage' && stages.value.length) return false
  if (items.value.length && ['item','result'].includes(c.kind)) return false
  if (statements.value.length && ['gate','action','line'].includes(c.kind)) return false
  if (matrix.value && grid.value.compact && grid.value.included.has(c.pathId)) return false
  if (graph.value && ['gate','action','branch'].includes(c.kind)) return false
  if (score.value && (c.kind === 'dimension' || c.kind === 'group' && c.children?.some(d => d.kind === 'dimension'))) return false
  return true
}))
const hasTests = computed(() => decisions.value.some(c => c.evaluated != null || c.unknown || c.skip))
const firstColumn = computed(() => !rule.value ? '条件 / 节点' : ({ RULE_SET: '规则项', TABLE: '决策行', SCRIPT: '语句位置' })[props.model] || '节点')
</script>
