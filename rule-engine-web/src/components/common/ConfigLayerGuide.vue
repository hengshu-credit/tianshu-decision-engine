<template>
  <guidance-group :items="items" :guide-id="guideId" :label="title" class="config-layer-guide" :data-testid="testId" :aria-label="title">
    <template #header>
      <div class="config-layer-guide__heading">
        <div class="config-layer-guide__intro">
          <div class="config-layer-guide__title">{{ title }}</div>
          <p v-if="description" class="config-layer-guide__description">{{ description }}</p>
        </div>
        <span v-if="showProgress" class="config-layer-guide__progress" role="status">{{ readyCount }} / {{ requiredItems.length }} {{ progressLabel }}</span>
      </div>
    </template>
    <template #default="{ item, index }">
      <component
        :is="interactive ? 'button' : 'div'"
        :type="interactive ? 'button' : undefined"
        class="config-layer-guide__item"
        :class="{ 'is-ready': isReady(item), 'is-active': index === currentIndex, 'is-interactive': interactive }"
        :aria-current="index === currentIndex ? 'step' : undefined"
        :data-testid="itemTestIdPrefix ? `${itemTestIdPrefix}-${item.key}` : undefined"
        :data-step="item.key || undefined"
        @click="select(item, index)"
      >
        <b class="config-layer-guide__number" aria-hidden="true">{{ isReady(item) ? '✓' : index + 1 }}</b>
        <span class="config-layer-guide__copy">
          <strong>{{ item.label }}<span v-if="showProgress" class="config-layer-guide__state">{{ item.optional ? '可选' : isReady(item) ? readyStateLabel : index === currentIndex ? activeStateLabel : pendingStateLabel }}</span></strong>
          <small v-if="item.help || item.detail">{{ item.help || item.detail }}</small>
        </span>
      </component>
    </template>
  </guidance-group>
</template>

<script>
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
export default {
  components: { GuidanceGroup },
  name: 'ConfigLayerGuide',
  props: {
    guideId: { type: String, required: true },
    title: { type: String, default: '配置步骤' },
    description: { type: String, default: '' },
    items: { type: Array, default: () => [] },
    testId: { type: String, default: '' },
    showProgress: { type: Boolean, default: false },
    progressLabel: { type: String, default: '已就绪' },
    readyStateLabel: { type: String, default: '已就绪' },
    activeStateLabel: { type: String, default: '待完成' },
    pendingStateLabel: { type: String, default: '待配置' },
    interactive: { type: Boolean, default: false },
    itemTestIdPrefix: { type: String, default: '' },
  },
  emits: ['select'],
  computed: {
    requiredItems() { return this.items.filter(item => !item.optional) },
    readyCount() { return this.requiredItems.filter(this.isReady).length },
    currentIndex() {
      if (!this.items.length) return -1
      return this.showProgress ? this.items.findIndex(item => !item.optional && !this.isReady(item)) : 0
    },
  },
  methods: {
    isReady(item) { return item.status === 'READY' || item.ready === true },
    select(item, index) { if (this.interactive) this.$emit('select', item, index) },
  },
}
</script>

<style scoped>
.config-layer-guide { container-type: inline-size; }
.config-layer-guide__heading { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; margin-bottom: 8px; }
.config-layer-guide__intro { display: flex; align-items: baseline; flex-wrap: wrap; gap: 2px 12px; }
.config-layer-guide__title { color: var(--tianshu-text-primary); font-size: 14px; font-weight: 600; line-height: 1.5; }
.config-layer-guide__description { margin: 0; color: var(--tianshu-text-secondary); font-size: 12px; line-height: 1.6; }
.config-layer-guide__progress { flex: none; padding: 4px 10px; border-radius: 16px; background: var(--tianshu-info-bg); color: var(--tianshu-info-text); font-size: 12px; font-weight: 600; line-height: 1.5; }
.config-layer-guide :deep(.guidance-group__items) {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 192px), 1fr));
  gap: 8px;
}
/* 四项在标准字段弹窗中同排，六项在一般笔记本上排成两行。 */
@container (min-width: 592px) and (max-width: 791px) {
  .config-layer-guide :deep(.guidance-group__items:has(> li:nth-child(4):last-child)) {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@container (min-width: 600px) and (max-width: 1191px) {
  .config-layer-guide :deep(.guidance-group__items:has(> li:nth-child(5))) {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
.config-layer-guide :deep(.dismissible-guidance) {
  position: relative;
  gap: 4px;
  padding: 8px 4px 8px 10px;
  border-color: var(--tianshu-border-subtle);
  background: var(--tianshu-bg-surface);
}
.config-layer-guide :deep(.dismissible-guidance:has(.is-interactive:hover)) {
  border-color: var(--tianshu-primary-text);
  background: var(--tianshu-bg-hover);
}
.config-layer-guide :deep(.dismissible-guidance:has([aria-current="step"])) {
  border-color: var(--el-color-primary);
  background: var(--tianshu-info-bg);
}
.config-layer-guide :deep(.dismissible-guidance:has(.config-layer-guide__item:focus-visible)) {
  outline: 2px solid var(--tianshu-primary-text);
  outline-offset: 2px;
}
.config-layer-guide__item {
  display: flex;
  width: 100%;
  gap: 8px;
  align-items: flex-start;
  padding: 0;
  border: 0;
  color: var(--tianshu-text-primary);
  background: transparent;
  font: inherit;
  text-align: start;
}
.config-layer-guide__item.is-interactive { cursor: pointer; }
.config-layer-guide__item.is-interactive::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
}
.config-layer-guide__item:focus-visible { outline: none; }
.config-layer-guide :deep(.guidance-close) { position: relative; }
.config-layer-guide__number { display: inline-flex; flex: 0 0 20px; height: 20px; align-items: center; justify-content: center; color: var(--tianshu-text-secondary); background: var(--tianshu-bg-muted); border: 1px solid var(--tianshu-border); border-radius: 50%; font-size: 12px; }
.is-active .config-layer-guide__number { color: var(--tianshu-primary-text); background: var(--tianshu-bg-surface); border-color: var(--el-color-primary); }
.is-ready .config-layer-guide__number { color: var(--tianshu-brand-foreground); background: var(--el-color-primary); border-color: var(--el-color-primary); }
.config-layer-guide__copy { display: grid; min-width: 0; gap: 2px; }
.config-layer-guide__copy strong { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 8px; font-size: 13px; font-weight: 600; line-height: 1.5; }
.config-layer-guide__state { color: var(--tianshu-text-secondary); font-size: 12px; font-weight: 400; }
.is-ready .config-layer-guide__state { color: var(--tianshu-primary-text); }
.is-active .config-layer-guide__state { color: var(--tianshu-primary-text); font-weight: 600; }
.config-layer-guide__copy small { color: var(--tianshu-text-secondary); font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
@container (max-width: 480px) {
  .config-layer-guide__heading { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 4px 8px; }
  .config-layer-guide__intro { display: contents; }
  .config-layer-guide__description { grid-column: 1 / -1; grid-row: 2; }
  .config-layer-guide__progress { grid-area: 1 / 2; }
  .config-layer-guide :deep(.guidance-group__items) { gap: 4px; }
  .config-layer-guide :deep(.dismissible-guidance) { padding-block: 4px; }
}
</style>
