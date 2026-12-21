<template>
  <div class="asc-designer uiue-compact-workbench uiue-compact-designer">
    <!-- 顶部工具栏 -->
    <div class="asc-header">
      <div class="asc-title-area">
        <el-button
          size="small"
          :icon="ElIconBack"
          class="uiue-detail-back"
          aria-label="返回"
          data-designer-back
          title="返回"
          @click="$router.back()"
        />
        <el-icon class="asc-title-icon"><el-icon-data-line /></el-icon>
        <span class="asc-title">复杂评分卡设计器</span>
        <el-tag size="small" type="info" style="margin-left: 8px"
          >{{ totalDimensions }} 个评分维度</el-tag
        >
      </div>
      <div class="asc-toolbar designer-version-toolbar">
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
        <el-button size="small" :icon="ElIconPlus" @click="addGroup"
          >添加维度组</el-button
        >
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



    <!-- 基础配置 -->
    <div class="asc-card asc-base-config">
      <div class="asc-card-title">
        <el-icon><el-icon-setting /></el-icon> 基础配置
      </div>
      <div class="base-config-row">
        <div class="base-config-item">
          <span class="base-config-label">初始分数</span>
          <el-input-number
            v-model="model.initialScore"
            :min="-10000"
            :max="10000"
            size="small"
            style="width: 130px"
          />
        </div>
        <div class="base-config-item">
          <span class="base-config-label">评分赋值字段</span>
          <div class="result-var-picker">
            <operand-picker
              :vars="varPickerOptions"
              :functions="projectFunctions"
              :selected-vars="selectedVarPickerOptions"
              :value="model.resultVar.operand"
              :allowed-kinds="writeOperandKinds"
              writable-only
              placeholder="选择结果字段或手输路径"
              width="200px"
              @input="
                (value) => setFieldOperand(model.resultVar, 'operand', value)
              "
            />
          </div>
          <span v-if="model.resultVar.varLabel" class="result-var-label">{{
            model.resultVar.varLabel
          }}</span>
        </div>
        <div class="base-config-item">
          <span class="base-config-label">等级赋值字段（可选）</span>
          <operand-picker
            data-testid="scorecard-level-target"
            :vars="varPickerOptions"
            :selected-vars="selectedVarPickerOptions"
            :value="model.levelVar?.operand"
            :allowed-kinds="writeOperandKinds"
            writable-only
            placeholder="不选则仅输出分数"
            width="220px"
            @input="setLevelOperand"
          />
        </div>
      </div>
      <div class="level-config-hint">未选择等级赋值字段或未配置等级区间时，仅输出分数。</div>
    </div>

    <!-- 维度组列表 -->
    <div
      v-for="(group, gi) in model.dimensionGroups"
      :key="gi"
      class="asc-card asc-group" :data-validation-path="`$.dimensionGroups[${gi}]`"
    >
      <div class="asc-group-header">
        <div class="asc-group-left" @click="toggleGroup(gi)">
          <app-icon :name="group._collapsed ? 'ArrowRight' : 'ArrowDown'" />
          <el-input
            v-model="group.groupLabel"
            size="small"
            placeholder="维度组名称（如 客户基础信息）"
            class="group-label-input"
            @click.stop
          />
          <el-tag size="small" type="info"
            >{{ (group.dimensions || []).length }} 维度</el-tag
          >
          <div class="group-weight-summary" @click.stop>
            <span class="weight-label">组权重</span>
            <el-input-number
              v-model="group.weight"
              :min="0"
              :max="2"
              :step="0.1"
              size="small"
              controls-position="right"
              style="width: 100px"
            />
          </div>
        </div>
        <div class="asc-group-right">
          <el-button size="small" :icon="ElIconPlus" @click="addDimension(gi)"
            >添加维度</el-button
          >
          <el-button
            link
            size="small"
            :icon="ElIconDelete"
            class="btn-delete"
            @click="removeGroup(gi)"
          />
        </div>
      </div>

      <div v-show="!group._collapsed" class="asc-group-body">
        <div
          v-for="(dim, di) in group.dimensions"
          :key="di"
          class="asc-dimension" :data-validation-path="`$.dimensionGroups[${gi}].dimensions[${di}]`"
        >
          <div class="dim-header">
            <span class="dim-index">{{ gi + 1 }}.{{ di + 1 }}</span>
            <el-input
              v-model="dim.varLabel"
              size="small"
              placeholder="维度名称（仅用于展示）"
              style="width: 160px"
            />
            <span class="dim-subscore-label" title="命中规则产生的未加权子分，可选写入字段">子分赋值字段（可选）</span>
            <operand-picker
              :vars="varPickerOptions"
              :functions="projectFunctions"
              :selected-vars="selectedVarPickerOptions"
              :value="dim.subScoreOperand"
              expected-type="NUMBER"
              :data-validation-path="`$.dimensionGroups[${gi}].dimensions[${di}].subScoreOperand`"
              :allowed-kinds="writeOperandKinds"
              writable-only
              placeholder="选择子分赋值字段"
              width="180px"
              @input="(value) => setSubScoreOperand(dim, value)"
            />
            <div class="dim-weight-area">
              <span class="item-field-label">权重</span>
              <el-input-number
                v-model="dim.weight"
                :min="0"
                :max="2"
                :step="0.05"
                size="small"
                controls-position="right"
                style="width: 90px"
              />
            </div>
            <el-button size="small" :icon="ElIconPlus" @click="addRule(gi, di)"
              >添加规则</el-button
            >
            <el-button
              link
              size="small"
              :icon="ElIconDelete"
              class="btn-delete"
              @click="removeDimension(gi, di)"
            />
          </div>

          <p v-if="subScoreErrors.has(dim)" class="subscore-error" role="alert">
            {{ subScoreErrors.get(dim) }}
          </p>
          <!-- 规则表格 -->
          <table class="rule-table" v-if="dim.rules && dim.rules.length">
            <thead>
              <tr>
                <th class="col-idx">#</th>
                <th class="col-conditions">条件组合</th>
                <th class="col-score">分值</th>
                <th class="col-action">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(rule, ri) in dim.rules" :key="ri" :data-validation-path="`$.dimensionGroups[${gi}].dimensions[${di}].rules[${ri}]`">
                <td class="col-idx">{{ ri + 1 }}</td>
                <td class="col-conditions">
                  <div
                    v-for="(cond, ci) in rule.conditions"
                    :key="ci"
                    class="condition-row"
                  >
                    <operand-picker
                      :vars="varPickerOptions"
                      :functions="projectFunctions"
                      :selected-vars="selectedVarPickerOptions"
                      :value="cond.leftOperand"
                      :allowed-kinds="readOperandKinds"
                      placeholder="选择左操作数"
                      width="100%"
                      class="cond-var"
                      @input="
                        (value) =>
                          setConditionOperand(cond, 'leftOperand', value)
                      "
                    />
                    <el-select
                      v-model="cond.operator"
                      size="small"
                      class="cond-op"
                      @change="onConditionOperatorChange(cond)"
                    >
                      <el-option-group
                        v-for="operatorGroup in conditionOperatorGroups(cond)"
                        :key="operatorGroup.label"
                        :label="operatorGroup.label"
                      >
                        <el-option
                          v-for="option in operatorGroup.options"
                          :key="option.value"
                          :label="option.label"
                          :value="option.value"
                        />
                      </el-option-group>
                    </el-select>
                    <operand-picker
                      v-if="conditionRequiresValue(cond)"
                      :value="cond.rightOperand"
                      :condition-operator="cond.operator"
                      :vars="varPickerOptions"
                      :functions="projectFunctions"
                      :selected-vars="selectedVarPickerOptions"
                      :allowed-kinds="conditionRightAllowedKinds(cond)"
                      :context="conditionRightContext(cond)"
                      :expected-type="conditionRightExpectedType(cond)"
                      :enum-options="enumOptionsForOperand(cond.leftOperand)"
                      placeholder="选择值或字段"
                      width="100%"
                      class="cond-val"
                      @input="
                        (value) =>
                          setConditionOperand(cond, 'rightOperand', value)
                      "
                    />
                    <el-button
                      v-if="rule.conditions.length > 1"
                      link
                      size="small"
                      :icon="ElIconClose"
                      style="color: #ccc"
                      @click="rule.conditions.splice(ci, 1)"
                    />
                    <span
                      v-if="ci < rule.conditions.length - 1"
                      class="cond-and"
                      >且</span
                    >
                  </div>
                  <el-button
                    link
                    size="small"
                    :icon="ElIconPlus"
                    @click="addCondition(rule)"
                    >添加条件</el-button
                  >
                </td>
                <td class="col-score">
                  <el-input-number
                    v-model="rule.score"
                    size="small"
                    :min="-9999"
                    :max="9999"
                    class="score-input"
                  />
                </td>
                <td class="col-action">
                  <el-button
                    link
                    size="small"
                    :icon="ElIconDelete"
                    class="btn-delete"
                    @click="dim.rules.splice(ri, 1)"
                  />
                </td>
              </tr>
            </tbody>
          </table>
          <div v-else class="dim-empty">暂无规则，点击「添加规则」</div>
        </div>

        <div
          v-if="!group.dimensions || group.dimensions.length === 0"
          class="group-empty"
        >
          暂无维度，点击「添加维度」
        </div>
      </div>
    </div>

    <div v-if="model.dimensionGroups.length === 0" class="asc-card asc-empty">
      <el-icon style="font-size: 36px; color: #ddd"><el-icon-s-data /></el-icon>
      <p>暂无维度组，点击「添加维度组」开始配置</p>
    </div>

    <!-- 计算公式预览 -->
    <div class="asc-card asc-formula" v-if="model.dimensionGroups.length > 0">
      <div class="asc-card-title">
        <el-icon style="color: #d46b08"><el-icon-files /></el-icon> 计算公式预览
      </div>
      <div class="formula-content">
        <div class="formula-text">
          <code>{{ model.resultVar.varCode || 'score' }}</code>
          <span class="op"> = </span>
          <span v-if="model.initialScore !== 0">
            <code>{{ model.initialScore }}</code>
            <span class="op"> + </span>
          </span>
          <template
            v-for="(group, gi) in model.dimensionGroups"
            :key="'g-' + gi"
          >
            <span class="formula-group">
              <span class="formula-group-label">{{
                group.groupLabel || '维度组' + (gi + 1)
              }}</span>
              <template v-if="group.weight != null && group.weight !== 1">
                <span class="op"> × </span>
                <code>{{ group.weight }}</code>
              </template>
              <span class="formula-dims">
                (
                <template
                  v-for="(dim, di) in group.dimensions || []"
                  :key="'d-' + di"
                >
                  <span class="formula-term">
                    {{ dim.varLabel || dim.varCode || '维度' + (di + 1) }}
                    <template v-if="dim.weight != null && dim.weight !== 1">
                      <span class="op">×</span
                      >{{ dim.weight }}
                    </template>
                  </span>
                  <span
                    v-if="di < (group.dimensions || []).length - 1"
                    class="op"
                  >
                    +
                  </span>
                </template>
                )
              </span>
            </span>
            <span v-if="gi < model.dimensionGroups.length - 1" class="op">
              +
            </span>
          </template>
        </div>
      </div>
    </div>

    <!-- 权重汇总 -->
    <div class="asc-card" v-if="model.dimensionGroups.length > 0">
      <div class="asc-card-title asc-card-title-row">
        <span
          ><el-icon><el-icon-s-check /></el-icon> 权重汇总</span
        >
        <div class="weight-summary">
          <span class="weight-label-sm">总权重（约）：</span>
          <el-progress
            :percentage="totalWeightPercent"
            :color="totalWeightColor"
            :stroke-width="10"
            style="width: 150px; display: inline-block; vertical-align: middle"
          />
          <span class="weight-value" :style="{ color: totalWeightColor }">{{
            totalWeightDisplay
          }}</span>
        </div>
      </div>
      <div class="weight-detail-list">
        <div
          v-for="(group, gi) in model.dimensionGroups"
          :key="gi"
          class="weight-detail-item"
        >
          <span class="weight-detail-name">{{
            group.groupLabel || '维度组' + (gi + 1)
          }}</span>
          <span class="weight-detail-val"
            >组权重 {{ group.weight == null ? 1 : group.weight }}</span
          >
          <span class="weight-detail-dims">
            × (
            <template v-for="(dim, di) in group.dimensions || []" :key="di">
              <span
                >{{ dim.varLabel || '维度' }}:{{
                  dim.weight == null ? 1 : dim.weight
                }}</span
              >
              <span v-if="di < (group.dimensions || []).length - 1">, </span>
            </template>
            )
          </span>
        </div>
      </div>
    </div>

    <!-- 分数等级配置 -->
    <div class="asc-card">
      <div class="asc-card-title asc-card-title-row">
        <span
          ><el-icon><el-icon-medal /></el-icon> 分数等级配置（可选）</span
        >
        <el-button size="small" :icon="ElIconPlus" @click="addThreshold"
          >添加等级</el-button
        >
      </div>
      <score-threshold-editor
        :thresholds="model.thresholds"
        :vars="varPickerOptions"
        :selected-vars="selectedVarPickerOptions"
        :functions="projectFunctions"
        @change="changeThreshold"
        @change-min="(threshold, value) => threshold.min = value"
        @change-max="(threshold, value) => threshold.max = value"
        @remove="index => model.thresholds.splice(index, 1)"
      >
        <template #result="{ threshold }">
          <operand-picker
            :value="threshold.resultOperand"
            :vars="varPickerOptions"
            :functions="projectFunctions"
            :selected-vars="selectedVarPickerOptions"
            :allowed-kinds="valueOperandKinds"
            placeholder="选择等级结果或手输阈值"
            width="100%"
            @input="(value) => setThresholdOperand(threshold, value)"
          />
        </template>
        <template #empty><div class="group-empty">暂未配置等级，点击「添加等级」</div></template>
      </score-threshold-editor>
    </div>

    <!-- 脚本预览 -->
    <script-panel
      v-if="definitionId"
      :compile-result="designerCompileResult"
      :references="projectRefs"
      :version-references="scriptVersionReferences"
      :functions="projectFunctions"
    />

    <!-- 测试弹窗 -->
    <designer-test-dialog
      @locate="locateDesignerIssue"
      v-model:visible="testVisible"
      :execution-source="designerTestExecutionSource"
      :execution-source-name="viewRevisionLabel"
      :definition-id="definitionId"
      :project-id="projectIdForRefs"
      model-type="SCORE_ADV"
      :model-json-provider="serializeDesignerDraft"
      :params-template="testParamsTemplate"
    />
  </div>
