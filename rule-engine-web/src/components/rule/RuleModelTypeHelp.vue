<template>
  <help-popover class="model-type-help" label="按业务场景选型" placement="right" :width="358" v-slot="{ close }" @close="resetPreview">
    <div class="model-guide">
      <div class="scenario-chooser" role="group" aria-label="选择规则模型"
        @pointerleave="hoverType = ''" @focusout="focusType = ''">
        <button
          v-for="(item, type) in guides"
          :key="type"
          type="button"
          :aria-label="labels[type] + '，' + item.scenario"
          :disabled="disabled"
          :aria-pressed="type === modelType"
          @pointerenter="preview(type, $event)"
          @focus="focusPreview(type)"
          @click="choose(type, close)"
        >
          <strong>{{ labels[type] }}</strong>
          <span>{{ item.short }}</span>
          <Check v-if="type === modelType" aria-hidden="true" />
        </button>
      </div>
      <div class="current-model" aria-live="polite" aria-atomic="true">
        <template v-if="guide">
          <p><strong>{{ labels[previewType] }}</strong>{{ guide.purpose }}</p>
          <p><span>示例</span>{{ guide.example }}</p>
          <p><span>建议测试</span>{{ guide.check }}</p>
        </template>
        <p v-else>选择业务场景，查看对应模型的用法和测试建议。</p>
      </div>
      <p class="scenario-publish">创建后可继续配置和测试，通过校验和审批后再发布。</p>
    </div>
  </help-popover>
</template>

<script>
import { Check } from '@element-plus/icons-vue'
import HelpPopover from '@/components/common/HelpPopover.vue'
import { RULE_MODEL_LABELS } from '@/utils/ruleCallConfig'

const GUIDES = {
  TABLE: {
    short: '逐行判断', scenario: '按条件逐行给出处理结果', purpose: '逐行定义条件和对应的处理结果。',
    example: '未满 18 岁拒绝，符合准入条件则通过。', check: '单行命中、多行命中、未命中及边界值。',
  },
  TREE: {
    short: '逐层分支', scenario: '按客户情况逐层分支', purpose: '沿不同分支逐层判断。',
    example: '先判断新老客户，再分别看收入和逾期情况。', check: '逐条验证分支、缺失输入和最终落点。',
  },
  FLOW: {
    short: '多步编排', scenario: '串联多个步骤或子规则', purpose: '编排多个判断、动作和子规则调用。',
    example: '先检查准入，再调用评分规则，按分数分流。', check: '分支汇合、提前终止和子规则失败。',
  },
  RULE_SET: {
    short: '独立规则', scenario: '集中管理多条独立判断', purpose: '组合独立规则，设置命中后是否继续。',
    example: '集中管理多个拒绝条件，首条命中即停止。', check: '首条、多条、无命中和后续执行顺序。',
  },
  CROSS: {
    short: '双维查值', scenario: '按两个条件查结果', purpose: '按行列条件查找交叉格的结果。',
    example: '用客户等级和逾期次数确定授信额度。', check: '区间端点、重叠、空白格和区间外输入。',
  },
  SCORE: {
    short: '加权计分', scenario: '逐项打分后定级', purpose: '各项得分按权重累加，再按总分定级。',
    example: '结合年龄、收入和负债计算风险等级。', check: '单项得分、权重、缺失值及等级边界。',
  },
  CROSS_ADV: {
    short: '多层查值', scenario: '按多层行列条件查结果', purpose: '按多层行列条件组合查值。',
    example: '按客群、期限和风险等级匹配定价。', check: '维度边界、未覆盖组合和默认结果。',
  },
  SCORE_ADV: {
    short: '分段计分', scenario: '组合多个维度分段计分', purpose: '按维度分段计分，再组合得分。',
    example: '先按收入分档，再结合负债区间给分。', check: '分段边界、缺失值和各维度得分贡献。',
  },
  SCRIPT: {
    short: '自定义逻辑', scenario: '直接编写脚本', purpose: '直接编写 QL 脚本表达决策逻辑。',
    example: '通过变量选择器插入引用，编写自定义判断。', check: '正常、边界及异常路径，另核对动态引用。',
  },
}

export default {
  name: 'RuleModelTypeHelp',
  components: { Check, HelpPopover },
  props: { modelType: { type: String, default: '' }, disabled: Boolean },
  emits: ['update:modelType'],
  data() { return { guides: GUIDES, labels: RULE_MODEL_LABELS, hoverType: '', focusType: '' } },
  computed: {
    previewType() { return this.hoverType || this.focusType || this.modelType },
    guide() { return GUIDES[this.previewType] },
  },
  methods: {
    preview(type, event) {
      if (!this.disabled && event.pointerType !== 'touch') this.hoverType = type
    },
    focusPreview(type) {
      this.hoverType = ''
      this.focusType = type
    },
    resetPreview() {
      this.hoverType = ''
      this.focusType = ''
    },
    choose(type, close) {
      if (this.disabled) return
      this.$emit('update:modelType', type)
      this.resetPreview()
      close()
    },
  },
}
</script>

<style scoped>
:global(.configuration-form .el-select:has(+ .model-type-help)) {
  flex: 1 1 140px;
  min-width: 0;
}
.model-type-help { margin-inline-start: 8px; }
.model-guide { container-type: inline-size; }
.scenario-chooser {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 6px;
}
.scenario-chooser button {
  position: relative;
  display: grid;
  justify-items: center;
  align-content: center;
  gap: 2px;
  min-width: 0;
  padding: 6px 2px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: var(--tianshu-bg-soft);
  color: var(--tianshu-text-secondary);
  font: inherit;
  font-size: 12px;
  line-height: 1.4;
  cursor: pointer;
}
.scenario-chooser strong { color: var(--tianshu-text-primary); font-size: 13px; font-weight: 600; }
.scenario-chooser svg { position: absolute; right: 3px; bottom: 3px; width: 12px; }
.scenario-chooser button:enabled:hover { background: var(--tianshu-primary-soft-hover-bg); }
.scenario-chooser button:focus-visible { outline: 2px solid var(--tianshu-primary-text); outline-offset: 1px; }
.scenario-chooser button[aria-pressed="true"] {
  color: var(--tianshu-primary-text);
  border-color: var(--el-color-primary);
  background: var(--tianshu-bg-active);
}
.scenario-chooser button[aria-pressed="true"] strong { color: inherit; }
.scenario-chooser button:disabled { cursor: not-allowed; opacity: .65; }
.current-model {
  margin-top: 12px;
  display: grid;
  gap: 4px;
  font-size: 12px;
  line-height: 1.6;
}
.current-model p { margin: 0; }
.current-model strong { color: var(--tianshu-text-primary); font-size: 13px; margin-right: 8px; }
.current-model span { color: var(--tianshu-text-tertiary); margin-right: 8px; }
.scenario-publish {
  border-top: 1px solid var(--tianshu-border-subtle);
  margin: 10px 0 0;
  padding-top: 8px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tianshu-text-secondary);
}
@container (width < 300px) {
  .current-model { min-height: calc(5lh + 10px); align-content: start; }
  .scenario-chooser svg { right: 2px; bottom: 2px; width: 10px; }
}
</style>
