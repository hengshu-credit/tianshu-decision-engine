<template>
  <el-dialog
    v-model="visible" :title="active ? active.name : '会话文件'" append-to-body
    class="resizable-config-dialog ts-ai-dialog ts-file-workspace" width="860px"
    :close-on-click-modal="false" destroy-on-close @closed="reset"
  >
    <template v-if="!active">
      <p>已保存的原件可在个人 SFTP 的 /ai 目录查看。编辑只修改会话副本，请在刷新前下载或另存。</p>
      <section v-for="group in groups" :key="group.name">
        <h4>{{ group.name }}</h4>
        <div v-if="!group.items.length">暂无文件</div>
        <button v-for="(item, i) in group.items" :key="i" type="button" class="ts-office-file"
          :class="{ 'is-current': item === located }" @click="open(item)">
          <app-icon name="Document" />{{ item.location || item.name }}
          <small v-if="fileStatus(item)">{{ fileStatus(item) }}</small>
        </button>
      </section>
    </template>
    <template v-else>
      <p>会话文件 / {{ active.generated ? 'AI 生成' : '用户上传' }} / {{ active.location || active.name }}</p>
      <p v-if="fileStatus(active)">{{ fileStatus(active) }}</p>
      <div v-if="loading" role="status">正在读取文件…</div>
      <div v-else-if="error" role="alert">{{ error }}</div>
      <img v-else-if="image" :src="image" :alt="active.name" class="ts-file-picture" />
      <p v-else-if="active.binary">二进制文件 · {{ blob.size }} 字节。请下载后用对应的应用打开。</p>
      <template v-else>
        <div class="file-toolbar">
          <el-button :type="editing ? 'default' : 'primary'" @click="editing = false">预览</el-button>
          <el-button :type="editing ? 'primary' : 'default'" @click="editing = true">编辑</el-button>
          <small>编辑仅修改会话副本，原件保持不变。</small>
        </div>
        <textarea v-if="editing" aria-label="编辑文件内容" :value="content" @input="modify($event.target.value)" />
        <RichReply v-else-if="/\.(md|html?)$/i.test(active.name)" :text="content" :html-page="/\.html?$/i.test(active.name)" />
        <div v-else-if="tsvTable" class="ts-tsv-preview" role="region" :aria-label="active.name + ' 表格预览'">
          <div class="ts-tsv-scroll">
            <table>
              <thead>
                <tr>
                  <th v-for="(header, index) in tsvTable.headers" :key="index" scope="col">{{ header }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(row, rowIndex) in tsvTable.rows" :key="rowIndex">
                  <td v-for="(cell, cellIndex) in row" :key="cellIndex">{{ cell }}</td>
                </tr>
                <tr v-if="!tsvTable.rows.length">
                  <td :colspan="tsvTable.headers.length">暂无数据行</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <pre v-else>{{ content }}</pre>
      </template>
    </template>
    <template #footer>
      <div class="file-toolbar">
        <el-button v-if="active" @click="folder(active)">打开文件位置</el-button>
        <template v-if="active && !loading && !error">
          <el-button @click="downloadFile(active.name, blob)">下载文件</el-button>
          <el-button v-if="canWrite && active.generated && active.file" :disabled="busy || saving" @click="saveCopy(active)">另存到 SFTP</el-button>
          <el-button v-if="!s.archived && canAttach(active.name)" :disabled="busy" type="primary" @click="attach">引用到对话</el-button>
        </template>
        <el-button @click="visible = false">关闭</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getFile } from '@/api/sftpFiles'
import { aiWrite, aiWriteBinary } from '@/api/assistant'
import { allowed, assistant } from './session'
import { attachmentError } from './attachments'
import { isOffice } from './office'
import { canAttach, downloadFile, fileStatus, parseTsv, safeFilename, textFile } from './conversationFiles'

