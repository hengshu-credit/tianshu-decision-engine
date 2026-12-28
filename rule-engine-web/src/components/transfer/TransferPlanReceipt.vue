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
    <section v-if="production" class="production" aria-label="生产切换">
      <div class="receipt-heading">
        <h3>生产切换</h3>
        <el-tag>{{ productionState }}</el-tag>
        <span>{{ production.count }} 项</span>
        <el-button v-if="nextAction" :type="nextAction.path === 'rollback' ? 'danger' : 'primary'"
          :loading="running" @click="openProduction">{{ nextAction.label }}</el-button>
      </div>
      <p v-if="production.comment" class="review-comment"><strong>操作说明</strong> {{ production.comment }}</p>
      <p v-if="production.state === 'PENDING'">请在目标环境测试独立版本，核对下列资源和测试结果后确认验证。确认验证不会切换生产。</p>
      <p v-else-if="production.state === 'VERIFIED'">已确认验证。切换后，跟随最新版的调用将使用下列迁移版本。</p>
      <el-table :data="production.items" max-height="240" border>
        <el-table-column prop="resourceType" label="类型" min-width="110" />
        <el-table-column prop="resourceCode" label="资源编码" min-width="150" show-overflow-tooltip />
        <el-table-column prop="targetId" label="目标资源 ID" min-width="166" />
        <el-table-column prop="previousVersion" label="原生产版本" min-width="110" />
        <el-table-column prop="businessVersion" label="迁移版本" min-width="110" />
      </el-table>
      <el-dialog :model-value="!!confirming" :title="confirming?.label" width="min(520px, 92vw)" append-to-body
        :show-close="!running" :close-on-click-modal="false" :close-on-press-escape="!running" @close="confirming = null">
        <p>{{ confirming?.message }}</p>
        <el-input v-model="comment" type="textarea" :rows="3" aria-label="操作说明"
          :placeholder="confirming?.placeholder" :disabled="running" maxlength="500" show-word-limit />
        <template #footer>
          <el-button :disabled="running" @click="confirming = null">取消</el-button>
          <el-button :type="confirming?.path === 'rollback' ? 'danger' : 'primary'" :loading="running"
            :disabled="!comment.trim()" @click="confirmProduction">确认</el-button>
        </template>
      </el-dialog>
    </section>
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
      <el-table-column prop="sourceVersion" label="来源版本" min-width="95" />
      <el-table-column prop="versionPlan" label="对照或计划版本" min-width="144" />
      <el-table-column v-if="rows.some(row => row.pythonEnvironmentVersionId)" prop="pythonEnvironmentVersionId"
        label="目标 Python 环境版本" min-width="180" show-overflow-tooltip />
      <el-table-column prop="switchPlan" label="生产切换" min-width="138" />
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
import { metadataResponse } from '@/utils/metadataResponse'
import { canManageProduction } from './transferTargets'

