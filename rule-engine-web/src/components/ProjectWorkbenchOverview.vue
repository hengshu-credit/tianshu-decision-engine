<template>
  <section class="workbench-overview" aria-label="项目工作台">
    <div class="overview-heading">
      <div>
        <dismissible-guidance tag="p" guide-id="project.workbench" label="项目工作台说明" popup>集中查看配置进度、待处理事项和最近运行情况。</dismissible-guidance>
        <p v-if="workbench && workbench.observedAt">检查时间：{{ workbench.observedAt }}；来源统计仅含项目自有配置，未执行网络连通性测试。</p>
      </div>
      <div class="overview-status" aria-live="polite">
        <el-tag :type="readinessSummary.type">{{ readinessSummary.label }}</el-tag>
        <el-button
          data-testid="refresh-workbench"
          :loading="loading"
          :disabled="loading"
          @click="$emit('action', { actionCode: 'REFRESH_WORKBENCH' })"
        >{{ error ? '重新加载' : '刷新状态' }}</el-button>
      </div>
    </div>

    <el-alert
      v-if="error"
      class="overview-alert"
      title="工作台数据暂时无法读取"
      :description="error"
      type="warning"
      show-icon
      :closable="false"
    />
    <el-alert
      v-else-if="warnings.length"
      class="overview-alert"
      title="部分状态暂时无法读取"
      :description="warnings.join('；')"
      type="warning"
      show-icon
      :closable="false"
    />

    <div v-if="nextCheck" class="next-action-card">
      <div>
        <span class="section-kicker">下一步建议</span>
        <strong>{{ nextCheck.title }}</strong>
        <p>{{ nextCheck.reason }}</p>
      </div>
      <route-button
        v-if="nextCheck.actionCode"
        type="primary"
        :disabled="!canUseAction(nextCheck.actionCode)"
        :title="canUseAction(nextCheck.actionCode) ? '' : actionPermissionHint(nextCheck.actionCode)"
        :to="actionLocation(nextCheck)" :navigate="() => $emit('action', nextCheck)"
      >
        {{ nextCheck.actionLabel || '立即处理' }}
      </route-button>
    </div>

    <div class="metrics-grid" :aria-busy="loading">
      <div v-for="metric in metricItems" :key="metric.label" class="metric-card">
        <span>{{ metric.label }}</span>
        <strong>{{ metric.value }}</strong>
        <small>{{ metric.hint }}</small>
        <small v-for="line in metric.details" :key="line">{{ line }}</small>
      </div>
    </div>

    <div class="overview-grid">
      <div class="panel readiness-panel">
        <div class="panel-heading">
          <div>
            <h4>配置与运行检查</h4>
            <p>根据当前配置和执行记录检查；发布仍需完成规则校验与审批。</p>
          </div>
          <span>{{ checks.length ? `${readyCount}/${accessibleChecks.length} 已就绪` : '待检查' }}</span>
        </div>
        <div v-if="checks.length" class="check-list">
          <div v-for="item in checks" :key="item.code" class="check-row">
            <span
              class="status-mark"
              :class="`status-${item.status.toLowerCase()}`"
              aria-hidden="true"
            />
            <div class="check-content">
              <div class="check-title">
                <strong>{{ item.title }}</strong>
                <span>{{ statusText(item.status) }}</span>
              </div>
              <p>{{ item.reason }}</p>
            </div>
            <route-button
              v-if="item.actionCode"
              link
              type="primary"
              :disabled="!canUseAction(item.actionCode)"
              :title="canUseAction(item.actionCode) ? '' : actionPermissionHint(item.actionCode)"
              :to="actionLocation(item)" :navigate="() => $emit('action', item)"
            >
              {{ item.actionLabel || '查看' }}
            </route-button>
          </div>
        </div>
        <el-empty v-else :image-size="64" :description="loading ? '正在读取检查结果' : '暂无检查结果，请重新加载'" />
      </div>

      <div class="side-column">
        <div class="panel">
          <div class="panel-heading">
            <div>
              <h4>常用操作</h4>
              <p>始终在当前项目范围内创建和查看资源。</p>
            </div>
          </div>
          <div class="quick-actions">
            <route-button
              v-for="action in quickActions"
              :key="action.actionCode"
              plain
              :disabled="!canUseAction(action.actionCode)"
              :to="actionLocation(action)" :navigate="() => $emit('action', action)"
            >
              {{ action.actionLabel }}
            </route-button>
          </div>
          <p v-if="quickActions.some(action => !canUseAction(action.actionCode))" class="permission-hint">
            灰色入口表示当前账号没有对应模块的访问权限，请联系项目管理员。
          </p>
        </div>

        <div class="panel recent-panel">
          <div class="panel-heading">
            <div>
              <h4>最近一次执行</h4>
              <p>查看最近执行结果；调用来源和修订以日志详情为准。</p>
            </div>
          </div>
          <template v-if="recentExecution && !loading && !error">
            <div class="recent-summary">
              <el-tag :type="recentExecution.success === 1 ? 'success' : 'danger'">
                {{ recentExecution.success === 1 ? '执行成功' : '执行失败' }}
              </el-tag>
              <strong>{{ recentExecution.ruleCode || '未知规则' }}</strong>
            </div>
            <dl>
              <div>
                <dt>耗时</dt>
                <dd>{{ formatNumber(recentExecution.executeTimeMs) }} ms</dd>
              </div>
              <div>
                <dt>来源</dt>
                <dd>{{ recentExecution.source || '-' }}</dd>
              </div>
              <div>
                <dt>时间</dt>
                <dd>{{ recentExecution.createTime || '-' }}</dd>
              </div>
            </dl>
            <route-button link type="primary" :disabled="!canUseAction(logAction.actionCode)" :to="actionLocation({ ...logAction, traceId: recentExecution.traceId })" :navigate="() => $emit('action', { ...logAction, traceId: recentExecution.traceId })">
              查看执行日志
            </route-button>
          </template>
          <p v-else class="recent-status" role="status">{{ recentStatusText }}</p>
        </div>
      </div>
    </div>
  </section>
