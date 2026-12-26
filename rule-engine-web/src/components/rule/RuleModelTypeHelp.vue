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
import { ruleModelGuides } from '@/utils/ruleModelGuides'

export default {
  name: 'RuleModelTypeHelp',
  components: { Check, HelpPopover },
  props: { modelType: { type: String, default: '' }, disabled: Boolean },
  emits: ['update:modelType'],
  data() { return { guides: ruleModelGuides, labels: RULE_MODEL_LABELS, hoverType: '', focusType: '' } },
  computed: {
    previewType() { return this.hoverType || this.focusType || this.modelType },
    guide() { return this.guides[this.previewType] },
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
