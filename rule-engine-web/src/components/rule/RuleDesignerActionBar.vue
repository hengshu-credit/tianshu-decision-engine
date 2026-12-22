<template>
  <section class="rule-designer-actions" :aria-label="label">
    <div class="rule-designer-actions__buttons">
      <button v-for="action in actions" :key="action.key" type="button"
        v-permission="permissions[action.key] || (action.key === 'publish' ? 'rule:submit' : 'rule:edit')"
        class="rule-designer-actions__button uiue-button" :class="['rule-designer-actions__' + action.key, { 'uiue-button--primary': action.key === 'publish' }]"
        :data-action="action.key" :disabled="busy || state === 'SAVING' || (action.key === 'test' ? !canTest : !canEdit) || (action.key === 'publish' && !canPublish)"
        :aria-busy="busy" :title="titles[action.key] || (action.key === 'test' ? '使用当前页面配置测试' : action.label)"
        @click="$emit(action.key)"><el-icon class="rule-designer-actions__icon"><component :is="action.icon" /></el-icon><span>{{ action.label }}</span></button>
    </div>
    <div v-if="issueContext" class="issue-context">
      <span>校验定位 · {{ pathLabel(issueContext.path) }}：{{ issueContext.message }}</span>
      <button type="button" :disabled="issueContext.stale" @click="$emit('locate', issueContext)">定位问题</button>
    </div>
  </section>
  <el-dialog v-model="reportVisible" title="校验报告" width="880px" append-to-body :close-on-click-modal="false">
    <rule-validation-report v-if="report" class="rule-designer-validation" :report="report" locatable @locate="locateIssue" />
    <template #footer>
      <el-button data-action="close-report" @click="reportVisible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script>
import { markRaw } from 'vue'
import {
  Cpu as ElIconCpu,
  DocumentChecked as ElIconDocumentChecked,
  Promotion as ElIconPromotion,
  VideoPlay as ElIconVideoPlay,
  CircleCheck as ElIconCircleCheck,
} from '@element-plus/icons-vue'
import RuleValidationReport from '@/components/rule/RuleValidationReport.vue'
import { validationPathLabel } from '@/utils/validationIssueLocation'
/**
 * 设计器统一操作栏。组件按 canEdit、canTest 和 busy 决定按钮状态，
 * 通过同名事件把用户操作交给页面。编译、保存和送审由 ruleDraftMixin 处理。
 */
export default {
  name: 'RuleDesignerActionBar',
  components: { RuleValidationReport },
  props: {
    canEdit: Boolean, canTest: Boolean, busy: Boolean,
    canPublish: { type: Boolean, default: true },
    label: { type: String, default: '规则设计操作' },
    permissions: { type: Object, default: () => ({}) },
    titles: { type: Object, default: () => ({}) },
    state: { type: String, default: 'CLEAN' },
    report: { type: Object, default: null },
    issueContext: { type: Object, default: null },
    recovery: { type: Object, default: null },
  },
  emits: ['check', 'compile', 'save', 'publish', 'test', 'locate', 'restore', 'discard-recovery'],
  data: () => ({ reportVisible: false, actions: [
    { key: 'check', label: '检查', icon: markRaw(ElIconCircleCheck) },
    { key: 'compile', label: '编译', icon: markRaw(ElIconCpu) },
    { key: 'save', label: '保存', icon: markRaw(ElIconDocumentChecked) },
    { key: 'publish', label: '发布', icon: markRaw(ElIconPromotion) },
    { key: 'test', label: '测试', icon: markRaw(ElIconVideoPlay) },
  ] }),
  watch: {
    report: {
      immediate: true,
      /** 显式检查、存在错误或警告时自动展开。报告清空时同步收起上一次结果。 */
      handler(report) {
        if (!report) { this.reportVisible = false; return }
        const hasErrors = !report.valid || Boolean(report.errors?.length)
        const hasWarnings = Boolean(report.warnings?.length)
        this.reportVisible = report.autoOpen === true || hasErrors || hasWarnings
      },
    },
  },
  methods: {
    pathLabel: validationPathLabel,
    /** 关闭报告并将原始诊断项交回页面。具体节点路径和版本有效性由设计器判断。 */
    locateIssue(issue) {
      this.reportVisible = false
      this.$emit('locate', issue)
    },
  },
}
</script>

<style scoped>
.rule-designer-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 12px; }
.rule-designer-actions__buttons { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.rule-designer-actions__button { min-height: 32px; width: 78px; padding: 0 8px; display: inline-flex; align-items: center; justify-content: center; gap: 5px; border: 1px solid var(--tianshu-border-subtle); border-radius: 6px; background: var(--tianshu-bg-surface); color: var(--tianshu-text-primary); font: inherit; cursor: pointer; }
.rule-designer-actions__icon { flex: none; font-size: 14px; }
.rule-designer-actions__button:hover:not(:disabled) { background: var(--tianshu-bg-muted); color: var(--tianshu-text-primary); }
[data-brand-kind="solid"] .rule-designer-actions__publish:not(:disabled) {
  border-width: 2px;
  border-color: var(--tianshu-brand-foreground) !important;
}
.rule-designer-actions__button:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.rule-designer-actions__button:disabled { background: var(--tianshu-bg-muted); color: var(--tianshu-text-secondary); border-color: var(--tianshu-border-subtle); cursor: not-allowed; }
.rule-designer-actions__button[aria-busy="true"] { cursor: progress; }
.rule-designer-validation { color: var(--tianshu-text-primary); }
.rule-designer-validation :deep(.issue-row) { grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.issue-context { flex: 1 0 100%; }
.issue-context { color: var(--tianshu-text-primary); background: var(--tianshu-bg-muted); padding: 8px; }
</style>
