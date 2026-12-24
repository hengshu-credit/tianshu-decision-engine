<template>
  <div class="uiue-list-page approval-detail-page">
    <header class="detail-header">
      <el-button size="small" class="uiue-detail-back" aria-label="返回上一页" title="返回上一页" @click="goBack"><app-icon name="Back" /></el-button>
      <div v-if="request" class="header-main">
        <div>
          <div class="request-number">{{ request.requestNo }}</div>
          <h1>{{ resourceTitle }}</h1>
          <div class="header-meta">
            <el-tag :type="statusType(request.status)">
              {{ statusLabel(request.status) }}
            </el-tag>
            <span>{{ resourceTypeLabel(request.resourceType) }}</span>
            <span>{{ actionLabel(request.action) }}</span>
            <span>申请人 {{ request.applicant || '—' }}</span>
          </div>
        </div>
        <div class="header-actions uiue-action-group">
          <el-button
            v-if="request.resourceType === 'RULE'"
            @click="openRuleDesign"
          >
            打开规则设计
          </el-button>
          <el-button
            v-if="request.status === 'EDITING' && canManageDraft"
            @click="runPreflight"
          >
            依赖预检
          </el-button>
          <route-button v-if="request.resourceType === 'BILLING_POLICY' && request.status === 'EDITING' && canManageDraft"
            :to="{ path: '/billing', query: { billingDraft: String(request.id) } }">编辑草稿</route-button>
          <el-button v-for="action in availableActions" :key="action.key" :type="action.type"
            :plain="action.key === 'reject'" @click="$refs.actionDialog.open(request, action.key)">
            {{ action.title }}
          </el-button>
        </div>
      </div>
    </header>
    <transfer-plan-receipt v-if="request?.resourceType === 'TRANSFER_PLAN' && requestSnapshot().id"
      :id="requestSnapshot().id" :approval-status="request.status" />

    <main :aria-busy="loading" class="detail-content">
      <template v-if="request">
        <python-rollout-status v-if="pythonPublication" ref="pythonRollout" :request="request"
          @state="rolloutState = $event" @completed="loadDetail" />
        <el-alert v-if="pendingNewContent"
          title="新增内容正在待审批，须先由审批人驳回，才能删除草稿。审批通过前不会投入生产。"
          type="info" :closable="false" show-icon />
        <el-alert v-else-if="request.action === 'CREATE' && request.status === 'EDITING'"
          title="新增内容尚未提交审批；无下游引用时可直接删除草稿。投入生产前仍须审批通过。"
          type="info" :closable="false" show-icon />
        <section class="overview-grid">
          <article>
            <span>基准版本</span>
            <strong>{{ baseLabel }}</strong>
          </article>
          <article>
            <span>生命周期动作</span>
            <strong>{{ actionLabel(request.action) }}</strong>
          </article>
          <article>
            <span>依赖状态</span>
            <strong :class="{ danger: preflightErrors.length }">
              {{ preflightStatusLabel }}
            </strong>
          </article>
          <article>
            <span>凭据变更</span>
            <strong>{{ detail.credentialChanged ? '已变更（内容受保护）' : '无变更' }}</strong>
          </article>
        </section>

        <section class="content-card release-explanation" data-testid="release-explanation">
          <div class="section-heading compact">
            <div>
              <span class="section-kicker">RELEASE EXPLANATION</span>
              <h2>发布说明</h2>
            </div>
            <span>审批前快速确认变更范围、影响和生效条件</span>
          </div>
          <div class="review-scope" data-testid="approval-scope">
            <strong>{{ ownership }}</strong>
            <span v-if="request.resourceId">资源 #{{ request.resourceId }}</span>
            <span v-if="request.baseVersionId">基准快照 #{{ request.baseVersionId }}</span>
            <span v-if="request.targetVersionId">目标版本记录 #{{ request.targetVersionId }}</span>
            <span v-if="request.snapshotDigest" :title="request.snapshotDigest">申请摘要 {{ request.snapshotDigest.slice(0, 12) }}</span>
          </div>
          <div class="release-explanation-grid">
            <div v-for="item in releaseExplanation" :key="item.label" class="release-explanation-item">
              <span>{{ item.label }}</span>
              <strong>{{ item.value }}</strong>
              <small>{{ item.detail }}</small>
            </div>
          </div>
          <p class="review-impact" role="status">
            <template v-if="request.resourceType === 'RULE_PROJECT_BINDING'">本次只变更项目关联，共享规则本体保持不变。</template>
            <template v-else-if="visibleImpact">
              两层可见下游 {{ visibleImpact.count }} 项。
              <strong v-if="visibleImpact.other.length">涉及其他项目 #{{ visibleImpact.other.join('、#') }}。</strong>
              <span v-else-if="visibleImpact.projects.length">涉及项目 #{{ visibleImpact.projects.join('、#') }}。</span>
              数据流只反映可见静态关系，动态引用和未展开的依赖需另行核对。
            </template>
            <template v-else>下游范围尚未确认，不能据此判断没有跨项目影响。</template>
          </p>
        </section>

        <section
          v-if="request.status === 'REJECTED'"
          class="terminal-notice is-rejected"
        >
          <strong>本次草稿已终止，资源继续使用当前生效版本</strong>
          <span>驳回内容不可再编辑；申请和审批意见已完整保留在下方时间线中。</span>
        </section>
        <section
          v-else-if="request.status === 'CONFLICT'"
          class="terminal-notice is-conflict"
        >
          <strong>依赖或基准版本已经变化</strong>
          <span>该申请不会覆盖当前生效版本，请修正依赖后重新发起审批。</span>
        </section>

        <section class="content-card diff-section">
          <div class="section-heading">
            <div>
              <span class="section-kicker">VERSION COMPARISON</span>
              <h2>
                配置差异
                <span class="diff-summary">{{ compareStatusLabel }}</span>
              </h2>
            </div>
          </div>
          <div class="version-selector-row">
            <el-select
              v-model="compareLeftKey"
              class="version-selector-left"
              size="small"
            >
              <el-option
                v-for="item in compareOptions"
                :key="`left-${item.value}`"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
            <span class="version-selector-operator">对比</span>
            <el-select
              v-model="compareRightKey"
              class="version-selector-right"
              size="small"
            >
              <el-option
                v-for="item in compareOptions"
                :key="`right-${item.value}`"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
          </div>
          <version-snapshot-panel v-if="!missingComparisonBase" :resource-type="request.resourceType" :snapshot="compareModified"
            :original="compareOriginal" :comparing="compareLeftKey !== compareRightKey" :original-label="compareLeftLabel" :modified-label="compareRightLabel"
            :original-version="apiPreviewVersion(compareLeftKey)" :modified-version="apiPreviewVersion(compareRightKey)">
            <template v-if="compareLeftKey !== compareRightKey && businessRuleComparison" #detail>
              <rule-version-diff data-testid="business-config-diff" :model-type="businessRuleComparison.modelType"
                :left-version="businessRuleComparison.leftVersion" :right-version="businessRuleComparison.rightVersion" />
            </template>
          </version-snapshot-panel>
          <el-collapse v-if="isRequestComparison && changedFields.length" v-model="fieldPanels" class="approval-field-details">
            <el-collapse-item :title="`字段变更明细（${changedFields.length} 项）`" name="fields">
              <div v-if="fieldPanels.includes('fields')" class="diff-list">
                <div v-if="changedFields.length > 50" class="diff-list-toolbar">
                  <span>共 {{ changedFields.length }} 项变更，当前匹配 {{ filteredChangedFields.length }} 项</span>
                  <el-input v-model="fieldQuery" clearable placeholder="搜索变更字段路径" @input="fieldPage = 1" />
                </div>
                <article
                  v-for="field in visibleChangedFields"
                  :key="field.key"
                  class="diff-row"
                  :class="`is-${String(field.changeType || '').toLowerCase()}`"
                >
                  <header>
                    <code>{{ field.key }}</code>
                    <span v-if="field.sensitive" class="sensitive-badge">
                      敏感内容受保护
                    </span>
                    <span v-else class="change-badge">
                      {{ changeLabel(field.changeType) }}
                    </span>
                  </header>
                  <div class="diff-values">
                    <template v-for="side in ['leftValue','rightValue']" :key="side">
                      <preview-code-editor v-if="fieldLanguage(field, side)" :language="fieldLanguage(field, side)"
                        :label="field.key + (side === 'leftValue' ? ' · 基准' : ' · 当前')" :value="displayValue(field[side], false)" />
                      <pre v-else>{{ displayValue(field[side], field.sensitive) }}</pre>
                    </template>
                  </div>
                </article>
                <div v-if="!filteredChangedFields.length" class="no-diff">未找到匹配的变更字段</div>
                <el-pagination v-if="filteredChangedFields.length > tablePageSize" v-model:current-page="fieldPage" :page-size="tablePageSize" :total="filteredChangedFields.length" layout="total, prev, pager, next" />
              </div>
            </el-collapse-item>
          </el-collapse>
        </section>

        <section class="content-card versions-card">
          <div class="section-heading compact">
            <div>
              <span class="section-kicker">IMMUTABLE VERSIONS</span>
              <h2>历史生效版本</h2>
            </div>
            <span v-if="isSystemSetting">历史快照用于查看和对比；调整配置请在系统配置页提交新审批。</span>
            <span v-else-if="historyOnly">历史快照仅供查看和对比，变更请从对应业务页面重新提交。</span>
            <span v-else>可新增或复用版本号，恢复后可继续编辑；历史快照和审批记录保留。</span>
          </div>
          <el-table show-overflow-tooltip :data="detail.versions || []" row-key="id">
            <el-table-column label="版本" width="90">
              <template #default="{ row }"><strong>V{{ row.versionNo }}</strong><small v-if="row.revisionNo"> · 记录 {{ row.revisionNo }}</small></template>
            </el-table-column>
            <el-table-column prop="changeSummary" label="变更说明" min-width="240" />
            <el-table-column label="版本状态" width="110"><template #default="{ row }">{{ row.deleted ? '已删除' : row.effectiveStatus }}</template></el-table-column>
            <el-table-column prop="createBy" label="生效人" width="130" />
            <el-table-column label="生效时间" width="175">
              <template #default="{ row }">{{ formatTime(row.createTime) }}</template>
            </el-table-column>
            <el-table-column fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(historyOnly ? ['查看', '对比'] : ['查看', '对比', '恢复'])">
              <template #default="{ row }">
                <div class="approval-version-actions">
                  <el-button link type="info" @click="viewGovernanceVersion(row)">查看</el-button>
                  <el-button link type="primary" @click="compareGovernanceVersion(row)">对比</el-button>
                  <el-button v-if="!historyOnly" v-permission="'approval:submit'" link type="primary" :disabled="row.deleted || ['EDITING', 'PENDING'].includes(request.status)" @click="restoreVersion(row)">恢复</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </section>

        <section class="two-column-grid">
          <article class="content-card resizable-detail-card" :style="{ height: `${dependencyPanelHeight}px` }">
            <div class="section-heading compact">
              <div>
                <span class="section-kicker">DEPENDENCY CHECK</span>
                <h2>血缘与依赖</h2>
              </div>
              <el-button
                v-if="request.status === 'EDITING' && canManageDraft"
                v-permission="'approval:submit'"
                size="small"
                @click="runPreflight"
              >
                重新检查
              </el-button>
            </div>
            <div class="resizable-detail-card__body dependency-body">
              <div v-if="preflightErrors.length" class="issue-list">
                <div
                  v-for="issue in preflightErrors"
                  :key="`${issue.code}-${issue.referencePath}`"
                  class="issue-item"
                >
                  <strong>{{ issue.title || '依赖校验未通过' }}</strong>
                  <span class="issue-message">{{ issue.message }}</span>
                  <span class="issue-context">
                    {{ resourceTypeLabel(issue.resourceType) }} #{{ issue.resourceId || '—' }} ·
                    {{ dependencyReferenceLabel(issue) }}
                  </span>
                  <span class="issue-next-action">下一步：{{ issue.nextAction || '修复后重新执行依赖预检' }}</span>
                  <code v-if="issue.fixPath || issue.referencePath">技术定位：{{ issue.fixPath || issue.referencePath }}</code>
                </div>
              </div>
              <lineage-graph
                v-if="hasLiveLineage"
                :key="`${lineageNodeType}-${lineageNodeId}`"
                embedded
                fill-height
                :initial-node-type="lineageNodeType"
                :initial-node-id="lineageNodeId"
                initial-direction="ALL"
                @graph-loaded="impactGraph = $event"
              />
              <lineage-graph v-else-if="approvalLineage" embedded fill-height :initial-graph="approvalLineage" />
              <div v-if="(detail.dependencies || []).length" class="dependency-details">
                <div v-if="hasLiveLineage || approvalLineage" class="dependency-details-title">
                  依赖明细
                </div>
                <el-table show-overflow-tooltip :data="detail.dependencies" size="small">
                  <el-table-column label="依赖资源" min-width="250">
                    <template #default="{ row }">
                      <div class="dependency-resource-cell">
                        <strong>{{ row.resourceName || row.fieldName || resourceTypeLabel(row.targetResourceType) }}</strong>
                        <span>{{ row.resourceCode || row.fieldCode || resourceTypeLabel(row.displayResourceType || row.targetResourceType) }} · ID {{ row.targetResourceId || '—' }}</span>
                      </div>
                    </template>
                  </el-table-column>
                  <el-table-column label="类型 / 版本" width="170">
                    <template #default="{ row }">
                      <div class="dependency-version-cell">
                        <strong>{{ resourceTypeLabel(row.displayResourceType || row.targetResourceType) }}</strong>
                        <span>{{ row.versionSelection?.versionSource === 'BUSINESS_VERSION' ? `业务 v${row.targetVersionNo || '—'}` : row.versionSelection?.versionSource === 'RULE_BINDING' ? `规则绑定 v${row.targetVersionNo || '—'}` : `快照 v${row.targetVersionNo || '—'}` }} · 修订 {{ row.targetRevisionNo || row.targetVersionId || '—' }}</span>
                      </div>
                    </template>
                  </el-table-column>
                  <el-table-column label="状态" width="110">
                    <template #default="{ row }">
                      <el-tag size="small" :type="dependencyStatusType(row.resolutionStatus)">
                        {{ dependencyStatusLabel(row.resolutionStatus) }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="引用位置" min-width="240">
                    <template #default="{ row }">
                      <div class="dependency-reference" :title="row.referencePath || ''">
                        <strong>{{ dependencyReferenceLabel(row) }}</strong>
                        <small v-if="row.relationType || row.required !== undefined">{{ row.relationType || '引用' }} · {{ row.required === false ? '可选' : '必需' }}</small>
                      </div>
                    </template>
                  </el-table-column>
                  <el-table-column label="处理建议" min-width="190">
                    <template #default="{ row }">
                      {{ dependencyNextAction(row) }}
                    </template>
                  </el-table-column>
                </el-table>
              </div>
              <div
                v-else-if="!lineageNodeId || !lineageNodeType"
                class="table-empty"
              >
                当前配置没有外部依赖
              </div>
            </div>
            <editor-height-handle v-model="dependencyPanelHeight" :initial="620" :min="360" :max="960" label="调整血缘与依赖高度" />
          </article>

          <article class="content-card resizable-detail-card" :style="{ height: `${timelinePanelHeight}px` }">
            <div class="section-heading compact">
              <div>
                <span class="section-kicker">APPROVAL HISTORY</span>
                <h2>审批时间线</h2>
              </div>
            </div>
            <div class="resizable-detail-card__body">
              <ol class="timeline">
                <li v-for="event in detail.events || []" :key="event.id">
                  <span class="timeline-dot" />
                  <div>
                    <strong>{{ eventLabel(event.action) }}</strong>
                    <p>{{ event.comment || '未填写说明' }}</p>
                    <small>
                      {{ event.actor || 'SYSTEM' }} · {{ formatTime(event.createTime) }}
                    </small>
                  </div>
                </li>
              </ol>
            </div>
            <editor-height-handle v-model="timelinePanelHeight" :initial="620" :min="360" :max="960" label="调整审批时间线高度" />
          </article>
        </section>
      </template>
    </main>

    <approval-action-dialog ref="actionDialog" @completed="actionCompleted" @refresh="loadDetail" />
    <el-dialog v-model="versionPreviewVisible" :title="versionPreviewTitle" width="760px">
      <version-snapshot-panel v-if="versionPreviewVisible && request" :resource-type="request.resourceType"
        :snapshot="versionPreviewSnapshot" :modified-label="versionPreviewTitle" :modified-version="versionPreviewRecord" />
    </el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { normalizeProjectId } from '@/utils/projectContext'
import VersionSnapshotPanel from '@/components/common/VersionSnapshotPanel.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import { isExternalResource } from '@/utils/externalPreview'
import EditorHeightHandle from '@/components/common/EditorHeightHandle.vue'
import workspaceTabTitleMixin from '@/mixins/workspaceTabTitleMixin'
import { ElMessage } from 'element-plus'
import { chooseVersionRestore } from '@/utils/versionRestore'
import { isNewContentRequest } from '@/utils/governanceWorkspace'
import { useRoute, useRouter } from 'vue-router'
import {
  getGovernanceRequest,
  preflightGovernanceRequest,
  restoreGovernanceVersion,
} from '@/api/governance'
import { listRuleRevisions } from '@/api/definition'
import { hasPermission } from '@/security/permissionState'
import ApprovalActionDialog from './ApprovalActionDialog.vue'
import TransferPlanReceipt from '@/components/transfer/TransferPlanReceipt.vue'
import { isOverwrite, overwriteImpact } from '@/utils/versionPublication'
import { approvalActions, canManageDraft, isPythonPublication } from './approvalActions'
import PythonRolloutStatus from '@/components/model/PythonRolloutStatus.vue'
import { formatSnapshotJson } from '@/utils/versionSnapshot'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { resourceFieldLabel } from '@/utils/resourceVersionPreview'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import { resolveDesignerRouteName } from '@/utils/ruleDesignerNavigation'
import RuleVersionDiff from '@/components/rule/versionDiff/RuleVersionDiff.vue'
import LineageGraph from '@/views/lineage/LineageGraph.vue'

export default {
  name: 'ApprovalDetail',
  mixins: [workspaceTabTitleMixin(vm => vm.request ? vm.resourceTitle : '')],
  components: { TransferPlanReceipt, ApprovalActionDialog, EditorHeightHandle, VersionSnapshotPanel, PreviewCodeEditor, RuleVersionDiff, LineageGraph, PythonRolloutStatus },
  setup() {
    return {
      route: useRoute(),
      navigation: useRouter()
    }
  },
  data() {
    return {
      tablePageSize: DEFAULT_TABLE_PAGE_SIZE,
      loading: false,
      detailSequence: 0,
      rolloutState: null,
      detail: {},
      impactGraph: null,
      compareLeftKey: '',
      compareRightKey: 'CURRENT',
      versionPreviewVisible: false,
      versionPreviewTitle: '',
      versionPreviewSnapshot: '',
      versionPreviewRecord: null,
      fieldQuery: '',
      fieldPanels: [],
      fieldPage: 1,
      dependencyPanelHeight: 620,
      timelinePanelHeight: 620
    }
  },
  computed: {
    request() {
      return this.detail.request || null
    },
    baseLabel() {
      if (this.request.baseVersionNo != null) return `V${this.request.baseVersionNo}`
      return !this.request.baseVersionId && this.request.action === 'CREATE' ? '新资源' : '未记录版本号'
    },
    ownership() {
      const snapshot = this.requestSnapshot()
      const binding = this.request.resourceType === 'RULE_PROJECT_BINDING'
      const id = this.request.projectId ?? snapshot.projectId
      if (id && String(id) !== '0') return `${binding ? '规则关联' : '项目级'} · 项目 #${id}`
      if (!binding && (String(id) === '0' || snapshot.scope === 'GLOBAL')) return '全局资源'
      return '归属未确认'
    },
    visibleImpact() {
      const graph = this.impactGraph
      if (!this.hasLiveLineage || graph?.startNode?.id !== `${this.lineageNodeType}:${this.lineageNodeId}`) return null
      const nodes = new Map((graph.nodes || []).map(n => [n.id, n]))
      const seen = new Set([graph.startNode.id])
      let frontier = seen
      const projects = new Set()
      for (let depth = 0; depth < 2; depth++) {
        const next = new Set()
        for (const edge of graph.edges || []) {
          if (!frontier.has(edge.from) || seen.has(edge.to) || !nodes.has(edge.to)) continue
          next.add(edge.to)
          const id = nodes.get(edge.to).projectId
          if (id && String(id) !== '0') projects.add(String(id))
        }
        for (const id of next) seen.add(id)
        frontier = next
      }
      const owner = this.request.projectId ?? this.requestSnapshot().projectId
      return { count: seen.size - 1, projects: [...projects], other: owner && String(owner) !== '0' ? [...projects].filter(id => id !== String(owner)) : [] }
    },
    isFund() { return this.request?.resourceType === 'BILLING_POLICY' && this.requestSnapshot().kind === 'FUND' },
    historyOnly() {
      return this.isSystemSetting || this.isFund || ['RULE_PROJECT_BINDING', 'LIST_RECORD_BATCH', 'TRANSFER_PLAN'].includes(this.request?.resourceType)
    },
    isSystemSetting() {
      return this.request?.resourceType === 'SYSTEM_SETTING'
    },
    diff() {
      return this.detail.diff || { fields: [] }
    },
    changedFields() {
      return (this.diff.fields || []).filter(field => field.changed)
    },
    filteredChangedFields() {
      const query = this.fieldQuery.trim().toLowerCase()
      return this.changedFields.filter(field => !query || String(field.key || '').toLowerCase().includes(query))
    },
    visibleChangedFields() {
      return this.filteredChangedFields.slice((this.fieldPage - 1) * this.tablePageSize, this.fieldPage * this.tablePageSize)
    },
    compareOptions() {
      const currentLabel = this.request && this.request.status === 'EDITING'
        ? '当前审批（编辑中草稿）'
        : '当前审批（冻结快照）'
      return [
        ...((this.detail.versions || []).some(version => String(version.id) === String(this.request?.baseVersionId)) ? [] : [
          { label: this.request?.baseVersionId || this.request?.action !== 'CREATE' ? '基准快照不可用' : '空配置（新资源）', value: 'EMPTY' },
        ]),
        ...(this.detail.versions || []).map(version => ({
          label: this.governanceVersionLabel(version),
          value: `VERSION:${version.id}`
        })),
        { label: currentLabel, value: 'CURRENT' }
      ]
    },
    compareOriginal() {
      return this.comparisonSnapshot(this.compareLeftKey)
    },
    compareModified() {
      return this.comparisonSnapshot(this.compareRightKey)
    },
    compareLeftLabel() {
      return this.comparisonLabel(this.compareLeftKey)
    },
    compareRightLabel() {
      return this.comparisonLabel(this.compareRightKey)
    },
    missingComparisonBase() {
      return Boolean((this.request?.baseVersionId || this.request?.action !== 'CREATE') && [this.compareLeftKey, this.compareRightKey].includes('EMPTY'))
    },
    compareStatusLabel() {
      if (this.missingComparisonBase) return '基准快照不可用，无法核对完整差异'
      return this.prettySnapshot(this.compareOriginal) ===
        this.prettySnapshot(this.compareModified)
        ? '内容一致'
        : '内容有差异'
    },
    businessRuleComparison() {
      if (!this.request || this.request.resourceType !== 'RULE') return null
      const leftType = this.parseSnapshot(this.compareOriginal).modelType
      const rightType = this.parseSnapshot(this.compareModified).modelType
      if (leftType && rightType && leftType !== rightType) return null
      const modelType = this.ruleModelType()
      if (!modelType) return null
      return {
        modelType,
        leftVersion: this.ruleComparisonVersion(this.compareLeftKey, modelType),
        rightVersion: this.ruleComparisonVersion(this.compareRightKey, modelType)
      }
    },
    isRequestComparison() {
      const base = (this.detail.versions || []).find(version =>
        String(version.id) === String(this.request?.baseVersionId)
      )
      return this.compareRightKey === 'CURRENT' &&
        (base ? this.compareLeftKey === `VERSION:${base.id}` : this.compareLeftKey === 'EMPTY')
    },
    hasLiveLineage() {
      return !!(this.lineageNodeType && this.lineageNodeId && hasPermission('lineage:view'))
    },
    approvalLineage() {
      // 待创建资源没有生产 ID。仅展示本张审批单已返回的依赖，不向生产目录查询临时节点。
      if (this.hasLiveLineage || !this.request || !this.detail.dependencies?.length) return null
      const root = { id: 'APPROVAL:' + this.request.id, type: this.request.resourceType,
        code: this.request.requestNo, label: this.resourceTitle }
      const nodes = new Map([[root.id, root]])
      const edges = []
      for (const dep of this.detail.dependencies) {
        if (!dep.targetResourceType || dep.targetResourceId == null) continue
        const id = [dep.targetResourceType, dep.targetResourceId, dep.targetVersionId ?? ''].join(':')
        if (nodes.has(id)) continue
        nodes.set(id, { id, type: dep.displayResourceType || dep.targetResourceType, refId: dep.targetResourceId,
          label: dep.resourceName || dep.fieldName || this.resourceTypeLabel(dep.targetResourceType),
          code: dep.resourceCode || dep.fieldCode || String(dep.targetResourceId),
          versionLabel: dep.targetVersionNo == null ? '' : 'v' + dep.targetVersionNo })
        edges.push({ from: id, to: root.id, label: dep.relationType || '依赖' })
      }
      return edges.length ? { startNode: root, nodes: [...nodes.values()], edges } : null
    },
    lineageNodeType() {
      const type = this.request && this.request.resourceType
      return {
        PROJECT: 'PROJECT',
        VARIABLE: 'VARIABLE',
        DATA_OBJECT: 'DATA_OBJECT',
        RULE: 'RULE',
        RULE_PROJECT_BINDING: 'RULE',
        FUNCTION: 'FUNCTION',
        SFTP: 'SFTP',
        MODEL: 'MODEL',
        EXTERNAL_API: 'API',
        DATABASE: 'DB',
        LIST_LIBRARY: 'LIST',
        LIST_RECORD_BATCH: 'LIST',
        EXTERNAL_DATASOURCE: 'DATASOURCE'
      }[type] || ''
    },
    lineageNodeId() {
      if (!this.request) return ''
      const snapshot = this.requestSnapshot()
      if (this.request.resourceType === 'RULE_PROJECT_BINDING') {
        return snapshot.definitionId || ''
      }
      if (this.request.resourceType === 'LIST_RECORD_BATCH') {
        return snapshot.listId || this.request.resourceId
      }
      return this.request.resourceId
    },
    resourceTitle() {
      if (!this.request) return '审批详情'
      const value = this.requestSnapshot()
      if (this.request.resourceType === 'BILLING_POLICY') {
        if (value.kind === 'FUND') return [value.name, value.sum + ' 元', value.ref].join(' · ')
        return value.name || '账单策略'
      }
      if (this.request.resourceType === 'PYTHON_ENVIRONMENT') return value.name || value.environmentName || 'Python 环境版本'
      if (this.request.resourceType === 'TRANSFER_PLAN') return value.planName || '离线导入方案'
      if (this.isSystemSetting && value.settingName) return `系统配置 · ${value.settingName}`
      if (
        this.request.resourceType === 'RULE_PROJECT_BINDING' &&
        value.definitionId &&
        value.projectId
      ) {
        const action = this.request.action === 'DELETE' ? '移出' : '加入'
        const rule = value.ruleName
          ? `“${value.ruleName}”`
          : `#${value.definitionId}`
        const project = value.projectName
          ? `“${value.projectName}”`
          : `#${value.projectId}`
        return `将规则${rule}${action}项目${project}`
      }
      if (
        this.request.resourceType === 'LIST_RECORD_BATCH' &&
        value.batchId
      ) {
        const count = (value.addCount || 0) +
          (value.updateCount || 0) + (value.deleteCount || 0)
        return `${value.listName || '名单'} · ${count} 条内容变更`
      }
      return value.ruleName || value.modelName || value.funcName ||
        value.apiName || value.datasourceName || value.varLabel ||
        value.objectLabel || value.experimentName || value.listName ||
        value.validationName || value.billingName || value.projectName ||
        `${this.resourceTypeLabel(this.request.resourceType)} #${this.request.resourceId}`
    },
    preflightReport() { return this.parseReport(this.request?.validationReportJson) },
    preflightErrors() { return this.preflightReport.errors || [] },
    preflightStatusLabel() {
      if (this.preflightErrors.length) return `${this.preflightErrors.length} 个冲突`
      if (this.preflightReport.valid === true) return '上次预检通过'
      if (this.preflightReport.valid === false) return '预检未通过'
      return '尚未预检'
    },
    canManageDraft() { return canManageDraft(this.request) },
    pythonPublication() { return isPythonPublication(this.request) },
    availableActions() {
      const actions = this.request ? approvalActions(this.request) : []
      if (!this.pythonPublication) return actions
      if (['QUEUED','PREPARING','READY'].includes(this.rolloutState)) return actions.filter(action => action.key !== 'approve')
      if (this.rolloutState === 'FAILED') return actions.map(action => action.key === 'approve' ? { ...action, title: '重试候选预热' } : action)
      return actions
    },
    pendingNewContent() { return this.request?.status === 'PENDING' && isNewContentRequest(this.request) },
    changeHighlights() {
      const descriptions = {
        modelJson: '规则设计', content: '规则内容', scriptMode: '脚本模式', script: '规则脚本',
        groups: '分组策略', inputFields: '输入字段', outputFields: '输出字段', validationQuery: '校验 SQL',
        inputFieldsJson: '输入字段', outputFieldsJson: '输出字段',
        maxPoolSize: '最大连接数', minIdle: '最小空闲连接数', connectionTimeoutMs: '连接超时',
      }
      const labels = new Set()
      for (const item of this.changedFields) {
        const path = String(item.key || '').replace(/^\$\./, '').replace(/\[\d+\]/g, '').split('.')
        const key = path[0] === 'content' && path.length > 1 ? path[1] : path[0]
        if (!key || /^(?:id|compileTime|createTime|updateTime|updateBy|createBy|compiledScript|compileStatus|lockVersion|_ruleRevisionId)$/.test(path.at(-1))) continue
        const label = Object.hasOwn(descriptions, key) ? descriptions[key] : resourceFieldLabel(key)
        if (label !== key) labels.add(label)
        else if (/[\u4e00-\u9fff]/.test(item.label || '')) labels.add(item.label)
      }
      return [...labels].slice(0, 4).join('、') || '请展开字段明细核对变更'
    },
    releaseExplanation() {
      const changed = this.changedFields.length
      const dependencies = (this.detail.dependencies || []).length
      const status = this.request && this.request.status
      return [
        {
          label: '本次动作',
          value: this.request ? this.actionLabel(this.request.action) : '—',
          detail: this.resourceTitle,
        },
        {
          label: '配置变化',
          value: changed ? `${changed} 项字段变化` : '快照未发现字段差异',
          detail: changed ? this.changeHighlights : '可能是新资源或结构化内容未展开',
        },
        {
          label: '上游依赖',
          value: dependencies ? `${dependencies} 个依赖` : '无外部依赖',
          detail: this.preflightErrors.length ? `${this.preflightErrors.length} 个阻断问题待处理` : `${this.preflightStatusLabel}；提交时重新检查`,
        },
        {
          label: '生效条件',
          value: ['PENDING', 'EDITING'].includes(status)
            ? this.request?.publishMode === 'NEW_FIXED' ? '审批通过后独立发布' : '审批通过后生效'
            : this.statusLabel(status),
          detail: this.request?.publishMode === 'SET_LATEST'
            ? '审批通过后切换生产最新版并更新下游引用，固定版本和历史修订保留'
            : this.request?.publishMode === 'NEW_FIXED'
            ? '新增业务版本，保留当前最新版。跟随最新版的引用继续使用原版本。'
            : isOverwrite(this.request)
            ? `覆盖目标记录 #${this.request.expectedTargetSnapshotId || this.request.sourceVersionId}。${overwriteImpact()}`
            : this.request?.publishMode === 'NEW' ? '审批通过后新增业务版本并设为最新版，其他版本的草稿和审批继续保留'
            : '审批通过后按所选发布方式生效，历史快照和变更记录保留',
        },
      ]
    }
  },
  created() {
    this.loadDetail()
  },
  activated() {
    if (this.request && String(this.route.params.id) === String(this.request.id)) this.loadDetail()
  },
  watch: { detail() { this.fieldPage = 1 }, fieldQuery() { this.fieldPage = 1 } },
  methods: {
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    dependencyReferenceLabel(dependency) {
      const path = dependency && dependency.referencePath
      const scriptOffset = path && path.match(/@([0-9]+)$/)?.[1]
      const cleanPath = path ? path.replace(/@[0-9]+$/, '') : path
      const segments = this.referencePathSegments(cleanPath)
      if (!segments.length) return path || '—'

      const labels = []
      segments.forEach((segment, index) => {
        if (/^\d+$/.test(segment)) {
          const collection = labels.pop() || '项目'
          const item = this.resolveDependencyReference(
            segments.slice(0, index + 1)
          )
          const itemLabel = this.referenceItemLabel(item)
          labels.push(`${collection} ${Number(segment) + 1}${itemLabel ? `（${itemLabel}）` : ''}`)
          return
        }
        labels.push(this.referenceSegmentLabel(segment))
      })

      const value = this.resolveDependencyReference(segments)
      const suffix = value === undefined
        ? ''
        : ` = ${this.formatDependencyValue(value)}`
      const scriptPosition = scriptOffset
        ? ` · ${this.scriptPositionLabel(value, scriptOffset)}`
        : ''
      return `${labels.join(' · ')}${scriptPosition}${suffix}`
    },
    scriptPositionLabel(source, offset) {
      if (typeof source !== 'string') return `脚本字符 ${offset}`
      const position = Math.max(0, Math.min(Number(offset), source.length))
      const before = source.slice(0, position)
      const line = before.split('\n').length
      const column = position - before.lastIndexOf('\n')
      return `脚本第 ${line} 行第 ${column} 列`
    },
    dependencyStatusLabel(status) {
      return {
        RESOLVED: '已就绪',
        INACTIVE: '未发布/已停用',
        MISSING: '资源缺失',
        VERSION_MISSING: '版本缺失',
        VERSION_UNAVAILABLE: '版本不可用',
        TYPE_MISMATCH: '类型不匹配',
        SELF_REFERENCE: '自引用',
      }[status] || status || '待确认'
    },
    dependencyStatusType(status) {
      return status === 'RESOLVED'
        ? 'success'
        : ['INACTIVE', 'MISSING', 'VERSION_MISSING', 'VERSION_UNAVAILABLE', 'TYPE_MISMATCH', 'SELF_REFERENCE'].includes(status)
          ? 'danger'
          : 'warning'
    },
    dependencyNextAction(dependency) {
      if (!dependency || dependency.resolutionStatus === 'RESOLVED') return '无需处理；审批时固定使用该版本'
      if (dependency.issueMessage) return dependency.issueMessage
      return {
        INACTIVE: '先发布并启用上游资源，再重新预检',
        MISSING: '检查上游资源是否已删除或引用 ID 是否正确',
        VERSION_MISSING: '恢复上游生效版本后重新预检',
        VERSION_UNAVAILABLE: '重新选择可用的已发布版本',
        TYPE_MISMATCH: '修正引用类型后重新保存配置',
        SELF_REFERENCE: '移除对当前资源的引用',
      }[dependency.resolutionStatus] || '修复依赖后重新执行预检'
    },
    goBack() {
      if (window.history.state?.back) return this.navigation.back()
      const projectId = normalizeProjectId(this.route.query?.projectId)
      return this.navigation.replace({ path: '/approval', query: projectId ? { projectId } : {} })
    },
    async openRuleDesign() {
      const response = await listRuleRevisions(this.request.resourceId)
      const revisions = response.data || []
      const terminal = ['CONFLICT', 'REJECTED', 'CANCELLED']
        .includes(this.request.status)
      const bound = revisions.find(revision =>
        revision.governanceRequestId === this.request.id
      )
      const revision = terminal
        ? revisions.find(item => item.state === 'DRAFT') || bound
        : bound || revisions.find(item => item.state === 'REVIEW')
      const routeName = resolveDesignerRouteName(
        this.requestSnapshot().modelType
      )
      if (!revision || !routeName) {
        ElMessage.error('未找到可打开的规则修订')
        return
      }
      await this.navigation.push({
        name: routeName,
        params: { id: String(this.request.resourceId) },
        query: {
          sourceType: 'REVISION',
          sourceId: String(revision.id)
        }
      })
    },
    async loadDetail() {
      const sequence = ++this.detailSequence
      if (String(this.request?.id) !== String(this.route.params.id)) {
        this.impactGraph = null
        this.detail = {}
      }
      this.loading = true
      try {
        const response = await getGovernanceRequest(this.route.params.id)
        if (sequence !== this.detailSequence) return
        this.detail = response.data || {}
        const base = (this.detail.versions || []).find(version =>
          String(version.id) === String(this.detail.request?.baseVersionId)
        )
        this.compareLeftKey = base ? `VERSION:${base.id}` : 'EMPTY'
        this.compareRightKey = 'CURRENT'
        this.fieldPanels = []
      } finally {
        if (sequence === this.detailSequence) this.loading = false
      }
    },
    async runPreflight() {
      const response = await preflightGovernanceRequest(this.request.id)
      const report = response.data || {}
      if (report.valid) {
        ElMessage.success('依赖预检通过')
      } else {
        ElMessage.warning(`发现 ${(report.errors || []).length} 个阻断问题`)
      }
      await this.loadDetail()
    },
    actionCompleted(action, updated) {
      if (String(this.route.params.id) !== String(this.request.id)) return
      if (updated?.status) this.detail.request = { ...this.request, ...updated }
      if (action === 'approve' && updated?.status === 'PENDING') { this.$nextTick(() => this.$refs.pythonRollout?.load()); return }
      if (action === 'submit') return this.loadDetail()
      this.goBack()
    },
    async restoreVersion(version) {
      if (version.deleted || this.historyOnly) return
      const mode = this.request.resourceType === 'BILLING_POLICY' ? 'NEW' : await chooseVersionRestore(version.versionNo)
      if (!mode) return
      const response = await restoreGovernanceVersion(
        this.request.resourceType,
        this.request.resourceId,
        version.id, mode
      )
      ElMessage.success('已生成历史恢复草稿')
      const projectId = normalizeProjectId(this.route.query && this.route.query.projectId)
      this.navigation.push({
        path: `/approval/${response.data.id}`,
        query: projectId
          ? { projectId }
          : {},
      })
    },
    compareGovernanceVersion(version) {
      this.compareLeftKey = `VERSION:${version.id}`
      this.compareRightKey = 'CURRENT'
    },
    viewGovernanceVersion(version) {
      this.versionPreviewTitle = this.governanceVersionLabel(version)
      this.versionPreviewRecord = this.request.resourceType === 'EXTERNAL_API' ? version : null
      this.versionPreviewSnapshot = version.snapshotJson || ''
      this.versionPreviewVisible = true
    },
    apiPreviewVersion(key) {
      if (this.request?.resourceType !== 'EXTERNAL_API') return null
      if (key === 'CURRENT') return this.request
      return (this.detail.versions || []).find(row => key === `VERSION:${row.id}`) || null
    },
    comparisonSnapshot(key) {
      if (key === 'EMPTY') return '{}'
      if (key === 'CURRENT') {
        return this.request
          ? this.request.submittedSnapshotJson ||
              this.request.draftSnapshotJson || '{}'
          : '{}'
      }
      const id = String(key || '').replace('VERSION:', '')
      const version = (this.detail.versions || []).find(item => String(item.id) === id)
      return version ? version.snapshotJson || '{}' : '{}'
    },
    comparisonLabel(key) {
      const option = this.compareOptions.find(item => item.value === key)
      return option ? option.label : '空配置'
    },
    governanceVersionLabel(version) {
      return `历史生效 V${version.versionNo}${version.revisionNo != null ? ` · 修订 ${version.revisionNo}` : ''}`
    },
    parseSnapshot(snapshot) {
      if (!snapshot) return {}
      if (typeof snapshot === 'object') return snapshot
      try {
        const parsed = parseMetadataResponse(snapshot)
        return parsed && typeof parsed === 'object' ? parsed : {}
      } catch (error) {
        return {}
      }
    },
    ruleModelType() {
      const current = this.parseSnapshot(this.comparisonSnapshot('CURRENT'))
      if (current.modelType) return current.modelType
      for (const version of this.detail.versions || []) {
        const modelType = this.parseSnapshot(version.snapshotJson).modelType
        if (modelType) return modelType
      }
      return ''
    },
    ruleModelJson(snapshot, modelType) {
      const value = this.parseSnapshot(snapshot)
      const content = value.content && typeof value.content === 'object'
        ? value.content
        : this.parseSnapshot(value.content)
      const model = content.modelJson !== undefined
        ? content.modelJson
        : value.modelJson
      if (model !== undefined && model !== null && model !== '') {
        return typeof model === 'string' ? model : JSON.stringify(model)
      }
      if (modelType === 'SCRIPT' && value.script) {
        return JSON.stringify({ script: value.script })
      }
      return '{}'
    },
    ruleComparisonVersion(key, modelType) {
      const snapshot = this.comparisonSnapshot(key)
      const versionId = String(key || '').replace('VERSION:', '')
      const source = (this.detail.versions || []).find(item => String(item.id) === versionId)
      const current = key === 'CURRENT'
      return {
        version: source ? source.versionNo : '',
        versionLabel: current
          ? this.comparisonLabel(key)
          : source
            ? this.governanceVersionLabel(source)
            : '空配置',
        publishTime: source && source.createTime,
        publishBy: source && source.createBy,
        changeLog: source && source.changeSummary,
        modelJson: this.ruleModelJson(snapshot, modelType)
      }
    },
    prettySnapshot: formatSnapshotJson,
    requestSnapshot() {
      const text = this.request.submittedSnapshotJson || this.request.draftSnapshotJson
      try {
        return text ? parseMetadataResponse(text) || {} : {}
      } catch (error) {
        return {}
      }
    },
    referencePathSegments(path) {
      if (!path || typeof path !== 'string') return []
      return path
        .replace(/^\$\.?/, '')
        .replace(/\[['"]([^'"]+)['"]\]/g, '.$1')
        .replace(/\[([A-Za-z_$][\w$-]*)\]/g, '.$1')
        .replace(/\[(\d+)\]/g, '.$1')
        .split('.')
        .filter(Boolean)
    },
    resolveDependencyReference(pathOrSegments) {
      const segments = Array.isArray(pathOrSegments)
        ? pathOrSegments
        : this.referencePathSegments(pathOrSegments)
      let value = this.requestSnapshot()
      for (const segment of segments) {
        if (value === null || value === undefined || segment === '*') return undefined
        if (segment === 'json' && typeof value === 'string') {
          try { value = JSON.parse(value) } catch { return undefined }
          continue
        }
        value = Array.isArray(value)
          ? value[Number(segment)]
          : value[segment]
      }
      return value
    },
    referenceSegmentLabel(segment) {
      return {
        '*': '任意项',
        fields: '字段',
        options: '选项',
        projectId: '项目 ID',
        parentFieldId: '父字段 ID',
        targetRefId: '目标 ID',
        refId: '引用 ID',
        varId: '变量 ID',
        refVariableId: '引用变量 ID',
        refModelId: '引用模型 ID',
        refObjectId: '引用对象 ID',
        variableId: '变量 ID',
        modelId: '模型 ID',
        datasourceId: '数据源 ID',
        apiConfigId: '接口 ID',
        definitionId: '规则 ID',
        functionId: '函数 ID',
        listId: '名单 ID',
        objectId: '对象 ID',
        requestObjectId: '请求对象 ID',
        responseObjectId: '响应对象 ID',
      }[segment] || segment
    },
    referenceItemLabel(value) {
      if (!value || typeof value !== 'object' || Array.isArray(value)) return ''
      return value.varLabel || value.fieldLabel || value.label ||
        value.name || value.ruleName || value.varCode || value.fieldName || value.code || ''
    },
    formatDependencyValue(value) {
      if (value === null) return '空值'
      if (typeof value === 'object') {
        try {
          return JSON.stringify(value)
        } catch (error) {
          return String(value)
        }
      }
      return String(value)
    },
    parseReport(text) {
      try {
        const report = text ? JSON.parse(text) : null
        return report && typeof report === 'object' && !Array.isArray(report) ? report : {}
      } catch (error) {
        return {}
      }
    },
    fieldLanguage(field, side) {
      const value = field[side]
      if (!isExternalResource(this.request?.resourceType) || field.sensitive || value == null || value === '') return ''
      if (typeof value === 'string' && /(?:^|\.)(requestScript|responseScript|tokenResponseScript)$/.test(field.key)) return 'ql'
      return typeof value === 'object' || /^\s*[[{]/.test(value) ? 'json' : ''
    },
    displayValue(value, sensitive) {
      if (sensitive) {
        return value || '未配置'
      }
      if (value === null || value === undefined || value === '') return '—'
      return typeof value === 'object'
        ? JSON.stringify(value, null, 2)
        : String(value)
    },
    resourceTypeLabel(type) {
      return {
        VARIABLE: '字段',
        CONSTANT: '常量',
        DATA_OBJECT: '数据对象',
        OBJECT: '数据对象',
        MODEL: '模型',
        PYTHON_ENVIRONMENT: 'Python 环境',
        MODEL_OUTPUT: '模型输出',
        API: '外数 API',
        EXTERNAL_DATASOURCE: '外数源',
        EXTERNAL_API: '外数 API',
        DATABASE: '数据库',
        SFTP: 'SFTP',
        DB: '数据库',
        FUNCTION: '函数',
        RULE: '规则',
        RULE_PROJECT_BINDING: '项目规则关联',
        LIST_LIBRARY: '名单库',
        LIST: '名单库',
        LIST_RECORD_BATCH: '名单内容批次',
        FIELD_VALIDATION: '字段校验',
        BILLING_POLICY: '账单策略',
        BILLING_CONFIG: '计费配置',
        SYSTEM_SETTING: '系统配置',
        EXPERIMENT: '分流', TRANSFER_PLAN: '迁移方案',
        PROJECT: '项目'
      }[type] || type
    },
    actionLabel(action) {
      return {
        CREATE: '新增',
        UPDATE: '修改',
        ENABLE: '启用',
        DISABLE: '停用',
        DELETE: '删除',
        RESTORE: '恢复版本'
      }[action] || action
    },
    statusLabel(status) {
      return {
        EDITING: '草稿',
        PENDING: '审批中',
        APPROVED: '已通过',
        REJECTED: '已驳回',
        CONFLICT: '审批冲突',
        CANCELLED: '已取消'
      }[status] || status
    },
    statusType(status) {
      return {
        EDITING: 'info',
        PENDING: 'warning',
        APPROVED: 'success',
        REJECTED: 'danger',
        CONFLICT: 'danger',
        CANCELLED: 'info'
      }[status] || 'info'
    },
    changeLabel(type) {
      return {
        ADDED: '新增',
        REMOVED: '删除',
        MODIFIED: '修改'
      }[type] || '变化'
    },
    eventLabel(action) {
      return {
        CREATE_DRAFT: '创建草稿',
        SAVE_DRAFT: '保存草稿',
        SUBMIT: '提交审批',
        APPROVE: '审批通过并生效',
        REJECT: '审批驳回',
        CANCEL: '取消申请',
        CONFLICT: '依赖冲突'
      }[action] || action
    },
    formatTime(value) {
      return value ? String(value).replace('T', ' ').slice(0, 19) : '—'
    }
  }
}
</script>

<style scoped>
.review-scope { display: flex; flex-wrap: wrap; gap: 6px 18px; margin-bottom: 12px; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.review-scope strong { color: var(--tianshu-text-primary); }
.review-impact { margin: 12px 0 0; line-height: 1.65; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.review-impact strong { color: var(--el-color-warning); }
.release-explanation { margin-bottom: 16px; padding: 20px; }
.release-explanation .section-heading { padding: 0; }
.release-explanation-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.release-explanation-item { display: grid; min-height: 86px; gap: 5px; padding: 12px; background: var(--tianshu-bg-muted); border: 1px solid var(--tianshu-border-subtle); border-radius: 5px; }
.release-explanation-item > span { color: var(--tianshu-text-tertiary); font-size: 12px; }
.release-explanation-item strong { color: var(--tianshu-text-primary); font-size: 14px; }
.release-explanation-item small { color: var(--tianshu-text-secondary); line-height: 1.45; }
@media (max-width: 1000px) { .release-explanation-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
.release-explanation-item, .overview-grid article { min-width: 0; overflow-wrap: anywhere; }
@media (max-width: 479px) { .release-explanation-grid { grid-template-columns: 1fr; } }
.approval-detail-page {
  color: var(--tianshu-text-primary);
}

.detail-header {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 0 0 16px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}

.header-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 24px;
}

.request-number,
.section-kicker {
  color: var(--el-color-primary);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.1em;
}

.header-main h1 {
  margin: 5px 0 10px;
  font-size: 28px;
  letter-spacing: -0.035em;
}

.header-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.header-meta span {
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}

.detail-content > .el-alert { margin-bottom: 16px; }
.detail-content {
  padding: 16px 0 32px;
}

.overview-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.overview-grid article {
  display: flex;
  min-height: 88px;
  flex-direction: column;
  justify-content: center;
  padding: 17px 20px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  background: var(--tianshu-bg-surface);
}

.overview-grid span {
  margin-bottom: 8px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}

.overview-grid strong {
  font-size: 16px;
}

.overview-grid .danger {
  color: var(--tianshu-danger-text);
}

.terminal-notice {
  display: flex;
  flex-direction: column;
  gap: 5px;
  margin-bottom: 16px;
  padding: 15px 18px;
  border: 1px solid var(--tianshu-danger-border);
  border-left: 4px solid var(--tianshu-danger-text);
  border-radius: 9px;
  background: var(--tianshu-danger-bg);
}

.terminal-notice span {
  color: var(--tianshu-danger-text);
  font-size: 13px;
}

.content-card {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  background: var(--tianshu-bg-surface);
  box-shadow: 0 1px 3px var(--tianshu-shadow-color);
}

.diff-section {
  margin-bottom: 16px;
  padding: 22px;
}

.section-heading {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20px;
  margin-bottom: 18px;
}

.section-heading.compact {
  align-items: center;
  padding: 20px 20px 0;
}

.section-heading h2 {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin: 4px 0 0;
  font-size: 19px;
}

.section-heading > span {
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}

.diff-summary {
  display: inline-flex;
  align-items: center;
  padding: 3px 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 999px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 400;
  line-height: 1.4;
}

.version-selector-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr);
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.version-selector-row .el-select {
  width: 100%;
  min-width: 0;
}

.version-selector-operator {
  color: var(--tianshu-text-secondary);
  font-size: 13px;
  white-space: nowrap;
}

.business-diff-panel {
  margin-bottom: 24px;
  padding: 16px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-soft);
}

.business-diff-heading {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 12px;
}

.business-diff-heading h3 {
  margin: 4px 0 0;
  color: var(--tianshu-text-primary);
  font-size: 16px;
}

.business-diff-heading > span {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}

.technical-diff-heading {
  margin: 4px 0 10px;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
  font-weight: 600;
}

.dependency-details {
  margin-top: 12px;
}

.dependency-details-title {
  margin-bottom: 8px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 600;
}

.dependency-resource-cell,
.dependency-version-cell,
.dependency-reference {
  display: flex;
  max-width: 100%;
  min-width: 0;
  flex-direction: column;
  gap: 2px;
}

.dependency-resource-cell span,
.dependency-version-cell span,
.dependency-reference small {
  overflow: hidden;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.approval-version-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}

.diff-list {
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.diff-list-toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; color: var(--el-text-color-secondary); font-size: 12px; }
.diff-list-toolbar .el-input { width: 300px; margin-left: auto; }

.diff-row {
  overflow: hidden;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 9px;
}

.diff-row > header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-bg-soft);
}

.diff-row code {
  flex: 1;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}

.change-badge,
.sensitive-badge {
  padding: 3px 7px;
  border-radius: 5px;
  background: var(--tianshu-warning-bg);
  color: var(--tianshu-warning-text);
  font-size: 11px;
  font-weight: 700;
}

.is-added .change-badge {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}

.is-removed .change-badge {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}

.sensitive-badge {
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-secondary);
}

