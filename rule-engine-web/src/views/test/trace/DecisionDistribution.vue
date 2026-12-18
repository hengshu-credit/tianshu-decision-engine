<template>
  <div v-if="outcomes" class="decision-summary">
    <div class="outcomes">
      <span>至少命中一项 <b>{{ fmt(outcomes.any) }}</b></span>
      <span>无命中 <b>{{ fmt(outcomes.none) }}</b></span>
      <span>命中多项 <b>{{ fmt(outcomes.multiple) }}</b></span>
      <span>未完成判定 <b>{{ fmt(outcomes.unresolved) }}</b></span>
      <span v-if="node.uniqueConflicts" class="failed">唯一命中冲突 {{ fmt(node.uniqueConflicts) }}</span>
    </div>
    <div v-if="node.calls" class="segments" aria-label="命中、无命中和未完成判定的次数分布">
      <i v-for="(n,i) in [outcomes.any, outcomes.none, outcomes.unresolved]" :key="i" :style="{flex: n}" />
    </div>
  </div>
  <div class="table-scroll">
    <table class="trace-table rule-hits">
      <thead>
        <tr>
          <th rowspan="2">{{ node.modelType === 'RULE_SET' ? '规则项' : '决策行' }}</th>
          <th v-if="hasPredicate" rowspan="2" class="left">评估条件</th>
          <th colspan="5" scope="colgroup">条件判定</th>
          <th colspan="2" scope="colgroup">根执行</th>
        </tr>
        <tr><th>判定</th><th>命中</th><th>未命中</th><th>跳过</th><th>命中率</th><th>涉及笔数</th><th>命中笔数</th></tr>
      </thead>
      <tbody><tr v-for="row in items" :key="row.pathId">
        <td>
          <button type="button" @click="emit('choose',row)">{{ label(row) }}</button>
          <small v-if="row.priority != null">优先级 {{ row.priority }}</small>
          <small v-else-if="row.order">第 {{ row.order }} 行</small>
          <small v-if="row.unknown">未记录 {{ fmt(row.unknown) }}</small>
        </td>
        <td v-if="hasPredicate" class="left predicate-cell">
          <trace-predicate v-if="row.predicate" :value="row.predicate" />
          <span v-else>—</span>
        </td>
        <td>{{ fmt(row.evaluated) }}</td><td>{{ row.evaluated ? fmt(row.hit) : '—' }}</td>
        <td>{{ row.evaluated ? fmt(row.miss) : '—' }}</td><td>{{ fmt(row.skip) }}</td>
        <td><trace-rate :value="row.hit" :total="row.evaluated" /></td>
        <td>{{ fmt(row.rootCount) }}</td><td>{{ row.evaluated ? fmt(row.hitRoots) : '—' }}</td>
      </tr></tbody>
    </table>
  </div>
  <p class="trace-note">命中率按每项实际判定次数计算，跳过与未记录不计入分母。{{ multipleNote }}</p>
</template>
<script setup>
import { computed } from 'vue'
import { fmt, label } from './format'
import TracePredicate from './TracePredicate.vue'
import TraceRate from './TraceRate.vue'
const props = defineProps({ node: { type: Object, required: true }, items: { type: Array, required: true } })
const emit = defineEmits(['choose'])
const hasPredicate = computed(() => props.items.some(item => item.predicate))
const multipleNote = computed(() => ['FIRST','SERIAL'].includes(props.node.hitPolicy)
  ? '首项命中后停止，后续项可能被跳过。' : '同一笔可命中多项，命中笔数不可相加。')
const outcomes = computed(() => {
  const n = props.node
  const result = n.children.find(c => c.kind === 'result')
  const any = n.matchedCalls ?? result?.hit
  const none = n.noHitCalls ?? result?.miss
  if (any == null && none == null) return null
  return { any: any ?? 0, none: none ?? 0, multiple: n.multipleHitCalls ?? 0,
    unresolved: Math.max(0, n.calls - (any ?? 0) - (none ?? 0)) }
})
</script>