</template>

<script>
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import { canUseWorkbenchAction, workbenchActionLocation, workbenchActionPermissionHint } from '@/utils/workbenchActions'

const STATUS_TEXT = {
  RESTRICTED: '无查看权限',
  READY: '已就绪',
  OPTIONAL: '可选',
  ACTION_REQUIRED: '待配置',
  ATTENTION: '需关注',
  BLOCKED: '被阻塞',
  UNAVAILABLE: '暂不可用',
}

export default {
  components: { DismissibleGuidance },
  name: 'ProjectWorkbenchOverview',
  props: {
    projectId: { type: [String, Number], default: null },
    workbench: {
      type: Object,
      default: null,
    },
    loading: {
      type: Boolean,
      default: false,
    },
    error: {
      type: String,
      default: '',
    },
  },
  emits: ['action'],
  data() {
    return {
      quickActions: [
        { actionCode: 'CONFIGURE_FIELDS', actionLabel: '业务字段' },
        { actionCode: 'CONFIGURE_EXTERNAL_SOURCES', actionLabel: '外数管理' },
        { actionCode: 'CONFIGURE_DATABASE_SOURCES', actionLabel: '数据库' },
        { actionCode: 'CONFIGURE_SFTP_SOURCES', actionLabel: 'SFTP' },
        { actionCode: 'CONFIGURE_RULES', actionLabel: '规则设计' },
        { actionCode: 'TEST_RULES', actionLabel: '规则测试' },
        { actionCode: 'REVIEW_APPROVALS', actionLabel: '审批事项' },
        { actionCode: 'VIEW_LOGS', actionLabel: '执行日志' },
      ],
      logAction: { actionCode: 'VIEW_LOGS', actionLabel: '查看执行日志' },
    }
  },
  computed: {
    metrics() {
      return (this.workbench && this.workbench.metrics) || {}
    },
    checks() {
      if (this.loading || this.error) return []
      return (this.workbench && this.workbench.checks) || []
    },
    readinessSummary() {
      if (this.loading) return { type: 'info', label: '正在检查' }
      if (this.error) return { type: 'danger', label: '状态读取失败' }
      if (!this.checks.length) return { type: 'info', label: '尚未获取检查结果' }
      if (this.warnings.length || this.checks.some(item => item.status === 'UNAVAILABLE')) {
        return { type: 'warning', label: '部分状态待确认' }
      }
      return this.remainingCount
        ? { type: 'warning', label: `还有 ${this.remainingCount} 项待处理` }
        : { type: 'success', label: '当前检查项已就绪' }
    },
    warnings() {
      return (this.workbench && this.workbench.warnings) || []
    },
    recentExecution() {
      return this.workbench && this.workbench.recentExecution
    },
    recentStatusText() {
      if (this.loading) return '正在读取最近一次执行'
      if (this.error) return '读取失败，可刷新工作台重试'
      if (!this.workbench) return '尚未读取执行记录'
      const state = this.workbench.sectionStates?.RECENT
      if (state === 'UNAVAILABLE') return '执行记录读取失败，可刷新工作台重试'
      if (state === 'RESTRICTED' || !this.canUseAction('VIEW_LOGS')) return '当前项目无执行日志查看权限'
      if (!state && this.warnings.some(message => message.includes('最近一次执行'))) return '执行记录读取失败，可刷新工作台重试'
      return '暂无执行记录'
    },
    accessibleChecks() {
      return this.checks.filter(item => item.status !== 'RESTRICTED')
    },
    readyCount() {
      return this.accessibleChecks.filter((item) =>
        ['READY', 'OPTIONAL'].includes(item.status)
      ).length
    },
    remainingCount() {
      return this.accessibleChecks.filter(
        (item) => !['READY', 'OPTIONAL'].includes(item.status)
      ).length
    },
    nextCheck() {
      // 检查项已按配置依赖排序，先处理可执行的前置步骤。
      const priority = [['BLOCKED', 'ACTION_REQUIRED'], ['ATTENTION'], ['UNAVAILABLE']]
      return priority
        .map(statuses => this.checks.find(item => statuses.includes(item.status) && item.actionCode && this.canUseAction(item.actionCode)))
        .find(Boolean)
    },
    metricItems() {
      const states = this.workbench?.sectionStates || {}
      const valueFor = (key, value) => {
        if (this.loading) return '读取中'
        if (this.error || states[key] === 'UNAVAILABLE') return '读取失败'
        if (states[key] === 'RESTRICTED') return '无查看权限'
        return this.formatNumber(value)
      }
      const sourceDetails = [
        ['外数', 'EXTERNAL', 'externalDataSourceCount', 'enabledExternalDataSourceCount'],
        ['数据库', 'DATABASE', 'databaseDataSourceCount', 'enabledDatabaseDataSourceCount'],
        ['SFTP', 'SFTP', 'sftpDataSourceCount', 'enabledSftpDataSourceCount'],
      ].filter(([, key]) => states[key]).map(([label, key, total, enabled]) =>
        label + '：' + (states[key] === 'READY'
          ? this.metrics[enabled] + '/' + this.metrics[total]
          : valueFor(key, null)))
      const totalSources = this.formatNumber(this.metrics.dataSourceCount)
      const enabledSources = this.formatNumber(
        this.metrics.enabledDataSourceCount
      )
      const executionCount = this.formatNumber(
        this.metrics.recentExecutionCount
      )
      const successRate =
        this.metrics.recentSuccessRate == null
          ? '-'
          : `${this.metrics.recentSuccessRate}%`
      return [
        {
          label: '业务字段',
          value: valueFor('FIELD', this.metrics.fieldCount),
          hint: '项目级变量',
        },
        {
          label: '启用数据源',
          value: sourceDetails.length && (this.metrics.dataSourceCount == null || this.metrics.enabledDataSourceCount == null)
            ? '按类别查看' : `${enabledSources}/${totalSources}`,
          details: sourceDetails,
          hint: '项目自有外数、数据库与 SFTP；不含全局来源',
        },
        {
          label: '预测模型',
          value: valueFor('MODEL', this.metrics.modelCount),
          hint: '项目级模型',
        },
        {
          label: '规则状态',
          value: valueFor('RULE', this.metrics.publishedRuleCount == null ? null : `${this.metrics.publishedRuleCount} 已发布`),
          hint: this.metrics.draftRuleCount == null ? '项目可用规则' : `${this.metrics.draftRuleCount} 条草稿`,
        },
        {
          label: '待审批',
          value: valueFor('APPROVAL', this.metrics.pendingApprovalCount),
          hint: '等待处理的变更申请',
        },
        {
          label: '24 小时执行',
          value: valueFor('RUN_COUNT', executionCount),
          hint: `成功率 ${successRate}`,
        },
      ]
    },
  },
  methods: {
    actionLocation(item) {
      return workbenchActionLocation(item, this.projectId, this.metrics.firstUncoveredRuleId)
    },
    actionPermissionHint: workbenchActionPermissionHint,
    canUseAction(actionCode) { return canUseWorkbenchAction(actionCode, this.projectId) },
    statusText(status) {
      return STATUS_TEXT[status] || status
    },
    formatNumber(value) {
      return value == null ? '-' : value
    },
  },
}
</script>

