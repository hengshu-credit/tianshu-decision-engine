<template>
  <div class="mv-ruleset" :class="{ 'dt-trace': effectiveType === 'TABLE' }">
    <div
      v-if="running" class="rs-trace-summary"
      :class="{ 'is-empty': traceHitRows.length === 0 }"
    >
      <span class="rs-summary-label">命中规则</span>
      <template v-if="traceHitRows.length">
        <span
          v-for="row in traceHitRows"
          :key="row.key"
          class="rs-hit-pill"
        >
          {{ row.ruleCode }} {{ row.ruleName }}
        </span>
      </template>
      <span v-else class="rs-summary-empty">{{ traceSummaryEmpty }}</span>
      <span v-if="effectiveType === 'TABLE' && tablePolicyLabel" class="dt-trace-policy">命中策略 · {{ tablePolicyLabel }}</span>
    </div>
    <table class="rt-table rs-table">
      <thead>
        <tr>
          <th>规则</th>
          <th>条件明细</th>
          <th>{{ effectiveType === 'TABLE' ? '配置动作' : '动作' }}</th>
          <th v-if="running">状态</th>
        </tr>
      </thead>
      <tbody>
        <tr
          v-for="row in traceRuleRows"
          :key="row.key" :data-change="row.change || undefined"
          :class="{
            'rt-hit': row.hit,
            'rs-row-skipped': row.status === 'skipped',
          }"
        >
          <td class="rs-rule-cell">
            <template v-if="running">
              <div class="rs-rule-code">{{ row.ruleCode }}</div>
              <div v-if="row.ruleName" class="rs-rule-name">{{ row.ruleName }}</div>
            </template>
            <button v-else class="rule-toggle" :aria-expanded="!folded.has(row.key)" @click="toggle(row.key)">
              {{ folded.has(row.key) ? '▸' : '▾' }} {{ row.ruleCode }} {{ row.ruleName }}
            </button>
            <small v-if="row.disabled">已停用</small>
            <small v-if="row.change">{{ changeLabels[row.change] }}</small>
            <div v-if="row.priority != null" class="rs-rule-meta">
              优先级 {{ row.priority }} / 顺序 {{ row.order }}
            </div>
          </td>
          <td class="rs-cond-cell">
            <span v-if="folded.has(row.key)">已收起</span>
            <rule-set-condition-trace-node
              v-else-if="row.conditionTree"
              :node="row.conditionTree"
            />
            <div v-else-if="row.conditions?.length" class="rs-cond-tree">
              <template
                v-for="(item, idx) in row.conditions"
                :key="item.key || idx"
              >
                <div v-if="item.kind === 'join'" class="rs-cond-join">
                  {{ item.text }}
                </div>
                <div
                  v-else
                  class="rs-cond-line"
                  :class="{
                    'is-pass': item.result === true,
                    'is-fail': item.result === false,
                  }"
                >
                  <div class="rs-cond-var">
                    <content-reference mode="trace" :value="item.contentOperand || { varCode: item.varCode, varLabel: item.varName, varType: item.varType }" />
                  </div>
                  <span class="rs-cond-part"
                    >实际值 <strong>{{ item.actualText }}</strong></span
                  >
                  <span class="rs-cond-op">{{ item.operatorText }}</span>
                  <span class="rs-cond-part"
                    >阈值 <strong>{{ item.thresholdText }}</strong></span
                  >
                  <span
                    class="rs-cond-result"
                    :class="{
                      'is-pass': item.result === true,
                      'is-fail': item.result === false,
                      'is-skip': item.result === null,
                    }"
                  >
                    {{
                      item.result === true
                        ? '满足'
                        : item.result === false
                        ? '不满足'
                        : '未执行'
                    }}
                  </span>
                </div>
              </template>
            </div>
            <span v-else>{{ row.conditionText || '—' }}</span>
          </td>
          <td class="rs-action-cell">
            <span v-if="effectiveType === 'TABLE'" class="dt-action-heading">配置动作</span>
            <span v-if="folded.has(row.key)">—</span>
            <div v-else-if="!running && row.actions.length" class="rs-action-list">
              <version-business-node v-for="(action, i) in row.actions" :key="i" :node="action" />
            </div>
            <div v-else-if="row.actions.length" class="rs-action-list">
              <div
                v-for="(action, ai) in row.actions"
                :key="row.key + '-act-' + ai"
                class="rs-action-line"
              >
                <content-reference v-if="action.targetOperand" mode="trace" :value="action.targetOperand" wrap />
                <code v-else>{{ action.targetCode }}</code>
                <span v-if="action.targetName">{{ action.targetName }}</span>
                <strong>= {{ action.valueText }}</strong>
              </div>
            </div>
            <span v-else>-</span>
          </td>
          <td v-if="running" class="rs-status-cell">
            <span class="rs-status" :class="'rs-status--' + row.status">{{
              row.statusText
            }}</span>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
