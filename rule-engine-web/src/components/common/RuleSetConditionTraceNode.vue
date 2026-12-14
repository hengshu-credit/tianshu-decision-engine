<template>
  <div v-if="node.kind === 'group'" class="rs-trace-group" :class="resultClass">
    <div class="rs-trace-group-head">
      <span class="rs-trace-group-op">{{
        node.operator === 'OR' ? '或' : '且'
      }}</span>
      <span v-if="!node.config" class="rs-trace-group-result">{{ resultText }}</span>
    </div>
    <div class="rs-trace-group-body">
      <rule-set-condition-trace-node
        v-for="(child, index) in node.children"
        :key="index"
        :node="child"
      />
    </div>
  </div>
  <div v-else class="rs-trace-leaf" :class="resultClass" :data-change="node.change || undefined">
    <div class="rs-trace-leaf-var">
      <operand-value-display v-if="node.config" :operand="node.contentOperand" decorated />
      <content-reference v-else mode="trace" wrap :value="node.contentOperand || { varCode: node.varCode, varLabel: node.varName, varType: node.varType }" />
    </div>
    <span v-if="!node.config" class="rs-trace-leaf-part"
      >{{ node.actualSource === 'input' ? '输入值' : '实际值' }} <strong>{{ node.actualText }}</strong></span
    >
    <span class="rs-trace-leaf-op">{{ node.operatorText }}</span>
    <span v-if="node.hasThreshold !== false" class="rs-trace-leaf-part"
      ><content-reference :mode="node.config ? 'configuration' : 'trace'" wrap v-if="node.thresholdOperand" :value="node.thresholdOperand" /><template v-else>阈值 <strong>{{ node.thresholdText }}</strong></template></span
    >
    <span v-if="!node.config" class="rs-trace-leaf-result">{{ resultText }}</span>
  </div>
</template>

<script>
import ContentReference from './ContentReference.vue'
import OperandValueDisplay from './OperandValueDisplay.vue'
export default {
  components: { ContentReference, OperandValueDisplay },
  name: 'RuleSetConditionTraceNode',
  props: {
    node: { type: Object, required: true },
  },
  computed: {
    resultClass: function () {
      return this.node.result === true
        ? 'is-pass'
        : this.node.result === false
        ? 'is-fail'
        : 'is-skip'
    },
    resultText: function () {
      if (this.node.result === true)
        return this.node.kind === 'group' ? '条件组满足' : '满足'
      if (this.node.result === false)
        return this.node.kind === 'group' ? '条件组不满足' : '不满足'
      return this.node.traceStatus === 'missing' ? '未记录追踪' : '未执行'
    },
  },
}
</script>

<style lang="scss" scoped>
.rs-trace-group {
  border-left: 2px solid var(--tianshu-border);
  padding-left: 10px;
}
.rs-trace-group + .rs-trace-group,
.rs-trace-group + .rs-trace-leaf,
.rs-trace-leaf + .rs-trace-group,
.rs-trace-leaf + .rs-trace-leaf {
  margin-top: 8px;
}
.rs-trace-group.is-pass {
  border-left-color: var(--tianshu-success-text);
}
.rs-trace-group.is-fail {
  border-left-color: var(--tianshu-danger-text);
}
.rs-trace-group-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 24px;
  margin-bottom: 8px;
}
.rs-trace-group-op {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 20px;
  border-radius: 10px;
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
  font-size: 11px;
  font-weight: 700;
}
.rs-trace-group-result {
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
}
.rs-trace-group.is-pass > .rs-trace-group-head .rs-trace-group-result {
  color: var(--tianshu-success-text);
}
.rs-trace-group.is-fail > .rs-trace-group-head .rs-trace-group-result {
  color: var(--tianshu-danger-text);
}
.rs-trace-group-body > .rs-trace-group { margin-inline-start: calc(4ch - 12px); }
.rs-trace-group-body {
  min-width: 0;
}
.rs-trace-leaf {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 7px 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-surface);
}
.rs-trace-leaf[data-change] { box-shadow: inset 0 0 0 2px var(--preview-accent); }
.rs-trace-leaf.is-pass {
  border-color: var(--tianshu-success-border);
  background: var(--tianshu-success-bg);
}
.rs-trace-leaf.is-fail {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
}
.rs-trace-leaf-var {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: min(180px, 100%);
  max-width: 100%;
}
.rs-trace-leaf-var code {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-info-text);
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}
.rs-trace-leaf-var span,
.rs-trace-leaf-part {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.rs-trace-leaf-part { max-width: 100%; overflow-wrap: anywhere; }
.rs-trace-leaf-part strong,
.rs-trace-leaf-op {
  color: var(--tianshu-text-primary);
  font-size: 12px;
  font-weight: 700;
}
.rs-trace-leaf-result {
  margin-left: auto;
  padding: 1px 8px;
  border-radius: 10px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
  font-weight: 700;
}
.rs-trace-leaf.is-pass .rs-trace-leaf-result {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.rs-trace-leaf.is-fail .rs-trace-leaf-result {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
</style>
