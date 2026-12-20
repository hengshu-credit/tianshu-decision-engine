<template>
  <el-dialog
    :model-value="true"
    :title="office ? '从 SFTP 打开文档' : '引用 SFTP 文件'"
    width="960px"
    class="resizable-config-dialog ts-sftp-picker"
    append-to-body
    :close-on-click-modal="false"
    @close="emit('cancel')"
  >
    <p class="hint">
      {{ office ? '选择一份 Office 文档或 PDF，最大 10 MiB。' : '可跨目录选择，与本地附件合计最多 6 份、10 MiB。PDF 可预览并引用单页文字。' }}
      助手只能将结果另存到个人 /ai。
    </p>
    <SftpWorkspace
      reference-picker
      personal-initial-path="ai"
      :builtin-enabled="builtin"
      :external-enabled="external"
      :accept="office ? '.docx,.xlsx,.pptx,.pdf' : attachmentFormats"
      @pick="pick"
    />
    <template #footer>
      <div class="picker-footer">
        <div v-if="pending.length" class="selection" aria-label="已选文件">
          <el-tag v-for="(file, i) in pending" :key="file.name" :title="file.location" closable @close="pending.splice(i, 1)">
            {{ file.location }}
          </el-tag>
        </div>
        <div class="confirm">
          <el-button @click="emit('cancel')">取消</el-button>
          <el-button v-if="!office" type="primary" :disabled="!pending.length" @click="emit('select', pending)">
            引用所选文件{{ pending.length ? '（' + pending.length + '）' : '' }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, onDeactivated } from 'vue'
import { ElMessage } from 'element-plus'
import SftpWorkspace from '@/views/sftp/SftpWorkspace.vue'
import { attachmentFormats, attachmentError, sftpLocation } from './attachments'

const props = defineProps({ office: Boolean, builtin: Boolean, external: Boolean, existing: { type: Array, required: true } })
const emit = defineEmits(['cancel', 'select'])
const pending = ref([])
function pick(item) {
  const file = { ...item, location: sftpLocation(item.sftp) }
  const error = attachmentError(props.office ? [file] : [...props.existing, ...pending.value, file])
  if (error) return ElMessage.warning(error)
  if (props.office) return emit('select', [file])
  pending.value.push(file)
}
onDeactivated(() => emit('cancel'))
</script>

<style scoped>
:global(.ts-sftp-picker) {
  display: flex;
  flex-direction: column;
  height: min(80dvh, 800px);
  max-width: 96vw;
}
:global(.ts-sftp-picker > .el-dialog__body) {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  overflow: auto;
  gap: 12px;
}
.hint { margin: 0; line-height: 1.6; color: var(--el-text-color-regular); }
.sftp-workspace { min-height: 0; overflow: auto; }
.picker-footer { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; width: 100%; min-width: 0; }
.confirm { margin-left: auto; }
.selection { display: flex; gap: 8px; flex-wrap: wrap; max-height: 100px; overflow: auto; flex: 1 1 280px; min-width: 0; }
.selection .el-tag { max-width: 100%; }
.selection :deep(.el-tag__content) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
@media (max-width: 600px) {
  :global(.ts-sftp-picker) { height: 92dvh; }
}
</style>
