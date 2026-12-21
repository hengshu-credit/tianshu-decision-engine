<template>
  <div class="edge-properties-editor">
    <el-form size="small" label-width="80px" class="prop-form">
      <el-form-item label="连接线类型">
        <el-select
          :model-value="modelValue.edgeLineType || ''"
          placeholder="跟随全局"
          style="width: 100%"
          @update:model-value="updateProperty('edgeLineType', $event)"
        >
          <el-option label="跟随全局" value="" />
          <el-option label="折线" value="polyline" />
          <el-option label="直线" value="line" />
          <el-option label="弧线" value="bezier" />
        </el-select>
      </el-form-item>
      <el-form-item label="分支标签">
        <el-input
          :model-value="modelValue.conditionName"
          placeholder="如：是、否、金额>500"
          @update:model-value="updateProperty('conditionName', $event)"
        />
      </el-form-item>
      <el-form-item label="优先级">
        <el-input-number
          :model-value="state === 'condition' ? modelValue.priority : undefined"
          :disabled="state !== 'condition'"
          :placeholder="state === 'fallback' ? '兜底' : '待配置'"
          :min="-2147483648"
          :max="2147483647"
          :precision="0"
          controls-position="right"
          @change="updateProperty('priority', $event)"
          @keydown.enter.prevent.stop="$event.target.blur()"
        />
        <span v-if="state === 'condition'" class="priority-hint">P 值越小越先判断。按回车或移开焦点后排序。</span>
        <span v-else class="priority-hint">{{ state === 'fallback' ? '兜底分支固定在最后' : '条件未完成' }}，配置完整条件后可调序。</span>
      </el-form-item>
    </el-form>
    <div class="section-title">
      <span>条件表达式</span>
      <el-radio-group :model-value="mode" size="small" @update:model-value="$emit('update:mode', $event)">
        <el-radio-button value="visual">可视化</el-radio-button>
        <el-radio-button value="script">脚本</el-radio-button>
      </el-radio-group>
    </div>
    <div v-if="mode === 'visual'" class="cond-builder">
      <condition-group-editor
        v-if="conditionRoot"
        :group="conditionRoot"
        :vars="vars"
        :functions="functions"
        :list-options="listOptions"
        :get-var-options-fn="getVarOptionsFn"
        :selected-vars="selectedVars"
        @changed="$emit('condition-change')"
      />
      <el-button type="primary" size="small" :icon="Check" class="generate-condition" @click="$emit('generate')">
        生成表达式
      </el-button>
      <div v-if="conditionRoot?.children?.length || conditionRoot?.type === 'leaf'" class="generated-expr">{{ conditionSummary }}</div>
      <details v-if="modelValue.conditionExpr" class="generated-expr">
        <summary>查看生成表达式</summary>
        <ql-script-preview :value="modelValue.conditionExpr" :references="editorReferences" :functions="functions" :version-references="versionReferences" />
      </details>
    </div>
    <MonacoEditor
      v-else
      :value="modelValue.conditionExpr"
      language="ql"
      height="110px"
      :references="editorReferences"
      :functions="functions"
      :version-references="versionReferences"
      :options="{ ariaLabel: 'QLExpress 条件表达式', minimap: { enabled: false }, wordWrap: 'on' }"
      @update:value="updateProperty('conditionExpr', $event)"
    />
    <div class="hint-box condition-hint">清空整个条件组时为默认分支；未完成的条件不会视为默认分支。</div>
  </div>
</template>

<script>
import { markRaw } from 'vue'
import { Check } from '@element-plus/icons-vue'
import ConditionGroupEditor from '@/components/decision/ConditionGroupEditor.vue'
import MonacoEditor from '@/components/MonacoEditor.vue'
import QlScriptPreview from '@/components/common/QlScriptPreview.vue'
import { formatConditionTreeDescription } from '@/utils/expressionDisplay'
import { describeBranch } from './gatewayBranches'

export default {
  name: 'EdgePropertiesEditor',
  components: { ConditionGroupEditor, MonacoEditor, QlScriptPreview },
  props: {
    modelValue: { type: Object, required: true },
    conditionRoot: { type: Object, default: null },
    mode: { type: String, default: 'visual' },
    vars: { type: Array, default: () => [] },
    functions: { type: Array, default: () => [] },
    versionReferences: { type: Array, default: () => [] },
    listOptions: { type: Array, default: () => [] },
    selectedVars: { type: Array, default: () => [] },
    getVarOptionsFn: { type: Function, default: null },
  },
  emits: ['update:modelValue', 'update:mode', 'condition-change', 'generate'],
  data() {
    return { Check: markRaw(Check) }
  },
  computed: {
    state() { return describeBranch(this.modelValue).state },
    editorReferences() {
      return this.vars.map(item => ({
        ...item,
        refCode: item.refCode || item.varCode || item.scriptName,
        varLabel: item.varLabel || item.varLabelText || item.label,
        varType: item.varType || 'OBJECT',
        _varId: item._varId != null ? item._varId : item.id,
        _refType: item._refType || item.refType,
      })).filter(item => item.refCode)
    },
    conditionSummary() { return formatConditionTreeDescription(this.conditionRoot) },
  },
  methods: {
    updateProperty(field, value) {
      if (field === 'priority' && (this.state !== 'condition' || !Number.isInteger(value))) return
      const next = { ...this.modelValue, [field]: value }
      if (field === 'conditionExpr') {
        // 手写脚本成为条件来源，不能在再次打开时被旧的可视化配置覆盖。
        next.conditionConfig = null
        next.leftVarId = next.leftRefType = next.rightVarId = next.rightRefType = null
      }
      this.$emit('update:modelValue', next)
    },
  },
}
</script>

<style lang="scss" scoped>
.edge-properties-editor { min-width: 0; }
.priority-hint { margin-left: 8px; font-size: 12px; color: var(--tianshu-text-tertiary); }
.section-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
  font-size: 13px;
  font-weight: 600;
  color: var(--tianshu-text-primary);
}
.section-title :deep(.el-radio-button__inner) { min-width: 72px; padding: 6px 12px; }
.section-title :deep(.el-radio-button__orig-radio:checked + .el-radio-button__inner) {
  background: var(--tianshu-brand-background);
  border-color: var(--el-color-primary);
  color: var(--tianshu-brand-foreground);
  box-shadow: none;
}
.generate-condition { width: 100%; margin-top: 8px; }
.generated-expr {
  margin-top: 8px;
  padding: 6px 8px;
  background: var(--tianshu-designer-accent-bg);
  border: 1px solid var(--tianshu-designer-accent-border);
  border-radius: 4px;
}
.hint-box { padding: 6px 8px; font-size: 12px; line-height: 1.6; color: var(--tianshu-text-tertiary); background: var(--tianshu-bg-muted); border-radius: 4px; }
.condition-hint { margin-top: 6px; }
.mono-input :deep(textarea) { font-family: 'Consolas', 'Monaco', 'Courier New', monospace; font-size: 13px; line-height: 1.5; }
</style>
