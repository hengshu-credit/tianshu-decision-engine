import { listRuleRevisions } from '@/api/definition'
import * as definitionApi from '@/api/definition'
import RuleDesignerStatus from '@/components/rule/RuleDesignerStatus.vue'
import RuleDesignerDialogs from '@/components/rule/RuleDesignerDialogs.vue'
import {
  clearDraftRecovery,
  createDraftFingerprint,
} from '@/utils/ruleDesignerDraft'
import { registerDesignerLeaveGuard } from '@/utils/designerLeaveGuard'
import { hasPermission } from '@/security/permissionState'
import { graphIssueTarget, validationPathLabel, validationRepairHint } from '@/utils/validationIssueLocation'
import { revisionTestSource, previewTestSource } from '@/utils/ruleTestExecutionSource'

function unwrap(response) {
  return response && response.data !== undefined ? response.data : response
}

function isSourceId(value) {
  return /^[1-9]\d*$/.test(String(value || ''))
}

function sourceKey(source) {
  return source ? `${source.sourceType}:${source.sourceId}` : ''
}

const REVISION_STATE_LABELS = {
  DRAFT: '待修改',
  REVIEW: '评审中',
  REJECTED: '已驳回',
  APPROVED: '已批准',
  PUBLISHED: '已发布',
  OFFLINE: '已下线',
  DELETED: '已删除',
}

function checkCurrentGraph(designer) {
  if (typeof designer.createGraphValidationReport !== 'function') return true
  if (!designer.lf) return false
  const report = designer.createGraphValidationReport()
  if (report.valid) return true
  designer.designerValidationReport = { ...report, autoOpen: true }
  designer.designerActionState = 'CHECK_FAILED'
  return designer.designerValidationReport
}

/**
 * 九类设计器共享的版本读取、编辑保护、检查、编译、保存和送审流程。
 * 页面负责用 loadContent() 还原视图，用 serializeDesignerDraft() 返回可保存的完整模型字符串。
 * 初始化后调用 initializeDesignerDraftTracking() 建立比较基线，普通编辑只改内存。
 * viewRevision 是正在看的来源，draftRevision 是列表里找到的草稿，两者可能不同。
 */