</template>

<script>
import ScoreThresholdEditor from '@/components/decision/ScoreThresholdEditor.vue'
import { parseDesignerModelJson } from '@/utils/designerModelJson'
import { markRaw } from 'vue'
import {
  DataLine as ElIconDataLine,
  Setting as ElIconSetting,
  DataAnalysis as ElIconSData,
  Files as ElIconFiles,
  Finished as ElIconSCheck,
  Medal as ElIconMedal,
  Back as ElIconBack,
  Plus as ElIconPlus,
  Document as ElIconDocument,
  Cpu as ElIconCpu,
  VideoPlay as ElIconVideoPlay,
  Delete as ElIconDelete,
  Close as ElIconClose,
} from '@element-plus/icons-vue'
import varPickerMixin from '@/mixins/varPickerMixin'
import ruleDraftMixin from '@/mixins/ruleDraftMixin'
import { addThresholdInputs, changeThreshold, levelVarFromOperand, nextThreshold, normalizeScorecardLevelVar, thresholdOperandKeys } from '@/utils/scorecardLevel'
import OperandPicker from '@/components/common/OperandPicker.vue'
import ScriptPanel from '@/components/common/ScriptPanel.vue'
import DesignerTestDialog from '@/components/common/DesignerTestDialog.vue'
import RuleDraftReadOnly from '@/components/rule/RuleDraftReadOnly.vue'
import RuleDesignerActionBar from '@/components/rule/RuleDesignerActionBar.vue'
import {
  addCode,
  buildSampleParamsFromCodes,
  coerceSampleValue,
} from '@/utils/testSampleParams'
import {
  collectOperandReferences,
  compileOperand,
  createLiteralOperand,
  inferOperandType,
  operandChildren,
  operandFromReferenceFields,
  syncOperandReference,
} from '@/utils/operand'
import { getExpressionContext } from '@/constants/expressionContexts'
import { resolveEnumOption } from '@/utils/enumOption'
import {
  conditionOperatorAllowsVarValue,
  conditionLiteralOperandKinds,
  conditionOperatorRequiresValue,
  findConditionOperator,
  getConditionOperatorGroups,
  normalizeConditionOperator,
} from '@/constants/conditionOperators'