.diff-values {
  display: grid;
  grid-template-columns: 1fr 1fr;
}

.diff-values pre {
  min-height: 44px;
  margin: 0;
  padding: 12px 14px;
  overflow: auto;
  color: var(--tianshu-text-primary);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
}

.diff-values pre:first-child {
  border-right: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-danger-bg);
}

.diff-values pre:last-child {
  background: var(--tianshu-success-bg);
}

.no-diff,
.table-empty {
  padding: 32px;
  color: var(--tianshu-text-tertiary);
  text-align: center;
}

.two-column-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.25fr) minmax(360px, 0.75fr);
  gap: 16px;
  margin-bottom: 16px;
  align-items: start;
}

.resizable-detail-card {
  display: flex;
  min-height: 0;
  flex-direction: column;
  overflow: hidden;
}

.resizable-detail-card__body {
  min-height: 0;
  flex: 1;
  overflow: auto;
}

.dependency-body {
  display: flex;
  flex-direction: column;
}

.dependency-body > * { flex-shrink: 0; }
.dependency-body > .lineage-page { flex-grow: 1; }

.resizable-detail-card > .editor-height-handle {
  flex: 0 0 auto;
  border-top: 1px solid var(--tianshu-border-subtle);
}

.issue-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 0 20px 20px;
}

