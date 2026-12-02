<template>
  <div class="ct-designer uiue-compact-workbench uiue-compact-designer">
    <!-- 顶部工具栏 -->
    <div class="ct-header">
      <div class="ct-title-area">
        <el-button
          size="small"
          :icon="ElIconBack"
          class="uiue-detail-back"
          aria-label="返回"
          data-designer-back
          title="返回"
          @click="$router.back()"
        />
        <el-icon class="ct-title-icon"><el-icon-data-analysis /></el-icon>
        <span class="ct-title">交叉表设计器</span>
        <el-tag size="small" type="info" style="margin-left: 8px">
          {{ model.rowHeaders.length }} 行 × {{ model.colHeaders.length }} 列
        </el-tag>
      </div>
      <div class="ct-toolbar designer-version-toolbar">
        <rule-draft-read-only
          :visible="!canEditDraft"
          :loading="!draftGuardLoaded"
          :load-error="Boolean(draftGuardError) || varsLoadError"
          :revision-label="viewRevisionLabel"
          :revision-state="viewRevision ? viewRevision.state : ''"
          :can-fork="canForkViewRevision"
          :has-editable-draft="hasPendingDraft"
          :source-options="designerSourceOptions"
          :selected-source="selectedDesignerSource"
          :source-loading="designerSourcesLoading"
          :disabled="designerBusy"
          :read-only-reason="designerReadOnlyReason"
          :can-test-frozen="designerCanTest && referenceCatalogMode === 'FROZEN'"
          :migration-required="draftGuardLoaded && frozenReferenceCatalog?.localEditingAllowed === false"
          @test-frozen="handleTest"
          @open-migration="$router.push('/transfer')"
          @retry="startViewedRevisionRefresh(true)"
          @go-lifecycle="goRuleLifecycle"
          @fork="forkViewRevision"
          @change-source="switchDesignerSource"
          @delete-source="deleteDesignerSource"
        />
        <el-button-group>
          <el-button size="small" :icon="ElIconPlus" @click="addRow"
            >添加行</el-button
          >
          <el-button size="small" :icon="ElIconPlus" @click="addColumn"
            >添加列</el-button
          >
        </el-button-group>
        <el-divider direction="vertical" />
        <rule-designer-action-bar
          @check="handleCheck"
          @locate="locateDesignerIssue"
          :issue-context="incomingValidationIssue"
          :can-edit="canEditDraft"
          :can-test="designerCanTest"
          :state="designerActionState"
          :busy="designerBusy"
          :recovery="designerRecoveryCandidate"
          :report="designerValidationReport"
          @save="handleSave"
          @compile="handleCompile"
          @test="handleTest"
          @publish="handlePublish"
          @restore="restoreDesignerRecovery"
          @discard-recovery="discardDesignerRecovery"
        />
      </div>
    </div>

    <rule-designer-status :state="designerActionState" :field-count="varPickerOptions.length" :loading="loadingVars" :source-label="viewRevisionLabel" :reference-mode="referenceCatalogMode" :can-use-current-resources="canEnterDesignerLivePreview" @refresh-references="refreshLiveReferences" @use-current="runDesignerAction(enterDesignerLivePreview)" />
    <rule-designer-dialogs :choice="designerChoice" @resolve="resolveDesignerChoice" />



    <!-- 维度变量定义 -->
    <div class="ct-dim-panel">
      <div class="ct-dim-card">
        <div class="dim-label">
          <el-icon class="dim-icon row-icon"><el-icon-s-unfold /></el-icon>
          行维度
        </div>
        <operand-picker
          :vars="varPickerOptions"
          :selected-vars="selectedVarPickerOptions"
          :value="model.rowVar.operand"
          :allowed-kinds="readOperandKinds"
          placeholder="选择行维度字段或路径"
          style="margin-bottom: 6px"
          @input="(operand) => requestDimOperand('rowVar', operand)"
        />
        <el-input
          v-model="model.rowVar.varLabel"
          size="small"
          placeholder="中文名称（如 纳税人类型）"
          style="margin-bottom: 6px"
        />
      </div>
      <div class="ct-dim-cross">
        <div class="cross-label">×</div>
        <div class="cross-desc">{{ model.resultVar.varLabel || '结果值' }}</div>
      </div>
      <div class="ct-dim-card">
        <div class="dim-label">
          <el-icon class="dim-icon col-icon"><el-icon-s-fold /></el-icon> 列维度
        </div>
        <operand-picker
          :vars="varPickerOptions"
          :selected-vars="selectedVarPickerOptions"
          :value="model.colVar.operand"
          :allowed-kinds="readOperandKinds"
          placeholder="选择列维度字段或路径"
          style="margin-bottom: 6px"
          @input="(operand) => requestDimOperand('colVar', operand)"
        />
        <el-input
          v-model="model.colVar.varLabel"
          size="small"
          placeholder="中文名称（如 货物类别）"
          style="margin-bottom: 6px"
        />
      </div>
      <div class="ct-dim-card">
        <div class="dim-label">
          <el-icon class="dim-icon result-icon"><el-icon-finished /></el-icon>
          结果变量
        </div>
        <operand-picker
          :vars="varPickerOptions"
          :selected-vars="selectedVarPickerOptions"
          :value="model.resultVar.operand"
          :allowed-kinds="writeOperandKinds"
          writable-only
          placeholder="选择结果字段或路径"
          style="margin-bottom: 6px"
          @input="(operand) => setDimOperand('resultVar', operand)"
        />
        <el-input
          v-model="model.resultVar.varLabel"
          size="small"
          placeholder="中文名称（如 适用税率）"
          style="margin-bottom: 6px"
        />
        <el-select
          v-model="model.resultVar.varType"
          size="small"
          style="width: 100%; margin-top: 6px"
        >
          <el-option
            v-for="opt in varTypeFormOptions"
            :key="opt.value"
            :label="opt.label"
            :value="opt.value"
          />
        </el-select>
      </div>
    </div>

    <!-- 交叉矩阵 -->
    <div class="ct-matrix-wrap">
      <table class="ct-matrix">
        <colgroup>
          <col class="col-row-header" />
          <col
            v-for="(col, ci) in model.colHeaders"
            :key="'col-' + ci"
            class="col-data"
          />
          <col class="col-action" />
        </colgroup>
        <thead>
          <tr>
            <!-- 左上角交叉单元格 -->
            <th class="corner-cell">
              <div class="corner-row">{{ model.rowVar.varLabel || '行' }}</div>
              <div class="corner-divider" />
              <div class="corner-col">{{ model.colVar.varLabel || '列' }}</div>
            </th>
            <!-- 列头单元格 -->
            <th
              v-for="(col, ci) in model.colHeaders"
              :key="'ch-' + ci" :data-validation-path="`$.colHeaderOperands[${ci}]`"
              class="col-header-cell"
            >
              <div class="header-cell-inner">
                <operand-picker
                  :value="model.colHeaderOperands[ci]"
                  :vars="varPickerOptions"
                  :functions="projectFunctions"
                  :allowed-kinds="valueOperandKinds"
                  :expected-type="model.colVar.varType"
                  size="small"
                  placeholder="选择列值"
                  class="header-input"
                  @input="(operand) => setHeaderOperand('col', ci, operand)"
                />
                <el-tooltip content="删除此列" placement="top">
                  <el-button
                    link
                    size="small"
                    :icon="ElIconClose"
                    class="delete-col-btn"
                    aria-label="删除此列"
                    title="删除此列"
                    @click="requestRemoveColumn(ci)"
                  />
                </el-tooltip>
              </div>
            </th>
            <!-- 添加列按钮 -->
            <th class="add-col-cell">
              <el-button
                link
                size="small"
                :icon="ElIconPlus"
                aria-label="添加列"
                title="添加列"
                @click="addColumn"
                style="color: var(--el-color-primary)"
              />
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, ri) in model.rowHeaders" :key="'row-' + ri" :data-validation-path="`$.rowHeaderOperands[${ri}]`">
            <!-- 行头单元格 -->
            <td class="row-header-cell">
              <div class="row-header-inner">
                <operand-picker
                  :value="model.rowHeaderOperands[ri]"
                  :vars="varPickerOptions"
                  :functions="projectFunctions"
                  :allowed-kinds="valueOperandKinds"
                  :expected-type="model.rowVar.varType"
                  size="small"
                  placeholder="选择行值"
                  class="header-input"
                  @input="(operand) => setHeaderOperand('row', ri, operand)"
                />
                <el-tooltip content="删除此行" placement="right">
                  <el-button
                    link
                    size="small"
                    type="danger"
                    :icon="ElIconClose"
                    class="delete-row-btn"
                    aria-label="删除此行"
                    title="删除此行"
                    @click="requestRemoveRow(ri)"
                  />
                </el-tooltip>
              </div>
            </td>
            <!-- 数据单元格 -->
            <td
              v-for="(col, ci) in model.colHeaders"
              :key="'cell-' + ri + '-' + ci" :data-validation-path="`$.cellOperands[${ri}][${ci}]`"
              :class="[
                'data-cell',
                {
                  'cell-filled': isCellFilled(ri, ci),
                  'cell-focused': focusedCell === ri + '_' + ci,
                },
              ]"
            >
              <operand-picker
                :value="model.cellOperands[ri][ci]"
                :vars="varPickerOptions"
                :functions="projectFunctions"
                :allowed-kinds="valueOperandKinds"
                :expected-type="model.resultVar.varType"
                size="small"
                placeholder="选择结果值"
                class="cell-input"
                @input="(operand) => setCellOperand(ri, ci, operand)"
              />
            </td>
            <!-- 行操作 -->
            <td class="add-row-cell" />
          </tr>
          <!-- 添加行按钮行 -->
          <tr>
            <td class="add-row-trigger" @click="addRow">
              <el-button
                link
                size="small"
                type="primary"
                :icon="ElIconPlus"
                >添加行</el-button
              >
            </td>
            <td
              v-for="(col, ci) in model.colHeaders"
              :key="'add-' + ci"
              class="add-row-trigger"
              @click="addRow"
            />
            <td class="add-row-trigger" />
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 说明预览 -->
    <div class="ct-preview">
      <el-icon class="preview-icon"><el-icon-info /></el-icon>
      <span
        >查询逻辑：当 <strong>{{ model.rowVar.varCode || '行变量' }}</strong> =
        [行值] 且 <strong>{{ model.colVar.varCode || '列变量' }}</strong> =
        [列值] 时，输出
        <strong>{{ model.resultVar.varCode || '结果变量' }}</strong> =
        [对应单元格值]</span
      >
    </div>

    <!-- 脚本预览/编辑面板 -->
    <script-panel
      v-if="definitionId"
      :compile-result="designerCompileResult"
      :references="projectRefs"
      :version-references="scriptVersionReferences"
      :functions="projectFunctions"
    />

    <designer-test-dialog
      @locate="locateDesignerIssue"
      v-model:visible="testVisible"
      :execution-source="designerTestExecutionSource"
      :execution-source-name="viewRevisionLabel"
      :definition-id="definitionId"
      :project-id="projectIdForRefs"
      model-type="CROSS"
      :model-json-provider="serializeDesignerDraft"
      :params-template="testParamsTemplate"
    />
  </div>
