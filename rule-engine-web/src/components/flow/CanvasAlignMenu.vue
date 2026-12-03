<template>
  <el-dropdown trigger="click" placement="bottom-start" :disabled="disabled" @command="command => emit('align', command)">
    <el-button size="small" :icon="Operation" :disabled="disabled" aria-label="对齐与分布" title="对齐与分布">对齐与分布</el-button>
    <template #dropdown>
      <el-dropdown-menu aria-label="节点对齐与分布">
        <li v-if="count < 3" class="align-hint" role="presentation">
          {{ count < 2 ? selectionHint : '选中至少 3 个节点可等距分布' }}
        </li>
        <el-dropdown-item v-for="item in items" :key="item.kind" :command="item.kind"
          :disabled="count < item.minimum" :divided="item.divider">
          <span aria-hidden="true" class="align-glyph" :class="'align-glyph--' + item.kind"><i /><i /><i /></span>
          {{ item.label }}
        </el-dropdown-item>
      </el-dropdown-menu>
    </template>
  </el-dropdown>
</template>

<script setup>
import { Operation } from '@element-plus/icons-vue'

defineProps({
  count: { type: Number, required: true },
  disabled: Boolean,
  selectionHint: { type: String, default: '选中至少 2 个节点可对齐' },
})
const emit = defineEmits(['align'])
const items = [
  { kind: 'left', label: '左对齐', minimum: 2 },
  { kind: 'center', label: '水平居中', minimum: 2 },
  { kind: 'right', label: '右对齐', minimum: 2 },
  { kind: 'top', label: '顶对齐', minimum: 2, divider: true },
  { kind: 'middle', label: '垂直居中', minimum: 2 },
  { kind: 'bottom', label: '底对齐', minimum: 2 },
  { kind: 'distribute-x', label: '横向等距', minimum: 3, divider: true },
  { kind: 'distribute-y', label: '纵向等距', minimum: 3 },
]
</script>

<style scoped>
.align-hint {
  max-width: 230px;
  padding: 6px 16px 10px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  list-style: none;
}
.align-glyph {
  display: inline-flex;
  flex: none;
  flex-direction: column;
  justify-content: center;
  align-items: flex-start;
  gap: 2px;
  width: 16px;
  height: 16px;
  margin-inline-end: 8px;
}
.align-glyph i { width: 14px; height: 3px; border-radius: 1px; background: currentColor; }
.align-glyph i:nth-child(2) { width: 8px; }
.align-glyph i:last-child { width: 11px; }
.align-glyph--center, .align-glyph--middle { align-items: center; }
.align-glyph--right, .align-glyph--bottom { align-items: flex-end; }
.align-glyph--top, .align-glyph--middle, .align-glyph--bottom, .align-glyph--distribute-x { transform: rotate(90deg); }
.align-glyph--distribute-x, .align-glyph--distribute-y { justify-content: space-between; align-items: center; }
.align-glyph--distribute-x i, .align-glyph--distribute-y i { width: 12px; }
</style>