export default {
  components: { RuleDesignerStatus, RuleDesignerDialogs },
  data() {
    return {
      draftRevision: null,
      viewRevision: null,
      viewExactRevisionId: '',
      draftGuardLoaded: false,
      draftGuardPromise: null,
      draftIssues: [],
      draftGuardError: null,
      draftGuardNeedsRefresh: false,
      draftGuardActive: true,
      draftGuardDefinitionId: null,
      draftGuardRouteKey: '',
      viewRefreshToken: 0,
      designerRevisions: [],
      designerVersions: [],
      designerSourcesLoading: false,
      designerActionState: 'CLEAN',
      designerBaselineFingerprint: '',
      designerCurrentFingerprint: '',
      designerCheckedFingerprint: '',
      designerValidationReport: null,
      designerCompileResult: null,
      designerRecoveryCandidate: null,
      designerDraftTrackingReady: false,
      designerCaptureQueued: false,
      designerRestoringRecovery: false,
      designerLeaveUnregister: null,
      designerLeaveApproved: false,
      designerBusy: false,
      designerCompilePollToken: 0,
      designerCompileTaskId: '',
      designerChoice: null,
      designerChoiceResolve: null,
      designerSaveRequest: null,
      designerReferencePreview: false,
    }
  },
  computed: {
    usesDesignerReferenceCatalog() { return true },
    designerLocalEditingAllowed() {
      return typeof this.loadDesignerReferenceCatalog !== 'function' || this.frozenReferenceCatalog?.localEditingAllowed === true
    },
    designerReadOnlyReason() {
      if (this.draftGuardError || !this.draftGuardLoaded) return ''
      if (this.referenceCatalogMode === 'UNAVAILABLE') return this.referenceCatalogError || '所选版本引用目录不可用，原配置保留，不会用当前目录替代。'
      if (!this.designerLocalEditingAllowed) return '该版本尚未建立可验证的本地引用。可查看和测试原版本；如需修改，请先通过离线迁移确认本地关联。'
      return ''
    },
    canEnterDesignerLivePreview() { return this.canEditDraft && this.referenceCatalogMode === 'FROZEN' },
    incomingValidationIssue() {
      const query = this.$route && this.$route.query || {}
      if (!query.validationPath || query.sourceType !== 'REVISION' || query.validationSourceId !== query.sourceId) return null
      if (query.validationLockVersion !== undefined && query.validationLockVersion !== '' && this.viewRevision &&
        String(this.viewRevision.lockVersion) !== String(query.validationLockVersion)) {
        return { path: '$', message: '校验后配置已变化，请返回生命周期重新校验', revisionId: query.sourceId, stale: true }
      }
      return { path: String(query.validationPath), message: String(query.validationMessage || ''), revisionId: query.sourceId }
    },
    /** 只接受成对的 REVISION 或 VERSION 与正整数 ID。保留字符串形式，避免大整数被舍入。 */
    requestedSource() {
      const query = this.$route?.query || {}
      const sourceType = query.sourceType
      if (!['REVISION', 'VERSION'].includes(sourceType) || !isSourceId(query.sourceId)) {
        return null
      }
      return { sourceType, sourceId: String(query.sourceId) }
    },
    viewRevisionLabel() {
      if (!this.viewRevision) return ''
      if (this.viewRevision.state === 'DELETED') return '草稿已删除，不可保存'
      if (this.viewRevision.sourceType === 'LEGACY_CONTENT') {
        return '当前设计内容'
      }
      const prefix = this.viewRevision.state === 'VERSION' ? '版本' : this.viewRevision.state === 'DRAFT' ? '草稿' : '修订'
      return `${prefix} ${this.viewRevision.revisionNo || ''}`.trim()
    },
    canEditDraft() {
      return (
        this.draftGuardLoaded && !this.draftGuardError && !!this.viewRevision && this.viewRevision.state !== 'DELETED' && hasPermission('rule:edit')
        && this.designerLocalEditingAllowed && this.referenceCatalogMode !== 'UNAVAILABLE'
      )
    },
    canForkViewRevision() {
      return this.designerLocalEditingAllowed && ['VERSION', 'APPROVED', 'PUBLISHED', 'OFFLINE', 'LEGACY'].includes(
        this.viewRevision?.state
      )
    },
    hasPendingDraft() {
      return this.draftRevision?.state === 'DRAFT'
    },
    selectedDesignerSource() {
      if (this.viewRevision?.state === 'VERSION') return `VERSION:${this.viewRevision.sourceId || this.viewRevision.id}`
      if (!this.viewRevision || !isSourceId(this.viewRevision.id)) return ''
      return `REVISION:${String(this.viewRevision.id)}`
    },
    designerSourceOptions() {
      const revisions = this.designerRevisions
        .filter((item) => item && isSourceId(item.id) && item.state !== 'DELETED')
        .map((item) => ({
          value: `REVISION:${String(item.id)}`,
          label: item.state === 'DRAFT' ? `草稿 · ${item.revisionNo || item.id}${item.updateTime ? ' / ' + item.updateTime : ''}` : `${REVISION_STATE_LABELS[item.state] || '已保存'} · ${item.revisionNo || item.id}`,
          group: 'REVISION',
          id: String(item.id), state: item.state, lockVersion: item.lockVersion,
          sourceLabel: item.sourceId ? `基于${item.sourceType === 'VERSION' ? '版本快照' : '修订'} ${item.sourceId}` : '',
        }))
      const versions = this.designerVersions
        .filter((item) => item && isSourceId(item.id))
        .map((item) => ({
          value: `VERSION:${String(item.id)}`,
          label: `生产 · ${item.version || '—'}${item.publishTime ? ' / ' + item.publishTime : ''}`,
          group: 'VERSION',
        }))

      if (this.viewRevision && !['LEGACY', 'DELETED'].includes(this.viewRevision.state)) {
        const selectedValue = this.selectedDesignerSource
        const group = selectedValue.startsWith('VERSION:') ? 'VERSION' : 'REVISION'
        const options = group === 'VERSION' ? versions : revisions
        if (selectedValue && !options.some((item) => item.value === selectedValue)) {
          options.push({
            value: selectedValue,
            label:
              group === 'VERSION'
                ? `生产 · ${this.viewRevision.revisionNo || '—'}${this.viewRevision.publishTime ? ' / ' + this.viewRevision.publishTime : ''}`
                : this.viewRevision.state === 'DRAFT'
                  ? `草稿 · ${this.viewRevision.revisionNo || this.viewRevision.id}${this.viewRevision.updateTime ? ' / ' + this.viewRevision.updateTime : ''}`
                  : `${REVISION_STATE_LABELS[this.viewRevision.state] || '生命周期'} · ${this.viewRevision.revisionNo || this.viewRevision.id}`,
            group,
          })
        }
      }
      return [...versions, ...revisions]
    },
    designerCanTest() {
      return this.draftGuardLoaded && !this.draftGuardError && !!this.viewRevision && this.viewRevision.state !== 'DELETED' && hasPermission('rule:edit')
        && this.referenceCatalogMode !== 'UNAVAILABLE' && !this.loadingVars
    },
    /**
     * 未保存的修改、当前依赖预览及本地引用的历史设计走 PREVIEW，
     * 其余从正在查看的修订推导测试来源。测试窗口和执行请求必须使用同一个来源。
     */
    designerTestExecutionSource() {
      const localHistoricalSource = this.frozenReferenceCatalog?.referenceNamespace === 'LOCAL'
        && this.viewRevision && !['DRAFT', 'LEGACY'].includes(this.viewRevision.state)
      if (this.designerHasUnsavedChanges || this.designerReferencePreview || localHistoricalSource) return previewTestSource(this.viewRevision, this.definitionId || this.$route?.params?.id)
      return revisionTestSource(this.viewRevision)
    },
    designerHasUnsavedChanges() {
      return (
        this.designerActionState === 'SAVING' ||
        (
        this.designerDraftTrackingReady &&
        Boolean(this.designerCurrentFingerprint) &&
        this.designerCurrentFingerprint !== this.designerBaselineFingerprint
        )
      )
    },
  },
  watch: {
    '$route.query'() {
      if (!this.draftGuardActive || !this.isOwnDesignerRoute()) return
      const routeKey = this.currentDesignerRouteKey()
      if (!routeKey || routeKey === this.draftGuardRouteKey) return
      this.draftGuardRouteKey = routeKey
      this.startViewedRevisionRefresh(true)
    },
  },
  created() {
    this.draftGuardDefinitionId = String(this.$route?.params?.id || '')
    this.draftGuardRouteKey = this.currentDesignerRouteKey()
    this.startViewedRevisionRefresh(false)
  },
  mounted() {
    if (typeof window === 'undefined') return
    window.addEventListener('keydown', this.handleDesignerSaveShortcut)
    window.addEventListener('beforeunload', this.handleDesignerBeforeUnload)
    this.registerDesignerLeaveProtection()
  },
  updated() {
    this.queueDesignerDraftCapture()
  },
  beforeUnmount() {
    this.resolveDesignerChoice({ action: 'cancel' })
    this.viewRefreshToken++
    this.designerCompilePollToken++
    if (typeof window !== 'undefined') {
      window.removeEventListener('keydown', this.handleDesignerSaveShortcut)
      window.removeEventListener('beforeunload', this.handleDesignerBeforeUnload)
    }
    if (this.designerLeaveUnregister) this.designerLeaveUnregister()
  },
  beforeRouteLeave(to, _from, next) {
    if (this.designerLeaveApproved) {
      this.designerLeaveApproved = false
      next()
      return
    }
    if (this.isOwnExpressionRoute(to)) {
      next()
      return
    }
    this.confirmDesignerLeave({ discardRecovery: true }).then((confirmed) => {
      if (confirmed) next()
      else next(false)
    })
  },
  activated() {
    this.draftGuardActive = true
    this.registerDesignerLeaveProtection()
    if (!this.draftGuardNeedsRefresh || !this.isOwnDesignerRoute()) return
    this.draftGuardNeedsRefresh = false
    this.startViewedRevisionRefresh(true)
  },
  deactivated() {
    this.draftGuardActive = false
    this.draftGuardNeedsRefresh = !this.isOwnExpressionRoute()
  },
  methods: {
    /**
     * 从冻结目录切到当前环境的可编辑引用。等待过程中若切换来源，放弃旧操作。
     * 未完成本地引用迁移时禁止替换目录，避免把包内 ID 误认成本地资源。
     */
    async enterDesignerLivePreview() {
      if (this.designerReferencePreview && this.loadingVars && this.referenceCatalogPromise) {
        const action = this.designerActionSnapshot()
        await this.referenceCatalogPromise
        if (!this.isCurrentViewAction(action)) throw new Error('规则来源已变化，请重新操作')
      }
      if (!this.designerLocalEditingAllowed) throw new Error(this.designerReadOnlyReason || '该来源需要先通过离线迁移建立本地引用')
      if (this.referenceCatalogMode === 'UNAVAILABLE') throw new Error(this.referenceCatalogError || '引用目录尚未就绪')
      if (this.referenceCatalogMode !== 'FROZEN') return
      const action = this.designerActionSnapshot()
      this.designerReferencePreview = true
      await this.loadDesignerReferenceCatalog(this.viewRevision, { livePreview: true })
      if (!this.isCurrentViewAction(action)) throw new Error('规则来源已变化，请重新操作')
      if (this.referenceCatalogMode !== 'LIVE') throw new Error(this.referenceCatalogError || '当前环境目录读取失败')
      this._trySyncModelVarRefs?.()
    },
    /**
     * 校验修订、锁版本和画布内容后，再定位到脚本行、图节点或表单字段。
     * 新增表单控件时用 data-validation-path 对齐后端的模型路径，嵌套字段优先选最长匹配。
     *
     * @param {object} issue 诊断项，含 path 以及可选的 revisionId、checkedModelJson 或 details.line
     */
    async locateDesignerIssue(issue) {
      if (issue && issue.stale) { this.$message.warning('校验后配置已变化，请返回生命周期重新校验'); return }
      if (issue && issue.revisionId && String(issue.revisionId) !== String(this.viewRevision && this.viewRevision.id)) {
        this.$message.warning('校验结果不属于正在查看的修订，请重新校验')
        return
      }
      const checkedModelJson = issue?.checkedModelJson || (issue?.revisionId ? null : this.designerValidationReport?.checkedModelJson)
      if (checkedModelJson && createDraftFingerprint(this.serializeDesignerDraft()) !== createDraftFingerprint(checkedModelJson)) {
        this.$message.warning('配置已变化，请重新检查')
        return
      }
      if (this.designerHasUnsavedChanges && !checkedModelJson) {
        this.$message.warning('配置已有未保存修改，请先保存并检查，避免按旧位置定位')
        return
      }
      const path = String(issue && issue.path || '$').replace(/^\$\.logicflow\./, '$.')
      const groupIndex = path.match(/^\$\.dimensionGroups\[(\d+)\]/)?.[1]
      const group = this.model?.dimensionGroups?.[groupIndex]
      if (group?._collapsed) group._collapsed = false
      if (this.monacoEditor && (path === '$' || /script/i.test(path))) {
        const line = issue?.details?.line || String(issue?.message || '').match(/(?:line\s+|第\s*)(\d+)(?:\s*行|\b)/i)?.[1]
        if (line) {
          this.monacoEditor.revealLineInCenter(Number(line))
          this.monacoEditor.setPosition({ lineNumber: Number(line), column: 1 })
        }
        this.monacoEditor.focus()
        return
      }
      let model
      try { model = JSON.parse(checkedModelJson || this.viewRevision && this.viewRevision.modelJson || '{}') } catch (e) { model = {} }
      const graphTarget = graphIssueTarget(model, path)
      if (graphTarget && typeof this.locateGraphElement === 'function') {
        this.locateGraphElement(graphTarget)
        return
      }
      await this.$nextTick()
      const elements = this.$el && this.$el.querySelectorAll ? this.$el.querySelectorAll('[data-validation-path]') : []
      const target = Array.from(elements).filter(element => {
        const key = element.dataset.validationPath
        return path === key || path.startsWith(key + '.') || path.startsWith(key + '[')
      }).sort((a, b) => b.dataset.validationPath.length - a.dataset.validationPath.length)[0]
      if (target) {
        target.scrollIntoView({ block: 'center', behavior: 'smooth' })
        target.setAttribute('tabindex', '-1')
        target.focus({ preventScroll: true })
      } else {
        this.$message.info(`${validationPathLabel(path)}（${path}）：${validationRepairHint(issue)}`)
      }
    },
    registerDesignerLeaveProtection() {
      if (!this.isOwnDesignerRoute()) return
      const path = this.$route?.fullPath || this.$route?.path
      if (!path) return
      if (this.designerLeaveUnregister) this.designerLeaveUnregister()
      this.designerLeaveUnregister = registerDesignerLeaveGuard(path, () =>
        this.confirmDesignerLeave({ discardRecovery: true }),
        () => { this.designerLeaveApproved = false }
      )
    },
    designerSessionStorage() {
      try {
        return typeof window !== 'undefined' ? window.sessionStorage : null
      } catch {
        return null
      }
    },
    designerDraftIdentity(revision = this.draftRevision) {
      return {
        definitionId: this.definitionId || this.$route?.params?.id,
        revisionId: revision?.id,
        lockVersion: revision?.lockVersion,
      }
    },
    /**
     * 装载完成后记下干净状态，同时清除上一来源的任务 ID 和检查报告。
     *
     * @param {string} [modelJson] 已按当前设计器格式序列化的画布，省略时从组件重新读取
     */
    initializeDesignerDraftTracking(modelJson) {
      if (this.designerRestoringRecovery) return
      const incoming = this.incomingValidationIssue
      if (incoming && !incoming.stale && this.isOwnDesignerRoute()) {
        this.$nextTick(() => { if (this.incomingValidationIssue === incoming) this.locateDesignerIssue(incoming) })
      }
      this.designerCompileResult = this.savedDesignerCompileResult()
      if (!this.canEditDraft) {
        this.designerDraftTrackingReady = false
        this.designerRecoveryCandidate = null
        return
      }
      const serialized =
        typeof modelJson === 'string'
          ? modelJson
          : this.serializeDesignerDraft?.()
      if (typeof serialized !== 'string') return
      const fingerprint = createDraftFingerprint(serialized)
      this.designerBaselineFingerprint = fingerprint
      this.designerCurrentFingerprint = fingerprint
      this.designerCheckedFingerprint = ''
      this.designerValidationReport = null
      this.designerCompileTaskId = ''
      this.designerActionState = 'CLEAN'
      this.designerDraftTrackingReady = true
      this.designerRecoveryCandidate = null
    },
    savedDesignerCompileResult() {
      const source = this.viewRevision
      if (!source || typeof source.compiledScript !== 'string' || !source.compiledScript.trim()) return null
      return {
        compiledScript: source.compiledScript,
        compiledType: source.compiledType,
        compileSuccess: source.compileSuccess !== false && source.compileStatus !== 2,
        compileMessage: source.compileMessage || '',
        saved: true,
        sourceLabel: this.viewRevisionLabel,
      }
    },
    /**
     * 同步字段显示信息。仅当更新前没有用户改动或保存冲突时才重设基线。
     *
     * @param {Function} sync 同步执行的元数据回填函数，不能在回调内等待远程请求
     */
    syncDesignerReferenceMetadata(sync) {
      this.captureDesignerDraftState()
      const wasClean = this.designerDraftTrackingReady && !this.designerRestoringRecovery &&
        !this.designerHasUnsavedChanges && this.designerActionState !== 'SAVE_CONFLICT'
      const before = this.designerCurrentFingerprint
      sync()
      if (wasClean && typeof this.serializeDesignerDraft === 'function') {
        const serialized = this.serializeDesignerDraft()
        if (createDraftFingerprint(serialized) !== before) {
          this.initializeDesignerDraftTracking(serialized)
        }
      }
    },
    queueDesignerDraftCapture() {
      if (
        this.designerCaptureQueued ||
        !this.designerDraftTrackingReady ||
        typeof this.serializeDesignerDraft !== 'function'
      ) {
        return
      }
      this.designerCaptureQueued = true
      Promise.resolve().then(() => {
        this.designerCaptureQueued = false
        this.captureDesignerDraftState()
      })
    },
    /**
     * 比较当前画布和基线，修改后清除与旧配置绑定的检查与编译结果。
     * 该方法由更新周期和操作入口反复调用，不能在这里创建草稿。
     */
    captureDesignerDraftState() {
      if (
        !this.designerDraftTrackingReady ||
        !this.canEditDraft ||
        typeof this.serializeDesignerDraft !== 'function'
      ) {
        return
      }
      let modelJson
      try {
        modelJson = this.serializeDesignerDraft?.() || modelJson
      } catch {
        return
      }
      if (typeof modelJson !== 'string') return
      const fingerprint = createDraftFingerprint(modelJson)
      if (fingerprint === this.designerCurrentFingerprint) return
      this.designerCurrentFingerprint = fingerprint
      if (fingerprint === this.designerBaselineFingerprint) {
        this.designerCompileResult = this.savedDesignerCompileResult()
        this.designerActionState =
          this.designerCheckedFingerprint === fingerprint
            ? 'READY_TO_TEST'
            : 'CLEAN'
        this.designerRecoveryCandidate = null
        return
      }
      if (this.designerActionState !== 'SAVE_CONFLICT') {
        this.designerActionState = 'DIRTY'
      }
      this.designerCheckedFingerprint = ''
      this.designerValidationReport = null
      this.designerCompileResult = null
      this.designerCompileTaskId = ''
      // 普通编辑只更新内存状态，不自动创建服务端或浏览器草稿。
      if (this.referenceCatalogMode === 'FROZEN' && !this.designerReferencePreview) {
        this.enterDesignerLivePreview().catch(error => { this.referenceCatalogError = error.message })
      }
    },
    /**
     * 保存期间仍允许编辑。用已提交的文本更新基线，再读取当前画布，保留请求发出后的改动。
     *
     * @param {string} modelJson 已获服务端确认的请求原文
     */
    markDesignerDraftSaved(modelJson) {
      const fingerprint = createDraftFingerprint(modelJson)
      this.designerBaselineFingerprint = fingerprint
      this.designerCurrentFingerprint = typeof this.serializeDesignerDraft === 'function' ? createDraftFingerprint(this.serializeDesignerDraft()) : fingerprint
      this.designerCheckedFingerprint = ''
      this.designerValidationReport = null
      this.designerCompileResult = this.designerCurrentFingerprint === fingerprint ? this.savedDesignerCompileResult() : null
      this.designerCompileTaskId = ''
      this.designerDraftTrackingReady = true
      this.designerActionState = this.designerCurrentFingerprint === fingerprint ? 'SAVED_UNCHECKED' : 'DIRTY'
      clearDraftRecovery(
        this.designerSessionStorage(),
        this.designerDraftIdentity()
      )
      this.designerRecoveryCandidate = null
      this.designerReferencePreview = false
    },
    async restoreDesignerRecovery() {
      const recovery = this.designerRecoveryCandidate
      if (!recovery || typeof this.loadContent !== 'function') return
      const revision = this.viewRevision
      const serverModelJson = revision?.modelJson
      this.designerRestoringRecovery = true
      try {
        if (revision) revision.modelJson = recovery.modelJson
        await this.loadContent()
        await this.$nextTick()
      } finally {
        if (revision) revision.modelJson = serverModelJson
        this.designerRestoringRecovery = false
      }
      this.designerCurrentFingerprint = recovery.fingerprint
      this.designerActionState = 'DIRTY'
      this.designerCheckedFingerprint = ''
      this.designerValidationReport = null
      this.designerRecoveryCandidate = null
    },
    discardDesignerRecovery() {
      clearDraftRecovery(
        this.designerSessionStorage(),
        this.designerDraftIdentity()
      )
      this.designerRecoveryCandidate = null
    },
    async confirmDesignerLeave(options = {}) {
      this.captureDesignerDraftState()
      if (!this.designerHasUnsavedChanges) return true
      try {
        await this.$confirm(
          '当前设计有未保存修改，放弃修改并离开吗？',
          '未保存提醒',
          {
            type: 'warning',
            confirmButtonText: '放弃并离开',
            cancelButtonText: '继续编辑',
          }
        )
        if (options.discardRecovery) {
          this.discardDesignerRecovery()
          this.designerLeaveApproved = true
        }
        return true
      } catch {
        return false
      }
    },
    handleDesignerBeforeUnload(event) {
      this.captureDesignerDraftState()
      if (!this.designerHasUnsavedChanges) return
      event.preventDefault()
      event.returnValue = ''
    },
    handleDesignerSaveShortcut(event) {
      if (
        !this.canEditDraft ||
        !this.draftGuardActive ||
        !(event.ctrlKey || event.metaKey) ||
        String(event.key || '').toLowerCase() !== 's'
      ) {
        return
      }
      event.preventDefault()
      if (!this.designerBusy) this.runDesignerAction(() => this.handleSave?.())
    },
    ensureDesignerReadyForTest() {
      this.captureDesignerDraftState()
      if (this.designerCanTest) return true
      this.$message.warning('当前内容未加载或没有规则执行权限')
      return false
    },
    currentDesignerRouteKey() {
      if (!this.isOwnDesignerRoute()) return ''
      return `${this.draftGuardDefinitionId}:${sourceKey(this.requestedSource)}`
    },
    isOwnDesignerRoute(route = this.$route) {
      const routeId = route?.params?.id
      return (
        routeId != null &&
        String(routeId) === String(this.draftGuardDefinitionId || '')
      )
    },
    isOwnExpressionRoute(route = this.$route) {
      return (
        route?.name === 'ExpressionEditor' &&
        String(route?.params?.ruleId || '') ===
          String(this.draftGuardDefinitionId || '')
      )
    },
    /**
     * 发起来源刷新并保存共用 Promise，避免画布加载和保存各读一份修订。
     *
     * @param {boolean} reloadContent 首次创建由页面自行装载，路由切换时传 true 触发 loadContent
     */
    startViewedRevisionRefresh(reloadContent) {
      if (!this.isOwnDesignerRoute()) return Promise.resolve(null)
      if (Object.hasOwn(this.$data, 'testVisible')) this.testVisible = false
      const refreshPromise = this.refreshViewedRevision()
      this.draftGuardPromise = refreshPromise
      if (reloadContent) {
        this.runDesignerAction(() => refreshPromise.then((result) => {
          if (
            result &&
            this.isCurrentSource(result.sourceKey, result.refreshToken) &&
            this.viewRevision &&
            typeof this.loadContent === 'function'
          ) {
            return this.loadContent()
          }
          return null
        }))
      }
      return refreshPromise
    },
    isCurrentSource(requestedSourceKey, refreshToken) {
      return (
        refreshToken === this.viewRefreshToken &&
        requestedSourceKey === sourceKey(this.requestedSource)
      )
    },
    isCurrentViewAction(action) {
      return (
        this.draftGuardActive && this.isOwnDesignerRoute() &&
        this.isCurrentSource(action.sourceKey, action.refreshToken) &&
        String(this.viewRevision?.id) === action.viewId
      )
    },
    isCurrentDraftAction(action) {
      return (
        this.isCurrentViewAction(action) &&
        String(this.draftRevision?.id) === action.draftId
      )
    },
    async loadDraftRevision() {
      return this.startViewedRevisionRefresh(false)
    },
    /**
     * 并行读取修订与发布版本。显式指定来源时只接受目标详情，失败后保持只读。
     * 未指定时优先选业务版本号最大的快照，再选最新修订，均不存在才读旧工作区。
     *
     * @returns {Promise<object|null>} 仍属于本次请求的来源标识与刷新序号，过期或失败时返回 null
     */
    async refreshViewedRevision() {
      const definitionId = this.definitionId || this.$route.params.id
      const source = this.requestedSource
      const requestedSourceKey = sourceKey(source)
      const refreshToken = ++this.viewRefreshToken
      this.designerCompileResult = null
      this.designerCompileTaskId = ''
      this.designerReferencePreview = false
      this.clearReferenceCatalog?.()
      this.designerCompilePollToken++
      this.draftGuardLoaded = false
      this.draftRevision = null
      this.viewRevision = null
      this.viewExactRevisionId = source?.sourceType === 'REVISION' ? source.sourceId : ''
      this.draftIssues = []
      this.draftGuardError = null
      this.designerSourcesLoading = true
      const listPromise = Promise.resolve().then(() => listRuleRevisions(definitionId))
      const versionsPromise = Promise.resolve().then(() =>
        definitionApi.listPublishedVersions(definitionId, false)
      )
      this.loadDesignerVersions(
        versionsPromise,
        requestedSourceKey,
        refreshToken
      )
      try {
        if (source) {
          const exactSourcePromise = Promise.resolve().then(() =>
            source.sourceType === 'REVISION'
              ? definitionApi.getRuleRevision(definitionId, source.sourceId)
              : definitionApi.getVersionById(definitionId, source.sourceId, true)
          )
          const [listResult, sourceResult] = await Promise.allSettled([
            listPromise,
            exactSourcePromise,
          ])
          if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return null

          if (listResult.status === 'fulfilled') {
            const data = unwrap(listResult.value)
            const revisions = Array.isArray(data) ? [...data] : []
            revisions.sort(
              (left, right) =>
                Number(right.revisionNo || 0) - Number(left.revisionNo || 0)
            )
            this.draftRevision =
              revisions.find((item) => item.state === 'DRAFT') || null
            this.designerRevisions = revisions
          } else {
            this.designerRevisions = []
          }
          if (sourceResult.status !== 'fulfilled') {
            this.viewRevision = null
            this.draftGuardError = sourceResult.reason
            return null
          }

          const sourceData = unwrap(sourceResult.value)
          if (!sourceData) throw new Error('当前节点不存在')
          this.viewRevision =
            source.sourceType === 'VERSION'
              ? {
                  ...sourceData,
                  state: 'VERSION',
                  revisionNo: sourceData.businessVersion || sourceData.version,
                  sourceType: 'VERSION',
                  sourceId: source.sourceId,
                }
              : sourceData
          return { refreshToken, sourceKey: requestedSourceKey }
        }

        const response = await listPromise
        if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return null
        const data = unwrap(response)
        const revisions = Array.isArray(data) ? [...data] : []
        revisions.sort(
          (left, right) =>
            Number(right.revisionNo || 0) - Number(left.revisionNo || 0)
        )
        this.draftRevision =
          revisions.find((item) => item.state === 'DRAFT') || null
        this.designerRevisions = revisions
        const versionResponse = await versionsPromise
        if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return null
        const versions = this.normalizeDesignerVersions(versionResponse)
        if (versions.length) {
          const versionId = String(versions[0].id)
          const version = unwrap(await definitionApi.getVersionById(definitionId, versionId, true))
          if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return null
          if (!version) throw new Error('最新版本不存在或无法读取')
          this.viewRevision = { ...version, state: 'VERSION', revisionNo: version.businessVersion || version.version, sourceType: 'VERSION', sourceId: versionId }
          return { refreshToken, sourceKey: requestedSourceKey }
        }
        this.viewRevision = revisions[0] || null
        if (!this.viewRevision) {
          const contentResponse = await definitionApi.getContent(definitionId)
          if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return null
          const content = unwrap(contentResponse)
          const modelJson = content?.modelJson
          if (typeof modelJson !== 'string' || !modelJson.trim()) {
            throw new Error('当前规则没有可查看的历史内容')
          }
          try {
            JSON.parse(modelJson)
          } catch {
            throw new Error('当前规则的历史内容不是有效 JSON')
          }
          this.viewRevision = {
            id: `legacy-content:${definitionId}`,
            definitionId,
            state: 'LEGACY',
            sourceType: 'LEGACY_CONTENT',
            sourceId: String(definitionId),
            modelJson,
          }
        }
        return { refreshToken, sourceKey: requestedSourceKey }
      } catch (error) {
        if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return null
        this.viewRevision = null
        this.draftGuardError = error
        return null
      } finally {
        if (this.isCurrentSource(requestedSourceKey, refreshToken)) {
          if (this.viewRevision && typeof this.loadDesignerReferenceCatalog === 'function') {
            await this.loadDesignerReferenceCatalog(this.viewRevision)
          }
          if (this.isCurrentSource(requestedSourceKey, refreshToken)) this.draftGuardLoaded = true
        }
      }
    },
    loadDesignerVersions(versionsPromise, requestedSourceKey, refreshToken) {
      return Promise.resolve(versionsPromise)
        .then((response) => {
          if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return
          this.designerVersions = this.normalizeDesignerVersions(response)
        })
        .catch(() => {
          if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return
          this.designerVersions = []
        })
        .finally(() => {
          if (!this.isCurrentSource(requestedSourceKey, refreshToken)) return
          this.designerSourcesLoading = false
        })
    },
    normalizeDesignerVersions(response) {
      const data = unwrap(response)
      return (Array.isArray(data) ? [...data] : []).sort(
        (left, right) => Number(right.version || 0) - Number(left.version || 0)
      )
    },
    async runDesignerAction(action) {
      try {
        return await action()
      } catch (error) {
        if (!error?.requestErrorNotified) {
          this.$message.error(error?.message || '操作失败，请重试')
          if (error && typeof error === 'object') error.requestErrorNotified = true
        }
        return false
      }
    },
    requestDesignerChoice(kind, extra = {}) {
      if (this.designerChoice) return Promise.resolve({ action: 'cancel' })
      this.designerChoice = { kind, canOverwrite: this.viewRevision?.state === 'DRAFT', versions: this.designerVersions, ...extra }
      return new Promise(resolve => { this.designerChoiceResolve = resolve })
    },
    resolveDesignerChoice(choice = { action: 'cancel' }) {
      const resolve = this.designerChoiceResolve
      this.designerChoice = null
      this.designerChoiceResolve = null
      if (resolve) resolve(choice)
    },
    /** 构造编译和保存共用的来源。VERSION 用快照主键，REVISION 用修订主键，旧工作区省略两项。 */
    designerSourcePayload() {
      const view = this.viewRevision
      if (!view || view.state === 'LEGACY') return {}
      if (view.state === 'VERSION') return { sourceType: 'VERSION', sourceId: String(view.sourceId || view.id) }
      const exactId = this.viewExactRevisionId || String(view.id)
      return { sourceType: 'REVISION', sourceId: exactId }
    },
    /** 异步操作前记录路由来源、刷新序号和可见修订，等待结束后交给 isCurrentViewAction 核对。 */
    designerActionSnapshot() {
      return { sourceKey: sourceKey(this.requestedSource), refreshToken: this.viewRefreshToken, viewId: String(this.viewRevision?.id) }
    },
    designerConfigurationMatches(action, modelJson) {
      return this.isCurrentViewAction(action) && createDraftFingerprint(this.serializeDesignerDraft()) === createDraftFingerprint(modelJson)
    },
    /**
     * 等待后台编译，收到完成提示后仍要读任务详情。切换来源或开始下一次等待会使旧结果失效。
     *
     * @param {string} definitionId 提交编译的规则主键
     * @param {object} submitted 解包后的提交响应，兼容直接返回编译结果的接口
     * @param {object} action 提交前的 designerActionSnapshot()
     * @returns {Promise<object|false>} 编译报告或已过期标记。任务异常和等待超时向上抛出
     */
    async waitForDesignerCompile(definitionId, submitted, action) {
      const taskId = submitted?.taskId
      if (!taskId) return submitted
      const terminalStatuses = new Set(['SUCCEEDED', 'FAILED'])
      let task = submitted
      const pollToken = ++this.designerCompilePollToken
      const deadline = Date.now() + 30 * 60 * 1000
      while (!terminalStatuses.has(String(task?.status || '').toUpperCase())) {
        if (Date.now() >= deadline) throw new Error('编译任务等待超时，请稍后重新打开页面查看')
        const waitingSince = Date.now()
        const completed = unwrap(await definitionApi.waitForDesignerCompileTask(definitionId, taskId))
        // A saturated waiter registry can reply immediately; keep that fallback bounded.
        if (!completed && Date.now() - waitingSince < 200) await new Promise(resolve => window.setTimeout(resolve, 200))
        if (pollToken !== this.designerCompilePollToken || !this.isCurrentViewAction(action)) return false
        task = unwrap(await definitionApi.getDesignerCompileTask(definitionId, taskId))
      }
      if (pollToken !== this.designerCompilePollToken || !this.isCurrentViewAction(action)) return false
      if (task.result) return task.result
      if (String(task.status).toUpperCase() === 'FAILED') {
        throw new Error(task.errorMessage || '后台编译失败')
      }
      return task
    },
    /**
     * 切换前处理未保存内容。选择保存时先等待服务端确认，期间再次修改则暂停切换。
     *
     * @param {string} value 版本选择器中的组合值，例如 REVISION:103 或 VERSION:75
     */
    switchDesignerSource(value) {
      return this.runDesignerAction(async () => {
        const match = /^(REVISION|VERSION):([1-9]\d*)$/.exec(String(value || ''))
        if (!match || value === this.selectedDesignerSource || this.designerBusy) return false
        this.designerBusy = true
        try {
          this.captureDesignerDraftState()
          if (this.designerHasUnsavedChanges) {
            const action = this.designerActionSnapshot()
            const choice = await this.requestDesignerChoice('switch')
            if (choice.action === 'cancel' || !this.isCurrentViewAction(action)) return false
            if (choice.action === 'save') {
              const modelJson = this.serializeDesignerDraft()
              const result = await this.saveDraftModel(modelJson, { saveMode: choice.saveMode, stayOnSource: true })
              if (!result || !this.isCurrentViewAction({ ...action, viewId: String(result.revision.id) })) return false
              if (this.designerHasUnsavedChanges) throw new Error('保存期间配置又有修改，请再次选择切换方式')
            }
          }
          await this.$router.replace({ query: { ...(this.$route?.query || {}), sourceType: match[1], sourceId: match[2] } })
          return true
        } finally {
          this.designerBusy = false
        }
      })
    },
    async forkViewRevision() {
      return { revision: this.viewRevision }
    },
    /**
     * 按明确的保存意图提交画布。同一请求重试沿用 requestId，内容或目标变化则重新生成。
     * 若服务端返回冲突，保留本地画布让用户核对，不能自动改成覆盖最新草稿。
     *
     * @param {string} modelJson 当前设计的 JSON 文本。切换引用目录或等待保存选择后可能重新序列化
     * @param {object} [extra] 可附加接口映射，只有 updateOpenApiConfig 为 true 才更新
     * @param {'NEW'|'OVERWRITE'} [extra.saveMode] 当前草稿可覆盖，历史来源只能新建
     * @param {boolean} [extra.stayOnSource] 切版前保存时传 true，交由切版流程更新路由
     * @returns {Promise<object|false>} 含 revision 的保存结果。取消、无可提交变更或来源过期时返回 false
     */
    async saveDraftModel(modelJson, extra = {}) {
      if (this.draftGuardPromise) await this.draftGuardPromise
      if (!this.canEditDraft) throw new Error('当前规则没有可编辑内容、已被删除或没有编辑权限')
      const referenceAction = this.designerActionSnapshot()
      if (this.referenceCatalogMode === 'FROZEN') {
        await this.enterDesignerLivePreview()
        if (!this.isCurrentViewAction(referenceAction)) throw new Error('规则来源已变化，请重新保存')
        modelJson = this.serializeDesignerDraft?.() || modelJson
        if (typeof this.validateRuleCallCycle === 'function') {
          const valid = await this.validateRuleCallCycle()
          if (valid !== true) throw new Error(valid || '当前环境规则调用校验失败')
        }
      }
      if (this.designerActionState === 'SAVING') throw new Error('正在保存，请稍候')
      const definitionId = String(this.definitionId || this.$route.params.id)
      const action = this.designerActionSnapshot()
      const currentDraft = this.viewRevision.state === 'DRAFT' ? this.viewRevision : null
      const fingerprint = createDraftFingerprint(modelJson)
      if (currentDraft && this.designerDraftTrackingReady && fingerprint === this.designerBaselineFingerprint && !extra.updateOpenApiConfig) {
        return { revision: currentDraft, compileSuccess: currentDraft.compileSuccess !== false, issues: this.draftIssues }
      }
      let saveMode = currentDraft ? extra.saveMode : 'NEW'
      if (!saveMode) {
        const choice = await this.requestDesignerChoice('save')
        if (choice.action !== 'save' || !this.isCurrentViewAction(action)) return false
        saveMode = choice.saveMode
        // 弹窗期间仍可能编辑，保存确认时的当前配置。
        modelJson = this.serializeDesignerDraft?.() || modelJson
      }
      if (!['NEW', 'OVERWRITE'].includes(saveMode)) throw new Error('请选择保存方式')
      const body = { modelJson, saveMode, ...this.designerSourcePayload() }
      if (body.sourceType === 'VERSION' && ['NEW', 'REUSE'].includes(this.$route?.query?.restoreMode)) body.restoreMode = this.$route.query.restoreMode
      if (this.designerCompileTaskId && createDraftFingerprint(modelJson) === this.designerCheckedFingerprint) {
        body.compileTaskId = this.designerCompileTaskId
      }
      if (saveMode === 'OVERWRITE') {
        if (!currentDraft) throw new Error('只有当前草稿可以覆盖')
        body.revisionId = body.sourceId
        body.lockVersion = currentDraft.lockVersion
      }
      ;['openApiConfigJson', 'updateOpenApiConfig'].forEach(field => {
        if (Object.prototype.hasOwnProperty.call(extra, field)) body[field] = extra[field]
      })
      const signature = JSON.stringify({ definitionId, ...body })
      if (this.designerSaveRequest?.signature !== signature) {
        const bytes = globalThis.crypto.getRandomValues(new Uint8Array(16))
        this.designerSaveRequest = { signature, requestId: Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('') }
      }
      body.requestId = this.designerSaveRequest.requestId
      const previousState = this.designerActionState
      this.designerActionState = 'SAVING'
      let result
      try {
        result = unwrap(await definitionApi.saveDesignerDraft(definitionId, body))
        if (!result?.revision || result.revision.state !== 'DRAFT') throw new Error('草稿保存响应无效，页面修改仍保留')
      } catch (error) {
        if (error?.response?.data?.data?.errorCode === 'GOVERNANCE_NO_CHANGES') {
          if (this.isCurrentViewAction(action)) {
            this.designerActionState = previousState
            this.captureDesignerDraftState()
          }
          return false
        }
        if (this.isCurrentViewAction(action)) {
          this.designerActionState = error?.response?.status === 409 ? 'SAVE_CONFLICT' : 'DIRTY'
          this.captureDesignerDraftState()
        }
        throw error
      }
      this.designerSaveRequest = null
      if (!this.isCurrentViewAction(action)) return false
      this.draftRevision = result.revision
      this.viewRevision = result.revision
      this.designerReferencePreview = false
      this.viewExactRevisionId = String(result.revision.id)
      this.draftIssues = Array.isArray(result.issues) ? result.issues : []
      this.designerRevisions = [result.revision, ...this.designerRevisions.filter(item => String(item.id) !== String(result.revision.id))]
      this.markDesignerDraftSaved(body.modelJson)
      if (this.draftIssues.length) {
        const errors = this.draftIssues.filter(issue => issue.severity !== 'WARNING')
        this.designerValidationReport = {
          valid: errors.length === 0, errors, autoOpen: false,
          warnings: this.draftIssues.filter(issue => issue.severity === 'WARNING'),
        }
        if (errors.length && this.designerActionState === 'SAVED_UNCHECKED') this.designerActionState = 'SAVED_WITH_ISSUES'
      }
      if (!extra.stayOnSource) {
        const sourceId = String(result.revision.id)
        this.draftGuardRouteKey = `${this.draftGuardDefinitionId}:REVISION:${sourceId}`
        await this.$router.replace({ query: { ...(this.$route?.query || {}), sourceType: 'REVISION', sourceId } })
      }
      return result
    },
    handleCheck() {
      return this.runDesignerAction(async () => {
        if (this.designerBusy || !this.canEditDraft) return false
        this.captureDesignerDraftState()
        const local = checkCurrentGraph(this)
        if (local !== true) return local
        this.designerBusy = true
        try { return await this.compileDesignerDraft({ checkOnly: true }) } finally { this.designerBusy = false }
      })
    },
    /**
     * 检查和编译使用同一份模型快照，均不触发保存。展示结果前再次核对来源和指纹，
     * 防止等待期间的旧结果覆盖新配置。脚本生成成功后还要看 preflightReport.valid。
     *
     * @param {object} [options] 操作选项
     * @param {boolean} [options.checkOnly=false] 只展示检查报告，不替换脚本预览
     * @returns {Promise<object|false>} 编译结果、本地图校验报告或已失效标记
     */
    async compileDesignerDraft({ checkOnly = false } = {}) {
      if (!this.canEditDraft) throw new Error('当前内容不可编译或没有编辑权限')
      if (!checkOnly) {
        const local = checkCurrentGraph(this)
        if (local !== true) return local
      }
      const action = this.designerActionSnapshot()
      await this.enterDesignerLivePreview()
      if (!this.isCurrentViewAction(action)) throw new Error('规则来源已变化，请重新编译')
      const modelJson = this.serializeDesignerDraft()
      const definitionId = String(this.definitionId || this.$route.params.id)
      this.designerActionState = checkOnly ? 'CHECKING' : 'COMPILING'
      try {
        const submitted = unwrap(await definitionApi.compileDesignerModel(definitionId, { modelJson, ...this.designerSourcePayload() }))
        this.designerCompileTaskId = submitted?.taskId || ''
        const result = await this.waitForDesignerCompile(definitionId, submitted, action)
        if (result === false) return false
        this.captureDesignerDraftState()
        if (!this.isCurrentViewAction(action)) return false
        if (!this.designerConfigurationMatches(action, modelJson)) {
          this.$message.warning('校验期间配置已变化，请重新检查当前内容')
          return false
        }
        if (!checkOnly) this.designerCompileResult = result
        const report = result?.preflightReport || (checkOnly ? {
          valid: false,
          errors: [{ code: 'COMPILE_FAILED', message: result?.compileMessage || '未获取到完整校验报告，请重新检查' }],
          warnings: [],
        } : null)
        this.designerValidationReport = report ? {
          ...report,
          checkedModelJson: modelJson,
          ...(checkOnly ? { autoOpen: true } : {}),
        } : null
        this.designerCheckedFingerprint = result?.compileSuccess ? createDraftFingerprint(modelJson) : ''
        this.designerActionState = result?.compileSuccess && result?.preflightReport?.valid ? (checkOnly ? 'CHECKED' : 'READY_TO_TEST') : 'CHECK_FAILED'
        if (this.designerActionState === 'READY_TO_TEST') this.$message.success('编译完成，发布前检查通过')
        else if (!this.designerValidationReport) this.$message.error(result?.compileMessage || '编译失败')
        return result
      } catch (error) {
        if (this.isCurrentViewAction(action)) this.designerActionState = 'CHECK_FAILED'
        throw error
      }
    },
    /**
     * 对当前目标试算。仅 PREVIEW 随请求携带画布，避免历史快照混入未保存的编辑。
     *
     * @param {object} params 业务输入对象，不含请求外层字段
     * @param {string} modelType 预览模型类型，如 SCRIPT 或 TABLE
     */
    executeDesignerPreview(params, modelType) {
      if (!this.ensureDesignerReadyForTest()) return Promise.resolve(false)
      const executionSource = this.designerTestExecutionSource
      if (executionSource?.sourceType === 'PREVIEW' && !this.designerLocalEditingAllowed) return Promise.resolve(false)
      return this.runDesignerAction(() => definitionApi.executeRule({
        definitionId: String(this.definitionId || this.$route.params.id),
        projectId: this.projectIdForRefs,
        executionSource,
        ...(executionSource?.sourceType === 'PREVIEW' ? { modelType, modelJson: this.serializeDesignerDraft() } : {}),
        params,
      }))
    },
    /**
     * 获取已保存草稿的预检报告，同时匹配修订主键和锁版本。
     * 接口失败响应中也可能带有效的阻断报告，应保留报告供页面逐项展示。
     */
    async savedDraftPublicationReport(definitionId, { id, lockVersion }) {
      let report
      try {
        report = unwrap(await definitionApi.preflightRuleRevision(definitionId, id))
      } catch (error) {
        report = error.response?.data?.data
        if (!report || report.valid !== false) throw error
      }
      if (String(report?.revisionId) !== String(id) || report?.lockVersion == null
          || String(report.lockVersion) !== String(lockVersion)) {
        throw new Error('校验结果与当前草稿版本不一致，请刷新后重试')
      }
      return report
    },
    /**
     * 已保存且未变更的草稿直接重新预检，其他设计先编译并保存。用户确认期间若又有修改，
     * 必须重新核对。覆盖发布使用 bindingId 和 generation，送审成功后按 approvalRequestId 打开审批单。
     * 取消送审不会撤销前一步已经完成的保存。
     */
    handlePublish() {
      return this.runDesignerAction(async () => {
        if (!hasPermission('rule:edit') || !hasPermission('rule:submit')) throw new Error('没有提交规则发布审批的权限')
        if (this.designerBusy) return false
        if (!this.canEditDraft) throw new Error('当前规则未就绪或没有编辑权限')
        this.captureDesignerDraftState()
        this.designerBusy = true
        try {
          const definitionId = String(this.definitionId || this.$route.params.id)
          const initialJson = this.serializeDesignerDraft()
          const revision = this.viewRevision
          let saved, report
          if (revision?.state === 'DRAFT' && initialJson === revision.modelJson && this.designerDraftTrackingReady
              && createDraftFingerprint(initialJson) === this.designerBaselineFingerprint) {
            const initialAction = this.designerActionSnapshot()
            const [checked, versions] = await Promise.all([
              this.savedDraftPublicationReport(definitionId, revision), definitionApi.listPublishedVersions(definitionId, false),
            ])
            if (!this.isCurrentViewAction(initialAction)) return false
            if (!this.designerConfigurationMatches(initialAction, initialJson) || String(this.viewRevision.lockVersion) !== String(checked.lockVersion)) {
              throw new Error('发布准备期间草稿已变化，请重新发布')
            }
            if (!checked.valid) {
              this.designerValidationReport = { ...checked, checkedModelJson: initialJson, autoOpen: true }
              this.designerActionState = 'CHECK_FAILED'
              return false
            }
            saved = { revision }
            report = checked
            this.designerVersions = this.normalizeDesignerVersions(versions)
          } else {
            const compiled = await this.compileDesignerDraft()
            if (!compiled?.compileSuccess || !compiled.preflightReport?.valid) return false
            report = compiled.preflightReport
            saved = await this.saveDraftModel(this.serializeDesignerDraft())
            if (!saved) return false
            const savedAction = this.designerActionSnapshot()
            const versions = await definitionApi.listPublishedVersions(definitionId, false)
            if (!this.isCurrentViewAction(savedAction) || this.designerHasUnsavedChanges) return false
            this.designerVersions = this.normalizeDesignerVersions(versions)
          }
          const action = this.designerActionSnapshot()
          const modelJson = this.serializeDesignerDraft()
          const regression = report.regression
          const warnings = [...(report.warnings || [])]
          if (regression && (!regression.allowed || regression.requiredCount === 0)
              && !warnings.some(issue => issue.message === regression.message)) warnings.push({ code: 'REGRESSION_STATUS', message: regression.message })
          const choice = await this.requestDesignerChoice('publish', {
            warnings,
            publishMode: saved.revision.publishMode || 'NEW',
            targetVersionId: saved.revision.targetVersionId ? String(saved.revision.targetVersionId) : '',
          })
          if (choice.action !== 'publish' || !this.isCurrentViewAction(action)) return false
          if (!this.designerConfigurationMatches(action, modelJson)) {
            const compiled = await this.compileDesignerDraft()
            if (!compiled?.compileSuccess || !compiled.preflightReport?.valid) return false
            saved = await this.saveDraftModel(this.serializeDesignerDraft())
            if (!saved) return false
          }
          if (this.designerHasUnsavedChanges) throw new Error('配置又有修改，请重新发布')
          const body = { revisionId: String(saved.revision.id), lockVersion: saved.revision.lockVersion, publishMode: choice.publishMode, comment: choice.comment || '' }
          if (choice.publishMode === 'OVERWRITE') {
            const target = this.designerVersions.find(version => String(version.bindingId) === String(choice.targetVersionId))
            if (!target) throw new Error('请选择要覆盖的已发布版本')
            body.targetVersionId = String(target.bindingId)
            body.targetGeneration = target.generation
          }
          const submitAction = this.designerActionSnapshot()
          const result = unwrap(await definitionApi.publishDesignerDraft(String(this.definitionId || this.$route.params.id), body))
          if (!this.isCurrentViewAction(submitAction)) return result
          if (result?.revision) {
            this.viewRevision = result.revision
            this.designerRevisions = [result.revision, ...this.designerRevisions.filter(item => String(item.id) !== String(result.revision.id))]
            if (String(this.draftRevision?.id) === String(result.revision.id)) this.draftRevision = null
          }
          this.designerValidationReport = null
          this.designerActionState = 'SUBMITTED'
          const approvalRequestId = result?.approvalRequestId || result?.revision?.governanceRequestId
          const submittedAction = this.designerActionSnapshot()
          const submitted = await this.requestDesignerChoice('submitted', {
            approvalRequestId, canViewApproval: hasPermission('approval:view'),
          })
          if (submitted.action === 'approval' && approvalRequestId && hasPermission('approval:view') && this.isCurrentViewAction(submittedAction)) {
            await this.$router.push({ name: 'ApprovalDetail', params: { id: String(approvalRequestId) } })
          }
          return result
        } finally {
          this.designerBusy = false
        }
      })
    },
    deleteDesignerSource(item) {
      return this.runDesignerAction(async () => {
        if (item?.state !== 'DRAFT' || this.designerBusy) return false
        if (!hasPermission('rule:edit')) throw new Error('没有删除草稿的权限')
        const current = item.value === this.selectedDesignerSource
        const action = this.designerActionSnapshot()
        this.designerBusy = true
        try {
          try {
            await this.$confirm(current ? '删除当前草稿？页面未保存的修改也会放弃。' : '删除所选草稿？其他草稿和已发布版本保持不变。', '删除草稿', { type: 'warning', confirmButtonText: '删除草稿', cancelButtonText: '取消' })
          } catch { return false }
          await definitionApi.deleteDesignerDraft(String(this.definitionId || this.$route.params.id), String(item.id), item.lockVersion)
          this.designerRevisions = this.designerRevisions.filter(revision => String(revision.id) !== String(item.id))
          if (current && this.isCurrentViewAction(action)) {
            const versions = this.normalizeDesignerVersions(await definitionApi.listPublishedVersions(String(this.definitionId || this.$route.params.id), false))
            const draft = this.designerRevisions.find(revision => revision.state === 'DRAFT')
            const query = { ...(this.$route?.query || {}) }
            delete query.sourceType
            delete query.sourceId
            if (versions.length || draft) {
              query.sourceType = versions.length ? 'VERSION' : 'REVISION'
              query.sourceId = String(versions.length ? versions[0].id : draft.id)
            }
            this.designerDraftTrackingReady = false
            await this.$router.replace({ query })
          }
          this.$message.success('草稿已删除，审计记录保留')
          return true
        } finally {
          this.designerBusy = false
        }
      })
    },
    goRuleLifecycle() {
      this.$router.push({
        name: 'RuleDetail',
        params: { id: this.definitionId || this.$route.params.id },
        query: { focus: 'lifecycle' },
      })
    },
  },
}
