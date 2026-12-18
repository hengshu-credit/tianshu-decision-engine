<template>
  <div v-if="graph && !graph.large" class="trace-map">
    <svg :viewBox="graph.viewBox" :aria-label="node.modelType === 'TREE' ? '决策树路径分布' : '决策路径分布'"
      :style="{ minWidth: graph.width * 0.83 + 'px', maxWidth: graph.width * 1.12 + 'px' }">
      <defs><marker :id="arrow" viewBox="0 0 10 10" markerWidth="6" markerHeight="6" refX="9" refY="5" orient="auto">
        <path d="M0 0 L10 5 L0 10 Z" fill="var(--trace-brand)" />
      </marker></defs>
      <g v-for="link in graph.routes" :key="link.id" :class="{ quiet: link.via?.calls === 0 }">
        <polyline :points="link.points" :marker-end="'url(#' + arrow + ')'" />
        <g v-if="link.via" role="button" tabindex="0" class="map-choice" :aria-label="description(link.via)"
          @click="choose(link.via)" @keydown.enter.prevent="choose(link.via)" @keydown.space.prevent="choose(link.via)">
          <title>{{ label(link.via) }}</title>
          <polyline class="hit-area" :points="link.points" />
          <text :x="link.text.x" :y="link.text.y - 9">{{ link.text.value }}</text>
        </g>
      </g>
      <g v-for="box in graph.boxes" :key="box.id" class="map-choice" :class="[box.type,{ quiet: !box.row.calls }]"
        :transform="'translate(' + box.x + ',' + box.y + ')'" :aria-label="description(box.row)" role="button" tabindex="0"
        @click="choose(box.row)" @keydown.enter.prevent="choose(box.row)" @keydown.space.prevent="choose(box.row)">
        <title>{{ description(box.row) }}</title>
        <template v-if="box.type === 'exclusive-gateway'">
          <path d="M0 -28 L28 0 L0 28 L-28 0 Z" />
          <text y="-36">{{ box.short }}</text><text y="4">{{ fmt(box.row.calls) }}</text>
        </template>
        <template v-else-if="box.type === 'script-task'">
          <rect x="-80" y="-21" width="160" height="42" rx="5" />
          <text y="-3">{{ box.short }}</text><text class="count" y="13">{{ fmt(box.row.calls) }} 次</text>
        </template>
        <template v-else><circle r="25" /><text y="4">{{ box.short }}</text></template>
      </g>
    </svg>
  </div>
  <p v-else-if="graph?.large" class="trace-note">节点较多，请选择左侧判断节点查看局部路径。</p>
  <section v-for="{gate, branches, total} in groups" :key="gate.pathId">
    <div class="report-title">
      <button type="button" @click="choose(gate)"><strong>{{ label(gate) }}</strong></button>
      <small>已确认去向 {{ fmt(total) }} 次 · 去向不明 {{ fmt(gate.unresolvedCalls ?? Math.max(0, gate.calls - total)) }} 次</small>
    </div>
    <div class="table-scroll">
      <table class="trace-table">
        <thead><tr><th>分支去向</th><th v-if="branches.some(b=>b.predicate)" class="left">判断条件</th>
          <th>到达次数</th><th>涉及笔数</th><th>去向占比</th><th>跳过</th></tr></thead>
        <tbody><tr v-for="row in branches" :key="row.pathId">
          <td><button type="button" @click="choose(row)">{{ label(row) }}</button><small v-if="row.fallback">默认分支</small></td>
          <td v-if="branches.some(b=>b.predicate)" class="left predicate-cell">
            <trace-predicate v-if="row.predicate" :value="row.predicate" /><span v-else>{{ row.fallback ? '其他情况' : '—' }}</span>
          </td>
          <td>{{ fmt(row.calls) }}</td><td>{{ fmt(row.rootCount) }}</td><td><trace-rate :value="row.calls" :total="total" /></td><td>{{ fmt(row.skip) }}</td>
        </tr></tbody>
      </table>
    </div>
  </section>
  <p v-if="groups.length" class="trace-note">每个判断单独计算去向占比，分母为该判断有明确去向的次数。</p>
</template>
<script setup>
import { computed, useId } from 'vue'
import { fmt, label, description } from './format'
import TracePredicate from './TracePredicate.vue'
import TraceRate from './TraceRate.vue'
import { branchGroups, pathLayout } from './pathLayout'
const props = defineProps({ node: { type: Object, required: true } })
const emit = defineEmits(['choose'])
const choose = row => emit('choose',row)
const arrow = 'path-arrow-' + useId()
const graph = computed(() => pathLayout(props.node))
const groups = computed(() => branchGroups(props.node))
</script>
