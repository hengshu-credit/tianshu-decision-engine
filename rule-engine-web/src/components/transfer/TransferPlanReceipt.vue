<template>
  <el-alert v-if="loadError" :title="loadError" type="warning" :closable="false">
    <el-button link @click="load">重新获取迁移回执</el-button>
  </el-alert>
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
    <dl class="package-facts">
      <div><dt>原始 ZIP</dt><dd>{{ plan.packageName || '历史记录未保存文件名' }}</dd></div>
      <div><dt>包类型</dt><dd>{{ { RESOURCE_PACKAGE: '资源包', PROJECT_SET: '项目合集' }[plan.packageKind] || '未记录' }}</dd></div>
      <div><dt>文件大小</dt><dd>{{ plan.packageSize == null ? '未记录' : Number(plan.packageSize).toLocaleString() + ' 字节' }}</dd></div>
      <div class="package-digest"><dt>SHA-256</dt><dd>{{ plan.packageDigest || '未记录' }}</dd></div>
    </dl>
    <p v-if="plan.reviewComment" class="review-comment"><strong>{{ plan.planStatus === 'REJECTED' ? '驳回原因' : '审批意见' }}</strong> {{ plan.reviewComment }}</p>
    <details v-if="Array.isArray(plan.packageEntries)" :key="id" class="package-manifest">
      <summary>查看原始包清单 · {{ plan.packageName || '历史附件' }}</summary>
      <p>共 {{ plan.packageEntries.length }} 项，已选 {{ selectedCount }} 项，未选 {{ plan.packageEntries.length - selectedCount }} 项。</p>
      <el-table :data="plan.packageEntries" max-height="320" border>
        <el-table-column label="资源" min-width="170">
          <template #default="{ row }">{{ row.restricted ? '受限资源' : row.resourceName || row.resourceCode || row.key }}</template>
        </el-table-column>
        <el-table-column label="资源编码" min-width="140"><template #default="{ row }">{{ row.restricted ? '—' : row.resourceCode || '—' }}</template></el-table-column>
        <el-table-column label="所属成员" min-width="120"><template #default="{ row }">{{ row.restricted ? '—' : row.member || '—' }}</template></el-table-column>
        <el-table-column label="类型" min-width="110"><template #default="{ row }">{{ row.restricted ? '—' : row.resourceType }}</template></el-table-column>
        <el-table-column label="执行选择" width="95"><template #default="{ row }">{{ row.selected ? '已选' : '未选' }}</template></el-table-column>
      </el-table>
    </details>
    <h4>所选资源的执行方案</h4>
    <p v-if="plan.planStatus === 'APPLIED'" class="delivery-review" role="status">
      交付核对 · {{ rows.length }} 项计划，{{ reviewCount }} 项待核对。
      草稿和待审批项需继续处理，正式使用前请在目标环境回放样例。
      <el-checkbox v-if="reviewCount" v-model="onlyIssues">仅看待核对项</el-checkbox>
    </p>
    <el-table :data="onlyIssues && reviewCount ? rows.filter(row => row.reviewIssue) : rows" max-height="360" border>
      <el-table-column prop="member" label="项目" min-width="120" show-overflow-tooltip />
      <el-table-column prop="resourceCode" label="资源编码" min-width="140" show-overflow-tooltip />
      <el-table-column prop="resourceName" label="资源名称" min-width="140" show-overflow-tooltip />
      <el-table-column prop="plannedAction" label="迁移操作" min-width="110" />
      <el-table-column prop="deliveryLabel" label="审批后处理" min-width="105" />
      <el-table-column prop="plannedVersion" label="计划版本" min-width="95" />
      <el-table-column prop="version" label="实际版本" min-width="95" />
      <el-table-column v-if="reviewCount" prop="reviewIssue" label="核对事项" min-width="180" />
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
import { planStatusLabel } from './planStatus'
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
  data: () => ({ plan: null, running: false, timer: null, loadId: 0, loadError: '', onlyIssues: false }),
  computed: {
    selectedCount() {
      return (this.plan?.packageEntries || []).filter(entry => entry.selected).length
    },
    statusLabel() { return planStatusLabel(this.plan.planStatus) },
    reviewCount() { return this.rows.filter(row => row.reviewIssue).length },
    rows() {
      const actual = new Map(
        (this.plan.execution?.resources || []).map((row) => [(row.member || '') + '|' + row.sourceKey, row])
      )
      return (this.plan.resources || []).map((row) => {
        const outcome = actual.get((row.member || '') + '|' + row.key)
        const applied = this.plan.planStatus === 'APPLIED'
        const issues = []
        if (applied) {
          if (!outcome) issues.push('缺少资源回执')
          else {
            if (!outcome.targetId) issues.push('缺少目标 ID')
            if (row.plannedVersion != null && String(outcome.businessVersion) !== String(row.plannedVersion)) {
              issues.push(outcome.businessVersion == null ? '未记录实际版本' : '实际版本与计划不符')
            }
            if (outcome.status === 'DRAFT') issues.push('草稿待提交')
            if (outcome.status === 'PENDING') issues.push('待审批生效')
            if (!outcome.status || ['FAILED', 'ERROR', 'SKIPPED'].includes(outcome.status)) issues.push('请核对执行状态')
          }
        }
        return {
          ...row,
          reviewIssue: issues.join('、'),
          plannedAction: actions[row.plannedAction] || row.plannedAction || '—',
          deliveryLabel: deliveries[row.delivery] || '—',
          actualId: outcome?.targetId || '—',
          version: outcome?.businessVersion ?? '—',
          state: outcome?.status || (applied ? '缺少回执状态' : this.statusLabel),
        }
      })
    },
  },
  watch: {
    id: {
      immediate: true,
      handler() {
        this.plan = null
        this.onlyIssues = false
        this.load()
      },
    },
    approvalStatus() {
      this.load()
    },
  },
  beforeUnmount() {
    clearTimeout(this.timer)
    this.loadId++
  },
  methods: {
    async load() {
      clearTimeout(this.timer)
      const id = this.id
      const sequence = ++this.loadId
      this.loadError = ''
      try {
        const { data } = await request({ url: '/rule/transfer/plans/' + id, method: 'get' })
        if (sequence !== this.loadId || this.id !== id) return
        this.plan = data
        if (['READY', 'STAGED'].includes(data.planStatus)) this.timer = setTimeout(() => this.load(), 2000)
      } catch {
        if (sequence !== this.loadId) return
        this.plan = null
        this.loadError = '迁移回执加载失败，无法确认交付状态'
      }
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
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.receipt-heading h3 {
  margin: 0;
}
.plan-receipt {
  margin: 16px 0;
  min-width: 0;
  max-width: 100%;
}
.package-facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(180px, 100%), 1fr)); gap: 12px; }
.package-facts dt { color: var(--tianshu-text-tertiary); }
.package-facts dd { margin: 4px 0 0; overflow-wrap: anywhere; }
.package-digest { grid-column: 1 / -1; }
.package-manifest summary { cursor: pointer; padding: 8px 0; overflow-wrap: anywhere; color: var(--el-color-primary); }
.review-comment { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
