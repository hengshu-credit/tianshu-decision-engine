<template>
  <div v-if="readOnly && compact" class="condition-summary">
    <span class="condition-summary__label">{{ !group.children?.length ? '无附加条件' : group.op === 'OR' ? '满足任一条件' : '同时满足全部条件' }}</span>
    <template v-for="(child, index) in group.children" :key="index">
      <condition-group-editor v-if="child.type === 'group'" :group="child" read-only compact />
      <div v-else class="condition-summary__leaf">
        <operand-value-display :operand="child.leftOperand" compact />
        <span>{{ operatorLabel(child) }}</span>
        <operand-value-display v-if="operatorRequiresValue(child)" :operand="child.rightOperand" compact />
      </div>
    </template>
  </div>
  <trace-branch v-else-if="readOnly" snapshot :has-children="Boolean(group.children?.length)">
    <template #heading><strong>{{ group.op === 'OR' ? '满足任一条件' : '同时满足全部条件' }}</strong></template>
    <template v-for="(child, index) in group.children" :key="index">
      <condition-group-editor v-if="child.type === 'group'" :group="child" read-only />
      <trace-branch v-else snapshot>
        <template #heading>
          <operand-value-display :operand="child.leftOperand" />
          <strong>{{ operatorLabel(child) }}</strong>
          <operand-value-display v-if="operatorRequiresValue(child)" :operand="child.rightOperand" />
        </template>
      </trace-branch>
    </template>
  </trace-branch>
  <div v-else class="cg" :class="{ 'cg--nested': depth > 0 }">
    <div class="cg-head">
      <span v-if="depth === 0" class="cg-title">条件</span>
      <el-button-group class="cg-op">
        <el-button
          size="small"
          :type="group.op === 'AND' ? 'primary' : 'default'"
          @click="setGroupOp('AND')"
          >且</el-button
        >
        <el-button
          size="small"
          :type="group.op === 'OR' ? 'primary' : 'default'"
          @click="setGroupOp('OR')"
          >或</el-button
        >
      </el-button-group>
      <el-button
        v-if="depth > 0"
        link
        size="small"
        class="cg-remove-group"
        @click="$emit('remove-group')"
        >删除组</el-button
      >
    </div>

    <div class="cg-stem">
      <div class="cg-stem-line" aria-hidden="true" />
      <div class="cg-children">
        <div
          v-for="(child, idx) in group.children"
          :key="'n-' + depth + '-' + idx"
          class="cg-row"
          :data-validation-path="validationPath ? `${validationPath}.children[${idx}]` : undefined"
        >
          <condition-group-editor
            v-if="child.type === 'group'"
            :group="child"
            :vars="vars"
            :functions="functions"
            :list-options="listOptions"
            :depth="depth + 1"
            :validation-path="validationPath ? `${validationPath}.children[${idx}]` : undefined"
            :get-var-options-fn="getVarOptionsFn"
            :selected-vars="selectedVars"
            @remove-group="removeChild(idx)"
            @changed="$emit('changed')"
          />
          <div v-else class="cg-leaf">
            <div class="cg-field cg-field--operand">
              <operand-picker
                :value="child.leftOperand"
                :vars="vars"
                :functions="functions"
                :list-options="listOptions"
                :allowed-kinds="leftAllowedKinds"
                context="READ_EXPRESSION"
                :selected-vars="selectedVars"
                placeholder="选择左操作数..."
                size="small"
                width="100%"
                @input="(operand) => onLeftOperandChange(child, operand)"
              />
            </div>
            <div class="cg-field cg-field--op">
              <el-select
                v-model="child.operator"
                size="small"
                class="cg-sel-full"
                @change="onOpChange(child)"
              >
                <el-option-group
                  v-for="groupItem in operatorGroups(child)"
                  :key="groupItem.label"
                  :label="groupItem.label"
                >
                  <el-option
                    v-for="option in groupItem.options"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-option-group>
              </el-select>
            </div>
            <div
              v-if="operatorRequiresValue(child)"
              class="cg-field cg-field--operand"
            >
              <operand-picker
                :value="child.rightOperand"
                :condition-operator="child.operator"
                :vars="vars"
                :functions="functions"
                :list-options="listOptions"
                :allowed-kinds="rightAllowedKinds(child)"
                :context="rightContext(child)"
                :expected-type="rightExpectedType(child)"
                :enum-options="enumOptionsForOperand(child.leftOperand)"
                :selected-vars="selectedVars"
                placeholder="选择右操作数..."
                size="small"
                width="100%"
                @input="(operand) => onRightOperandChange(child, operand)"
              />
            </div>
            <span v-else class="cg-field cg-field--any">无需右值</span>
            <div class="cg-field cg-field--actions">
              <el-button
                link
                size="small"
                class="cg-del"
                @click="removeChild(idx)"
                >删除</el-button
              >
            </div>
          </div>
        </div>

        <div class="cg-footer-btns">
          <el-button size="small" round @click="addLeaf">加条件</el-button>
          <el-button size="small" round @click="addSubGroup">加条件组</el-button>
        </div>
      </div>
    </div>
  </div>
