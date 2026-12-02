<template>
  <section v-if="plan" class="plan-receipt">
    <div class="receipt-heading">
      <h3>迁移方案</h3>
      <el-tag>{{ statusLabel }}</el-tag>
      <el-button
        v-if="['READY', 'FAILED', 'STAGED'].includes(plan.planStatus)"
        v-permission="'transfer:import'"
        :loading="running"
        @click="resume"
        >继续执行</el-button
      >
    </div>
    <div v-if="plan.progress?.message && ['READY', 'STAGED'].includes(plan.planStatus)" role="status">
      <el-progress :percentage="Number(plan.progress.percent)" />{{ plan.progress.message }}
    </div>
    <el-table :data="rows" max-height="360" border>
      <el-table-column prop="member" label="项目" min-width="120" show-overflow-tooltip />
      <el-table-column prop="resourceCode" label="资源编码" min-width="140" show-overflow-tooltip />
      <el-table-column prop="resourceName" label="资源名称" min-width="140" show-overflow-tooltip />
      <el-table-column prop="plannedAction" label="迁移操作" min-width="110" />
      <el-table-column prop="deliveryLabel" label="审批后处理" min-width="105" />
      <el-table-column prop="version" label="目标版本" min-width="105" />
      <el-table-column prop="actualId" label="实际资源 ID" min-width="120" />
      <el-table-column prop="state" label="状态" min-width="118" />
    </el-table>
    <el-table v-if="plan.execution?.issues?.length" :data="plan.execution.issues" border max-height="220">
      <el-table-column prop="member" label="项目" />
      <el-table-column label="资源"
        ><template #default="{ row }">{{ row.code || '整包' }}</template></el-table-column
      >
      <el-table-column prop="field" label="问题字段" />
      <el-table-column prop="message" label="失败原因" min-width="260" />
    </el-table>
  </section>
</template>
<script>
import request from '@/api/request'
const actions = {
  NEW_VERSION: '新增版本',
  CREATE: '新增',
  OVERWRITE: '覆盖',
  OVERWRITE_FIXED: '覆盖指定版本',
  REUSE: '复用',
}
const deliveries = { DRAFT: '草稿', SUBMIT: '提交', PUBLISH: '发布' }
export default {
  name: 'TransferPlanReceipt',
  props: { id: { type: [Number, String], required: true }, approvalStatus: String },
  data: () => ({ plan: null, running: false, timer: null }),
  computed: {
    statusLabel() {
      return (
        {
          PENDING: '待审批',
          READY: '审批通过，等待执行',
          STAGED: '配置已写入，正在处理资源',
          APPLIED: '执行完成',
          FAILED: '审批通过，执行失败',
          REJECTED: '已退回',
          CANCELLED: '已取消',
        }[this.plan.planStatus] || this.plan.planStatus
      )
    },
    rows() {
      const actual = new Map(
        (this.plan.execution?.resources || []).map((row) => [(row.member || '') + '|' + row.sourceKey, row])
      )
      return (this.plan.resources || []).map((row) => {
        const outcome = actual.get((row.member || '') + '|' + row.key)
        return {
          ...row,
          plannedAction: actions[row.plannedAction] || row.plannedAction || '—',
          deliveryLabel: deliveries[row.delivery] || '—',
          actualId: outcome?.targetId || '—',
          version: outcome?.businessVersion || row.plannedVersion || '—',
          state: outcome?.status || this.statusLabel,
        }
      })
    },
  },
  watch: {
    id: {
      immediate: true,
      handler() {
        this.load()
      },
    },
    approvalStatus() {
      this.load()
    },
  },
  beforeUnmount() {
    clearTimeout(this.timer)
  },
  methods: {
    async load() {
      clearTimeout(this.timer)
      const id = this.id
      const { data } = await request({ url: '/rule/transfer/plans/' + id, method: 'get' })
      if (this.id !== id) return
      this.plan = data
      if (['READY', 'STAGED'].includes(data.planStatus)) this.timer = setTimeout(() => this.load(), 2000)
    },
    async resume() {
      if (this.running) return
      this.running = true
      try {
        await request({ url: '/rule/transfer/plans/' + this.id + '/retry', method: 'post', timeout: 1800000 })
        await this.load()
      } finally {
        this.running = false
      }
    },
  },
}
</script>
<style scoped>
.receipt-heading {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.receipt-heading h3 {
  margin: 0;
}
.plan-receipt {
  margin: 16px 0;
}
</style>