<script setup>
import { ref, watch } from 'vue'
import ContentReference from '@/components/common/ContentReference.vue'
import RuleSetConditionTraceNode from '@/components/common/RuleSetConditionTraceNode.vue'
import VersionBusinessNode from '@/components/common/VersionBusinessNode.vue'
import { changeLabels } from './previewChanges'
const props = defineProps({
  effectiveType: String, running: Boolean, tablePolicyLabel: String,
  traceRuleRows: { type: Array, required: true }, traceHitRows: Array, traceSummaryEmpty: String,
})
const folded = ref(new Set())
function toggle(key) {
  if (folded.value.has(key)) folded.value.delete(key)
  else folded.value.add(key)
}
watch(() => props.traceRuleRows, () => folded.value.clear())
</script>
<style scoped>
.mv-ruleset {
  padding: 12px 0;
}
.dt-trace {
  container-type: inline-size;
  overflow-wrap: anywhere;
}
.dt-trace-policy {
  margin-left: auto;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.dt-action-heading { display: none; }
.dt-trace :deep(.rs-trace-leaf-var) { flex-basis: 100%; }
.dt-trace :deep(.content-ref--wrap) { flex-wrap: wrap; }
.dt-trace :deep(.content-ref__code), .dt-trace :deep(.content-ref__name) { flex: 0 1 auto; }
.dt-trace .rs-action-line { align-items: flex-start; flex-direction: column; gap: 2px; }
.dt-trace .rs-table { table-layout: fixed; }
.dt-trace .rs-table th:first-child { width: 12%; }
.dt-trace .rs-table th:nth-child(3) { width: 22%; }
.dt-trace .rs-table th:last-child { width: 14%; }
.dt-trace .rs-status { height: auto; min-height: 24px; padding: 2px 8px; }
@container (max-width: 720px) {
  .dt-trace .rs-table, .dt-trace tbody { display: block; }
  .dt-trace thead { position: absolute; clip-path: inset(50%); }
  .dt-trace tbody { display: grid; gap: 10px; }
  .dt-trace tbody tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    padding: 10px;
    gap: 8px;
    border: 1px solid var(--tianshu-border);
    border-radius: 8px;
  }
  .dt-trace .rs-table td { padding: 0; border: 0; background: transparent; }
  .dt-trace .rs-row-skipped { background: var(--tianshu-bg-muted); }
  .dt-trace .rs-status-cell { grid-area: 1 / 2; }
  .dt-trace .rs-cond-cell, .dt-trace .rs-action-cell { grid-column: 1 / -1; min-width: 0; }
  .dt-trace .dt-action-heading { display: block; margin-bottom: 4px; font-weight: 600; color: var(--tianshu-text-secondary); }
}
.rs-trace-summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
  padding: 10px 12px;
  border: 1px solid var(--tianshu-info-border);
  border-radius: 8px;
  background: var(--tianshu-info-bg);
}
.rs-trace-summary.is-empty {
  border-color: var(--tianshu-border-subtle);
  background: var(--tianshu-bg-muted);
}
.rs-summary-label {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 600;
}
.rs-hit-pill {
  display: inline-flex;
  align-items: center;
  min-height: 24px;
  padding: 0 10px;
  border-radius: 12px;
  background: var(--tianshu-success-bg);
  border: 1px solid var(--tianshu-success-border);
  color: var(--tianshu-success-text);
  font-size: 12px;
  font-weight: 700;
}
.rs-summary-empty {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.rs-table th:nth-child(1) {
  width: 180px;
}
.rs-table th:nth-child(3) {
  width: 220px;
}
.rs-table th:nth-child(4) {
  width: 96px;
}
.rs-table td {
  vertical-align: top;
}
.rs-rule-cell,
.rs-cond-cell,
.rs-action-cell {
  text-align: left !important;
}
.rs-rule-code {
  color: var(--tianshu-text-primary);
  font-size: 13px;
  font-weight: 700;
}
.rs-rule-name {
  margin-top: 2px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.rs-rule-meta {
  margin-top: 6px;
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
}
.rs-cond-tree {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rs-cond-join {
  width: 28px;
  height: 20px;
  border-radius: 10px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
}
.rs-cond-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 7px 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-surface);
}
.rs-cond-line.is-pass {
  border-color: var(--tianshu-success-border);
  background: var(--tianshu-success-bg);
}
.rs-cond-line.is-fail {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
}
.rs-cond-var {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 180px;
}
.rs-cond-var code,
.rs-action-line code {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-info-text);
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}
.rs-cond-var span,
.rs-action-line span {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.rs-cond-part {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.rs-cond-part strong {
  color: var(--tianshu-text-primary);
  font-weight: 700;
}
.rs-cond-op {
  color: var(--tianshu-text-primary);
  font-size: 12px;
  font-weight: 700;
}
.rs-cond-result {
  margin-left: auto;
  padding: 1px 8px;
  border-radius: 10px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
  font-weight: 700;
}
.rs-cond-result.is-pass {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.rs-cond-result.is-fail {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.rs-action-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rs-action-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.rs-action-line strong {
  color: var(--tianshu-text-primary);
  font-size: 12px;
}
.rs-status-cell {
  text-align: center !important;
  vertical-align: middle !important;
}
.rs-status {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 56px;
  height: 24px;
  border-radius: 12px;
  font-size: 12px;
  font-weight: 700;
}
.rs-status--hit {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.rs-status--miss {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.rs-status--missing,
.rs-status--skipped {
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-tertiary);
}
.rs-row-skipped td {
  color: var(--tianshu-text-tertiary);
  background: var(--tianshu-bg-muted);
}
.mv-table {
  padding: 12px 0;
}
.rt-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.rt-table th {
  background: var(--tianshu-bg-muted);
  padding: 8px 10px;
  border: 1px solid var(--tianshu-border-subtle);
  font-weight: 600;
  color: var(--tianshu-text-secondary);
  text-align: center;
  white-space: nowrap;
}
.rt-table td {
  padding: 8px 10px;
  border: 1px solid var(--tianshu-border-subtle);
  text-align: center;
  color: var(--tianshu-text-primary);
}
.rt-table tr.rt-hit {
  background: var(--tianshu-success-bg);
}
.rt-table tr.rt-hit td {
  font-weight: 600;
}
.rt-table tr.rt-skipped {
  background: var(--tianshu-bg-soft);
}
.rt-badge {
  color: var(--tianshu-success-text);
  font-weight: 700;
  white-space: nowrap;
}
.rt-footer {
  text-align: center;
  margin-top: 10px;
  font-size: 12px;
  color: var(--tianshu-text-secondary);
  line-height: 1.8;
}
.rule-toggle { font: inherit; font-weight: 600; background: none; padding: 0; border: none; text-align: left; color: inherit; cursor: pointer; }
.rs-rule-cell small { display: block; padding-top: 4px; }
.rs-table tr[data-change] > td { background: var(--preview-fill); }
.rs-table tr[data-change] > td:first-child { box-shadow: inset 3px 0 var(--preview-accent); }
.mv-ruleset { min-width: 0; max-width: 100%; overflow-x: auto; }
.rs-table { overflow-wrap: anywhere; }
.mv-ruleset:not(.dt-trace) .rs-table { min-width: 580px; }
</style>