</template>

<script>
import { parseDesignerModelJson } from '@/utils/designerModelJson'
import { markRaw } from 'vue'
import {
  DataAnalysis as ElIconDataAnalysis,
  Expand as ElIconSUnfold,
  Fold as ElIconSFold,
  Finished as ElIconFinished,
  InfoFilled as ElIconInfo,
  Back as ElIconBack,
  Plus as ElIconPlus,
  Document as ElIconDocument,
  Cpu as ElIconCpu,
  VideoPlay as ElIconVideoPlay,
  Close as ElIconClose,
} from '@element-plus/icons-vue'
import { VAR_TYPE_FORM_OPTIONS } from '@/constants/varTypes'
import varPickerMixin from '@/mixins/varPickerMixin'
import ruleDraftMixin from '@/mixins/ruleDraftMixin'
import DesignerTestDialog from '@/components/common/DesignerTestDialog.vue'
import OperandPicker from '@/components/common/OperandPicker.vue'
import ScriptPanel from '@/components/common/ScriptPanel.vue'
import RuleDraftReadOnly from '@/components/rule/RuleDraftReadOnly.vue'
import RuleDesignerActionBar from '@/components/rule/RuleDesignerActionBar.vue'
import {
  collectOperandReferences,
  compileOperand,
  createLiteralOperand,
  operandFromReferenceFields,
  syncOperandReference,
} from '@/utils/operand'
import { getExpressionContext } from '@/constants/expressionContexts'