</template>

<script>
import TraceBranch from '@/components/common/TraceBranch.vue'
import OperandValueDisplay from '@/components/common/OperandValueDisplay.vue'
import OperandPicker from '@/components/common/OperandPicker.vue'
import {
  createEmptyGroup,
  createEmptyLeaf,
} from '@/utils/decisionConditionTree'
import {
  conditionOperatorAllowsVarValue,
  conditionLiteralOperandKinds,
  conditionOperatorRequiresValue,
  findConditionOperator,
  getConditionOperatorGroups,
  getConditionOperatorOptions,
  normalizeConditionOperator,
} from '@/constants/conditionOperators'
import { getExpressionContext } from '@/constants/expressionContexts'
import { inferOperandType } from '@/utils/operand'
import { resolveEnumOption } from '@/utils/enumOption'

const READ_EXPRESSION_KINDS =
  getExpressionContext('READ_EXPRESSION').allowedKinds

export default {
  name: 'ConditionGroupEditor',
  components: { OperandPicker, OperandValueDisplay, TraceBranch },
  props: {
    validationPath: { type: String, default: '' },
    group: { type: Object, required: true },
    readOnly: Boolean,
    compact: Boolean,
    vars: { type: Array, default: () => [] },
    functions: { type: Array, default: () => [] },
    listOptions: { type: Array, default: () => [] },
    selectedVars: { type: Array, default: () => [] },
    depth: { type: Number, default: 0 },
    getVarOptionsFn: { type: Function, default: null },
  },
  computed: {
    leftAllowedKinds() {
      return READ_EXPRESSION_KINDS
    },
  },
  watch: {
    vars: {
      deep: true,
      immediate: true,
      handler() { this.normalizeEnumConditions() },
    },
  },
  methods: {
    operatorLabel(leaf) {
      return findConditionOperator(leaf.operator, this.leftOperandType(leaf), leaf.leftOperand)?.label || leaf.operator
    },
    setGroupOp(op) {
      this.group['op'] = op
      this.notifyChanged()
    },
    leftOperandType(leaf) {
      return inferOperandType(leaf && leaf.leftOperand) || 'STRING'
    },
    operatorOptions(leaf) {
      return getConditionOperatorOptions(
        this.leftOperandType(leaf),
        leaf && leaf.leftOperand
      )
    },
    operatorGroups(leaf) {
      return getConditionOperatorGroups(
        this.leftOperandType(leaf),
        leaf && leaf.leftOperand
      )
    },
    operatorRequiresValue(leaf) {
      return conditionOperatorRequiresValue(
        leaf && leaf.operator,
        this.leftOperandType(leaf),
        leaf && leaf.leftOperand
      )
    },
    rightAllowedKinds(leaf) {
      const context = this.rightContext(leaf)
      if (context === 'LIST_QUERY_CONFIG')
        return getExpressionContext(context).allowedKinds
      return conditionOperatorAllowsVarValue(
        leaf && leaf.operator,
        this.leftOperandType(leaf),
        leaf && leaf.leftOperand
      )
        ? getExpressionContext(context).allowedKinds
        : conditionLiteralOperandKinds(leaf && leaf.operator)
    },
    rightContext(leaf) {
      const option = findConditionOperator(
        leaf && leaf.operator,
        this.leftOperandType(leaf),
        leaf && leaf.leftOperand
      )
      return (option && option.rightContext) || 'READ_EXPRESSION'
    },
    enumOptionsForOperand(operand) {
      if (String(operand?.valueType || '').toUpperCase() !== 'ENUM') return []
      const refId = operand.refId
      const refType = operand.refType
      const match = this.vars.find(item =>
        (refId == null || String(item._varId ?? item.id ?? item.varObj?.id) === String(refId)) &&
        (!refType || String(item._refType || item.refType || item.varObj?.refType) === String(refType)) &&
        (item.varCode === operand.code || item.varCode === operand.value || refId != null)
      )
      return match?.enumOptions || []
    },
    normalizeEnumConditions() {
      const normalize = leaf => {
        if (!leaf || String(leaf.leftOperand?.valueType || '').toUpperCase() !== 'ENUM' || leaf.rightOperand?.kind !== 'LITERAL') return
        const match = resolveEnumOption(leaf.rightOperand.value, this.enumOptionsForOperand(leaf.leftOperand))
        if (!match) return
        const next = { ...leaf.rightOperand, value: match.optionValue, valueType: 'ENUM', optionValue: match.optionValue, optionLabel: match.optionLabel }
        if (JSON.stringify(next) !== JSON.stringify(leaf.rightOperand)) leaf.rightOperand = next
      }
      ;(this.group.children || []).forEach(child => child.type === 'group' ? (child.children || []).forEach(normalize) : normalize(child))
    },
    rightExpectedType(leaf) {
      const option = findConditionOperator(
        leaf && leaf.operator,
        this.leftOperandType(leaf),
        leaf && leaf.leftOperand
      )
      return (option && option.rightValueType) || this.leftOperandType(leaf)
    },
    onOpChange(leaf, notify = true) {
      const type = this.leftOperandType(leaf)
      const operator = normalizeConditionOperator(
        leaf.operator || '==',
        type,
        leaf.leftOperand
      )
      if (operator !== leaf.operator) leaf['operator'] = operator
      if (!conditionOperatorRequiresValue(operator, type, leaf.leftOperand)) {
        leaf['rightOperand'] = null
        if (notify) this.notifyChanged()
        return
      }
      if (
        leaf.rightOperand &&
        !this.rightAllowedKinds(leaf).includes(leaf.rightOperand.kind)
      ) {
        leaf['rightOperand'] = null
      }
      if (notify) this.notifyChanged()
    },
    onLeftOperandChange(leaf, operand) {
      leaf['leftOperand'] = operand || null
      const type = this.leftOperandType(leaf)
      leaf['operator'] = normalizeConditionOperator(
        leaf.operator || '==',
        type,
        operand
      )
      this.onOpChange(leaf, false)
      this.notifyChanged()
    },
    onRightOperandChange(leaf, operand) {
      leaf['rightOperand'] = operand || null
      this.notifyChanged()
    },
    addLeaf() {
      if (!Array.isArray(this.group.children)) this.group['children'] = []
      this.group.children.push(createEmptyLeaf())
      this.notifyChanged()
    },
    addSubGroup() {
      if (!Array.isArray(this.group.children)) this.group['children'] = []
      const group = createEmptyGroup('AND')
      group.children.push(createEmptyLeaf())
      this.group.children.push(group)
      this.notifyChanged()
    },
    removeChild(idx) {
      this.group.children.splice(idx, 1)
      this.notifyChanged()
    },
    notifyChanged() {
      this.$emit('changed')
    },
  },
  emits: ['remove-group', 'changed'],
}
</script>