<style lang="scss" scoped>
.workbench-overview {
  margin-bottom: 24px;
}

.overview-heading,
.panel-heading,
.next-action-card,
.check-row,
.recent-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.overview-heading {
  margin-bottom: 12px;
  gap: 12px;
  flex-wrap: wrap;
}

.overview-status {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.panel-heading h4 {
  margin: 0;
  color: var(--tianshu-text-primary);
}

.overview-heading p,
.panel-heading p,
.next-action-card p,
.check-content p {
  margin: 4px 0 0;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.5;
}

.overview-alert {
  margin-bottom: 12px;
}

.next-action-card {
  gap: 16px;
  margin-bottom: 12px;
  padding: 16px;
  border: 1px solid var(--tianshu-info-border);
  border-radius: 6px;
  background: var(--tianshu-info-bg);
}

.next-action-card strong {
  display: block;
  margin-top: 4px;
  color: var(--tianshu-text-primary);
  font-size: 16px;
}

.section-kicker {
  color: var(--tianshu-info-text);
  font-size: 12px;
  font-weight: 700;
}

.metrics-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 12px;
  min-height: 92px;
  margin-bottom: 12px;
}

.metric-card,
.panel {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-surface);
}

.metric-card {
  display: flex;
  flex-direction: column;
  min-width: 0;
  padding: 12px;
}