function conditionOperandType(condition) {
  return inferOperandType(condition && condition.leftOperand) || 'STRING'
}

export default {
  data() {
    return {
      definitionId: null,
      contentLoaded: false,
      model: {
        initialScore: 100,
        resultVar: { varCode: '', varLabel: '', _varId: null },
        levelVar: levelVarFromOperand(null),
        dimensionGroups: [],
        thresholds: [],
      },
      testVisible: false,
      testParamsTemplate: {},
      testParamsJson: '{}',
      testResult: null,
      readOperandKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      writeOperandKinds: getExpressionContext('WRITE_TARGET').allowedKinds,
      valueOperandKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      ElIconBack: markRaw(ElIconBack),
      ElIconPlus: markRaw(ElIconPlus),
      ElIconDocument: markRaw(ElIconDocument),
      ElIconCpu: markRaw(ElIconCpu),
      ElIconVideoPlay: markRaw(ElIconVideoPlay),
      ElIconDelete: markRaw(ElIconDelete),
      ElIconClose: markRaw(ElIconClose),
    }
  },
  components: {
    ScoreThresholdEditor,
    RuleDesignerActionBar,
    RuleDraftReadOnly,
    DesignerTestDialog,
    OperandPicker,
    ScriptPanel,
    ElIconDataLine,
    ElIconSetting,
    ElIconSData,
    ElIconFiles,
    ElIconSCheck,
    ElIconMedal,
  },
  name: 'AdvancedScorecard',
  mixins: [varPickerMixin, ruleDraftMixin],
  computed: {
    // 页面只按稳定引用提醒，服务端编译时再核对解析后的脚本路径与父子路径。
    subScoreErrors() {
      const model = this.model
      const key = op => op?.refId != null && op.refType && op.versionMode !== 'FIXED'
        ? JSON.stringify([op.refType, String(op.refId), op.relativePath || '']) : null
      const inputs = new Set()
      const read = op => {
        const id = key(op)
        if (id) inputs.add(id)
        operandChildren(op).forEach(read)
      }
      const total = key(model.resultVar?.operand)
      const level = model.thresholds?.length ? key(model.levelVar?.operand) : null
      if (level) model.thresholds.forEach(row => thresholdOperandKeys.forEach(name => read(row[name])))
      const dimensions = (model.dimensionGroups || []).flatMap(group => group.dimensions || [])
      for (const dim of dimensions) {
        read(dim.operand)
        for (const rule of dim.rules || []) {
          for (const condition of rule.conditions || []) {
            read(condition.leftOperand)
            read(condition.rightOperand)
          }
        }
      }
      const seen = new Set()
      const errors = new Map()
      for (const dim of dimensions) {
        const target = dim.subScoreOperand
        if (!target) continue
        const id = key(target)
        if (id && id === total) errors.set(dim, '子分不能与总分使用同一字段')
        else if (id && id === level) errors.set(dim, '子分不能与等级使用同一字段')
        else if (inputs.has(id)) errors.set(dim, '子分不能覆盖评分卡输入字段')
        else if (seen.has(id)) errors.set(dim, '子分字段已被其他维度使用')
        else if (target.valueType && inferOperandType(target) !== 'NUMBER') errors.set(dim, '请选择数值类型的子分字段')
        if (id) seen.add(id)
      }
      return errors
    },
    totalDimensions() {
      return this.model.dimensionGroups.reduce(
        (sum, g) => sum + (g.dimensions || []).length,
        0
      )
    },
    /** 所有维度组的有效权重之和 */
    totalWeight() {
      return this.model.dimensionGroups.reduce((sum, g) => {
        const groupWeight = g.weight != null ? g.weight : 1
        const dimWeights = (g.dimensions || []).reduce(
          (ds, d) => ds + (d.weight != null ? d.weight : 1),
          0
        )
        return sum + groupWeight * dimWeights
      }, 0)
    },
    totalWeightPercent() {
      return Math.min(100, Math.round(this.totalWeight * 100))
    },
    totalWeightDisplay() {
      // 汇总仅供阅读，避免二进制小数噪声；配置值和实际计算保持原样。
      return Number.isFinite(this.totalWeight) ? String(Number(this.totalWeight.toPrecision(15))) : '无法计算'
    },
    totalWeightColor() {
      const w = this.totalWeight
      if (Math.abs(w - 1.0) < 0.05) return '#087a5d'
      if (w > 1.05) return '#c93333'
      return '#b45309'
    },
  },
  watch: {
    varOptionsByCode: {
      deep: true,
      handler() { this.normalizeEnumConditions() },
    },
  },
  created() {
    this.definitionId = this.$route.params.id
    this.loadContent()
  },
  methods: {
    changeThreshold,
    normalizeEnumConditions() {
      ;(this.model.dimensionGroups || []).forEach(group => (group.dimensions || []).forEach(dim =>
        (dim.rules || []).forEach(rule => (rule.conditions || []).forEach(condition => {
          if (String(condition.leftOperand?.valueType || '').toUpperCase() !== 'ENUM' || condition.rightOperand?.kind !== 'LITERAL') return
          const match = resolveEnumOption(condition.rightOperand.value, this.enumOptionsForOperand(condition.leftOperand))
          if (!match) return
          condition.rightOperand = { ...condition.rightOperand, value: match.optionValue, valueType: 'ENUM', optionValue: match.optionValue, optionLabel: match.optionLabel }
          condition.value = match.optionValue
        }))))
    },
    collectSelectedVarItems() {
      const items = []
      const add = (operand) =>
        collectOperandReferences(operand).forEach((reference) =>
          items.push({
            varCode: reference.code,
            varType: reference.valueType,
            _varId: reference.refId,
            _refType: reference.refType,
          })
        )
      add(this.model.resultVar && this.model.resultVar.operand)
      add(this.model.levelVar && this.model.levelVar.operand)
      const groups = this.model.dimensionGroups || []
      groups.forEach((group) => {
        const dimensions = group.dimensions || []
        dimensions.forEach((dim) => {
          add(dim.operand)
          add(dim.subScoreOperand)
          const rules = dim.rules || []
          rules.forEach((rule) => {
            const conditions = rule.conditions || []
            conditions.forEach((cond) => {
              add(cond.leftOperand)
              add(cond.rightOperand)
            })
          })
        })
      })
      ;(this.model.thresholds || []).forEach(row => thresholdOperandKeys.forEach(key => add(row[key])))
      return items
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
        this._syncModelVarRefs()
        this.contentLoaded = true
        this.$nextTick(() =>
          this.initializeDesignerDraftTracking(this.serializeDesignerDraft())
        )
      }
    },
    normalizeModel() {
      this.model['levelVar'] = normalizeScorecardLevelVar(this.model)
      if (this.model.initialScore == null) this.model['initialScore'] = 100
      if (!this.model.resultVar)
        this.model['resultVar'] = { varCode: '', varLabel: '', _varId: null }
      if (!this.model.dimensionGroups) this.model['dimensionGroups'] = []
      if (!this.model.thresholds) this.model['thresholds'] = []
      if (!this.model.resultVar.operand)
        this.model.resultVar['operand'] = operandFromReferenceFields(
          this.model.resultVar
        )
      this.model.dimensionGroups.forEach((g) => {
        if (g.weight == null) g['weight'] = 1
        ;(g.dimensions || []).forEach((d) => {
          if (d.weight == null) d['weight'] = 1
          if (!d.operand) d['operand'] = operandFromReferenceFields(d)
          ;(d.rules || []).forEach((rule) =>
            (rule.conditions || []).forEach((cond) => {
              if (!cond.leftOperand)
                cond['leftOperand'] = operandFromReferenceFields(cond)
              if (!cond.rightOperand)
                cond['rightOperand'] = createLiteralOperand(
                  cond.value,
                  cond.varType || 'STRING'
                )
            })
          )
        })
      })
      this.model.thresholds.forEach((threshold) => {
        if (!threshold.resultOperand)
          threshold['resultOperand'] = createLiteralOperand(
            threshold.result,
            'STRING'
          )
      })
    },
    /** 根据 modelJson 中已有的 _varId 同步填充变量元信息 */
    _syncModelVarRefs() {
      const refs = this.projectRefs || []
      const findRef = (varId, refType) => {
        if (varId == null) return null
        return (
          refs.find(
            (r) =>
              r.varObj &&
              String(r.varObj.id) === String(varId) &&
              (!refType || r.refType === refType)
          ) || null
        )
      }
      const fillRef = (v) => {
        if (!v) return
        const ref = findRef(v._varId, v._refType)
        if (ref) {
          v.varCode = ref.refCode
          v.varLabel = ref.refLabel.label + ' ' + ref.refLabel.code
          v.varType = ref.varType
          v._refType = ref.refType
        }
      }
      if (this.model.resultVar) fillRef(this.model.resultVar)
      ;(this.model.dimensionGroups || []).forEach((g) =>
        (g.dimensions || []).forEach((d) => fillRef(d))
      )
      this.syncAllOperands()
    },
    setFieldOperand(holder, field, value) {
      holder[field] = value
      holder.varCode = compileOperand(value)
      holder.varLabel =
        (value && (value.label || value.code || value.value)) || ''
      holder.varType = (value && value.valueType) || holder.varType
      holder._varId = value && value.refId != null ? value.refId : null
      holder._refType = (value && value.refType) || null
    },
    setSubScoreOperand(dimension, value) {
      dimension.subScoreOperand = value || null
    },
    setConditionOperand(condition, field, value) {
      condition[field] = value
      if (field === 'leftOperand') {
        condition.varCode = compileOperand(value)
        condition.varLabel =
          (value && (value.label || value.code || value.value)) || ''
        condition._varId = value && value.refId != null ? value.refId : null
        condition._refType = (value && value.refType) || null
        condition['operator'] = normalizeConditionOperator(
          condition.operator || '==',
          conditionOperandType(condition),
          value
        )
        this.onConditionOperatorChange(condition)
      } else {
        condition.value = compileOperand(value)
      }
    },
    conditionOperandType(condition) {
      return conditionOperandType(condition)
    },
    conditionOperatorGroups(condition) {
      return getConditionOperatorGroups(
        conditionOperandType(condition),
        condition && condition.leftOperand
      )
    },
    conditionRequiresValue(condition) {
      return conditionOperatorRequiresValue(
        condition && condition.operator,
        conditionOperandType(condition),
        condition && condition.leftOperand
      )
    },
    conditionRightContext(condition) {
      const option = findConditionOperator(
        condition && condition.operator,
        conditionOperandType(condition),
        condition && condition.leftOperand
      )
      return (option && option.rightContext) || 'READ_EXPRESSION'
    },
    conditionRightExpectedType(condition) {
      const option = findConditionOperator(
        condition && condition.operator,
        conditionOperandType(condition),
        condition && condition.leftOperand
      )
      return (
        (option && option.rightValueType) || conditionOperandType(condition)
      )
    },
    conditionRightAllowedKinds(condition) {
      const context = this.conditionRightContext(condition)
      if (context === 'LIST_QUERY_CONFIG')
        return getExpressionContext(context).allowedKinds
      return conditionOperatorAllowsVarValue(
        condition && condition.operator,
        conditionOperandType(condition),
        condition && condition.leftOperand
      )
        ? getExpressionContext(context).allowedKinds
        : conditionLiteralOperandKinds(condition && condition.operator)
    },
    onConditionOperatorChange(condition) {
      const type = conditionOperandType(condition)
      const operator = normalizeConditionOperator(
        condition.operator || '==',
        type,
        condition.leftOperand
      )
      condition['operator'] = operator
      if (
        !conditionOperatorRequiresValue(operator, type, condition.leftOperand)
      ) {
        condition['rightOperand'] = null
        condition.value = ''
      }
    },
    setLevelOperand(operand) {
      this.model['levelVar'] = levelVarFromOperand(operand)
    },
    setThresholdOperand(threshold, value) {
      threshold['resultOperand'] = value
      threshold.result = compileOperand(value)
    },
    syncAllOperands() {
      const sync = (holder, field) => {
        if (!holder || !holder[field]) return
        const result = syncOperandReference(
          holder[field],
          this.varPickerOptions
        )
        if (result.changed) this.setFieldOperand(holder, field, result.operand)
      }
      sync(this.model.resultVar, 'operand')
      if (this.model.levelVar) {
        const level = syncOperandReference(this.model.levelVar.operand, this.varPickerOptions)
        if (level.changed) this.setLevelOperand(level.operand)
      }
      ;(this.model.thresholds || []).forEach(row => thresholdOperandKeys.forEach(key => {
        if (!row[key]) return
        const result = syncOperandReference(row[key], this.varPickerOptions)
        if (!result.changed) return
        if (key === 'resultOperand') this.setThresholdOperand(row, result.operand)
        else row[key] = result.operand
      }))
      ;(this.model.dimensionGroups || []).forEach((group) =>
        (group.dimensions || []).forEach((dim) => {
          sync(dim, 'operand')
          if (dim.subScoreOperand) {
            const subScore = syncOperandReference(dim.subScoreOperand, this.varPickerOptions)
            if (subScore.changed) dim.subScoreOperand = subScore.operand
          }
          const rules = dim.rules || []
          rules.forEach((rule) =>
            (rule.conditions || []).forEach((condition) => {
              ['leftOperand', 'rightOperand'].forEach((field) => {
                const result = syncOperandReference(
                  condition[field],
                  this.varPickerOptions
                )
                if (result.changed)
                  this.setConditionOperand(condition, field, result.operand)
              })
            })
          )
        })
      )
    },
    toggleGroup(gi) {
      const g = this.model.dimensionGroups[gi]
      g['_collapsed'] = !g._collapsed
    },
    addGroup() {
      this.model.dimensionGroups.push({
        groupLabel: '',
        dimensions: [],
        weight: 1.0,
        _collapsed: false,
      })
    },
    removeGroup(gi) {
      this.model.dimensionGroups.splice(gi, 1)
    },
    addDimension(gi) {
      this.model.dimensionGroups[gi].dimensions.push({
        varCode: '',
        varLabel: '',
        _varId: null,
        operand: null,
        subScoreOperand: null,
        weight: 1.0,
        rules: [],
      })
    },
    removeDimension(gi, di) {
      this.model.dimensionGroups[gi].dimensions.splice(di, 1)
    },
    addRule(gi, di) {
      this.model.dimensionGroups[gi].dimensions[di].rules.push({
        conditions: [
          {
            leftOperand: null,
            operator: '==',
            rightOperand: createLiteralOperand('', 'STRING'),
            varCode: '',
            value: '',
          },
        ],
        score: 0,
      })
    },
    addCondition(rule) {
      rule.conditions.push({
        leftOperand: null,
        operator: '==',
        rightOperand: createLiteralOperand('', 'STRING'),
        varCode: '',
        value: '',
      })
    },
    addThreshold() {
      this.model.thresholds.push({
        ...nextThreshold(this.model.thresholds),
        result: '',
        resultOperand: createLiteralOperand('', 'STRING'),
      })
    },
    async performDesignerSave() {
      const result = await this.saveDraftModel(this.serializeDesignerDraft())
      if (!result) return false
      this.refreshProjectRefs({ afterSave: true })

      this.$message.success('草稿已保存')
      return result
    },
    serializeDesignerDraft() {
      const saveModel = JSON.parse(JSON.stringify(this.model))
      ;(saveModel.dimensionGroups || []).forEach((group) => {
        delete group._collapsed
      })
      return JSON.stringify(saveModel)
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
        if (!this.validateResultVariable()) return false
        this.designerBusy = true
        try { return await this.compileDesignerDraft() } finally { this.designerBusy = false }
      })
    },
    validateResultVariable() {
      const resultVar = this.model && this.model.resultVar
      const operand = resultVar && resultVar.operand
      const hasOperand = operand && typeof operand === 'object' && !Array.isArray(operand)
        && (operand.kind || operand.code || operand.value)
      const hasReference = resultVar && resultVar._varId != null
      const hasLegacyCode = resultVar && String(resultVar.varCode || '').trim()
      if (hasOperand || hasReference || hasLegacyCode) return true
      this.$message.warning('请先选择复杂评分卡的结果变量')
      return false
    },
    async handleTest() {
      if (!this.ensureDesignerReadyForTest()) return
      this.testParamsTemplate = this.buildTestParamsTemplate()
      this.testParamsJson = JSON.stringify(
        this.buildTestParamsTemplate(),
        null,
        2
      )
      this.testResult = null
      this.testVisible = true
    },
    buildTestParamsTemplate() {
      const codes = new Set()
      addThresholdInputs(this.model, codes)
      const groups = this.model.dimensionGroups || []
      groups.forEach((group) => {
        const dimensions = group.dimensions || []
        dimensions.forEach((dim) => {
          addCode(codes, dim.varCode)
          collectOperandReferences(dim.operand).forEach((reference) =>
            addCode(codes, reference.code || reference.path)
          )
          const rules = dim.rules || []
          rules.forEach((rule) => {
            const conditions = rule.conditions || []
            conditions.forEach((cond) => {
              addCode(codes, cond.varCode)
              collectOperandReferences(cond.leftOperand).forEach((reference) =>
                addCode(codes, reference.code || reference.path)
              )
              collectOperandReferences(cond.rightOperand).forEach((reference) =>
                addCode(codes, reference.code || reference.path)
              )
            })
          })
        })
      })
      const params = buildSampleParamsFromCodes(
        Array.from(codes),
        this.projectRefs
      )
      groups.forEach((group) => {
        const dimensions = group.dimensions || []
        dimensions.forEach((dim) => {
          const firstRule = (dim.rules || []).find(
            (rule) => rule && rule.conditions && rule.conditions.length
          )
          if (!firstRule) return
          firstRule.conditions.forEach((cond) => {
            if (cond.rightOperand && cond.rightOperand.kind !== 'LITERAL')
              return
            if (!cond.varCode || cond.value === undefined || cond.value === '')
              return
            const ref = this.projectRefs.find((r) => r.refCode === cond.varCode)
            const sampleValue = cond.rightOperand
              ? cond.rightOperand.value
              : cond.value
            params[cond.varCode] = coerceSampleValue(sampleValue, ref)
          })
        })
      })
      return params
    },
  },
}
</script>

