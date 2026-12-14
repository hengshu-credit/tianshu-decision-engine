<template>
  <div class="graph-toolbar" @pointerdown.stop>
    <el-button size="small" :icon="ElIconDownload" :aria-label="preview ? '下载 PNG' : '下载PNG' + name" @click="$emit('downloadPng', $event)">下载 PNG</el-button>
    <el-button size="small" :icon="ElIconMagicStick" @click="$emit('resetToBestLayout', $event)">一键美化</el-button>
    <canvas-align-menu :count="count" selection-hint="按住 Shift、Ctrl 或 ⌘ 点击多个节点后对齐" @align="$emit('alignSelectedNodes', $event)" />
    <el-button size="small" :icon="ElIconMapLocation" :class="{ 'is-tool-active': miniMapVisible }" :aria-pressed="miniMapVisible" @click="$emit('toggleMiniMap', $event)">小地图</el-button>
    <el-button-group size="small">
      <el-button :icon="ElIconZoomIn" :aria-label="'放大' + name" title="放大" @click="$emit('zoomIn', $event)" />
      <el-button :icon="ElIconZoomOut" :aria-label="'缩小' + name" title="缩小" @click="$emit('zoomOut', $event)" />
      <el-button :icon="ElIconRank" :aria-label="'适配' + name" title="适配画布" @click="$emit('fitGraph', $event)" />
    </el-button-group>
    <el-select
      v-model="zoomInput"
      class="zoom-input"
      size="small"
      filterable
      allow-create
      default-first-option
      :aria-label="name + '缩放比例'"
      @change="$emit('onZoomInputChange', $event)"
      @keyup.enter="$emit('onZoomInputChange', $event)"
    >
      <el-option v-for="preset in zoomPresets" :key="preset" :label="`${preset}%`" :value="`${preset}%`" />
    </el-select>
    <button v-if="preview" type="button" class="zoom-percent" aria-label="恢复 100% 并居中" @click="$emit('center')">{{ zoomPercent }}%</button>
    <span v-else class="zoom-percent">{{ zoomPercent }}%</span>
    <graph-designer-navigator
      v-model:target="target"
      :options="options"
      :issues="[]"
      :show-mini-map="false"
      :show-issues="false"
      @search="$emit('searchGraphElements', $event)"
      @locate="$emit('locateGraphNavigationItem', $event)"
    />
    <slot />
    <el-button size="small" :icon="ElIconRefreshLeft" :aria-label="preview ? '重置' : '重置' + name" @click="$emit('reset')">重置</el-button>
  </div>
</template>
<script setup>
import {
  MagicStick as ElIconMagicStick,
  MapLocation as ElIconMapLocation,
  ZoomIn as ElIconZoomIn,
  ZoomOut as ElIconZoomOut,
  Rank as ElIconRank,
  RefreshLeft as ElIconRefreshLeft,
  Download as ElIconDownload,
} from '@element-plus/icons-vue'
import GraphDesignerNavigator from './GraphDesignerNavigator.vue'
import CanvasAlignMenu from './CanvasAlignMenu.vue'

defineProps({
  name: { type: String, default: '血缘图' }, preview: Boolean, miniMapVisible: Boolean,
  count: Number, zoomPercent: Number, zoomPresets: Array, options: Array,
})
const zoomInput = defineModel({ type: String })
const target = defineModel('target', { type: String })
defineEmits(['downloadPng', 'resetToBestLayout', 'alignSelectedNodes', 'toggleMiniMap', 'zoomIn', 'zoomOut',
  'fitGraph', 'onZoomInputChange', 'searchGraphElements', 'locateGraphNavigationItem', 'reset', 'center'])
</script>
<style scoped>
.graph-toolbar {
  --designer-toolbar-foreground: var(--tianshu-text-secondary);
  --designer-toolbar-control-background: var(--tianshu-bg-surface);
  --designer-toolbar-control-border: var(--tianshu-border);
  --designer-toolbar-control-hover-background: var(--tianshu-bg-hover);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 6px;
  max-width: 100%;
  box-sizing: border-box;
  padding: 6px 8px;
  border: 1px solid var(--designer-toolbar-control-border);
  border-radius: 6px;
  background: var(--tianshu-bg-surface);
  box-shadow: var(--tianshu-shadow-small);
  color: var(--designer-toolbar-foreground);
  z-index: 2;
}
.graph-toolbar button {
  min-width: 30px;
  height: 30px;
  padding: 0 8px;
  border: 1px solid var(--designer-toolbar-control-border);
  border-radius: 4px;
  color: var(--designer-toolbar-foreground);
  background: var(--designer-toolbar-control-background);
  cursor: pointer;
}
.graph-toolbar button:hover,
.graph-toolbar button:focus-visible {
  color: var(--designer-toolbar-foreground);
  border-color: var(--el-color-primary-light-5);
  background: var(--designer-toolbar-control-hover-background);
  outline: none;
}
.graph-toolbar :deep(.el-button),
.graph-toolbar :deep(.el-select__wrapper) {
  border-color: var(--designer-toolbar-control-border);
  background: var(--designer-toolbar-control-background);
  color: var(--designer-toolbar-foreground);
}
.graph-toolbar :deep(.el-button:hover),
.graph-toolbar :deep(.el-button:focus-visible),
.graph-toolbar :deep(.is-tool-active) {
  border-color: var(--el-color-primary-light-5);
  color: var(--el-color-primary);
  background: var(--designer-toolbar-control-hover-background);
}
.graph-toolbar :deep(.el-button:not(.is-tool-active):focus:not(:focus-visible)) {
  border-color: var(--designer-toolbar-control-border);
  color: var(--designer-toolbar-foreground);
  background: var(--designer-toolbar-control-background);
  box-shadow: none;
}
.graph-toolbar :deep(.el-button + .el-button) {
  margin-left: 0;
}
.graph-toolbar :deep(.el-button) {
  --tianshu-button-text: var(--tianshu-primary-text);
  --tianshu-button-soft-hover-bg: var(--tianshu-bg-hover);
  --tianshu-button-soft-active-bg: color-mix(in srgb, var(--el-color-primary) 8%, var(--tianshu-bg-surface));
  --tianshu-button-border: var(--el-color-primary-light-5);
}
.graph-toolbar :deep(.toolbar-edge-select) {
  width: 120px;
}
.graph-toolbar :deep(.zoom-input) {
  width: 92px;
  flex: 0 0 92px;
}
.graph-toolbar :deep(.toolbar-canvas-settings) {
  min-width: 100px;
}
.zoom-percent {
  min-width: 44px;
  color: var(--designer-toolbar-foreground);
  font-size: 12px;
  text-align: center;
}
</style>
