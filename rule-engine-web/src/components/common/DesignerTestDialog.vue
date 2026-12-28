<template>
  <el-dialog
    class="resizable-config-dialog"
    custom-resize-handle
    :title="isExperiment ? '分流实验离线测试' : '测试执行'"
    v-model="innerVisible"
    width="760px"
    append-to-body
    :close-on-click-modal="false"
    @closed="emitPendingLocation"
  >
    <div class="designer-test-dialog">
      <el-alert v-if="executionSource" :title="executionSourceLabel(executionSource, executionSourceName || resolvedIdentity)" type="info" :closable="false" show-icon style="margin-bottom: 10px" />
      <el-alert v-if="isExperiment" class="preview-notice" type="info" :closable="false" title="按当前页面配置离线试算，不保存草稿，不影响发布"
        :description="modelJson?.routingMode === 'RATIO'
          ? '分流随机值可填 0 至 99.99，最多两位小数。只执行命中的生产组，不派发测试组，不调用外数。'
          : '只执行条件命中的生产组，不派发测试组，不调用外数。'" />
      <dismissible-guidance v-else guide-id="designer.test-impact" heading="测试调用与写入说明" label="测试调用与写入说明">
        画布预览使用离线输入，不会请求外数、数据库或 SFTP，也不会写入名单或产生实际费用。请填写来源替代值。需要真实调用时，请到规则测试页选择「生产调用」并提交审批。
      </dismissible-guidance>
      <details class="test-settings"><summary>执行设置</summary><div
        style="
          margin-bottom: 10px;
          display: flex;
          align-items: center;
          gap: 8px;
        "
      >
        <span>页面请求超时</span>
        <el-input-number
          v-model="requestTimeoutMs"
          :min="1000"
          :max="1800000"
          :step="1000"
          size="small"
        />
        <span style="color: var(--tianshu-text-tertiary)">毫秒</span>
      </div></details>
      <dialog-resize-handle :visible="visible" :min-width="640" :min-height="420" />
      <div class="editor-label">输入参数</div>
      <el-radio-group v-if="schemaFields.length" size="small" aria-label="输入方式" :model-value="inputMode" @update:model-value="changeInputMode">
        <el-radio-button value="fields">按字段填写</el-radio-button>
        <el-radio-button value="json">JSON 编辑</el-radio-button>
      </el-radio-group>
      <div v-if="schemaLoading" class="schema-loading" role="status">正在加载字段样例，可以先编辑参数；已输入内容会保留。</div>
      <el-alert
        v-if="schemaDiagnostics.length"
        :title="schemaDiagnostics.join('；')"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 8px"
      />
      <div v-if="schemaFields.length && inputMode === 'fields'" class="test-input-fields">
        <div v-for="row in inputRows" :key="row.field.scriptName" class="test-input-row">
          <label :for="'designer-input-' + row.field.scriptName">{{ row.field.fieldLabel }} · {{ row.field.fieldType }} <code>{{ row.field.scriptName }}</code></label>
          <select :aria-label="row.field.scriptName + ' 值状态'" :value="row.mode" @change="editField(row, $event.target.value, row.initial)">
            <option value="VALUE">填写值</option><option value="NULL">显式 null</option><option value="MISSING">不传此字段</option>
          </select>
          <select v-if="row.mode === 'VALUE' && row.type === 'BOOLEAN'" :id="'designer-input-' + row.field.scriptName" :value="row.text" @change="editField(row, 'VALUE', $event.target.value)">
            <option>true</option><option>false</option>
          </select>
          <code-input v-else-if="row.mode === 'VALUE' && ['LIST','MAP','OBJECT'].includes(row.type)"
            :label="row.field.scriptName + ' 样例值'" :height="120" :model-value="row.text"
            @update:model-value="editField(row, 'VALUE', $event)" />
          <el-input v-else-if="row.mode === 'VALUE'" :id="'designer-input-' + row.field.scriptName" :aria-label="row.field.scriptName + ' 样例值'"
            :model-value="row.text"
            @update:model-value="editField(row, 'VALUE', $event)" />
          <span v-if="fieldErrors[row.field.scriptName]" class="json-error">{{ fieldErrors[row.field.scriptName] }}</span>
        </div>
      </div>
      <monaco-editor v-else
        v-model:value="paramsJson"
        language="json"
        height="max(160px, calc(260px + var(--dialog-resize-height-delta, 0px)))"
        @change="validateJson"
      />
      <div v-if="jsonError" class="json-error">{{ jsonError }}</div>

      <div v-if="result" ref="testResult" class="test-result">
        <el-alert
          :title="resultThrottled ? executionStatusLabel(result.executionStatus) : result.success ? '执行成功' : '执行失败'"
          :type="resultThrottled ? 'warning' : result.success ? 'success' : 'error'"
          :description="executionStatusHint(result.executionStatus)"
          :closable="false"
          show-icon
        />
        <p v-if="isExperiment && result.groupCode" class="result-meta">
          命中分组 {{ result.groupName || result.groupCode }}（{{ result.groupCode }}） · 执行规则 v{{ result.ruleVersion }}
        </p>
        <el-tabs v-model="activeTab" class="result-tabs">
          <el-tab-pane label="本次输入" name="input">
            <pre class="result-pre">{{ lastInputText }}</pre>
          </el-tab-pane>
          <el-tab-pane label="执行输出" name="output">
            <pre class="result-pre">{{ formatOutput(result.output) }}</pre>
          </el-tab-pane>
          <el-tab-pane label="表达式追踪树" name="tree" lazy>
            <div class="result-trace">
              <trace-tree
                :trace-info="traceInfoJson"
                :model-type="modelType"
                :definition-model="testedModel"
                :model-data="testedModel"
                :input-params="lastInputText"
                :output-result="outputResultJson"
                :execute-time-ms="result.executeTimeMs"
              />
            </div>
          </el-tab-pane>
          <el-tab-pane v-if="result.errorMessage" :label="resultThrottled ? '容量提示' : '错误信息'" name="error">
            <pre class="result-pre" :class="resultThrottled ? 'capacity-pre' : 'error-pre'">{{ result.errorMessage }}</pre>
            <rule-validation-report v-if="result.executionIssues?.length" :report="{ scope: 'EXECUTION', valid: false, errors: result.executionIssues, warnings: [] }" locatable @locate="locateExecutionIssue" />
            <details v-if="result.executionErrorDetail" class="execution-error-detail"><summary>技术详情</summary><pre class="result-pre">{{ result.executionErrorDetail }}</pre></details>
          </el-tab-pane>
        </el-tabs>
        <div class="result-meta">耗时 {{ result.executeTimeMs || 0 }} ms</div>
      </div>
    </div>
    <template v-slot:footer>
      <slot name="save-sample" :text="paramsJson" :disabled="schemaLoading || executing || invalidInput">
        <save-rule-test-input v-if="targetType === 'RULE'" :definition-id="definitionId" :project-id="projectId"
          :read-input="() => paramsJson" :disabled="schemaLoading || executing || invalidInput" @saved="defaultSaved" />
      </slot>
      <el-button size="small" @click="close">关闭</el-button>
      <el-button size="small" :disabled="schemaLoading || executing" @click="resetParams">重置样例</el-button>
      <el-button
        size="small"
        type="primary"
        :icon="ElIconVideoPlay"
        :loading="executing"
        :disabled="schemaLoading || executing || invalidInput"
        @click="execute"
      >
        执行测试
      </el-button>
    </template>
  </el-dialog>