.issue-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 11px 13px;
  border-left: 3px solid var(--tianshu-danger-text);
  background: var(--tianshu-danger-bg);
}

.issue-item strong {
  color: var(--tianshu-danger-text);
  font-size: 13px;
}

.issue-message,
.issue-context,
.issue-next-action {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  line-height: 1.5;
}

.issue-next-action {
  color: var(--tianshu-danger-text);
  font-weight: 600;
}

.issue-item code {
  color: var(--tianshu-danger-text);
  font-size: 11px;
}

.timeline {
  margin: 0;
  padding: 4px 22px 22px 40px;
  list-style: none;
}

.timeline li {
  position: relative;
  padding: 0 0 20px 18px;
  border-left: 1px solid var(--tianshu-border-subtle);
}

.timeline li:last-child {
  padding-bottom: 0;
  border-left-color: transparent;
}

.timeline-dot {
  position: absolute;
  top: 3px;
  left: -5px;
  width: 9px;
  height: 9px;
  border: 2px solid var(--tianshu-bg-surface);
  border-radius: 50%;
  background: var(--el-color-primary);
  box-shadow: 0 0 0 1px var(--tianshu-primary-text);
}

.timeline p {
  margin: 5px 0;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}

.timeline small {
  color: var(--tianshu-text-tertiary);
}