const productionActions = {
  PENDING: { path: 'verify', label: '确认验证', message: '请确认已在目标环境测试迁移版本并核对结果。此次只记录验证结论。', placeholder: '请填写测试范围、结果和核对依据' },
  VERIFIED: { path: 'activate', label: '切换生产', message: '确认将清单中的迁移版本设为生产最新版？跟随最新版的调用将立即使用这些版本。', placeholder: '请填写切换依据' },
  ACTIVE: { path: 'rollback', label: '回滚生产', message: '确认将清单中的资源恢复到切换前的生产版本？独立版本仍会保留。', placeholder: '请填写回滚原因' },
}
const actions = {
  NEW_VERSION: '自动比对',
  CREATE: '新增',
  OVERWRITE: '历史覆盖记录',
  OVERWRITE_FIXED: '历史指定版覆盖记录',
  REUSE: '复用',
}
const deliveries = { DRAFT: '草稿', SUBMIT: '提交', PUBLISH: '发布独立版' }
export default {
  name: 'TransferPlanReceipt',
  props: { id: { type: [Number, String], required: true }, approvalStatus: String },
  data: () => ({ plan: null, running: false, timer: null, loadId: 0, loadError: '', onlyIssues: false, confirming: null, comment: '' }),
  computed: {
    production() {
      const production = this.plan?.production
      return this.plan?.planStatus === 'APPLIED' && production?.count > 0 && production.items?.length ? production : null
    },
    productionState() {
      return { PENDING: '待验证', VERIFIED: '已验证', ACTIVE: '已切换生产', ROLLED_BACK: '已回滚' }[this.production?.state] || '待核对'
    },
    nextAction() {
      if (!this.production || this.production.items.length !== Number(this.production.count)
        || !this.production.items.every(item => item.targetId && item.previousVersion && item.businessVersion && canManageProduction(item.projectId))) return null
      return productionActions[this.production.state]
    },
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
        const boundProject = row.resourceType === 'PROJECT' && row.plannedAction === 'REUSE'
        const autoMatch = row.plannedAction === 'NEW_VERSION' && Object.hasOwn(row, 'latestRequested')
        if (applied) {
          if (!outcome) issues.push('缺少资源回执')
          else {
            if (!outcome.targetId) issues.push('缺少目标 ID')
            if (!boundProject && !autoMatch && row.plannedVersion != null && String(outcome.businessVersion) !== String(row.plannedVersion)) {
              issues.push(outcome.businessVersion == null ? '未记录实际版本' : '实际版本与计划不符')
            }
            if (outcome.status === 'DRAFT') issues.push('草稿待提交')
            if (outcome.status === 'DRAFT_REUSED') issues.push('已复用相同草稿，尚未发布')
            if (outcome.status === 'PENDING') issues.push('待审批生效')
            if (!outcome.status || ['FAILED', 'ERROR', 'SKIPPED'].includes(outcome.status)) issues.push('请核对执行状态')
          }
        }
        return {
          ...row,
          reviewIssue: issues.join('、'),
          versionPlan: boundProject ? '绑定已有项目' : autoMatch
            ? row.plannedVersion == null ? '自动匹配' : '优先对照 v' + row.plannedVersion
            : row.plannedVersion ?? '—',
          switchPlan: row.latestRequested ? '验证后手动切换' : row.targetId == null || row.draftOnlyTarget ? '首次发布自动最新' : '保持现状',
          plannedAction: actions[row.plannedAction] || row.plannedAction || '—',
          deliveryLabel: row.plannedAction === 'REUSE' ? '复用' : row.resourceType === 'PROJECT' ? '绑定或新建项目' : deliveries[row.delivery] || '—',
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
        this.running = false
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
      this.confirming = null
      try {
        const { data } = await request({ ...metadataResponse, url: '/rule/transfer/plans/' + id, method: 'get' })
        if (sequence !== this.loadId || this.id !== id) return
        this.plan = data
        if (['READY', 'STAGED'].includes(data.planStatus)) this.timer = setTimeout(() => this.load(), 2000)
      } catch {
        if (sequence !== this.loadId) return
        this.plan = null
        this.loadError = '迁移回执加载失败，无法确认交付状态'
      }
    },
    openProduction() {
      if (this.running || !this.nextAction) return
      this.comment = ''
      this.confirming = this.nextAction
    },
    async confirmProduction() {
      const action = this.confirming
      const comment = this.comment.trim()
      if (this.running || !action || action.path !== this.nextAction?.path || !comment) return
      const id = this.id
      const sequence = ++this.loadId
      this.running = true
      try {
        const { data } = await request({
          ...metadataResponse, url: '/rule/transfer/plans/' + id + '/' + action.path, method: 'post',
          data: { comment }, timeout: 1800000,
        })
        if (this.id !== id || this.loadId !== sequence) return
        this.confirming = null
        this.plan = data
      } catch {
        // 提交响应丢失时先读回执，避免按过期状态重复发起操作。
        if (this.id === id && this.loadId === sequence) await this.load()
      } finally {
        if (this.id === id) this.running = false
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
.production { margin: 16px 0; padding: 16px; border: 1px solid var(--el-border-color); border-radius: 8px; }
.production .el-button { margin-inline-start: auto; }
.package-facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(180px, 100%), 1fr)); gap: 12px; }
.package-facts dt { color: var(--tianshu-text-tertiary); }
.package-facts dd { margin: 4px 0 0; overflow-wrap: anywhere; }
.package-digest { grid-column: 1 / -1; }
.package-manifest summary { cursor: pointer; padding: 8px 0; overflow-wrap: anywhere; color: var(--el-color-primary); }
.review-comment { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