.metric-card span,
.metric-card small {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}

.metric-card strong {
  margin: 6px 0 4px;
  overflow: hidden;
  color: var(--tianshu-text-primary);
  font-size: 20px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.overview-grid {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(280px, 1fr);
  gap: 12px;
}

.panel {
  padding: 16px;
}

.panel-heading {
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 12px;
}

.panel-heading > span {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  white-space: nowrap;
}

.check-list {
  border-top: 1px solid var(--tianshu-border-subtle);
}

.check-row {
  justify-content: flex-start;
  gap: 10px;
  min-height: 58px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}

.check-row:last-child {
  border-bottom: 0;
}

.status-mark {
  width: 9px;
  height: 9px;
  border: 2px solid var(--tianshu-border-strong);
  border-radius: 50%;
  box-sizing: border-box;
  flex: 0 0 auto;
}

.status-ready {
  border-color: var(--tianshu-success-border);
  background: var(--tianshu-success-text);
}

.status-optional {
  border-color: var(--tianshu-border-strong);
  background: var(--tianshu-bg-surface);
}

.status-action_required,
.status-attention {
  border-color: var(--tianshu-warning-border);
  background: var(--tianshu-warning-bg);
}

.status-blocked,
.status-unavailable {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
}

.check-content {
  min-width: 0;
  flex: 1;
}

.check-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.check-title strong {
  color: var(--tianshu-text-primary);
  font-size: 13px;
}

.check-title span {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}

.side-column {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.quick-actions {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.quick-actions :deep(.el-button) {
  margin-left: 0;
}

.permission-hint { color: var(--tianshu-text-secondary); font-size: 12px; line-height: 1.5; }

.recent-summary {
  justify-content: flex-start;
  gap: 8px;
  margin-bottom: 12px;
}

.recent-panel dl {
  margin: 0 0 8px;
}

.recent-status {
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}

.recent-panel dl div {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 0;
  border-bottom: 1px solid #eef2f7;
  font-size: 12px;
}

.recent-panel dt {
  color: var(--tianshu-text-tertiary);
}

.recent-panel dd {
  margin: 0;
  color: var(--tianshu-text-primary);
  text-align: right;
}

@media (max-width: 1280px) {
  .metrics-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 960px) {
  .overview-grid {
    grid-template-columns: 1fr;
  }
}
</style>