</template>

<script>
import SaveRuleTestInput from '@/components/test/SaveRuleTestInput.vue'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { schemaFieldsToTestFields } from '@/utils/testSchema'
import { normalizeVarType } from '@/constants/conditionOperators'
import { inputObject, inputAt, changeTestInput } from '@/utils/designerTestInputs'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import { readTraceModel } from '@/utils/traceSnapshot'
import { markRaw } from 'vue'
import { VideoPlay as ElIconVideoPlay } from '@element-plus/icons-vue'
import { $emit } from '../../utils/gogocodeTransfer'
import { executeRule, getRuleTestSchema } from '@/api/definition'
import { getExperimentPreviewSchema, executeExperimentPreview } from '@/api/testRuns'
import { offlineDefaults } from '@/views/test/testRunTools'
import MonacoEditor from '@/components/MonacoEditor'
import CodeInput from './CodeInput.vue'
import TraceTree from '@/components/common/TraceTree.vue'
import DialogResizeHandle from '@/components/common/DialogResizeHandle.vue'
import RuleValidationReport from '@/components/rule/RuleValidationReport.vue'
import { normalizeTestResult, formatTestOutput } from '@/utils/testResult'
import { executionStatusLabel, executionStatusHint } from '@/utils/executionStatus'
import { executionSourceKey, executionSourceLabel, requireExecutionIdentity } from '@/utils/ruleTestExecutionSource'

