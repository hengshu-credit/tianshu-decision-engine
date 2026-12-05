<template>
  <section>
    <div class="plan-toolbar"><el-button size="small" :loading="loading" @click="load">刷新</el-button></div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table :data="records" :aria-busy="loading" row-key="planId" border>
      <el-table-column prop="packageName" label="原始 ZIP" min-width="180" show-overflow-tooltip />
      <el-table-column label="审批与执行" min-width="135"><template #default="{ row }">{{ planStatusLabel(row.planStatus) }}</template></el-table-column>
      <el-table-column prop="createTime" label="申请时间" min-width="165" />
      <el-table-column label="操作" width="88" fixed="right"><template #default="{ row }"><el-button link @click="$emit('open', row.planId)">查看</el-button></template></el-table-column>
    </el-table>
    <el-pagination :current-page="page" :page-size="tablePageSize" :total="total" layout="prev, pager, next" @current-change="changePage" />
  </section>
</template>
<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { listTransferPlans } from '@/api/transfer'
import { planStatusLabel } from './planStatus'
export default {
  name: 'TransferPlanHistory',
  emits: ['open'],
  data: () => ({ tablePageSize: DEFAULT_TABLE_PAGE_SIZE, records: [], total: 0, page: 1, loading: false, error: '', sequence: 0 }),
  mounted() { this.load() },
  beforeUnmount() { this.sequence++ },
  methods: {
    planStatusLabel,
    changePage(page) { this.page = page; this.load() },
    async load() {
      const sequence = ++this.sequence
      this.loading = true
      this.error = ''
      try {
        const { data } = await listTransferPlans({ pageNum: this.page, pageSize: this.tablePageSize })
        if (sequence === this.sequence) {
          this.records = data.records
          this.total = data.total
        }
      } catch (error) {
        if (sequence === this.sequence) {
          this.records = []
          this.total = 0
          this.error = error.message || '读取迁移申请失败'
        }
      } finally { if (sequence === this.sequence) this.loading = false }
    }
  }
}
</script>
<style scoped>
.plan-toolbar { display: flex; justify-content: flex-end; padding-bottom: 12px; }
</style>
