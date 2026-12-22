<template>
  <el-dropdown ref="menu" trigger="click" placement="top-start" :disabled="disabled" @command="select">
    <button
      type="button"
      class="ts-permission"
      :class="{ elevated: value === 'danger-full-access' }"
      aria-label="授权模式"
      :title="current.name + ' · ' + current.detail"
      :disabled="disabled"
    >
      <app-icon :name="current.icon" /><span>{{ current.name }}</span><app-icon name="ArrowDown" />
    </button>
    <template #dropdown>
      <el-dropdown-menu class="ts-permission-list">
        <el-dropdown-item v-for="item in modes" :key="item.key" :command="item.key" :class="{ 'is-selected': value === item.key }">
          <div class="ts-mode-item" :class="{ active: value === item.key }">
            <strong>{{ item.name }}<app-icon v-if="value === item.key" name="Check" /></strong>
            <span>{{ item.detail }}</span>
          </div>
        </el-dropdown-item>
      </el-dropdown-menu>
    </template>
  </el-dropdown>
</template>

<script setup>
import { computed, ref } from 'vue'

const props = defineProps({ disabled: Boolean })
const value = defineModel({ type: String, required: true })
const menu = ref()
const modes = [
  { key: 'read-only', name: '只读', icon: 'View', detail: '仅分析和查询，调用工具前询问。禁用业务写入和 SFTP 另存。' },
  { key: 'workspace-write', name: '工作区写入', icon: 'Lock', detail: '调用工具前询问，变更需预览并确认。' },
  { key: 'danger-full-access', name: '完全访问', icon: 'Unlock', detail: '本会话自动调用工具、执行变更和审批，回执会发给当前模型。无需逐次确认，审批通过可能立即生效。' },
]
const current = computed(() => modes.find((item) => item.key === value.value) || modes[0])
function select(key) {
  if (!props.disabled) value.value = key
}
defineExpose({ open: () => menu.value?.handleOpen() })
</script>

<style scoped>
.ts-permission {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 5px 8px;
  height: 30px;
  border: none;
  border-radius: 8px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-muted);
  font: inherit;
  font-size: 13px;
  line-height: 20px;
  cursor: pointer;
}
.ts-permission.elevated { color: var(--el-color-warning); }
.ts-permission:enabled:is(:hover, :focus-visible) { background: var(--tianshu-primary-soft-hover-bg); }
.ts-permission:focus-visible { outline: 2px solid var(--tianshu-primary-text); }
.ts-permission:disabled { color: var(--tianshu-text-disabled); cursor: not-allowed; }
.ts-mode-item {
  display: grid;
  gap: 4px;
  padding-block: 6px;
  width: min(272px, 76vw);
  white-space: normal;
  line-height: 1.55;
}
.ts-mode-item strong { display: flex; justify-content: space-between; align-items: center; }
.ts-mode-item.active strong { color: var(--tianshu-primary-text); }
.ts-mode-item span { font-size: 12px; color: var(--tianshu-text-secondary); }
@container chat (max-width: 420px) {
  .ts-permission { padding-inline: 6px; gap: 3px; font-size: 12px; }
  .ts-permission .el-icon:first-child { display: none; }
}
@container chat (max-width: 330px) {
  .ts-permission span { display: none; }
  .ts-permission .el-icon:first-child { display: inline-flex; }
}
</style>