/**
 * 九类设计器和分流实验共用的试算窗口。规则按 executionSource 试算，实验只接受离线配置预览。
 * 预览时提供 modelJsonProvider 读取最新画布，指定修订或发布快照时仅按该来源执行。
 * 字段编辑与 JSON 编辑共享 paramsJson，避免两套状态在切换输入方式时互相覆盖。
 */
export default {
  data() {
    return {
      paramsJson: '{}',
      inputMode: 'json',
      schemaFields: [],
      fieldEdits: Object.create(null),
      fieldErrors: Object.create(null),
      lastInputText: '',
      jsonError: '',
      result: null,
      lastInput: null,
      testedModelJson: null,
      pendingLocation: null,
      executing: false,
      activeTab: 'output',
      resolvedTemplate: null,
      resolvedIdentity: null,
      schemaDiagnostics: [],
      schemaLoading: false,
      schemaSourceError: '',
      schemaRequestId: 0,
      executionRequestId: 0,
      sampleOwnerKey: '',
      lastGeneratedParams: '{}',
      requestTimeoutMs: 180000,
      ElIconVideoPlay: markRaw(ElIconVideoPlay),
    }
  },
  name: 'DesignerTestDialog',
  components: { CodeInput, SaveRuleTestInput, DismissibleGuidance, MonacoEditor, TraceTree, DialogResizeHandle, RuleValidationReport },
  props: {
    visible: {
      type: Boolean,
      default: false,
    },
    definitionId: {
      type: [String, Number],
      default: null,
    },
    executionSource: { type: Object, default: null },
    executionSourceName: { type: String, default: '' },
    targetType: {
      type: String,
      default: 'RULE',
    },
    projectId: {
      type: [String, Number],
      default: null,
    },
    modelType: {
      type: String,
      default: '',
    },
    modelJson: {
      type: [Object, String],
      default: null,
    },
    modelJsonProvider: {
      type: Function,
      default: null,
    },
    savedSample: { type: [String, Object], default: null },
    paramsTemplate: {
      type: [Object, String],
      default: () => ({}),
    },
  },
  computed: {
    isExperiment() { return this.targetType === 'EXPERIMENT' },
    invalidInput() {
      return Boolean(this.jsonError) || Object.keys(this.fieldErrors).length > 0
        || (this.isExperiment && (!this.resolvedIdentity?.modelDigest || !!this.schemaSourceError))
    },
    inputRows() {
      let input
      try { input = inputObject(this.paramsJson) } catch { return [] }
      return this.schemaFields.map(field => {
        const name = field.scriptName, value = inputAt(input, name), type = normalizeVarType(field.fieldType)
        const mode = value === undefined ? 'MISSING' : value === null ? 'NULL' : 'VALUE'
        const text = typeof value === 'string' ? value : mode === 'VALUE' ? stringifyExactJson(value) : ''
        return { field, mode, type, text: this.fieldEdits[name] ?? text,
          initial: ({ NUMBER: '0', BOOLEAN: 'false', LIST: '[]', OBJECT: '{}', MAP: '{}' }[type] ?? '') }
      })
    },
    testedModel() {
      // 仅给未带模型的旧追踪补充本次提交的快照，不能用正在编辑的内容还原历史执行。
      return readTraceModel(this.testedModelJson, this.modelType)
    },
    resultThrottled() {
      return Boolean(this.result && this.result.executionStatus === 'THROTTLED')
    },
    traceInfoJson() {
      return this.result && this.result.traces
        ? JSON.stringify(this.result.traces)
        : ''
    },
    outputResultJson() {
      return this.result && this.result.hasOutput
        ? JSON.stringify(this.result.output)
        : ''
    },
    innerVisible: {
      get() {
        return this.visible
      },
      set(value) {
        $emit(this, 'update:visible', value)
      },
    },
  },
  watch: {
    executionSource: { deep: true, handler() { this.executionContextChanged() } },
    definitionId() { this.executionContextChanged() },
    projectId() { this.executionContextChanged() },
    visible(value) {
      if (value) this.open()
      else this.invalidateRequests()
    },
    paramsTemplate: {
      deep: true,
      handler() {
        if (this.visible && !this.schemaLoading && this.paramsJson === this.lastGeneratedParams) this.resetParams()
      },
    },
  },
  beforeUnmount() { this.invalidateRequests() },
  methods: {
    changeInputMode(mode) {
      if (Object.keys(this.fieldErrors).length) return this.$message.error('请先修正字段值')
      if (mode === 'fields') {
        try { inputObject(this.paramsJson) } catch (error) { return this.$message.error(error.message) }
      }
      this.inputMode = mode
    },
    /**
     * 按类型更新 JSON，未通过校验的文本只留在 fieldEdits，避免污染可提交参数。
     *
     * @param {object} row 当前输入行，row.field 含字段路径和类型
     * @param {'VALUE'|'MISSING'|'NULL'} mode 区分填写、不传和显式置空
     * @param {string} text 输入原文或该类型的初始值
     */
    editField(row, mode, text) {
      const key = row.field.scriptName
      try {
        this.paramsJson = changeTestInput(this.paramsJson, row.field, mode, text)
        delete this.fieldEdits[key]
        delete this.fieldErrors[key]
      } catch (error) { this.fieldEdits[key] = text; this.fieldErrors[key] = error.message }
    },
    /** 记录试算时的模型原文，弹窗关闭后再通知设计器定位，防止焦点被弹窗夺回。 */
    locateExecutionIssue(issue) {
      this.pendingLocation = { ...issue, checkedModelJson: this.testedModelJson }
      this.close()
    },
    async emitPendingLocation() {
      if (!this.pendingLocation) return
      const target = this.pendingLocation
      this.pendingLocation = null
      await this.$nextTick()
      this.$emit('locate', target)
    },
    executionStatusLabel,
    executionStatusHint,
    executionSourceLabel,
    executionContextChanged() {
      this.invalidateRequests()
      this.result = null
      this.lastInput = null
      if (this.visible) this.open()
    },
    /** 把定义、项目和来源组合成请求标识。仅预览及旧画布模式还需比较模型原文。 */
    executionContextKey() {
      return JSON.stringify([this.definitionId, this.projectId, executionSourceKey(this.executionSource),
        this.executionSource && this.executionSource.sourceType !== 'PREVIEW' ? null : this.currentModelJson()])
    },
    /**
     * 字段样例和正式点击测试共用此方法，避免展示某版字段却运行另一版脚本。
     *
     * @returns {object} 指定已保存目标时只含来源，预览时还带模型类型和画布快照
     */
    executionSourcePayload() {
      if (this.executionSource && this.executionSource.sourceType !== 'PREVIEW') return { executionSource: { ...this.executionSource } }
      return {
        ...(this.executionSource ? { executionSource: { ...this.executionSource } } : {}),
        modelType: this.modelType || undefined,
        modelJson: this.currentModelJson(),
      }
    },
    /**
     * 以目标、项目和测试来源区分输入归属。同一来源重开保留手工编辑，
     * 首次加载样例期间若用户已输入内容，也不能被稍后返回的默认值覆盖。
     */
    async open() {
      this.pendingLocation = null
      this.executionRequestId++
      this.executing = false
      this.result = null
      this.lastInput = null
      this.activeTab = 'output'
      this.resolvedTemplate = null
      this.resolvedIdentity = null
      this.schemaDiagnostics = []
      this.schemaSourceError = ''
      const owner = `${this.targetType}:${this.definitionId}:${this.projectId}:${executionSourceKey(this.executionSource)}`
      if (owner !== this.sampleOwnerKey) {
        this.sampleOwnerKey = owner
        this.schemaFields = []
        this.inputMode = 'json'
        this.resetParams()
      }
      const hadFields = this.schemaFields.length > 0
      const inputAtOpen = this.paramsJson
      const wasEdited = inputAtOpen !== this.lastGeneratedParams || Object.keys(this.fieldEdits).length > 0
      const requestId = ++this.schemaRequestId
      await this.loadTestSchema(requestId)
      if (requestId !== this.schemaRequestId) return
      if (!this.schemaFields.length) this.inputMode = 'json'
      if (!wasEdited && this.paramsJson === inputAtOpen && !Object.keys(this.fieldEdits).length) {
        this.resetParams()
        if (!hadFields && this.schemaFields.length) this.changeInputMode('fields')
      }
    },
    invalidateRequests() {
      this.schemaRequestId++
      this.executionRequestId++
      this.schemaLoading = false
      this.executing = false
    },
    /**
     * 按当前测试来源读取输入字段和样例。旧请求或错误来源的响应不能替换当前表单。
     * 若所选来源解析失败，可展示已保存的默认样例，执行仍须先解决来源错误。
     *
     * @param {number} [requestId] 当前窗口本轮字段加载序号，关闭或换版时作废
     */
    async loadTestSchema(requestId = ++this.schemaRequestId) {
      const modelJson = this.currentModelJson()
      if (!this.definitionId && !modelJson) return
      this.schemaLoading = true
      const context = this.executionContextKey()
      const definitionId = this.definitionId
      const source = this.executionSource ? { ...this.executionSource } : null
      try {
        const response = this.isExperiment ? await getExperimentPreviewSchema(this.modelJson) : await getRuleTestSchema({
          targetType: this.targetType || 'RULE',
          targetId: this.definitionId,
          projectId: Number(this.projectId) > 0 ? this.projectId : undefined,
          ...this.executionSourcePayload(),
        })
        const schema =
          response && response.data !== undefined ? response.data : response
        if (requestId !== this.schemaRequestId || context !== this.executionContextKey()) return
        requireExecutionIdentity(schema?.executionIdentity, definitionId, source)
        this.resolvedIdentity = schema?.executionIdentity || null
        this.schemaFields = schemaFieldsToTestFields(schema?.inputs)
        if (this.isExperiment) {
          if (this.resolvedIdentity?.sourceType !== 'PREVIEW' || !this.resolvedIdentity.modelDigest) {
            throw new Error('未能核对当前分流配置，请重新打开测试')
          }
          this.resolvedTemplate = { ...schema.sampleParams, ...offlineDefaults(),
            ...(this.modelJson.routingMode === 'RATIO' ? { __route_random: 0 } : {}) }
        } else if (schema && schema.sampleParams) {
          this.resolvedTemplate = schema.sampleParamsJson || schema.sampleParams
        }
        this.schemaDiagnostics =
          schema && Array.isArray(schema.diagnostics) ? schema.diagnostics : []
      } catch (e) {
        if (requestId === this.schemaRequestId && context === this.executionContextKey()) {
          this.schemaSourceError = e.message || '测试字段解析失败'
          this.schemaDiagnostics = [this.schemaSourceError]
          if (source && definitionId && this.targetType === 'RULE' && this.savedSample == null) {
            try {
              const { data } = await getRuleTestSchema({ targetType: 'RULE', targetId: definitionId })
              if (requestId === this.schemaRequestId && context === this.executionContextKey() && data?.savedDefault)
                this.resolvedTemplate = data.sampleParamsJson || data.sampleParams
            } catch { /* 继续显示所选测试来源的诊断。 */ }
          }
        }
      } finally {
        if (requestId === this.schemaRequestId) this.schemaLoading = false
      }
    },
    defaultSaved(text) {
      this.resolvedTemplate = text
      this.lastGeneratedParams = text
    },
    resetParams() {
      this.fieldErrors = Object.create(null)
      this.fieldEdits = Object.create(null)
      const template = this.savedSample ?? this.normalizeTemplate()
      try { this.paramsJson = stringifyExactJson(typeof template === 'string' ? parseExactJson(template) : template, 2) }
      catch { this.paramsJson = this.formatJson(template) }
      this.lastGeneratedParams = this.paramsJson
      this.jsonError = ''
    },
    normalizeTemplate() {
      if (this.resolvedTemplate !== null) return this.resolvedTemplate
      if (typeof this.paramsTemplate === 'string') {
        try {
          return JSON.parse(this.paramsTemplate || '{}')
        } catch (e) {
          return {}
        }
      }
      return this.paramsTemplate || {}
    },
    validateJson(value) {
      this.jsonError = ''
      if (!value || !value.trim()) return
      try {
        JSON.parse(value)
      } catch (e) {
        this.jsonError = 'JSON 格式错误：' + e.message
      }
    },
    async previewExperiment(params) {
      const modelDigest = this.resolvedIdentity.modelDigest
      const { data } = await executeExperimentPreview({ experiment: this.modelJson, modelDigest, params }, this.requestTimeoutMs)
      const result = data?.results?.[0]
      if (result?.executionIdentity?.sourceType !== 'PREVIEW' || result.executionIdentity.modelDigest !== modelDigest) {
        throw new Error('试算结果与当前分流配置不匹配，请重新打开测试')
      }
      return { ...result, groupCode: data.groupCode, groupName: data.groupName, ruleVersion: data.ruleVersion }
    },
    executeRuleInput(params, exact) {
      const sourcePayload = this.executionSourcePayload()
      this.testedModelJson = sourcePayload.modelJson || null
      const payload = {
        definitionId: this.definitionId,
        projectId: Number(this.projectId) > 0 ? this.projectId : undefined,
        ...sourcePayload,
        params,
      }
      const wire = JSON.stringify(params) === stringifyExactJson(exact)
        ? payload : stringifyExactJson({ ...payload, params: exact })
      return executeRule(wire, this.requestTimeoutMs)
    },
    /**
     * 固定本次输入和画布后提交试算。普通 JSON 往返会损失精度时改用精确序列化的请求文本。
     * 展示前复核请求序号、画布与服务端返回的执行身份。结果中的错误和追踪一并保留。
     */
    async execute() {
      if (this.schemaLoading || this.executing) return
      if (this.executionSource && this.schemaSourceError) {
        this.$message.error(this.schemaSourceError)
        return
      }
      if (this.invalidInput) {
        this.$message.error('请先修正 JSON 格式错误')
        return
      }
      let params, exact
      try {
        exact = inputObject(this.paramsJson)
        params = JSON.parse(this.paramsJson || '{}')
      } catch (e) {
        this.jsonError = 'JSON 格式错误：' + e.message
        return
      }
      this.executing = true
      const requestId = ++this.executionRequestId
      const context = this.executionContextKey()
      const definitionId = this.definitionId
      const source = this.executionSource ? { ...this.executionSource } : null
      this.result = null
      this.lastInput = params
      this.lastInputText = this.paramsJson
      try {
        const res = this.isExperiment ? await this.previewExperiment(exact) : await this.executeRuleInput(params, exact)
        if (requestId !== this.executionRequestId || context !== this.executionContextKey()) return
        const result = normalizeTestResult(res)
        requireExecutionIdentity(result.executionIdentity, definitionId, source)
        this.result = result
        this.activeTab =
          this.result && this.result.errorMessage ? 'error' : 'output'
      } catch (e) {
        if (requestId !== this.executionRequestId) return
        this.result = normalizeTestResult({
          success: false,
          errorMessage: e.message || '执行异常',
          executeTimeMs: 0,
          result: null,
        })
        this.activeTab = 'error'
      } finally {
        if (requestId === this.executionRequestId) {
          this.executing = false
          await this.$nextTick()
          if (requestId === this.executionRequestId && this.visible && this.result) {
            const resultElement = this.$refs.testResult
            if (resultElement?.scrollIntoView) resultElement.scrollIntoView({ block: 'start' })
          }
        }
      }
    },
    close() {
      this.invalidateRequests()
      this.innerVisible = false
    },
    /**
     * 优先调用父设计器的取值函数，适用于尚未同步到属性的图节点或脚本编辑。
     *
     * @returns {string|null} 当前模型 JSON 原文，未提供模型时返回 null
     */
    currentModelJson() {
      const currentModel = this.modelJsonProvider
        ? this.modelJsonProvider()
        : this.modelJson
      return typeof currentModel === 'string'
        ? currentModel
        : currentModel
        ? JSON.stringify(currentModel)
        : null
    },
    formatJson(value) {
      if (value === null || value === undefined) return '{}'
      try {
        return JSON.stringify(
          typeof value === 'string' ? JSON.parse(value) : value,
          null,
          2
        )
      } catch (e) {
        return String(value)
      }
    },
    formatOutput(value) {
      return this.isExperiment && value !== undefined ? stringifyExactJson(value, 2) : formatTestOutput(value)
    },
  },
  emits: ['update:visible', 'locate'],
}
</script>

