<template>
  <details v-if="rows.length" class="skipped-resources" open>
    <summary>{{ title }}（{{ rows.length }} 项）</summary>
    <el-table :data="rows" size="small" max-height="240" :aria-label="title">
      <el-table-column v-if="rows.some(row => row.member)" prop="member" label="合集成员" min-width="100" />
      <el-table-column prop="resourceCode" label="编码" min-width="130" />
      <el-table-column prop="sourceKey" label="源资源" min-width="130" />
      <el-table-column label="跳过原因" min-width="220">
        <template #default="{ row }"><strong v-if="row.selected">已勾选覆盖 · </strong>{{ row.reason }}</template>
      </el-table-column>
    </el-table>
  </details>
</template>

<script>
export default {
  name: 'TransferSkippedResources',
  props: { rows: { type: Array, required: true }, title: { type: String, required: true } },
}
</script>

<style scoped>
.skipped-resources { min-width: 0; margin: 12px 0; }
.skipped-resources summary { margin-bottom: 8px; cursor: pointer; }
</style>
