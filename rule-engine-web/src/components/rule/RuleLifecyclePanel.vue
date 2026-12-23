<template>
  <el-card class="lifecycle-panel" shadow="never">
    <template #header>
      <div class="panel-header">
        <slot name="selector"><strong>修订 v{{ lifecycleRevision.revisionNo || '—' }}</strong></slot>
        <el-tag :type="stateType" size="small">{{ stateLabel }}</el-tag>
      </div>
    </template>

    <div class="release-overview" role="region" aria-label="发布就绪概览">
      <dl>
        <dt>当前修订</dt><dd>v{{ lifecycleRevision.revisionNo || '—' }} · {{ stateLabel }}</dd>
        <dt>线上版本</dt><dd>{{ onlineRevision.id ? `修订 v${onlineRevision.revisionNo}` : '暂无已发布修订' }}<code v-if="onlineArtifactDigest" :title="onlineArtifactDigest">{{ shortDigest(onlineArtifactDigest) }}</code></dd>
        <dt>依赖检查</dt><dd>{{ freshValidation ? (dependencyIssues.length ? `${dependencyIssues.length} 项需核对，见下方校验报告` : '未发现依赖问题') : '尚未校验' }}</dd>
        <dt>固定用例（可选）</dt><dd>{{ regression ? regression.message : '可选，尚未复核' }} <el-button link type="primary" @click="$emit('show-regression')">查看回归证据</el-button></dd>
      </dl>
    </div>

    <el-alert
      v-if="state === 'REVIEW' && approvalRequestId"
      title="修订已进入统一审批中心并被冻结；请在审批详情中完成通过、驳回或取消。"
      type="info"
      :closable="false"
    />
    <el-alert v-else-if="state === 'REVIEW'" title="评审中的修订已冻结；驳回后本次草稿终止，规则继续使用当前生效版本。" type="info" :closable="false" />
    <el-alert v-if="state === 'REJECTED'" title="本次申请已驳回并终止；审批记录已保留，规则继续使用当前生效版本。" type="warning" :closable="false" />
    <el-alert v-if="state === 'APPROVED'" title="制品已固化，可发布；后续源模型变化不会修改该制品。" type="success" :closable="false" />

    <div v-if="!historical && validationReport && validationReport.breakingSchemaChange && state === 'REVIEW'" class="risk-reason">
      <label>风险接受原因</label>
      <el-input v-model="forceReason" type="textarea" :rows="2" placeholder="说明兼容窗口、调用方通知或回滚安排" />
    </div>
    <div v-if="!historical && state === 'REVIEW' && !approvalRequestId" class="risk-reason">
      <label>评审意见 / 驳回原因</label>
      <el-input v-model="comment" type="textarea" :rows="2" placeholder="驳回申请时必须填写原因" />
    </div>

    <div class="action-row">
      <route-button v-if="lifecycleRevision.id" data-testid="view-design" :disabled="actionLoading" :to="designerLocation" :navigate="() => emitAction('view-design')">{{ !historical && state === 'DRAFT' ? '进入设计' : '查看设计' }}</route-button>
      <el-button v-if="!historical && state === 'DRAFT'" data-testid="preflight" @click="emitAction('preflight')">发布前校验</el-button>
      <el-button v-if="!historical && state === 'DRAFT'" v-permission="{ allOf: ['approval:submit', 'rule:submit'] }" data-testid="submit" type="primary" @click="emitAction('submit')">提交评审</el-button>
      <route-button v-if="state === 'REVIEW' && approvalRequestId" data-testid="go-approval" type="primary" :to="'/approval/' + approvalRequestId" :navigate="() => emitAction('go-approval')">前往统一审批</route-button>
      <el-button v-if="!historical && state === 'REVIEW' && !approvalRequestId" v-permission="'rule:approve'" data-testid="reject" :disabled="!comment.trim()" @click="emitAction('reject')">驳回本次申请</el-button>
      <el-button v-if="!historical && state === 'REVIEW' && !approvalRequestId" v-permission="'rule:approve'" data-testid="approve" type="primary" :disabled="approvalReasonMissing" @click="emitAction('approve')">批准并固化制品</el-button>
      <el-button v-if="!historical && state === 'APPROVED'" v-permission="'rule:submit'" data-testid="publish" type="primary" @click="emitAction('publish')">发布修订 v{{ lifecycleRevision.revisionNo }}</el-button>
      <route-button v-if="!historical && ['APPROVED', 'PUBLISHED', 'OFFLINE'].includes(state)" data-testid="edit-design" :loading="actionLoading" :disabled="actionLoading" :to="designerLocation" :navigate="() => emitAction('edit-design')">基于此修订编辑</route-button>
      <el-button v-if="['APPROVED', 'PUBLISHED', 'OFFLINE'].includes(state) && lifecycleRevision.artifactId" v-permission="'rule:download'" data-testid="download" @click="emitAction('download')">下载制品</el-button>
      <el-button v-if="['APPROVED', 'PUBLISHED', 'OFFLINE'].includes(state) && lifecycleRevision.artifactId" v-permission="{ allOf: ['rule:download', 'transfer:export'] }" data-testid="migration-download" @click="emitAction('migration-download')">下载当前配置迁移包</el-button>
      <el-button v-if="!historical && state === 'PUBLISHED'" v-permission="'rule:submit'" data-testid="offline" @click="emitAction('offline')">下线</el-button>
    </div>
  </el-card>
