<template>
  <section class="ts-ai-right-sidebar-body" role="tabpanel" aria-label="会话文件">
    <div class="ts-ai-right-sidebar-summary">
      <strong>会话文件</strong>
      <span>{{ fileRows.length }} 个</span>
    </div>
    <div v-if="fileRows.length" class="ts-ai-right-file-list">
      <article
        v-for="file in fileRows"
        :key="file.key"
        class="ts-ai-right-file"
        @contextmenu.prevent="openContextMenu($event, file)"
      >
        <button
          type="button"
          class="ts-ai-right-file-main"
          :title="file.location || file.name"
          @click="emit('open-file', file)"
          @keydown="keyboardContextMenu($event, file)"
        >
          <app-icon :name="file.generated ? 'MagicStick' : 'Document'" />
          <span>
            <strong>{{ file.name }}</strong>
            <small>{{ fileTypeLabel(file) }} · {{ file.location || fileSource(file) }}</small>
          </span>
        </button>
      </article>
    </div>
    <p v-else class="ts-ai-right-empty">本次会话还没有文件。上传或生成的文件会显示在这里。</p>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import AppIcon from '@/components/common/AppIcon.vue'
import { fileStatus } from './conversationFiles'

const props = defineProps({
  messages: { type: Array, default: () => [] },
  files: { type: Array, default: () => [] },
})
const emit = defineEmits(['open-file', 'context-file'])

function fileKey(file) {
  const reference = file.sftp
  return [reference?.source || '', reference?.projectId ?? '', reference?.path || '', file.name].join('|')
}

function fileSource(file) {
  if (fileStatus(file)) return fileStatus(file)
  if (file.sftp) return 'SFTP 引用'
  return file.generated ? 'AI 生成' : '上传文件'
}

function fileTypeLabel(file) {
  const extension = file.name?.split('.').at(-1)?.toLowerCase()
  return {
    py: 'Python',
    js: 'JavaScript',
    ts: 'TypeScript',
    txt: '文本',
    md: 'Markdown',
    csv: 'CSV',
    json: 'JSON',
    xlsx: 'Excel',
    docx: 'Word',
    pptx: 'PowerPoint',
    pdf: 'PDF',
    png: '图片',
    jpg: '图片',
    jpeg: '图片',
  }[extension] || '文件'
}

function openContextMenu(event, file) {
  emit('context-file', { event, file })
}

function keyboardContextMenu(event, file) {
  if (event.key !== 'ContextMenu' && !(event.shiftKey && event.key === 'F10')) return
  event.preventDefault()
  emit('context-file', { event: { currentTarget: event.currentTarget, clientX: 0, clientY: 0 }, file })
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