export default {
  data() {
    return {
      definitionId: null,
      contentLoaded: false,
      model: {
        rowVar: { varCode: '', varLabel: '', varType: 'STRING' },
        colVar: { varCode: '', varLabel: '', varType: 'STRING' },
        resultVar: { varCode: '', varLabel: '', varType: 'NUMBER' },
        rowHeaders: [''],
        colHeaders: [''],
        cells: [['']],
        rowHeaderOperands: [null],
        colHeaderOperands: [null],
        cellOperands: [[null]],
      },
      readOperandKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      writeOperandKinds: getExpressionContext('WRITE_TARGET').allowedKinds,
      valueOperandKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      focusedCell: null,
      testVisible: false,
      testParamsTemplate: {},
      varTypeFormOptions: VAR_TYPE_FORM_OPTIONS,
      ElIconBack: markRaw(ElIconBack),
      ElIconPlus: markRaw(ElIconPlus),
      ElIconDocument: markRaw(ElIconDocument),
      ElIconCpu: markRaw(ElIconCpu),
      ElIconVideoPlay: markRaw(ElIconVideoPlay),
      ElIconClose: markRaw(ElIconClose),
    }
  },
  components: {
    RuleDesignerActionBar,
    RuleDraftReadOnly,
    DesignerTestDialog,
    OperandPicker,
    ScriptPanel,
    ElIconDataAnalysis,
    ElIconSUnfold,
    ElIconSFold,
    ElIconFinished,
    ElIconInfo,
  },
  name: 'CrossTable',
  mixins: [varPickerMixin, ruleDraftMixin],
  created() {
    this.definitionId = this.$route.params.id
    this.loadContent()
  },
  methods: {
    filledMatrixCells(predicate = () => true) {
      return this.model.cells.reduce((total, row, ri) => total + row.filter((value, ci) => {
        if (!predicate(ri, ci)) return false
        const operand = this.model.cellOperands[ri]?.[ci]
        return operand && operand.kind !== 'LITERAL' || value !== '' && value != null
      }).length, 0)
    },
    async confirmMatrixChange(message, count) {
      if (!count) return true
      try {
        await this.$confirm(`${message} 影响 ${count} 个已配置结果。`, '确认矩阵变更', {
          type: 'warning', confirmButtonText: '继续变更', cancelButtonText: '保留配置',
        })
        return true
      } catch { return false }
    },
    async requestDimOperand(key, operand) {
      if (JSON.stringify(this.model[key].operand) === JSON.stringify(operand)) return
      if (!await this.confirmMatrixChange('更换维度字段会改变条件含义，现有矩阵结果将清空，需要重新填写。', this.filledMatrixCells())) return
      this.setDimOperand(key, operand)
      this.model.cells = this.model.cells.map(row => row.map(() => ''))
      this.model.cellOperands = this.model.cellOperands.map(row => row.map(() => null))
    },
    async requestRemoveRow(index) {
      if (this.model.rowHeaders.length <= 1) return this.removeRow(index)
      if (await this.confirmMatrixChange('删除该行将移除这一行的结果，其他行保持不变。', this.filledMatrixCells(ri => ri === index))) this.removeRow(index)
    },
    async requestRemoveColumn(index) {
      if (this.model.colHeaders.length <= 1) return this.removeColumn(index)
      if (await this.confirmMatrixChange('删除该列将移除这一列的结果，其他列保持不变。', this.filledMatrixCells((_ri, ci) => ci === index))) this.removeColumn(index)
    },
    collectSelectedVarItems() {
      const items = []
      const add = (operand) =>
        collectOperandReferences(operand).forEach((reference) =>
          items.push({
            varCode: reference.code,
            _varId: reference.refId,
            _refType: reference.refType,
            varType: reference.valueType,
          })
        )
      ;['rowVar', 'colVar', 'resultVar'].forEach((key) =>
        add(this.model[key] && this.model[key].operand)
      )
      ;(this.model.rowHeaderOperands || []).forEach(add)
      ;(this.model.colHeaderOperands || []).forEach(add)
      ;(this.model.cellOperands || []).forEach((row) => row.forEach(add))
      return items
    },
    setDimOperand(dimKey, operand) {
      const dim = this.model[dimKey]
      dim['operand'] = operand || null
      dim['varCode'] = operand ? operand.code || operand.value || '' : ''
      dim['varLabel'] = operand
        ? operand.label || operand.code || operand.value || ''
        : ''
      dim['varType'] = (operand && operand.valueType) || dim.varType || 'STRING'
      dim['_varId'] = operand && operand.refId != null ? operand.refId : null
      dim['_refType'] = (operand && operand.refType) || ''
    },
    setHeaderOperand(axis, index, operand) {
      const operands =
        axis === 'row'
          ? this.model.rowHeaderOperands
          : this.model.colHeaderOperands
      const values =
        axis === 'row' ? this.model.rowHeaders : this.model.colHeaders
      operands[index] = operand || null
      values[index] =
        operand && operand.kind === 'LITERAL'
          ? operand.value
          : compileOperand(operand)
    },
    setCellOperand(row, column, operand) {
      this.model.cellOperands[row][column] = operand || null
      this.model.cells[row][column] =
        operand && operand.kind === 'LITERAL'
          ? operand.value
          : compileOperand(operand)
    },
    applyVarToDim(variable, dimKey) {
      if (!variable) return
      const varLabel = variable.varLabel || variable.varCode
      const _varId =
        variable._varId || (variable.varObj && variable.varObj.id) || null
      const _refType =
        variable._refType ||
        variable.refType ||
        (variable.varObj && variable.varObj.refType) ||
        null
      this.model[dimKey] = {
        ...this.model[dimKey],
        varCode: variable.varCode,
        varLabel,
        _varId,
        _refType,
        varType: variable.varType,
      }
      // 如果是枚举行/列变量，自动填充表头
      if (variable.varType === 'ENUM') {
        const options = this.getVarOptions(variable.varCode)
        if (options.length > 0) {
          const vals = options.map((o) => o.optionValue)
          if (dimKey === 'rowVar') {
            const oldLen = this.model.rowHeaders.length
            this.model.rowHeaders = vals
            this.model.rowHeaderOperands = vals.map((value) =>
              createLiteralOperand(value, variable.varType)
            )
            const colCount = this.model.colHeaders.length
            this.model.cells = vals.map((_, ri) =>
              ri < oldLen
                ? [
                    ...(this.model.cells[ri] || []),
                    ...Array(
                      Math.max(
                        0,
                        colCount - (this.model.cells[ri] || []).length
                      )
                    ).fill(''),
                  ]
                : Array(colCount).fill('')
            )
          } else if (dimKey === 'colVar') {
            this.model.colHeaders = vals
            this.model.colHeaderOperands = vals.map((value) =>
              createLiteralOperand(value, variable.varType)
            )
            this.model.cells = this.model.cells.map((row) => {
              const newRow = [...row]
              while (newRow.length < vals.length) newRow.push('')
              return newRow.slice(0, vals.length)
            })
          }
        }
      }
    },
    async loadContent() {
      try {
        if (this.draftGuardPromise) await this.draftGuardPromise
        const content = this.viewRevision
        if (content && content.modelJson) {
          this.model = parseDesignerModelJson(content.modelJson)
        }
      } catch (e) {
        this.$message.error('加载内容失败: ' + (e.message || '未知错误'))
      } finally {
        this.normalizeModel()
        this.contentLoaded = true
        this._trySyncModelVarRefs()
        this.$nextTick(() =>
          this.initializeDesignerDraftTracking(this.serializeDesignerDraft())
        )
      }
    },
    /** 加载最新变量后，同步 model 中行/列/结果变量的 varCode 和 varLabel */
    _syncModelVarRefs() {
      let changed = false
      ;['rowVar', 'colVar', 'resultVar'].forEach((key) => {
        if (!this.model[key]) return
        const result = syncOperandReference(
          this.model[key].operand,
          this.varPickerOptions
        )
        if (result.changed) {
          this.setDimOperand(key, result.operand)
          changed = true
        }
      })
      if (changed) this.$forceUpdate()
    },
    normalizeModel() {
      if (!this.model.rowVar)
        this.model['rowVar'] = { varCode: '', varLabel: '', varType: 'STRING' }
      if (!this.model.colVar)
        this.model['colVar'] = { varCode: '', varLabel: '', varType: 'STRING' }
      if (!this.model.resultVar)
        this.model['resultVar'] = {
          varCode: '',
          varLabel: '',
          varType: 'NUMBER',
        }
      if (!this.model.rowHeaders) this.model['rowHeaders'] = ['']
      if (!this.model.colHeaders) this.model['colHeaders'] = ['']
      if (!this.model.cells) this.model['cells'] = [['']]
      const rows = this.model.rowHeaders.length
      const cols = this.model.colHeaders.length
      while (this.model.cells.length < rows) {
        this.model.cells.push(Array(cols).fill(''))
      }
      this.model.cells.forEach((row) => {
        while (row.length < cols) row.push('')
      })
      ;['rowVar', 'colVar', 'resultVar'].forEach((key) => {
        const dim = this.model[key]
        if (!dim.operand) dim['operand'] = operandFromReferenceFields(dim)
      })
      if (!Array.isArray(this.model.rowHeaderOperands))
        this.model['rowHeaderOperands'] = this.model.rowHeaders.map((value) =>
          createLiteralOperand(value, this.model.rowVar.varType)
        )
      if (!Array.isArray(this.model.colHeaderOperands))
        this.model['colHeaderOperands'] = this.model.colHeaders.map((value) =>
          createLiteralOperand(value, this.model.colVar.varType)
        )
      if (!Array.isArray(this.model.cellOperands))
        this.model['cellOperands'] = this.model.cells.map((row) =>
          row.map((value) =>
            createLiteralOperand(value, this.model.resultVar.varType)
          )
        )
      while (this.model.rowHeaderOperands.length < rows)
        this.model.rowHeaderOperands.push(null)
      while (this.model.colHeaderOperands.length < cols)
        this.model.colHeaderOperands.push(null)
      while (this.model.cellOperands.length < rows)
        this.model.cellOperands.push(Array(cols).fill(null))
      this.model.cellOperands.forEach((row) => {
        while (row.length < cols) row.push(null)
      })
    },
    isCellFilled(ri, ci) {
      return !!(
        this.model.cells[ri] &&
        this.model.cells[ri][ci] !== '' &&
        this.model.cells[ri][ci] !== null &&
        this.model.cells[ri][ci] !== undefined
      )
    },
    addRow() {
      const colCount = Math.max(1, (this.model.colHeaders || []).length)
      this.model.rowHeaders.push('')
      this.model.cells.push(Array(colCount).fill(''))
      this.model.rowHeaderOperands.push(null)
      this.model.cellOperands.push(Array(colCount).fill(null))
    },
    removeRow(ri) {
      if (this.model.rowHeaders.length <= 1) {
        this.$message.warning('至少保留一行')
        return
      }
      this.model.rowHeaders.splice(ri, 1)
      this.model.cells.splice(ri, 1)
      this.model.rowHeaderOperands.splice(ri, 1)
      this.model.cellOperands.splice(ri, 1)
    },
    addColumn() {
      this.model.colHeaders.push('')
      this.model.cells.forEach((row) => row.push(''))
      this.model.colHeaderOperands.push(null)
      this.model.cellOperands.forEach((row) => row.push(null))
    },
    removeColumn(ci) {
      if (this.model.colHeaders.length <= 1) {
        this.$message.warning('至少保留一列')
        return
      }
      this.model.colHeaders.splice(ci, 1)
      this.model.cells.forEach((row) => row.splice(ci, 1))
      this.model.colHeaderOperands.splice(ci, 1)
      this.model.cellOperands.forEach((row) => row.splice(ci, 1))
    },
    async performDesignerSave() {
      const result = await this.saveDraftModel(JSON.stringify(this.model))
      if (!result) return false
      this.refreshProjectRefs({ afterSave: true })

      this.$message.success('草稿已保存')
      return result
    },
    serializeDesignerDraft() {
      return JSON.stringify(JSON.parse(JSON.stringify(this.model)))
    },
    handleSave() {
      return this.runDesignerAction(async () => {
        if (this.designerBusy) return false
        this.designerBusy = true
        try { return await this.performDesignerSave() } finally { this.designerBusy = false }
      })
    },
    handleCompile() {
      return this.runDesignerAction(async () => {
        if (this.designerBusy) return false
        this.designerBusy = true
        try { return await this.compileDesignerDraft() } finally { this.designerBusy = false }
      })
    },
    async handleTest() {
      if (!this.ensureDesignerReadyForTest()) return
      this.testParamsTemplate = this.buildTestParamsTemplate()
      this.testVisible = true
    },
    buildTestParamsTemplate() {
      const params = {}
      if (this.model.rowVar && this.model.rowVar.varCode) {
        params[this.model.rowVar.varCode] =
          (this.model.rowHeaders || []).filter(Boolean)[0] || ''
      }
      if (this.model.colVar && this.model.colVar.varCode) {
        params[this.model.colVar.varCode] =
          (this.model.colHeaders || []).filter(Boolean)[0] || ''
      }
      return params
    },
  },
}
</script>

