<template>
  <el-dialog
    :model-value="!!s.officeId"
    :title="pdf ? 'PDF 预览' : doc ? 'Univer Office' : 'Office 文件'"
    :class="['ts-office-window', 'resizable-config-dialog', { 'is-document': doc || pdf }]"
    append-to-body
    :width="doc || pdf ? '96vw' : '620px'"
    :close-on-click-modal="false"
    :before-close="minimize"
    :close-on-press-escape="!doc"
    destroy-on-close
  >
    <PdfPreview v-if="pdf" :file="pdf.file" :name="pdf.name" allow-quote @quote="quote" />
    <template v-else-if="doc">
      <div class="ts-office-bar">
        <strong>{{ formats[doc.format] }}</strong>
        <label
          ><input v-model="doc.title" maxlength="100" aria-label="Office 文件名" /><span
            >.{{ doc.format }}</span
          ></label
        >
        <el-button :disabled="!!writing" @click="minimize">返回对话</el-button>
        <el-button v-if="!s.archived" :disabled="!!writing || expired || !!s.controller"
          :loading="writing === 'attach'" @click="deliver('attach')">引用编辑副本</el-button>
        <el-button :disabled="!!writing || expired" :loading="writing === 'local'" @click="deliver('local')">
          <app-icon name="Download" />下载到本地
        </el-button>
        <el-button
          v-if="canWrite"
          type="primary"
          :disabled="!!writing || expired"
          :loading="writing === 'sftp'"
          @click="deliver('sftp')"
          ><app-icon name="FolderOpened" />保存到个人 SFTP</el-button
        >
      </div>
      <div class="ts-office-note" :class="{ warn: !!error }" role="status">
        {{
          error ||
          receipt ||
          (doc.delivery && fileStatus(doc) + '。编辑仅修改临时副本。') ||
          '正在编辑临时副本。完成输入后请按 Enter 或点击空白处，待同步完成再导出。不会覆盖原件。'
        }}
      </div>
      <iframe
        v-if="!expired && viewer"
        :key="doc.id"
        ref="frame"
        :src="viewer"
        title="Univer Office 编辑器"
        referrerpolicy="no-referrer"
      />
    </template>
    <template v-else>
      <p class="ts-office-help">打开已有的 Office 文件进行预览与编辑，或查看 PDF。</p>
      <p v-if="s.officePending" role="status">正在打开文档，请稍候…</p>
      <p v-if="s.officeError" class="warn" role="alert">{{ s.officeError }}</p>
      <div class="ts-office-import">
        <el-button :disabled="s.officePending" @click="upload.click()">打开本地文件</el-button>
        <el-button v-if="canRead" :disabled="s.officePending" @click="emit('sftp')">从 SFTP 打开</el-button>
        <input
          ref="upload"
          type="file"
          hidden
          accept=".xlsx,.docx,.pptx,.pdf"
          aria-label="打开本地 Office 文件"
          @change="importLocal"
        />
      </div>
      <p class="ts-office-note">支持 XLSX、DOCX、PPTX 编辑及 PDF 只读预览，每个文件不超过 10 MiB。</p>
      <h4 v-if="s.documents.length">本次会话的文档</h4>
      <div v-for="item in s.documents" :key="item.id" class="ts-office-row">
        <button class="ts-office-file" type="button" @click="open(item.id)">
          {{ item.title }}.{{ item.format }}
        </button>
        <el-button link type="danger" @click="discard(item)">移除</el-button>
      </div>
      <p class="ts-office-note">
        <template v-if="canWrite">本地原件上传后自动保存到个人 SFTP 的 /ai 目录。</template>
        编辑副本在删除会话或闲置约 30 分钟后清理，请及时下载或另存。
      </p>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch, onBeforeUnmount, nextTick, defineAsyncComponent } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { retainPdf, sftpPdf, officeActive, officeClose, officeDownload, officeSave } from '@/api/aiOffice'
import { allowed, assistant } from './session'
import { addOffice, formats, canName, isOffice } from './office'
import { attachmentError } from './attachments'
import { downloadFile, fileStatus } from './conversationFiles'

