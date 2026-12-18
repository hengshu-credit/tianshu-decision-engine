<template>
  <div class="table-scroll">
    <table class="trace-table script-trace">
      <thead><tr><th>脚本位置</th><th class="left">语句 / 分支</th><th>执行</th><th>涉及笔数</th><th>为真</th><th>为假</th><th>跳过</th><th>成立率</th></tr></thead>
      <tbody>
        <tr v-for="{ row, depth } in lines" :key="row.pathId" :class="{ 'script-branch': row.kind === 'branch' }">
          <td><code v-if="row.line">第 {{ row.line }} 行<template v-if="row.column"> · {{ row.column }} 列</template></code><span v-else>—</span></td>
          <td class="left">
            <button type="button" :style="{ paddingLeft: Math.min(10, depth) * 18 + 'px' }" @click="emit('choose',row)">
              <span v-if="depth" class="muted">└</span>
              <b>{{ row.operation || label(row) }}</b>
              <code v-if="row.operator">{{ row.identifier || '…' }} {{ row.operator }} …</code>
            </button>
            <small v-if="row.unknown">未记录 {{ fmt(row.unknown) }}</small>
          </td>
          <td>{{ fmt(row.calls) }}</td><td>{{ fmt(row.rootCount) }}</td>
          <td>{{ row.evaluated ? fmt(row.hit) : '—' }}</td><td>{{ row.evaluated ? fmt(row.miss) : '—' }}</td>
          <td>{{ fmt(row.skip) }}</td><td><trace-rate :value="row.hit" :total="row.evaluated" /></td>
        </tr>
      </tbody>
    </table>
  </div>
  <p class="trace-note">位置来自执行时的表达式追踪。赋值、函数和返回语句只统计执行与跳过，未记录的位置显示横线。</p>
</template>
<script setup>
import { computed } from 'vue'
import { fmt, label } from './format'
import TraceRate from './TraceRate.vue'
const props = defineProps({ items: { type: Array, required: true } })
const emit = defineEmits(['choose'])
const lines = computed(() => {
  const out = []
  function visit(list, depth) {
    for (const row of list) {
      if (!['gate','line','branch','action'].includes(row.kind)) continue
      out.push({ row, depth })
      visit(row.children || [], depth + 1)
    }
  }
  visit(props.items, 0)
  return out
})
</script>
