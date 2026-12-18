<template>
  <el-dialog v-if="visible" :model-value="visible" :title="title" width="1000px" append-to-body destroy-on-close class="sftp-client-dialog" @update:model-value="cancel"
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy">
    <sftp-client v-if="visible && (!requireProject || project)" :source="source" :project-id="project"
      :initial-path="initialPath" :picker="picker" :accept="accept" @select="select" @busy="busy = $event">
      <el-form-item v-if="requireProject" label="项目">
        <project-resource-select v-model="project" :disabled="busy || !!projectId" required-permission="builtin-sftp:download" />
      </el-form-item>
    </sftp-client>
    <div v-else-if="visible">
      <p>请选择执行项目，浏览本人在该项目中的文件。</p>
      <project-resource-select v-model="project" required-permission="builtin-sftp:download" />
    </div>
    <template #footer>
      <span v-if="accept" class="file-accept">可选格式 {{ accept }}</span>
      <el-button :disabled="busy" @click="cancel">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, onDeactivated } from 'vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import SftpClient from './SftpClient.vue'

const props = defineProps({
  title: { type: String, default: '从个人 SFTP 选择文件' },
  source: { type: [String, Number], default: 'ENGINE' },
  projectId: { type: [String, Number], default: null },
  initialPath: { type: String, default: '' },
  requireProject: Boolean,
  picker: { type: Boolean, default: true },
  accept: { type: String, default: '' },
})
const emit = defineEmits(['select', 'cancel'])
const visible = ref(false)
const busy = ref(false)
const project = ref(null)
function open() {
  busy.value = false
  project.value = props.projectId || null
  visible.value = true
}
function select(path) {
  visible.value = false
  emit('select', path)
}
function cancel() {
  if (!visible.value) return
  visible.value = false
  emit('cancel')
}
onDeactivated(cancel)
defineExpose({ open })
</script>

<style scoped>
.file-accept { margin-right: 16px; color: var(--el-text-color-regular); overflow-wrap: anywhere; }
:global(.sftp-client-dialog .file-client) { height: 100%; min-height: 300px; }
:global(.sftp-client-dialog) { height: min(78vh, 800px); }
:global(.sftp-client-dialog > .el-dialog__body) { flex: 1; }
</style>