const props = defineProps({ canRead: Boolean, canWrite: Boolean })
const PdfPreview = defineAsyncComponent(() => import('./PdfPreview.vue'))
const pdf = ref()
const emit = defineEmits(['compose', 'sftp'])
const s = assistant()
const upload = ref()
const frame = ref()
const writing = ref('')
const error = ref('')
const expired = ref(false)
const receipt = ref('')
const doc = computed(() => s.documents.find((d) => d.id === s.officeId))
const viewer = computed(() => {
  if (!doc.value?.fileKey) return ''
  return '/api/rule/ai/office/' + doc.value.id + '/viewer?file=' + encodeURIComponent(doc.value.fileKey) + '&lang=zh-CN'
})
let disposed = false
function current() {
  return !disposed && allowed() && s === assistant()
}
function show() {
  pdf.value = null
  s.officeError = ''
  s.officeId = 'files'
}
function minimize() {
  if (!writing.value) {
    s.officeId = ''
    pdf.value = null
  }
}
function quote(text, page) {
  const value = s.text + '\n「' + pdf.value.name + '」第 ' + page + ' 页\n' + text
  if (value.length > 16000) return ElMessage.warning('本页文字超出消息长度，请选择其他页面')
  s.text = value.trim()
  minimize()
  emit('compose')
}
function open(id) {
  error.value = ''
  expired.value = false
  receipt.value = ''
  s.officeId = id
}
async function importDocument(input) {
  if (!current() || s.officePending) return
  const id = await addOffice(s, input, current)
  if (id && current() && s.officeId === 'files') open(id)
}
async function attached(item) {
  show()
  if (/\.pdf$/i.test(item.name)) {
    s.officePending = true
    try {
      const file = item.file || (await sftpPdf(item)).data
      if (!current() || s.officeId !== 'files') return
      pdf.value = { name: item.name, file }
      if (item.file && props.canWrite && !s.archived && item.delivery?.status !== 'SAVED') {
        const conversation = s.conversation
        try {
          const { data } = await retainPdf(file, conversation, s.permissionMode)
          if (!current() || conversation !== s.conversation) return
          item.delivery = data
          if (data.status === 'SAVED') ElMessage.success(fileStatus(item))
          else ElMessage.warning(fileStatus(item))
        } catch {
          if (current() && conversation === s.conversation) ElMessage.warning('PDF 自动保存失败，仍可在本地预览')
        }
      }
    } catch (e) {
      s.officeError = e.message || '无法读取当前账户的 PDF'
    } finally {
      s.officePending = false
    }
    return
  }
  const previous = s.documents.find((doc) => doc.source === item)
  if (previous) return open(previous.id)
  await importDocument(item)
}
async function importLocal(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (!file) return
  if ((!isOffice(file.name) && !/\.pdf$/i.test(file.name)) || file.size > 10485760) {
    s.officeError = '请选择 10 MiB 以内的 XLSX、DOCX、PPTX 或 PDF 文件'
    return
  }
  await attached({ name: file.name, file })
}
async function discard(item) {
  try {
    await ElMessageBox.confirm('将移除本次临时副本，未下载或另存的修改会丢失。', '移除文档', {
      confirmButtonText: '移除',
      cancelButtonText: '取消',
    })
    if (!current()) return
    await officeClose(item.id).catch((e) => {
      if (e.response?.status !== 403) throw e
    })
    s.documents = s.documents.filter((d) => d.id !== item.id)
  } catch (e) {
    if (e instanceof Error) s.officeError = e.message
  }
}
async function deliver(destination) {
  const item = doc.value
  if (writing.value || !current() || !item) return
  error.value = ''
  receipt.value = ''
  if (!canName(item.title)) {
    error.value = '请输入有效文件名，不包含路径或特殊字符'
    return
  }
  const name = item.title + '.' + item.format
  writing.value = destination
  try {
    if (destination === 'sftp') {
      await ElMessageBox.confirm('保存到个人 /ai/' + name + '，已有同名文件不会覆盖。', '确认保存', {
        confirmButtonText: '保存',
        cancelButtonText: '取消',
      })
    }
    if (!current() || item !== doc.value) return
    frame.value?.focus()
    await nextTick()
    if (destination === 'sftp') {
      await officeSave(item.id, name)
      receipt.value = '已保存至个人 SFTP · /ai/' + name
    } else {
      const { data } = await officeDownload(item.id)
      if (!current() || doc.value !== item) return
      if (!data.size || !['application/octet-stream', 'application/zip'].includes(data.type.split(';')[0]))
        throw new Error('未取得 Office 文件，请检查登录状态')
      if (destination === 'attach') {
        if (s.archived || s.controller) return
        const file = new File([data], name, { type: data.type })
        const files = s.files.filter((entry) => entry !== item.source && entry.documentId !== item.id)
        files.push({ name, file, size: file.size, documentId: item.id, modified: true })
        const problem = attachmentError(files)
        if (problem) throw Error(problem)
        s.files = files
        s.officeId = ''
        emit('compose')
        return
      }
      downloadFile(name, data)
      receipt.value = '已生成下载文件 · ' + name
    }
  } catch (e) {
    if (e instanceof Error) error.value = e.message || '导出失败，请重试'
  } finally {
    writing.value = ''
  }
}
watch(
  doc,
  (item, _, cleanup) => {
    if (!item) return
    const heartbeat = setInterval(async () => {
      try {
        await officeActive(item.id)
      } catch {
        if (doc.value === item) {
          error.value = '文档已过期或连接中断，请返回对话重新打开'
          expired.value = true
        }
        clearInterval(heartbeat)
      }
    }, 60000)
    cleanup(() => clearInterval(heartbeat))
  },
  { immediate: true },
)
onBeforeUnmount(() => {
  disposed = true
})
defineExpose({ show, open, attached })
</script>