</template>

<script>
export default {
  name: 'RuleLifecyclePanel',
  props: {
    historical: Boolean,
    designerLocation: { type: Object, default: null },
    lifecycleRevision: { type: Object, default: () => ({ state: 'DRAFT' }) },
    validationReport: { type: Object, default: null },
    onlineArtifactDigest: { type: String, default: '' },
    onlineRevision: { type: Object, default: () => ({}) },
    actionLoading: { type: Boolean, default: false },
    approvalRequestId: { type: [Number, String], default: null }
  },
  emits: ['action', 'show-regression'],
  data() { return { forceReason: '', comment: '' } },
  computed: {
    freshValidation() { return this.validationReport && String(this.validationReport.revisionId) === String(this.lifecycleRevision.id) && this.validationReport.lockVersion != null && String(this.validationReport.lockVersion) === String(this.lifecycleRevision.lockVersion) },
    regression() { return this.freshValidation ? this.validationReport.regression : null },
    dependencyIssues() { return [...(this.validationReport?.errors || []), ...(this.validationReport?.warnings || [])].filter(issue => /DEPENDENCY|REFERENCE|MODEL_VERSION/.test(issue.code || '')) },
    state() { return this.lifecycleRevision.state || 'DRAFT' },
    stateLabel() { return ({ DRAFT: '草稿', REVIEW: '评审中', REJECTED: '已驳回', APPROVED: '已批准', PUBLISHED: '已发布', OFFLINE: '已下线' })[this.state] || this.state },
    stateType() { return ({ DRAFT: 'info', REVIEW: 'warning', REJECTED: 'danger', APPROVED: 'success', PUBLISHED: 'success', OFFLINE: 'info' })[this.state] || 'info' },
    approvalReasonMissing() { return Boolean(this.validationReport && this.validationReport.breakingSchemaChange && !this.forceReason.trim()) }
  },
  methods: {
    emitAction(action) { this.$emit('action', { action, comment: this.comment, forcePublishReason: this.forceReason.trim() }) },
    shortDigest(value) { return value ? `${value.slice(0, 10)}…${value.slice(-8)}` : '—' }
  }
}
</script>

<style scoped>
.panel-header, .action-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.release-overview dl { display: grid; grid-template-columns: max-content minmax(0, 1fr) max-content minmax(0, 1fr); gap: 10px 16px; margin: 0 0 16px; }
.release-overview dt { color: var(--tianshu-text-secondary); }
.release-overview dd { margin: 0; overflow-wrap: anywhere; }
.release-overview code { margin-left: 8px; color: var(--tianshu-text-tertiary); }
.action-row > .el-button { margin: 0; }
@media (max-width: 800px) {
  .release-overview dl { grid-template-columns: max-content minmax(0, 1fr); }
}
.risk-reason { display: grid; gap: 8px; margin-top: 16px; max-width: 720px; }
.risk-reason label { color: #4b5563; font-size: 13px; font-weight: 600; }
.action-row { flex-wrap: wrap; margin-top: 16px; }
</style>
