<template>
  <div class="page-help" :class="{ 'page-help--tabs': tabs }" @keyup.enter.stop>
    <help-popover label="使用说明" placement="bottom-end" :width="368">
      <template #icon><Reading class="page-help__icon" aria-hidden="true" /></template>
      <div class="page-help__content"><slot /></div>
    </help-popover>
  </div>
</template>

<script setup>
import { provide } from 'vue'
import { Reading } from '@element-plus/icons-vue'
import HelpPopover from './HelpPopover.vue'

defineProps({ tabs: Boolean })
provide('tianshuPageHelp', true)
</script>

<style lang="scss">
.page-help {
  display: inline-flex;
  flex: none;
  align-items: center;
  vertical-align: middle;
  text-align: start;
  // 最后一条提示关闭后不保留空入口，恢复个人偏好时自动重新显示。
  &:not(:has(.dismissible-guidance)) { display: none; }
  .help-popover__trigger { gap: 6px; padding-inline: 6px; white-space: nowrap; }
  .page-help__icon { width: 16px; height: 16px; }
}

// 与页签同高，给可滚动的原生导航预留空间，不参与页签选择和表格高度分配。
.page-help--tabs {
  display: block;
  position: relative;
  height: 0;
  min-height: 0;
  z-index: 2;

  > .help-popover {
    position: absolute;
    inset-inline-end: 0;
    top: 0;
    height: 40px;
    align-items: center;
  }
  &:has(.dismissible-guidance) + .el-tabs > .el-tabs__header {
    padding-inline-end: 98px;
    .el-tabs__nav-wrap { min-width: 0; }
  }
}

.page-help .page-help__content {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
  white-space: normal;

  .guidance-group { margin: 0; }
  .guidance-group > .guidance-group__items { grid-template-columns: minmax(0, 1fr); gap: 12px; }
  .dismissible-guidance {
    position: relative;
    display: block;
    padding: 0;
    margin: 0;
    border: none;
    border-radius: 0;
    background: transparent;
  }
  .dismissible-guidance.approval-guide {
    padding: 10px 12px;
    border-radius: 6px;
    background: var(--tianshu-info-bg);
    .guidance-close { top: 6px; right: 8px; }
  }
  .guidance-content { display: grid; gap: 3px; }
  .guidance-heading { padding-inline-end: 44px; font-size: 13px; line-height: 22px; }
  .guidance-body { font-size: 13px; line-height: 1.6; }
  .guidance-close {
    position: absolute;
    top: -3px;
    right: 0;
    width: 40px;
    height: 28px;
    color: var(--tianshu-text-tertiary);
    font: inherit;
    font-size: 12px;
  }
  @media (hover: hover) and (pointer: fine) {
    .dismissible-guidance:not(:hover, :focus-within) > .guidance-close { opacity: 0; }
  }
  .guidance-close:is(:hover, :focus-visible) { color: var(--tianshu-primary-text); }
}
@media (max-width: 600px) {
  .page-help--tabs .help-popover__trigger > span { display: none; }
  .page-help--tabs .help-popover__trigger { width: 36px; height: 36px; justify-content: center; }
  .page-help--tabs:has(.dismissible-guidance) + .el-tabs > .el-tabs__header { padding-inline-end: 44px; }
}
</style>
