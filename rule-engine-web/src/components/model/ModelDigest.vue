<template>
  <details v-if="value" class="model-checksum">
    <summary>{{ execution ? '核对运行版本' : '核对文件内容' }}</summary>
    <p v-if="execution">用于核对模型实际运行的版本。即使文件相同，运行环境、入口或配置变化也可能改变这个值。</p>
    <p v-else>将本地模型文件的 SHA-256 与下方数值比对。两者一致，表示文件内容相同。</p>
    <code>{{ value }}</code>
  </details>
  <span v-else>{{ emptyText }}</span>
</template>

<script setup>
defineProps({
  value: String,
  execution: Boolean,
  emptyText: { type: String, default: '未记录' },
})
</script>

<style scoped>
.model-checksum { color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
summary { color: var(--tianshu-primary-text); cursor: pointer; }
p { margin: 6px 0; }
code { font-size: 12px; user-select: text; }
</style>