<style lang="scss" scoped>
.asc-designer {
  position: relative;
  background: var(--tianshu-bg-page);
  padding: 20px;
}
.asc-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  background: var(--tianshu-bg-surface);
  border-radius: 4px;
  padding: 14px 20px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.1);
  margin-bottom: 16px;
  flex-wrap: wrap;
  gap: 8px;
}
.asc-title-area {
  display: flex;
  align-items: center;
}
.asc-title-icon {
  font-size: 18px;
  color: var(--el-color-primary);
  margin-right: 8px;
}
.asc-title {
  font-size: 16px;
  font-weight: bold;
  color: var(--tianshu-text-primary);
}
.asc-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
}
.asc-card {
  background: var(--tianshu-bg-surface);
  border-radius: 4px;
  padding: 16px 20px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.1);
  margin-bottom: 16px;
}
.asc-card-title {
  font-size: 14px;
  font-weight: bold;
  color: var(--tianshu-text-primary);
  margin-bottom: 14px;
  display: flex;
  align-items: center;
  gap: 6px;
  i {
    color: var(--el-color-primary);
  }
}
.asc-card-title-row {
  justify-content: space-between;
}
.level-config-hint {
  margin-top: 8px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}

.base-config-row {
  display: flex;
  gap: 24px;
  flex-wrap: wrap;
  align-items: center;
}
.base-config-item {
  display: flex;
  align-items: center;
  gap: 10px;
}
.base-config-label {
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  white-space: nowrap;
}
.result-var-picker {
  display: flex;
  align-items: center;
  gap: 4px;
}
.result-var-switch-btn {
  padding: 4px 8px;
  color: var(--tianshu-text-tertiary);
  &:hover {
    color: var(--el-color-primary);
  }
}
.result-var-label {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
  margin-left: 4px;
}
.asc-group {
  padding: 0;
  overflow: hidden;
}
.asc-group-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  background: var(--tianshu-bg-muted);
  border-bottom: 1px solid var(--tianshu-border-subtle);
  gap: 8px;
}
.asc-group-left {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  flex: 1;
  flex-wrap: wrap;
}
.asc-group-right {
  display: flex;
  align-items: center;
  gap: 4px;
}
.group-label-input {
  max-width: 300px;
}
.group-weight-summary {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: 8px;
}
.weight-label {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
  white-space: nowrap;
}
.asc-group-body {
  padding: 16px;
}
.asc-dimension {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  margin-bottom: 12px;
  overflow: hidden;
  transition: box-shadow 0.2s, border-color 0.2s;
  &:hover {
    box-shadow: 0 2px 8px rgba(24, 144, 255, 0.15);
    border-color: var(--tianshu-designer-accent-border);
  }
}
.dim-header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  background: var(--tianshu-bg-soft);
  border-bottom: 1px solid var(--tianshu-border-subtle);
  flex-wrap: wrap;
}
.dim-index {
  width: 32px;
  height: 22px;
  border-radius: 11px;
  background: var(--el-color-primary);
  color: #fff;
  font-size: 11px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  font-weight: bold;
}
.subscore-error {
  margin: 0;
  padding: 8px 12px;
  color: var(--tianshu-danger-text);
  background: var(--tianshu-danger-bg);
  font-size: 13px;
}
.dim-subscore-label {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  white-space: nowrap;
}
.dim-weight-area {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
}
.item-field-label {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
  white-space: nowrap;
}
.rule-table {
  width: 100%;
  border-collapse: collapse;
  th,
  td {
    border: 1px solid var(--tianshu-border-subtle);
    padding: 8px 10px;
    vertical-align: top;
  }
  th {
    background: var(--tianshu-bg-muted);
    font-size: 12px;
    color: var(--tianshu-text-tertiary);
    font-weight: 600;
    text-align: center;
  }
  .col-idx {
    width: 40px;
    text-align: center;
  }
  .col-conditions {
  }
  .col-score {
    width: 120px;
    text-align: center;
  }
  .col-action {
    width: 60px;
    text-align: center;
  }
}
.condition-row {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
  &:last-child {
    margin-bottom: 2px;
  }
}
.cond-var {
  flex: 3;
  min-width: 0;
}
.cond-op {
  flex: 0 0 108px;
  width: 108px;
}
.cond-val {
  flex: 2;
  min-width: 0;
}
.score-input {
  width: 100%;
}
.cond-and {
  font-size: 11px;
  color: var(--el-color-primary);
  font-weight: bold;
  margin: 0 2px;
  flex-shrink: 0;
}
.dim-empty,
.group-empty,
.asc-empty {
  text-align: center;
  padding: 20px;
  color: var(--tianshu-text-tertiary);
  font-size: 13px;
}
.asc-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}
.asc-formula {
  background: var(--tianshu-warning-bg);
  border: 1px solid var(--tianshu-warning-border);
}
.formula-content {
  overflow-x: auto;
}
.formula-text {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  font-size: 13px;
  line-height: 1.8;
  code {
    font-family: 'Consolas', monospace;
    background: rgba(0, 0, 0, 0.05);
    padding: 1px 5px;
    border-radius: 3px;
    color: var(--tianshu-warning-text);
  }
}
.op {
  color: var(--tianshu-text-secondary);
  font-weight: bold;
  font-size: 13px;
}
.formula-group {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  background: var(--tianshu-designer-alt-bg);
  border: 1px solid var(--tianshu-designer-alt-border);
  border-radius: 4px;
  padding: 2px 8px;
}
.formula-group-label {
  color: var(--tianshu-warning-text);
  font-size: 12px;
  font-weight: 600;
}
.formula-dims {
  font-size: 12px;
  color: var(--tianshu-text-secondary);
}
.formula-term {
  color: var(--tianshu-primary-text);
  font-weight: 500;
}
.weight-summary {
  display: flex;
  align-items: center;
  gap: 8px;
}
.weight-label-sm {
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  font-weight: normal;
}
.weight-value {
  font-weight: bold;
  font-size: 14px;
  min-width: 36px;
}
.weight-detail-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.weight-detail-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  background: var(--tianshu-bg-muted);
  border-radius: 4px;
  font-size: 12px;
  color: var(--tianshu-text-secondary);
}
.weight-detail-name {
  font-weight: 600;
  color: var(--tianshu-text-primary);
  min-width: 120px;
}
.weight-detail-val {
  color: var(--el-color-primary);
  font-weight: 500;
}
.weight-detail-dims {
  color: #888;
}
.test-hint {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
  margin-bottom: 8px;
}
.test-result {
  margin-top: 16px;
}
</style>
