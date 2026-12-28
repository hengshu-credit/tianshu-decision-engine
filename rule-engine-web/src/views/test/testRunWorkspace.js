import { getDefinition } from '@/api/definition'
import { getExperiment } from '@/api/experiment'
import { getTestRun, submitTestRun, executeTestRun, cancelTestRun, changeTestRunRow } from '@/api/testRuns'
import { normalizeProjectId } from '@/utils/projectContext'
import { readParamPath } from '@/utils/testSchema'
import { stringifyExactJson } from '@/utils/exactJson'
import { executionSourceKey, requireExecutionIdentity } from '@/utils/ruleTestExecutionSource'
import { normalizeTestResult } from '@/utils/testResult'
import { allowsRunAction, pendingReceipt, runStatusLabel, runStatusType, validateRunRows, offlineDefaults } from './testRunTools'

const productionRisk = '将按生产配置真实调用外部服务、执行写入，并在执行日志中留痕，按配置计费。'
const defaultVersion = () => ({ versionMode: 'LATEST', versionId: null })

export default {
  data() {
    return {
      targetType: 'RULE', experimentVersion: defaultVersion(), runMode: 'OFFLINE',
      runFields: [], runRows: [], runFileDigest: '', runRecord: null, runSignature: '',
      runEpoch: 0, runBusy: '', runPoll: null, runError: '', recordsVisible: false, failedReplacement: false,
      sampleDialog: false, restoreSequence: 0, restoringRun: false, restoringTab: false, workspaceActive: true, uploadingRows: false,
    }
  },
  computed: {
    isExperiment() { return this.targetType === 'EXPERIMENT' },
    isBatchRun() { return this.activeTestTab === 'batch' },
    isProduction() { return this.runMode === 'PRODUCTION' },
    runDisplayStatus() { return pendingReceipt(this.runRecord) ? 'UNKNOWN' : this.runRecord?.status },
    targetName() { return this.isExperiment ? this.selectedRule?.experimentName : this.selectedRule?.ruleName },
    runTarget() {
      return {
        targetType: this.targetType, targetId: this.selectedRuleId,
        projectId: this.selectedProjectId || this.selectedRule?.projectId || undefined,
        ...(this.isExperiment ? { versionId: this.experimentVersion.versionId || undefined }
          : { executionSource: this.selectedExecutionSource || undefined }),
        mode: this.runMode, batch: this.isBatchRun, rows: [],
      }
    },
    runContext() { return stringifyExactJson(this.runTarget) },
    canSubmitRun() {
      return this.isProduction && this.runReady && allowsRunAction(this.runTarget, 'submit')
        && !['PENDING', 'APPROVED', 'UNKNOWN', 'INTERRUPTED'].includes(this.runDisplayStatus)
    },
    runReady() {
      return this.workspaceActive && this.activeTestTab !== 'cases' && !this.runBusy && !this.executing &&
        !this.restoringRun && !this.testCaseLoading && !this.generatingMock && !this.uploadingRows && this.testContextReady &&
        (!this.loadedTestCase || (!this.testCasesLoading && !this.testCasesError && this.belongsToRule(this.loadedTestCase, this.selectedRuleId))) &&
        allowsRunAction(this.runTarget, 'edit') &&
        this.runRecord?.status !== 'RUNNING' && (!this.isBatchRun || !this.failedReplacement && !!this.runRows.length)
    },
    canExecuteRun() {
      if (!this.runReady) return false
      if (!this.isProduction) return true
      if (!this.runRecord?.id || this.runRecord.status !== 'APPROVED' || !allowsRunAction(this.runTarget, 'submit')) return false
      try { return this.runSignature === stringifyExactJson(this.buildRunRequest()) } catch { return false }
    },
    runSummary() {
      const kind = this.isBatchRun ? '整批 ' + this.runRows.length + ' 笔' : '单笔'
      return [this.targetName, this.selectedTestSourceLabel, kind].filter(Boolean).join(' · ')
    },
  },
  watch: {
    recordsVisible(open) {
      if (!open && this.workspaceActive && this.runRecord?.status === 'RUNNING') this.refreshRun()
    },
    '$route.fullPath'() {
      if (this.workspaceActive && this.$route?.path === '/test' && this.$route.query?.targetType === 'EXPERIMENT') {
        this.openExperimentLink(this.$route.query)
      }
    },
    runContext: { flush: 'sync', handler() {
      this.invalidateRun()
      this.runRows = []
      this.runFileDigest = ''
      this.uploadingRows = false
      this.failedReplacement = false
      this.sampleDialog = false
      this.recordsVisible = false
    } },
    activeTestTab: { flush: 'sync', handler(tab, previous) {
      this.invalidateRun()
      this.sampleDialog = false
      this.recordsVisible = false
      this.caseToolsVisible = false
      if (this.restoringTab) return
      this.restoreSequence++
      this.restoringRun = false
      if (tab !== 'batch' && previous !== 'batch') return
      this.runMode = 'OFFLINE'
      this.resetRunInputs()
      if (this.selectedRuleId && !this.testSourcesLoading) this.loadVariables()
    } },
    expectationJson: { flush: 'sync', handler() { if (this.isProduction && !this.isBatchRun) this.invalidateRun() } },
    expectedSnapshotJson: { flush: 'sync', handler() { if (this.isProduction && !this.isBatchRun) this.invalidateRun() } },
    params: { deep: true, flush: 'sync', handler() { if (this.isProduction && !this.isBatchRun) this.invalidateRun() } },
    paramsJson: { flush: 'sync', handler() { if (this.isProduction && !this.isBatchRun) this.invalidateRun() } },
  },
  activated() {
    this.workspaceActive = true
    if (['PENDING', 'APPROVED', 'RUNNING', 'INTERRUPTED'].includes(this.runRecord?.status)) this.refreshRun()
  },
  deactivated() { this.suspendRun() },
  beforeUnmount() { this.suspendRun() },
  methods: {
    runStatusLabel, runStatusType,
    suspendRun() {
      this.workspaceActive = false
      this.restoreSequence++
      this.restoringRun = false
      this.runEpoch++
      this.runBusy = ''
      this.executing = false
      clearTimeout(this.runPoll)
    },
    invalidateRun() {
      this.runEpoch++
      clearTimeout(this.runPoll)
      this.runRecord = null
      this.runSignature = ''
      this.runBusy = ''
      this.runError = ''
      this.executing = false
    },
    resetRunInputs() {
      this.invalidateRun()
      this.resetInputLoadState()
      this.resetExecutionState()
      this.resetExpectationContext()
      this.params = []
      this.updateInputJson('{}')
      this.runFields = []
    },
    async changeTargetType(type) {
      if (this.targetType === type) return
      this.targetType = type
      this.experimentVersion = defaultVersion()
      this.ruleScope = this.contextProjectId ? 'PROJECT' : 'ALL'
      await this.onScopeChange()
    },
    async changeRunMode(mode) {
      if (mode === this.runMode || this.testCaseLoading) return
      let previous
      if (!this.isBatchRun && this.testContextReady) {
        try { previous = this.buildParamMap() } catch { /* 无效 JSON 不带入新模式。 */ }
      }
      this.runMode = mode
      this.resetExecutionState()
      this.resetInputLoadState()
      this.params = []
      this.updateInputJson('{}')
      if (!this.selectedRuleId || this.testSourcesLoading) return
      const loading = this.loadVariables()
      const sequence = this.inputLoadRequestId
      await loading
      if (previous && sequence === this.inputLoadRequestId && this.testContextReady) {
        // 仅沿用新契约里仍可编辑的业务字段，绝不把来源值或自填字段带入生产。
        for (const param of this.params) {
          if (!param.fromVar || ['SYSTEM', 'ROUTE'].includes(param.refType)) continue
          const value = readParamPath(previous, param.key)
          if (value !== undefined || this.loadedTestCase) param.value = this.caseDisplayValue(value)
        }
        this.updateInputJson(stringifyExactJson(this.buildFormParamMap(), 2))
      }
    },
    onRunUpload(busy, failedReplacement = false) {
      this.uploadingRows = busy
      this.failedReplacement = failedReplacement
    },
    blankRunRow() {
      const values = this.params.map(param => ({ ...param, value: param.sourceType === 'MODEL' ? undefined : null }))
      const row = this.buildFormParamMap(values)
      return this.isProduction ? row : { ...row, ...offlineDefaults() }
    },
    setRunRows({ rows, fileDigest = '' }) {
      this.invalidateRun()
      this.failedReplacement = false
      this.runRows = rows
      this.runFileDigest = fileDigest
    },
    async changeBatchRow(rowNo, change) {
      const current = this.runRecord
      if (!this.isBatchRun || this.isProduction || current?.status !== 'COMPLETED' || !this.runReady) {
        throw new Error('当前批次不可修改，请核对任务状态和权限')
      }
      const epoch = ++this.runEpoch
      this.runError = ''
      this.runBusy = 'row'
      try {
        const { data } = await changeTestRunRow(current.id, rowNo, change, this.requestTimeoutMs)
        if (epoch !== this.runEpoch) return
        if (data?.status !== 'COMPLETED' || !data.id || !data.request?.rows?.length || data.mode !== 'OFFLINE' ||
          String(data.targetId) !== String(current.targetId) || data.targetType !== current.targetType) {
          throw new Error('未收到有效的批次结果，请在测试记录中核对')
        }
        this.runRecord = data
        this.runRows = data.request.rows
        this.runFileDigest = ''
        this.notifySuccess(change.action === 'REMOVE' ? '已移除样本并更新统计' : '已执行第 ' + rowNo + ' 笔并更新批量结果')
      } finally {
        if (epoch === this.runEpoch) this.runBusy = ''
      }
    },
    fillSample(values, exact = false) {
      this.releaseTestCase(true)
      let input = values
      if (!exact && this.isProduction) {
        input = Object.create(null)
        for (const field of this.runFields) {
          const value = readParamPath(values, field.scriptName)
          if (value !== undefined) this.setParamValue(input, field.scriptName, value)
        }
      } else if (!exact && !this.isProduction && this.runFields.some(field => field.scriptName === 'trace_id')) {
        input = { ...offlineDefaults(), ...values }
      }
      this.replaceParamsFromValues(input)
      this.updateInputJson(stringifyExactJson(input, 2))
      this.resetExecutionState()
    },
    applyHistory(rows) {
      this.sampleDialog = false
      if (this.isBatchRun) this.setRunRows({ rows })
      else this.fillSample(rows[0], true)
    },
    buildRunRequest() {
      const defaults = !this.isBatchRun && !this.isProduction && !this.runFields.some(field => field.scriptName === 'trace_id')
        ? offlineDefaults() : {}
      const rows = this.isBatchRun ? this.runRows : [{ ...defaults, ...this.buildParamMap() }]
      validateRunRows(rows, !this.isProduction)
      const request = { ...this.runTarget, rows, fileDigest: this.runFileDigest || undefined }
      if (this.isProduction && !this.isBatchRun && !this.isExperiment) {
        request.scenarioId = this.loadedTestCase?.id
        request.expectationJson = this.expectationJson ?? '{"version":1,"mode":"SNAPSHOT"}'
        request.expectedResponseJson = this.expectedSnapshotJson
      }
      return request
    },
    async submitRun() {
      if (!this.canSubmitRun) return
      const editorCheck = !this.isBatchRun && this.$refs.expectationEditor?.validate?.()
      if (editorCheck && !editorCheck.valid) { this.notifyWarning(editorCheck.errors[0]); return }
      const epoch = ++this.runEpoch
      this.runBusy = 'submit'
      this.runError = ''
      try {
        const request = this.buildRunRequest()
        const signature = stringifyExactJson(request)
        await this.$confirm(this.runSummary + '。' + productionRisk + ' 本次仅提交审批，通过后还需确认执行一次。修改输入须重新申请。', '确认提交生产测试审批',
          { type: 'warning', confirmButtonText: '确认提交', cancelButtonText: '取消', closeOnClickModal: false })
        if (epoch !== this.runEpoch || signature !== stringifyExactJson(this.buildRunRequest())) return
        const { data } = await submitTestRun(request)
        if (epoch !== this.runEpoch) return
        if (!data?.id || data.status !== 'PENDING') throw new Error('未收到有效的待审批记录，请核对测试记录')
        this.runRecord = data
        this.runSignature = signature
        this.resetExecutionState()
        this.notifySuccess('已提交生产测试审批')
      } catch (error) {
        if (epoch === this.runEpoch && error?.message) this.runError = error.message
      } finally {
        if (epoch === this.runEpoch) this.runBusy = ''
      }
    },
    pollRun() {
      clearTimeout(this.runPoll)
      if (this.workspaceActive && this.runRecord?.status === 'RUNNING') {
        this.runPoll = setTimeout(() => this.refreshRun(), 2500)
      }
    },
    async refreshRun() {
      const id = this.runRecord?.id
      if (!id || this.runBusy) return
      const epoch = ++this.runEpoch
      this.runBusy = 'refresh'
      clearTimeout(this.runPoll)
      try {
        const { data } = await getTestRun(id)
        if (epoch !== this.runEpoch) return
        if (String(data?.id) !== String(id)) throw new Error('返回的测试记录与当前申请不符')
        this.runError = ''
        this.runRecord = data
        this.pollRun()
      } catch (error) {
        if (epoch === this.runEpoch) {
          this.runError = error.message || '查询测试记录失败'
          this.runRecord = { ...this.runRecord, status: 'UNKNOWN' }
        }
      } finally {
        if (epoch === this.runEpoch) this.runBusy = ''
      }
    },
    async stopRun() {
      if (this.runBusy || this.runRecord?.status !== 'RUNNING') return
      const epoch = ++this.runEpoch
      this.runBusy = 'stop'
      clearTimeout(this.runPoll)
      try {
        await this.$confirm('已发出的请求仍可能完成，已发生的费用会保留。', '停止后续测试', { type: 'warning' })
        if (epoch !== this.runEpoch) return
        const { data } = await cancelTestRun(this.runRecord.id)
        if (epoch === this.runEpoch) {
          this.runRecord = { ...this.runRecord, ...data }
          this.runBusy = ''
          await this.refreshRun()
        }
      } catch (error) {
        if (epoch === this.runEpoch && error?.message) this.runError = error.message
      } finally {
        if (epoch === this.runEpoch) { this.runBusy = ''; this.pollRun() }
      }
    },
    async handleExecute() {
      if (!this.canExecuteRun) return
      const editorCheck = !this.isBatchRun && this.$refs.expectationEditor?.validate?.()
      if (editorCheck && !editorCheck.valid) { this.notifyWarning(editorCheck.errors[0]); return }
      const epoch = ++this.runEpoch
      const batch = this.isBatchRun
      const approvedRun = this.isProduction ? this.runRecord : null
      const configuredExpectation = this.expectationJson
      const expectedResponseJson = this.expectedSnapshotJson
      this.runError = ''
      this.runBusy = 'execute'
      try {
        const request = this.buildRunRequest()
        const body = { request }
        if (!batch && !this.isExperiment) {
          body.expectationJson = configuredExpectation ?? '{"version":1,"mode":"SNAPSHOT"}'
          body.expectedResponseJson = expectedResponseJson
          if (this.loadedTestCase?.id) body.scenarioId = this.loadedTestCase.id
        }
        if (this.isProduction) {
          await this.$confirm(this.runSummary + '。' + productionRisk + ' 确认后立即执行，本次审批仅可使用一次。', '确认执行生产测试',
            { type: 'warning', confirmButtonText: '确认执行', cancelButtonText: '取消', closeOnClickModal: false })
          if (epoch !== this.runEpoch || this.runRecord?.status !== 'APPROVED' ||
              this.runSignature !== stringifyExactJson(this.buildRunRequest())) return
          body.approvalId = this.runRecord.id
          body.confirmed = true
        }
        this.resetExecutionState()
        this.executing = true
        this.executedInputParamsJson = batch ? '' : stringifyExactJson(this.buildParamMap())
        // 无论服务器返回何种状态，不能直接重放已发出的生产请求。
        this.runSignature = ''
        this.runRecord = null
        const { data } = await executeTestRun(body, this.requestTimeoutMs)
        if (epoch !== this.runEpoch) return
        this.runRecord = data
        if (batch) { this.pollRun(); return }
        if (pendingReceipt(data)) {
          this.runError = data.recoveries?.[0]?.reason || '请核实原调用回执，勿重复提交'
          return
        }
        if (data.status === 'INTERRUPTED') { this.runError = data.error || '执行中断，请核对测试记录'; return }
        this.showSingleResult(data, request, configuredExpectation, expectedResponseJson)
      } catch (error) {
        if (epoch !== this.runEpoch || !error?.message) return
        if (!this.executing) { this.notifyWarning(error.message); return }
        if (approvedRun && !this.runRecord) {
          this.runRecord = { ...approvedRun, status: 'UNKNOWN' }
          this.runError = error.message
          return
        }
        if (batch) this.runError = error.message
        else {
          this.testValidation = { status: 'NOT_EVALUATED', message: '执行请求未完成，未进行预期校验', checks: [], diffs: [] }
          this.result = { success: false, errorMessage: error.message, executeTimeMs: 0 }
        }
      } finally {
        if (epoch === this.runEpoch) { this.executing = false; this.runBusy = '' }
      }
    },
    showSingleResult(data, request, expectationJson, expectedResponseJson) {
      const payload = this.unwrapValidatedResponse(data)
      requireExecutionIdentity(payload.execution.executionIdentity, request.targetId, request.executionSource)
      this.lastRawResponse = { data: payload.execution }
      this.lastRawResponseJson = payload.responseJson
      this.result = normalizeTestResult(payload.execution)
      this.testValidation = payload.validation
      this.executedExpectationJson = expectationJson
      this.executedExpectedSnapshotJson = expectedResponseJson
      this.traceTab = 'tree'
    },
    onRunResumed(data, request) {
      // 从记录恢复其他测试时，不替换用户当前正在编辑的目标和输入。
      if (!this.isProduction || !data?.id || this.runRecord?.id !== data.id || this.executing) return
      this.invalidateRun()
      this.resetExecutionState()
      this.runRecord = data
      // 详情打开时由详情刷新批次进度，关闭后工作区接管，避免两处同时轮询。
      if (this.isBatchRun || data.status !== 'COMPLETED') return
      try {
        this.executedInputParamsJson = stringifyExactJson(request.rows[0])
        this.showSingleResult(data, request, request.expectationJson, request.expectedResponseJson)
      } catch (error) { this.runError = error.message }
    },
    async openExperimentLink(query) {
      const targetId = normalizeProjectId(query.targetId)
      const projectId = normalizeProjectId(query.projectId)
      const versionId = normalizeProjectId(query.versionId)
      this.restoreSequence++
      this.restoringRun = false
      this.resetRunInputs()
      this.resetTestSources()
      this.resetTestCases()
      this.selectedRuleId = null
      this.selectedRule = null
      this.rules = []
      this.ruleListRequestId++
      this.ruleContextRequestId++
      this.ruleListLoading = false
      this.targetType = 'EXPERIMENT'
      this.contextProjectId = projectId
      if (!targetId || query.versionId != null && !versionId || query.projectId != null && !projectId) {
        this.runError = '分流测试目标、项目或版本标识无效'
        return
      }
      await this.restoreRun({ request: {
        targetType: 'EXPERIMENT', targetId, projectId, versionId, batch: false, mode: 'OFFLINE',
      } }, true)
    },
    async restoreRun(record, fromLink = false) {
      const request = record.request
      if ((!fromLink && !request?.rows?.length) || this.restoringRun) return
      const sequence = ++this.restoreSequence
      this.recordsVisible = false
      this.restoringRun = true
      this.invalidateRun()
      try {
        const experiment = request.targetType === 'EXPERIMENT'
        const { data: target } = await (experiment ? getExperiment : getDefinition)(request.targetId)
        if (sequence !== this.restoreSequence) return
        if (String(target?.id) !== String(request.targetId)) throw new Error('无法确认测试目标')
        if (this.contextProjectId && String(request.projectId) !== String(this.contextProjectId)) throw new Error('请切换到本次申请的项目后再载入')
        if (experiment && normalizeProjectId(target.projectId) !== normalizeProjectId(request.projectId)) {
          throw new Error('分流实验与所选项目不一致，请重新选择')
        }
        this.restoringTab = true
        this.activeTestTab = request.batch ? 'batch' : 'test'
        this.restoringTab = false
        this.targetType = request.targetType
        this.runMode = request.mode
        this.ruleScope = request.projectId ? 'PROJECT' : 'ALL'
        this.selectedProjectId = request.projectId || null
        this.selectedRuleId = target.id
        this.rules = [target]
        await this.onRuleChange(experiment && request.versionId ? { versionMode: 'FIXED', versionId: request.versionId } : undefined)
        if (sequence !== this.restoreSequence || fromLink) return
        if (!experiment) {
          const source = this.testSourceOptions.find(option => executionSourceKey(option.source) === executionSourceKey(request.executionSource))
          if (!source) throw new Error('申请的规则版本已变更，请重新提交审批')
          if (this.selectedTestSourceValue !== source.value) {
            this.selectedTestSourceValue = source.value
            await this.onTestSourceChange()
          }
        }
        if (sequence !== this.restoreSequence || !this.testContextReady) return
        if (request.batch) this.setRunRows(request)
        else {
          this.fillSample(request.rows[0], true)
          if (request.scenarioId != null) {
            const saved = this.testCases.find(item => String(item.id) === String(request.scenarioId))
            if (!saved) throw new Error('申请绑定的固定用例已不可用，请重新选择并提交审批')
            this.loadedTestCase = saved
            this.loadedRequestJson = saved.requestJson
          }
          if (request.expectationJson != null) this.expectationJson = request.expectationJson
          if (request.expectedResponseJson != null) this.expectedSnapshotJson = request.expectedResponseJson
        }
        this.runRecord = record
        if (['PENDING', 'APPROVED'].includes(record.status)) this.runSignature = stringifyExactJson(this.buildRunRequest())
        this.pollRun()
      } catch (error) {
        if (sequence === this.restoreSequence) this.runError = error.message || '无法载入测试记录'
      } finally {
        if (sequence === this.restoreSequence) this.restoringRun = false
      }
    },
  },
}