<style lang="scss" scoped>
.condition-summary { display: grid; gap: 8px; font-size: 13px; }
.condition-summary__label { color: var(--tianshu-text-secondary); font-size: 12px; }
.condition-summary__leaf { display: flex; flex-wrap: wrap; align-items: baseline; gap: 8px; line-height: 1.6; }
.condition-summary > .condition-summary { border-left: 2px solid var(--tianshu-border-subtle); padding-left: 12px; }
.cg {
  font-size: 13px;
  width: 100%;
  max-width: 100%;
  box-sizing: border-box;
  container-type: inline-size;
}
.cg--nested {
  padding-left: 8px;
  border-left: 2px solid var(--tianshu-border-subtle);
}
.cg-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.cg-title {
  font-weight: 600;
  color: var(--tianshu-text-primary);
  margin-right: 4px;
}
.cg-remove-group {
  color: #f56c6c !important;
  margin-left: auto;
}
.cg-stem {
  display: flex;
  align-items: stretch;
  width: 100%;
  min-width: 0;
}
.cg-stem-line {
  width: 2px;
  flex-shrink: 0;
  background: #e0e0e0;
  border-radius: 1px;
  margin-right: 12px;
  min-height: 24px;
}
.cg-children {
  flex: 1 1 0;
  min-width: 0;
  max-width: 100%;
  box-sizing: border-box;
  overflow-x: visible;
}
.cg-row {
  margin-bottom: 10px;
  width: 100%;
  min-width: 0;
}
.cg-leaf {
  display: grid;
  grid-template-columns:
    minmax(220px, 1.35fr)
    minmax(96px, 120px)
    minmax(340px, 1.75fr)
    auto;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-width: 0;
}
@container (max-width: 820px) {
  .cg-leaf {
    grid-template-columns: minmax(0, 1fr) 96px auto;
  }
  .cg-field--operand:nth-child(3),
  .cg-field--any {
    grid-column: 1 / 3;
  }
  .cg-field--actions {
    grid-column: 3;
  }
}
@container (max-width: 360px) {
  .cg-leaf {
    grid-template-columns: minmax(0, 1fr);
  }
  .cg-field--operand:nth-child(3),
  .cg-field--any,
  .cg-field--actions {
    grid-column: 1;
  }
  .cg-field--op {
    width: 100%;
  }
}
.cg-field {
  min-width: 0;
  display: flex;
  align-items: center;
}
.cg-field--op {
  width: 96px;
}
.cg-field--any {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.cg-field--actions {
  justify-content: flex-end;
}
.cg-sel-full {
  width: 100%;
}
.cg-field :deep(.operand-picker),
.cg-field :deep(.var-picker-wrap) {
  width: 100% !important;
  max-width: 100%;
}
.cg-del {
  color: #f56c6c !important;
  flex-shrink: 0;
}
.cg-footer-btns {
  display: flex;
  gap: 8px;
  margin-top: 4px;
}
@media (max-width: 768px) {
  .cg-leaf {
    grid-template-columns: 1fr;
  }
  .cg-field--op {
    width: 100%;
  }
  .cg-field--actions {
    justify-content: flex-end;
  }
}
</style>