<style>
.ts-office-window {
  max-width: 98vw;
  max-height: 96dvh;
  overflow: auto;
}
.ts-office-window.is-document {
  display: flex;
  flex-direction: column;
  height: 94dvh;
  margin: 3dvh auto !important;
}
.ts-office-window.is-document .el-dialog__body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}
.ts-office-window iframe {
  width: 100%;
  flex: 1;
  min-height: 180px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
  background: var(--tianshu-bg-surface);
}
.ts-office-help {
  margin: 14px 0;
}
.ts-office-symbol {
  display: inline-grid;
  place-items: center;
  width: 30px;
  height: 32px;
  border-radius: 8px;
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
  font-weight: 700;
  font-size: 16px;
}
.ts-office-symbol.xlsx {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.ts-office-symbol.pptx {
  background: var(--tianshu-warning-bg);
  color: var(--tianshu-warning-text);
}
.ts-office-window .warn {
  color: var(--tianshu-danger-text);
}
.ts-office-note {
  font-size: 13px;
  color: var(--tianshu-text-tertiary);
  margin: 10px 0 14px;
  line-height: 1.7;
  overflow-wrap: anywhere;
}
.ts-office-import,
.ts-office-bar,
.ts-office-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin: 14px 0;
}
.ts-office-bar {
  margin: 10px 0 0;
}
.ts-office-bar label {
  flex: 1;
  min-width: 170px;
  display: flex;
  align-items: center;
  gap: 6px;
}
.ts-office-bar input {
  font: inherit;
  min-width: 0;
  width: 100%;
  border: 1px solid var(--tianshu-border);
  border-radius: 7px;
  padding: 7px 9px;
  color: var(--tianshu-text-primary);
  background: var(--tianshu-bg-surface);
}
.ts-office-file {
  display: flex;
  gap: 10px;
  align-items: center;
  flex: 1;
  max-width: 100%;
  cursor: pointer;
  background: var(--tianshu-bg-soft);
  border: 1px solid var(--tianshu-border-subtle);
  color: var(--tianshu-primary-text);
  border-radius: 8px;
  padding: 10px 12px;
  margin: 6px 0;
  text-align: left;
  overflow-wrap: anywhere;
}
.ts-office-file:hover {
  border-color: var(--el-color-primary);
}
</style>