const props = defineProps({ busy: Boolean, canWrite: Boolean })
const saving = ref(false)
const emit = defineEmits(['office'])
const RichReply = defineAsyncComponent(() => import('./RichReply.vue'))
const s = assistant()
const visible = ref(false)
const active = shallowRef()
const located = shallowRef()
const loading = ref(false)
const editing = ref(false)
const image = ref('')
const error = ref('')
const blob = shallowRef()
const content = ref('')
const tsvTable = computed(() => (/\.tsv$/i.test(active.value?.name || '') ? parseTsv(content.value) : null))
const groups = computed(() => {
  const files = [...new Set([...s.messages.flatMap((m) => m.files || []), ...s.files])]
  return [
    { name: 'AI 生成', items: files.filter((item) => item.generated) },
    { name: '用户上传', items: files.filter((item) => !item.generated) },
  ]
})
let pending
function reset() {
  pending?.abort()
  if (image.value) URL.revokeObjectURL(image.value)
  image.value = ''
  active.value = null
  located.value = null
  error.value = ''
  content.value = ''
  blob.value = null
  editing.value = false
}
function folder(file) {
  reset()
  visible.value = true
  located.value = file
  nextTick(() => document.querySelector('.ts-file-workspace .is-current')?.scrollIntoView({ block: 'nearest' }))
}
async function open(item) {
  if (isOffice(item.name) || /\.pdf$/i.test(item.name)) {
    visible.value = false
    emit('office', item)
    return
  }
  reset()
  active.value = item
  visible.value = true
  loading.value = true
  pending = new AbortController()
  const { signal } = pending
  try {
    const file = item.file || (await getFile(item.sftp, item.sftp.path, false, signal)).data
    if (signal.aborted) return
    if (file.size > 10485760) throw Error('文件超过 10 MiB，无法预览')
    blob.value = file
    if (/\.(png|jpe?g)$/i.test(item.name)) {
      image.value = URL.createObjectURL(file)
    } else if (!item.binary) {
      if (!textFile(item.name)) throw Error('暂不支持这种文件类型')
      const text = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer())
      if (!signal.aborted) content.value = text
    }
  } catch (e) {
    if (!signal.aborted) error.value = e.message || '文件读取失败'
  } finally {
    if (!signal.aborted) loading.value = false
  }
}
function modify(text) {
  const item = active.value
  content.value = text
  blob.value = new File([text], item.name, { type: 'text/plain;charset=utf-8' })
  Object.assign(item, { file: blob.value, size: blob.value.size, modified: true, unsaved: true })
}
async function saveCopy(item) {
  if (!item.generated || saving.value || !props.canWrite || props.busy) return
  const conversation = s.conversation
  const file = item.file
  const dot = item.name.includes('.') ? item.name.lastIndexOf('.') : item.name.length
  const extension = item.name.slice(dot)
  const current = () => allowed() && assistant() === s && conversation === s.conversation &&
    props.canWrite && !s.archived && !s.planning && s.permissionMode !== 'read-only'
  saving.value = true
  try {
    const { value } = await ElMessageBox.prompt('保存到个人 SFTP 的 /ai 目录，已有文件不会覆盖。', '另存到 SFTP', {
      inputValue: item.name.slice(0, dot) + '-副本' + extension,
      inputValidator: (name) =>
        (safeFilename(name) && name.endsWith(extension)) ||
        '请填写不含路径的文件名' + (extension ? '，保留 ' + extension + ' 扩展名' : ''),
      confirmButtonText: '保存',
      cancelButtonText: '取消',
    })
    const text = item.binary ? null : new TextDecoder('utf-8', { ignoreBOM: true }).decode(await file.arrayBuffer())
    if (!current() || item.file !== file) return
    if (item.binary) await aiWriteBinary(value, file)
    else await aiWrite(value, text)
    if (!current()) return
    if (item.file === file && item.unsaved) {
      item.delivery = { status: 'SAVED', savedName: value }
      item.unsaved = false
    }
    ElMessage.success('已保存到个人 SFTP · /ai/' + value)
  } catch (e) {
    if (current() && !['cancel', 'close'].includes(e)) ElMessage.error(e.message || '文件另存失败')
  } finally {
    saving.value = false
  }
}
function attach() {
  if (!s.files.includes(active.value)) {
    const error = attachmentError([...s.files, active.value])
    if (error) return ElMessage.warning(error)
    s.files.push(active.value)
  }
  visible.value = false
}
watch(() => s.conversation, () => {
  visible.value = false
  reset()
})
onBeforeUnmount(reset)
defineExpose({ open, folder, saveCopy })
</script>

<style scoped>
:global(.ts-file-workspace) { max-width: 96vw; height: min(720px, 82dvh); }
:global(.ts-file-workspace .el-dialog__body) { overflow: auto; overflow-wrap: anywhere; }
.file-toolbar { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; margin: 8px 0; }
.file-toolbar .el-button { margin: 0; }
.ts-office-file.is-current { border-color: var(--tianshu-primary-text); background: var(--tianshu-primary-soft-bg); }
.ts-file-picture { max-width: 100%; max-height: 50dvh; object-fit: contain; }
.ts-tsv-preview {
  max-width: 100%;
  border: 1px solid var(--tianshu-border);
  border-radius: 8px;
  background: var(--tianshu-bg-muted);
  overflow: hidden;
}
.ts-tsv-scroll {
  max-width: 100%;
  max-height: 52dvh;
  overflow: auto;
}
.ts-tsv-preview table {
  width: 100%;
  min-width: max-content;
  border-collapse: separate;
  border-spacing: 0;
  color: var(--tianshu-text-primary);
  line-height: 1.5;
}
.ts-tsv-preview th,
.ts-tsv-preview td {
  min-width: 120px;
  padding: 9px 12px;
  border-right: 1px solid var(--tianshu-border-subtle);
  border-bottom: 1px solid var(--tianshu-border-subtle);
  text-align: left;
  vertical-align: top;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.ts-tsv-preview th {
  position: sticky;
  top: 0;
  z-index: 1;
  background: var(--tianshu-bg-elevated);
  color: var(--tianshu-text-primary);
  font-weight: 600;
  white-space: nowrap;
}
.ts-tsv-preview tr > :last-child { border-right: 0; }
.ts-tsv-preview tbody tr:last-child td { border-bottom: 0; }
textarea, pre {
  display: block; box-sizing: border-box; width: 100%; max-height: 48dvh; padding: 12px;
  white-space: pre-wrap; overflow: auto; overflow-wrap: anywhere; line-height: 1.6;
  border-radius: 8px; background: var(--tianshu-bg-muted); color: var(--tianshu-text-primary);
  border: 1px solid var(--tianshu-border);
}
textarea { height: 42dvh; resize: vertical; }
</style>
