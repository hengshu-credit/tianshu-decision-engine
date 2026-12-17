<template>
  <div class="config-changes">
    <div class="line between diff-summary" v-if="before">
      <b>共 {{ count }} 项变更</b>
      <el-checkbox v-model="changedOnly">仅看变更</el-checkbox>
    </div>
    <div class="diff-table">
      <table>
        <thead>
          <tr>
            <th>配置项</th>
            <th v-if="before">{{ left }}</th>
            <th>{{ right }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="f in visible" :key="f.key" :class="{ modified: before && f.changed }">
            <th scope="row">{{ f.key }}</th>
            <td v-if="before">{{ f.before }}</td>
            <td>{{ f.after }}</td>
          </tr>
        </tbody>
      </table>
      <el-empty v-if="!visible.length" description="配置内容相同" :image-size="48" />
    </div>
  </div>
</template>
<script setup>
import { computed, ref } from 'vue'
import { differences } from './model.mjs'
const props = defineProps({
  before: Object,
  after: Object,
  left: { type: String, default: '变更前' },
  right: { type: String, default: '变更后' },
})
const changedOnly = ref(false)
const all = computed(() => differences(props.before, props.after))
const count = computed(() => all.value.filter((f) => f.changed).length)
const visible = computed(() => all.value.filter((f) => !props.before || !changedOnly.value || f.changed))
</script>
<style scoped>
.diff-summary {
  margin-bottom: 8px;
}
.diff-table {
  overflow: auto;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
}
table {
  min-width: 100%;
  border-collapse: collapse;
  white-space: nowrap;
  text-align: left;
  font-size: 13px;
}
td,
th {
  padding: 9px 14px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
tbody tr:last-child > * {
  border-bottom: none;
}
thead {
  background: var(--tianshu-table-header-bg);
}
tbody th {
  width: 145px;
  color: var(--tianshu-text-secondary);
  font-weight: 500;
}
.modified {
  background: var(--tianshu-primary-soft-bg);
}
.modified td:last-child {
  color: var(--tianshu-primary-text);
  font-weight: 600;
}
</style>