.versions-card {
  margin-bottom: 16px;
  overflow: hidden;
}

.version-preview {
  max-height: 560px;
  margin: 0;
  padding: 14px;
  overflow: auto;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  background: var(--tianshu-bg-soft);
  font: 12px/1.6 ui-monospace, SFMono-Regular, Menlo, monospace;
  white-space: pre-wrap;
}

@media (max-width: 1000px) {
  .header-main {
    align-items: flex-start;
    flex-direction: column;
  }

  .overview-grid {
    grid-template-columns: 1fr 1fr;
  }

  .two-column-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 680px) {
  .detail-content {
    padding-right: 14px;
    padding-left: 14px;
  }

  .detail-header {
    flex-direction: column;
  }

  .header-main {
    width: 100%;
  }

  .overview-grid {
    gap: 8px;
    margin-bottom: 12px;
  }

  .overview-grid article {
    padding: 9px 12px;
    min-height: 64px;
  }

  .overview-grid span { margin-bottom: 4px; }
  .overview-grid strong { font-size: 14px; }

  .diff-values {
    grid-template-columns: 1fr;
  }

  .version-selector-row {
    grid-template-columns: 1fr;
  }

  .version-selector-operator {
    justify-self: start;
  }

  .diff-values pre:first-child {
    border-right: 0;
    border-bottom: 1px solid var(--tianshu-border-subtle);
  }
}
</style>
