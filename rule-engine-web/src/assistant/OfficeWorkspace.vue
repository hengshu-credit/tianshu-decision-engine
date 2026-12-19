<template>
  <el-dialog
    :model-value="!!s.officeId"
    :title="pdf ? 'PDF 预览' : doc ? undefined : 'Office 文件'"
    :show-close="!doc"
    :class="[
      'ts-office-window',
      'resizable-config-dialog',
      { 'is-document': doc || pdf, 'is-office-editor': doc },
    ]"
    append-to-body
    :width="doc || pdf ? '96vw' : '620px'"
    :close-on-click-modal="false"
    :before-close="minimize"
    :close-on-press-escape="!doc"
    destroy-on-close
  >
    <PdfPreview v-if="pdf" :file="pdf.file" :name="pdf.name" allow-quote @quote="quote" />
    <template v-else-if="doc">
      <div class="ts-office-document-toolbar">
        <div class="ts-office-document-identity">
          <span class="ts-office-format" :class="doc.format">{{ formats[doc.format] }}</span>
          <div class="ts-office-document-name">
            <strong :aria-label="'Office 文件名：' + doc.title">{{ doc.title }}<span>.{{ doc.format }}</span></strong>
            <small>编辑副本 · 不会覆盖原件</small>
          </div>
          <el-button class="ts-office-rename" :disabled="!!writing || expired" @click="renameDocument">
            <app-icon name="Edit" />重命名
          </el-button>
        </div>
        <div class="ts-office-document-actions">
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
          <el-button
            class="ts-office-close-panel"
            link
            :disabled="!!writing"
            aria-label="关闭 Office 面板"
            title="关闭 Office 面板"
            @click="minimize"
            ><app-icon name="Close" aria-hidden="true" /></el-button
          >
        </div>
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
      <p class="ts-office-note">支持 XLSX、DOCX、PPTX 编辑及 PDF 只读预览，每个文件不超过 {{ officeMaxMiB(s.settings) }} MiB。</p>
      <h4 v-if="s.documents.length">本次会话的文档</h4>
      <div v-for="item in s.documents" :key="item.id" class="ts-office-row">
        <button class="ts-office-file" type="button" @click="open(item.id)">
          {{ item.title }}.{{ item.format }}
        </button>
        <el-button link type="danger" @click="discard(item)">移除</el-button>
      </div>
      <p class="ts-office-note">
        <template v-if="canWrite">本地原件上传后自动保存到个人 SFTP 的 /ai 目录。</template>
        临时副本闲置 {{ officeCleanupMinutes(s.settings) }} 分钟后清理，请及时下载或另存。
      </p>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch, onMounted, onBeforeUnmount, nextTick, defineAsyncComponent } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { retainPdf, sftpPdf, officeActive, officeClose, officeDownload, officeSave } from '@/api/aiOffice'
