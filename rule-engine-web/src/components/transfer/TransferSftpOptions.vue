<template>
  <div class="file-options">
    <el-checkbox :model-value="enabled" :disabled="busy" @change="toggle">携带 SFTP 固定文件快照</el-checkbox>
    <template v-if="enabled">
      <p>读取所选范围内 SFTP 变量的固定文件，单文件限 10 MiB。导入后变量改读目标项目的内置 SFTP，动态路径和收件目录仅迁移配置。</p>
      <p>请确认文件内容可分发，不要包含密钥或口令。首次导出请使用完整包。</p>
      <div class="baseline">
        <el-upload accept=".json" :auto-upload="false" :show-file-list="false" :disabled="busy || reading" :on-change="select">
          <el-button size="small" :disabled="busy || reading">选择上次摘要清单</el-button>
        </el-upload>
        <span v-if="baseline.length">增量导出 · 已知 {{ baseline.length }} 份文件</span>
        <span v-else>完整导出 · 相同内容只打包一次</span>
        <el-button v-if="baseline.length" link :disabled="busy" @click="clear">改用完整包</el-button>
      </div>
      <p v-if="error" role="alert">{{ error }}</p>
    </template>
    <div v-if="summary" class="baseline">
      <span>上次导出 · {{ summary.references }} 项引用，{{ summary.digests.length }} 份不同文件，随包 {{ summary.included }} 份</span>
      <el-button v-if="summary.digests.length" link type="primary" @click="download">保存本次摘要清单</el-button>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'

const props = defineProps({ busy: Boolean, summary: Object })
const emit = defineEmits(['change', 'reading'])
const enabled = ref(false)
const reading = ref(false)
const error = ref('')
const baseline = ref([])
function clear() {
  baseline.value = []
  error.value = ''
  emit('change', enabled.value ? { includeSftpFiles: true } : {})
}
function toggle(value) {
  enabled.value = value
  clear()
}
async function select(upload) {
  const file = upload.raw
  if (!file || props.busy || reading.value) return
  clear()
  reading.value = true
  emit('reading', true)
  try {
    if (file.size > 1024 * 1024) throw new Error()
    const data = JSON.parse(await file.text())
    if (data.kind !== 'TIANSHU_SFTP_BASELINE_V1' || !Array.isArray(data.digests)
        || !data.digests.length || data.digests.length > 10000
        || data.digests.some(hash => typeof hash !== 'string' || !/^[a-f0-9]{64}$/.test(hash))) throw new Error()
    if (!enabled.value) return
    baseline.value = [...new Set(data.digests)]
    emit('change', { includeSftpFiles: true, sftpBaseline: baseline.value })
  } catch {
    error.value = '摘要清单无效，已切换为完整包。请使用上次导出时保存的 JSON 清单。'
  } finally {
    reading.value = false
    emit('reading', false)
  }
}
function download() {
  const file = new Blob([JSON.stringify({ kind: 'TIANSHU_SFTP_BASELINE_V1', digests: props.summary.digests })], { type: 'application/json' })
  const link = document.createElement('a')
  link.download = 'tianshu-sftp-baseline.json'
  link.href = URL.createObjectURL(file)
  link.click()
  URL.revokeObjectURL(link.href)
}
</script>

<style scoped>
.file-options { display: grid; gap: 8px; min-width: 0; margin-top: 8px; }
.file-options p, .baseline { font-size: 12px; line-height: 1.6; color: var(--el-text-color-secondary); margin: 0; }
.file-options [role="alert"] { color: var(--el-color-danger); }
.baseline { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
</style>