<style scoped>
.designer-test-dialog {
  min-height: 340px;
}
.preview-notice { margin-bottom: 12px; }
.test-settings { margin-bottom: 12px; }
.test-settings summary { cursor: pointer; width: fit-content; }
.test-settings[open] summary { margin-bottom: 8px; }
.test-input-fields { display: grid; gap: 12px; margin: 12px 0; }
.test-input-row { display: grid; gap: 6px 10px; grid-template-columns: auto minmax(0, 1fr); align-items: center; }
.test-input-row label, .test-input-row .json-error { grid-column: 1 / -1; overflow-wrap: anywhere; }
.test-input-row label code { margin-inline-start: 6px; color: var(--tianshu-text-secondary); }
.test-input-row select { min-height: 30px; padding: 3px 7px; color: var(--el-text-color-primary); background: var(--el-bg-color); border: 1px solid var(--el-border-color); border-radius: 4px; }
.editor-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--tianshu-text-primary);
  margin-bottom: 8px;
}
.schema-loading {
  margin-bottom: 8px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.json-error {
  color: var(--tianshu-danger-text);
  font-size: 12px;
  margin-top: 6px;
}
.test-result {
  margin-top: 14px;
}
.result-tabs {
  margin-top: 10px;
}
.result-trace {
  max-height: 420px;
  overflow: auto;
}
.result-pre {
  background: var(--tianshu-bg-muted);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  padding: 10px 12px;
  margin: 0;
  max-height: 220px;
  overflow: auto;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}
.error-pre {
  background: var(--tianshu-danger-bg);
  border-color: var(--tianshu-danger-border);
  color: var(--tianshu-danger-text);
}
.capacity-pre {
  background: var(--tianshu-warning-bg);
  border-color: var(--tianshu-warning-border);
  color: var(--tianshu-warning-text);
}
.result-meta {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  text-align: right;
}
</style>