import { allowed, assistant } from './session'
import { addOffice, formats, canName, isOffice, officeMaxBytes, officeMaxMiB, officeCleanupMinutes } from './office'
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
function handleViewerMessage(event) {
  if (event.origin !== window.location.origin || event.source !== frame.value?.contentWindow) return
  const data = event.data
  if (!data || data.source !== 'tianshu-office-viewer') return
  if (data.type === 'close') {
    minimize()
    return
  }
  if (data.type !== 'message') return
  const level = ['success', 'warning', 'error', 'info'].includes(data.level) ? data.level : 'info'
  const message = String(data.message || '').trim()
  if (message) ElMessage({ message, type: level, grouping: true, showClose: true })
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
  if (id && current()) open(id)
  return id
}
async function attached(item) {
  error.value = ''
  expired.value = false
  if (/\.pdf$/i.test(item.name)) {
    s.officePending = true
    s.officeError = ''
    try {
      const limit = officeMaxBytes(s.settings)
      const file = item.file || (await sftpPdf(item, limit)).data
      if (!current()) return
      if (file.size > limit) throw Error('文件超过 ' + officeMaxMiB(s.settings) + ' MiB，无法预览')
      pdf.value = { name: item.name, file }
      if (item.file && props.canWrite && !s.archived && item.delivery?.status !== 'SAVED') {
        const conversation = s.conversation
        try {
          const { data } = await retainPdf(file, conversation, s.permissionMode, limit)
          if (!current() || conversation !== s.conversation) return
          item.delivery = data
          if (data.status === 'SAVED') ElMessage.success(fileStatus(item))
          else ElMessage.warning(fileStatus(item))
        } catch {
          if (current() && conversation === s.conversation) ElMessage.warning('PDF 自动保存失败，仍可在本地预览')
        }
      }
      if (current()) s.officeId = 'pdf'
    } catch (e) {
      s.officeError = e.message || '无法读取当前账户的 PDF'
      if (current()) ElMessage.error(s.officeError)
    } finally {
      s.officePending = false
    }
    return
  }
  const previous = s.documents.find((doc) => doc.source === item)
  if (previous) return open(previous.id)
  const id = await importDocument(item)
  if (!id && current() && s.officeError) ElMessage.error(s.officeError)
}
async function importLocal(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (!file) return
  const limit = officeMaxBytes(s.settings)
  if ((!isOffice(file.name) && !/\.pdf$/i.test(file.name)) || file.size > limit) {
    s.officeError = '请选择 ' + officeMaxMiB(s.settings) + ' MiB 以内的 XLSX、DOCX、PPTX 或 PDF 文件'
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
async function renameDocument() {
  const item = doc.value
  if (!item || writing.value || expired.value) return
  try {
    const { value } = await ElMessageBox.prompt(
      '文件名不含扩展名，最多 100 个字符，不能包含路径或特殊字符。',
      '重命名文档',
      {
        inputValue: item.title,
        inputPlaceholder: '请输入文件名',
        confirmButtonText: '保存名称',
        cancelButtonText: '取消',
        inputValidator: (next) => canName(String(next || '').trim()) || '请输入有效文件名',
      },
    )
    const title = String(value || '').trim()
    if (title && title !== item.title) {
      item.title = title
      error.value = ''
      receipt.value = '文件名已更新，导出时将使用新名称'
    }
  } catch (reason) {
    if (reason !== 'cancel' && reason !== 'close') {
      error.value = reason instanceof Error ? reason.message : String(reason)
    }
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
onMounted(() => window.addEventListener('message', handleViewerMessage))
onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('message', handleViewerMessage)
})
defineExpose({ show, open, openFile: attached, attached })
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
.ts-office-window.is-office-editor > .el-dialog__header {
  display: none;
}
.ts-office-window.is-document .el-dialog__body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  padding: 14px 16px 16px;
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
.ts-office-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin: 14px 0;
}
.ts-office-document-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 0 0 12px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.ts-office-document-identity,
.ts-office-document-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  flex-wrap: wrap;
}
.ts-office-document-identity {
  flex: 1 1 320px;
}
.ts-office-document-actions {
  justify-content: flex-end;
  flex: 0 1 auto;
}
.ts-office-close-panel {
  flex: none;
  width: 32px;
  height: 32px;
  padding: 0;
  border-radius: 7px;
  color: var(--tianshu-text-secondary);
  font-size: 18px;
}
.ts-office-close-panel:hover:not(:disabled) {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
}
.ts-office-format {
  display: inline-grid;
  place-items: center;
  min-width: 52px;
  height: 30px;
  padding: 0 9px;
  border-radius: 7px;
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
  font-size: 12px;
  font-weight: 700;
}
.ts-office-format.xlsx {
  color: var(--tianshu-success-text);
  background: var(--tianshu-success-bg);
}
.ts-office-format.pptx {
  color: var(--tianshu-warning-text);
  background: var(--tianshu-warning-bg);
}
.ts-office-document-name {
  display: grid;
  min-width: 0;
  gap: 2px;
}
.ts-office-document-name strong {
  min-width: 0;
  overflow: hidden;
  color: var(--tianshu-text-primary);
  font-size: 15px;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ts-office-document-name strong span {
  color: var(--tianshu-text-tertiary);
  font-weight: 500;
}
.ts-office-document-name small {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.ts-office-rename {
  flex: none;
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
@media (max-width: 920px) {
  .ts-office-document-toolbar {
    align-items: stretch;
    flex-direction: column;
  }
  .ts-office-document-actions {
    justify-content: flex-start;
  }
}
@media (max-width: 560px) {
  .ts-office-window.is-document .el-dialog__body {
    padding: 10px;
  }
  .ts-office-document-actions,
  .ts-office-document-actions .el-button {
    width: 100%;
  }
  .ts-office-document-actions .el-button {
    margin-left: 0;
  }
  .ts-office-document-identity {
    align-items: flex-start;
  }
}
</style>