<style lang="scss" scoped>
.ct-designer {
  position: relative;
  background: var(--tianshu-bg-surface);
  border-radius: 4px;
  padding: 16px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.1);
}
.ct-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
  flex-wrap: wrap;
  gap: 8px;
}
.ct-title-area {
  display: flex;
  align-items: center;
}
.ct-title-icon {
  font-size: 18px;
  color: var(--el-color-primary);
  margin-right: 8px;
}
.ct-title {
  font-size: 16px;
  font-weight: bold;
  color: var(--tianshu-text-primary);
}
.ct-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
}
.ct-dim-panel {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 16px;
  padding: 12px;
  background: var(--tianshu-bg-muted);
  border-radius: 6px;
  border: 1px solid var(--tianshu-border-subtle);
}
.ct-dim-card {
  flex: 1;
  min-width: 160px;
}
.dim-label {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--tianshu-text-secondary);
  margin-bottom: 6px;
}
.dim-icon {
  font-size: 15px;
}
.row-icon {
  color: var(--el-color-primary);
}
.col-icon {
  color: var(--tianshu-color-secondary);
}
.result-icon {
  color: #fa8c16;
}
.ct-dim-cross {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding-top: 32px;
}
.cross-label {
  font-size: 28px;
  color: #bbb;
  line-height: 1;
}
.cross-desc {
  font-size: 11px;
  color: var(--tianshu-text-tertiary);
  margin-top: 4px;
  white-space: nowrap;
}
.ct-matrix-wrap {
  overflow-x: auto;
  border-radius: 6px;
  border: 1px solid var(--tianshu-border-subtle);
  margin-bottom: 12px;
}
.ct-matrix {
  border-collapse: collapse;
  width: 100%;
  table-layout: auto;
  th,
  td {
    border: 1px solid var(--tianshu-border-subtle);
    padding: 0;
    vertical-align: middle;
  }

  .col-row-header {
    width: 140px;
    min-width: 120px;
  }
  .col-data {
    width: 130px;
    min-width: 110px;
  }
  .col-action {
    width: 50px;
  }
}
.corner-cell {
  background: var(--tianshu-bg-muted);
  position: relative;
  overflow: hidden;
  padding: 0;
  min-height: 56px;
}
.corner-row {
  position: absolute;
  bottom: 6px;
  left: 8px;
  font-size: 11px;
  color: var(--tianshu-text-tertiary);
}
.corner-col {
  position: absolute;
  top: 6px;
  right: 8px;
  font-size: 11px;
  color: var(--tianshu-text-tertiary);
}
.corner-divider {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background: linear-gradient(
    to bottom right,
    transparent calc(50% - 0.5px),
    var(--tianshu-border),
    transparent calc(50% + 0.5px)
  );
  pointer-events: none;
}
.col-header-cell {
  background: var(--tianshu-designer-accent-bg);
  padding: 4px;
  text-align: center;
}
.header-cell-inner {
  display: flex;
  align-items: center;
  gap: 4px;
}
.header-input {
  flex: 1;
}
.delete-col-btn {
  flex-shrink: 0;
  color: #ccc !important;
  padding: 0 !important;
  font-size: 13px;
  &:hover {
    color: #f76e6c !important;
  }
}
.add-col-cell {
  background: var(--tianshu-bg-soft);
  text-align: center;
  padding: 4px;
}
.row-header-cell {
  background: var(--tianshu-designer-alt-bg);
  padding: 4px;
}
.row-header-inner {
  display: flex;
  align-items: center;
  gap: 4px;
}
.delete-row-btn {
  flex-shrink: 0;
  padding: 0 !important;
  font-size: 13px;
}
.data-cell {
  background: var(--tianshu-bg-surface);
  padding: 4px;
  transition: background 0.15s;
  &.cell-filled {
    background: var(--tianshu-designer-accent-bg);
  }
  &.cell-focused {
    background: var(--tianshu-bg-active) !important;
    outline: none;
  }
  &:hover {
    background: var(--tianshu-bg-hover);
  }
}
.cell-input :deep(input) {
  text-align: center;
  font-weight: 500;
}
.add-row-trigger {
  background: var(--tianshu-bg-muted);
  text-align: center;
  cursor: pointer;
  height: 32px;
  padding: 4px;
  &:hover {
    background: var(--el-color-primary-light-9);
  }
}
.add-row-cell {
  background: var(--tianshu-bg-muted);
}
.ct-preview {
  padding: 8px 12px;
  background: var(--tianshu-designer-accent-bg);
  border-radius: 4px;
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  display: flex;
  align-items: center;
  gap: 8px;
}
.preview-icon {
  color: var(--el-color-primary);
  font-size: 14px;
  flex-shrink: 0;
}
.test-result {
  margin-top: 16px;
}
.script-override-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 14px;
  background: var(--tianshu-warning-bg);
  border: 1px solid var(--tianshu-warning-border);
  border-radius: 4px;
  margin-top: 8px;
  font-size: 12px;
  color: var(--tianshu-warning-text);
  i {
    color: var(--tianshu-warning-text);
    font-size: 14px;
  }
}
@media (max-width: 1200px) {
  .ct-designer {
    padding: 12px;
  }
  .ct-dim-panel {
    gap: 10px;
  }
}
</style>
