<template>
  <div class="example-editor">
    <el-select :model-value="selected" aria-label="示例方式" @update:model-value="change">
      <el-option label="MOCK 自动生成" value="AUTO" />
      <el-option label="固定值" value="FIXED" />
      <el-option label="不生成 Mock" value="NONE" />
      <el-option label="绑定测试用例" value="CASE" />
      <el-option label="绑定 MOCK 规则" value="RULE" />
    </el-select>
    <template v-if="selected === 'AUTO' || selected === 'FIXED'">
      <code-input v-if="structured" :model-value="selected === 'FIXED' ? value : ''" label="固定示例值" :height="140"
        placeholder="输入固定 JSON 示例" @update:model-value="setFixedValue" />
      <el-input v-else :model-value="selected === 'FIXED' ? value : ''" placeholder="输入固定示例值"
        aria-label="固定示例值" @update:model-value="setFixedValue" />
    </template>
    <case-example-picker v-if="selected === 'CASE'" :binding="caseBinding" :project-id="projectId" :field-type="fieldType"
      @change="$emit('update:caseBinding', $event)" />
    <mock-rule-select v-if="['AUTO', 'FIXED', 'RULE'].includes(selected)" :key="selected === 'RULE' ? 'bind' : 'generate'"
      :bind-rule="selected === 'RULE'" :model-value="ruleId" :field-type="fieldType" :project-id="projectId"
      @update:model-value="$emit('update:ruleId', $event)" @generated="setFixedValue" />
    <span v-if="selected === 'AUTO'" class="example-help">生成测试入参时自动匹配 MOCK 规则。直接填写或从 MOCK 填入可保存为固定值。</span>
  </div>
</template>
<script setup>
import { computed } from 'vue'
import CodeInput from '@/components/common/CodeInput.vue'
import CaseExamplePicker from './CaseExamplePicker.vue'
import { mockType } from '@/utils/mockTypes'
import MockRuleSelect from './MockRuleSelect.vue'
const props = defineProps({ caseBinding: { type: String, default: null }, projectId: { type: [String,Number], default: null },
  mode: { type: String, default: '' }, value: { type: String, default: '' },
  ruleId: { type: [String, Number], default: null }, fieldType: { type: String, required: true }
})
const emit = defineEmits(['update:mode','update:value','update:ruleId','update:caseBinding'])
const selected = computed(() => props.mode || (props.ruleId ? 'RULE' : props.value ? 'FIXED' : 'AUTO'))
const structured = computed(() => ['OBJECT','LIST'].includes(mockType(props.fieldType)))
function change(mode) {
  emit('update:mode',mode)
  if (mode !== 'CASE') emit('update:caseBinding', null)
  if (mode !== 'RULE') emit('update:ruleId',null)
  if (mode !== 'FIXED') emit('update:value','')
}
function setFixedValue(value) {
  if (selected.value !== 'FIXED') change('FIXED')
  emit('update:value', value)
}
</script>
<style scoped>
.example-editor { display: flex; flex-wrap: wrap; gap: 8px; width: 100%; }
.example-editor > :first-child { flex: 0 1 168px; }
.example-editor > .el-input, .example-editor > .case-example-picker { flex: 1 1 180px; min-width: 0; }
.example-editor > .code-input { flex-basis: 100%; order: 1; }
.example-editor > .code-input ~ .example-help { order: 2; }
.example-help { flex-basis: 100%; color: var(--tianshu-text-secondary); font-size: 12px; line-height: 1.5; }
</style>
