<template>
  <section class="ts-ai-right-sidebar-body" role="tabpanel" aria-label="会话文件">
    <div class="ts-ai-right-sidebar-summary">
      <strong>会话文件</strong>
      <span>{{ fileRows.length }} 个</span>
    </div>
    <div v-if="fileRows.length" class="ts-ai-right-file-list">
      <article v-for="file in fileRows" :key="file.key" class="ts-ai-right-file">
        <button type="button" class="ts-ai-right-file-main" :title="file.location || file.name" @click="emit('open-file', file)">
          <app-icon :name="file.generated ? 'MagicStick' : 'Document'" />
          <span>
            <strong>{{ file.name }}</strong>
            <small>{{ file.location || fileSource(file) }}</small>
          </span>
        </button>
        <div class="ts-ai-right-file-actions">
          <button type="button" title="打开文件" @click="emit('open-file', file)">打开</button>
          <button
            v-if="file.file && canAttach(file.name)"
            type="button"
            title="添加到当前问题"
            @click="emit('attach-file', file)"
          >
            引用
          </button>
        </div>
      </article>
    </div>
    <p v-else class="ts-ai-right-empty">本次会话还没有文件。上传或生成的文件会显示在这里。</p>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import AppIcon from '@/components/common/AppIcon.vue'
import { canAttach, fileStatus } from './conversationFiles'

const props = defineProps({
  messages: { type: Array, default: () => [] },
  files: { type: Array, default: () => [] },
})
const emit = defineEmits(['open-file', 'attach-file'])

function fileKey(file) {
  const reference = file.sftp
  return [reference?.source || '', reference?.projectId ?? '', reference?.path || '', file.name].join('|')
}

function fileSource(file) {
  if (fileStatus(file)) return fileStatus(file)
  if (file.sftp) return 'SFTP 引用'
  return file.generated ? 'AI 生成' : '上传文件'
}

const fileRows = computed(() => {
  const rows = []
  const seen = new Set()
  for (const file of [...props.messages.flatMap(message => message.files || []), ...props.files].toReversed()) {
    const key = fileKey(file)
    if (seen.has(key)) continue
    seen.add(key)
    rows.push({ ...file, key })
  }
  return rows
})
</script>
