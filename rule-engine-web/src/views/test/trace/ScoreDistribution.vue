<template>
  <div class="score-summary">
    <div class="report-title">
      <strong>{{ title }}</strong>
      <small>完整计分 {{ fmt(node.scoreCount) }} 次<template v-if="node.kind === 'rule' && node.scoreCount != null"> · 排除 {{ fmt(node.calls - node.scoreCount) }} 次</template></small>
    </div>
    <div v-if="node.conditions || node.predicate" class="score-predicate">
      <score-condition v-if="node.conditions" :conditions="node.conditions" />
      <span v-if="node.points != null">原始分 {{ fmt(node.points) }}</span>
      <span v-if="node.weight != null">权重 {{ fmt(node.weight) }}</span>
    </div>
    <div v-if="node.scoreCount" class="score-board">
      <div class="score-values">
        <span>{{ node.kind === 'rule' ? '平均得分' : '平均贡献' }}<strong>{{ fmt(node.avgScore) }}</strong></span>
        <span>中位数<b>{{ fmt(node.scoreMedian) }}</b></span>
        <span>P95 分值<b>{{ fmt(node.scoreP95) }}</b></span>
      </div>
      <div v-if="bins.length" class="score-bins" role="img" aria-label="计分区间分布">
        <div v-for="bin in bins" :key="bin.label" :title="bin.label + ' 分 · ' + fmt(bin.count) + ' 次'">
          <b>{{ fmt(bin.count) }}</b><i :style="{ '--share': bin.count / peak }" /><span>{{ bin.label.replaceAll('.0,', ',').replace('.0)', ')') }}</span>
        </div>
      </div>
    </div>
    <p v-else class="trace-note">没有完整计分样本，保留已记录的判定。</p>
    <template v-if="rows.length">
      <div class="report-title"><strong>维度与命中档位</strong><small>平均贡献已计入权重和未命中的零分</small></div>
      <div class="table-scroll">
        <table class="trace-table score-table">
          <thead>
            <tr>
              <th v-if="advanced" rowspan="2">维度组</th><th rowspan="2">评估条件</th>
              <th colspan="4" scope="colgroup">条件判定</th><th colspan="3" scope="colgroup">分值计算</th>
            </tr>
            <tr><th>判定</th><th>命中</th><th>跳过</th><th>命中率</th><th>原始分</th><th>维度权重</th><th>平均贡献</th></tr>
          </thead>
          <tbody>
            <tr v-for="{group, dim, band, span, dimSpan} in rows" :key="band.pathId">
              <td v-if="span" :rowspan="span" class="soft">
                <button type="button" @click="emit('choose', group)">{{ label(group) }}</button>
                <small>组权重 {{ fmt(group.weight) }}</small>
              </td>
              <td class="score-condition">
                <button type="button" :title="label(dim) + ' · ' + label(band)" @click="emit('choose', band)">
                  <trace-predicate v-if="band.predicate" :value="band.predicate" />
                  <score-condition v-else-if="band.conditions?.length" :conditions="band.conditions" />
                  <template v-else>{{ label(dim) }}{{ band.conditions ? ' · 无条件' : dim !== band ? ' · ' + label(band) : '' }}</template>
                </button>
                <small v-if="band.unknown">未记录 {{ fmt(band.unknown) }}</small>
              </td>
              <td>{{ fmt(band.evaluated) }}</td><td>{{ band.evaluated ? fmt(band.hit) : '—' }}</td><td>{{ fmt(band.skip) }}</td>
              <td><trace-rate :value="band.hit" :total="band.evaluated" /></td>
              <td>{{ band.points > 0 ? '+' : '' }}{{ fmt(band.points) }}</td>
              <td v-if="dimSpan" :rowspan="dimSpan" class="soft">{{ fmt(dim.weight) }}</td>
              <td v-if="dimSpan" :rowspan="dimSpan" class="soft">
                <button type="button" :title="label(dim) + ' · 计分样本 ' + fmt(dim.scoreCount) + ' · 累计分 ' + fmt(dim.scoreSum)"
                  @click="emit('choose', dim)">{{ fmt(dim.avgScore) }}</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="balanced" class="score-formula">
        <b>平均得分</b> = {{ fmt(node.initialScore) }}
        <template v-for="dim in dimensions" :key="dim.pathId">
          <span>{{ dim.avgScore < 0 ? '−' : '+' }}</span>
          <button type="button" @click="emit('choose', dim)">{{ label(dim) }} {{ fmt(Math.abs(dim.avgScore)) }}</button>
        </template>
        <b>≈ {{ fmt(node.avgScore) }}</b>
      </div>
      <p v-if="missing" class="trace-note">部分执行快照缺少评分配置，相关字段、分值或权重以横线或档位名称显示。</p>
    </template>
  </div>
</template>
<script setup>
import { computed } from 'vue'
import TracePredicate from './TracePredicate.vue'
import ScoreCondition from './ScoreCondition.vue'
import { fmt, label } from './format'
import TraceRate from './TraceRate.vue'

const props = defineProps({ node: { type: Object, required: true }, title: String })
const emit = defineEmits(['choose'])
const bins = computed(() => props.node.scoreBins || [])
const peak = computed(() => Math.max(1, ...bins.value.map(bin => bin.count)))
const advanced = computed(() => props.node.kind === 'group' || (props.node.children || []).some(n => n.kind === 'group'))
const rows = computed(() => {
  const out = []
  const groups = props.node.kind === 'group' || !advanced.value ? [props.node] : props.node.children.filter(n => n.kind === 'group')
  for (const group of groups) {
    const start = out.length
    for (const dim of (group.children || []).filter(n => n.kind === 'dimension')) {
      const bands = (dim.children || []).filter(n => n.kind === 'band')
      if (!bands.length) bands.push(dim)
      bands.forEach((band, i) => out.push({ group, dim, band, span: 0, dimSpan: i === 0 ? bands.length : 0 }))
    }
    if (advanced.value && start < out.length) out[start].span = out.length - start
  }
  return out
})
const dimensions = computed(() => rows.value.filter(r => r.dimSpan).map(r => r.dim))
const missing = computed(() => rows.value.some(r => r.band.points == null || (!r.band.conditions && !r.band.predicate) || r.dim.weight == null || advanced.value && r.group.weight == null))
const balanced = computed(() => {
  const root = props.node
  if (!root.scoreCount || root.initialScore == null || root.avgScore == null || dimensions.value.some(d => d.scoreCount !== root.scoreCount || d.avgScore == null)) return false
  const total = dimensions.value.reduce((sum, d) => sum + d.avgScore, root.initialScore)
  return Math.abs(root.avgScore - total) < 1e-7
})
</script>
