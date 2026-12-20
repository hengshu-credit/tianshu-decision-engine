<template>
  <section class="file-client" :class="{ 'is-context-menu': contextMenu }" aria-label="SFTP 网页客户端" :aria-busy="loading || columnLoading || busy"
    @dragover.prevent="dragging = writable && !busy" @dragleave.self="dragging = false" @drop.prevent="drop">
    <slot name="heading" :writable="writable" :loaded="!!listing" />
    <div v-if="source" class="uiue-search-container uiue-filter-toolbar file-tools">
      <el-form inline size="small" @submit.prevent>
        <slot />
        <el-form-item>
          <el-input v-model="search" clearable placeholder="搜索当前目录" aria-label="搜索当前目录">
            <template #prefix><app-icon name="Search" /></template>
          </el-input>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar"><div class="btn-right">
        <el-button size="small" :disabled="!source || busy || loading" @click="load(path)"><app-icon name="Refresh" />刷新</el-button>
        <template v-if="writable">
          <el-button size="small" :disabled="busy" :title="createFolderHint" @click="change('mkdir')"><app-icon name="FolderAdd" />{{ createFolderLabel }}</el-button>
          <el-button type="primary" size="small" :disabled="busy" @click="input.click()"><app-icon name="Upload" />上传文件</el-button>
          <input ref="input" type="file" multiple hidden aria-label="上传到当前目录" @change="upload($event.target.files)" />
        </template>
      </div></div>
      <el-button
        v-if="contextMenu && projectFolder && path === 'ai' && writable"
        class="project-create-button"
        size="small"
        :disabled="busy"
        :title="createFolderHint"
        @click="change('mkdir')"
      ><app-icon name="FolderAdd" />{{ createFolderLabel }}</el-button>
    </div>
    <div v-if="source" class="location">
      <nav class="breadcrumbs" aria-label="当前路径">
        <button v-if="path" type="button" class="parent-link" :disabled="busy" aria-label="返回上级" @click="load(path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : '')">返回上级</button>
        <button type="button" :disabled="busy" @click="load('')"><app-icon name="Folder" />根目录</button>
        <template v-for="(part, i) in parts" :key="i">
          <span class="breadcrumb-separator">›</span><button type="button" :disabled="busy" @click="load(parts.slice(0,i+1).join('/'))">{{ part }}</button>
        </template>
      </nav>
      <el-tag v-if="listing && !$slots.heading" disable-transitions size="small" :type="writable ? 'success' : 'info'">{{ writable ? '可读写' : '只读' }}</el-tag>
      <el-select v-model="sort" aria-label="排序字段" size="small" class="file-order" @change="resetSortDirection">
        <el-option label="名称" value="name" /><el-option label="类型" value="type" /><el-option label="修改日期" value="modified" /><el-option label="大小" value="size" />
      </el-select>
      <div class="view-modes" role="group" aria-label="文件视图">
        <el-button size="small" :type="viewMode === 'list' ? 'primary' : 'default'" aria-label="列表视图" title="列表视图" @click="setViewMode('list')">
          <app-icon name="List" />
        </el-button>
        <el-button size="small" :type="viewMode === 'tiles' ? 'primary' : 'default'" aria-label="网格视图" title="网格视图" @click="setViewMode('tiles')">
          <app-icon name="Grid" />
        </el-button>
        <el-button size="small" :type="viewMode === 'columns' ? 'primary' : 'default'" aria-label="层级视图" title="层级列视图" @click="setViewMode('columns')">
          <app-icon name="Menu" />
        </el-button>
      </div>
    </div>
    <div v-if="transfer" class="transfer" role="status">
      <span>{{ transfer }}</span><el-progress :percentage="progress" /><el-button link @click="controller?.abort()">取消上传</el-button>
    </div>
    <div v-if="!source" class="file-state"><app-icon name="FolderOpened" />从目录中选择文件位置</div>
    <div v-else-if="loading" class="file-state" role="status">正在读取目录…</div>
    <div v-else-if="error" class="file-state" role="alert">
      {{ error }}<el-button size="small" @click="load(path)">重试</el-button>
    </div>
    <div v-else-if="viewMode === 'columns' && columnError" class="file-state" role="alert">
      {{ columnError }}<el-button size="small" @click="syncColumns(path)">重试</el-button>
    </div>
    <div v-else-if="viewMode === 'columns' && columnLoading" class="file-state" role="status">正在读取层级目录…</div>
    <div v-else-if="viewMode === 'columns'" class="column-view" aria-label="层级列视图">
      <div v-for="column in columnEntries" :key="column.path || 'root'" class="column-pane" :class="{ active: column.path === path }">
        <div class="column-title">{{ column.path ? column.path.split('/').at(-1) : '根目录' }}</div>
        <div class="column-list">
          <div v-if="!column.entries.length" class="column-state">当前目录为空</div>
          <template v-else>
            <div v-for="entry in columnRows(column)" :key="entry.name" class="column-entry-wrap" @contextmenu.prevent="emitContext(entry, column.path, $event)">
              <button type="button" class="column-entry" :class="{ selected: entry.directory && columnPath(column.path, entry.name) === path }"
                :disabled="busy || (referencePicker && !entry.directory && !acceptFile(entry.name, accept))"
                :title="entry.name" @click="open(entry, column.path)">
                <app-icon :name="fileIcon(entry)" />
                <span>{{ entry.name }}</span>
                <small v-if="!entry.directory">{{ fileSize(entry.size) }}</small>
                <app-icon v-if="entry.directory" class="column-chevron" name="ArrowRight" />
              </button>
              <div v-if="!entry.directory && column.path === path" class="column-entry-actions">
                <el-button v-if="picker || referencePicker" link size="small" :disabled="busy || !acceptFile(entry.name, accept)" @click="select(entry, column.path)">选择</el-button>
                <template v-else>
                  <el-button v-if="previewType(entry.name)" link size="small" :disabled="busy" @click="open(entry, column.path)">预览</el-button>
                  <el-button link size="small" :disabled="busy" @click="download(entry, column.path)">下载</el-button>
                </template>
                <el-dropdown v-if="!referencePicker" trigger="click" :disabled="busy" @command="command => handle(command, entry, column.path)">
                  <el-button link size="small" :aria-label="'更多操作 ' + entry.name" :disabled="busy"><app-icon name="MoreFilled" /></el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="preview">预览</el-dropdown-item>
                      <el-dropdown-item v-if="picker" command="download">下载</el-dropdown-item>
                      <el-dropdown-item command="copy">复制路径</el-dropdown-item>
                      <el-dropdown-item v-if="writable" command="move">重命名或移动</el-dropdown-item>
                      <el-dropdown-item v-if="listing.deletable" command="delete" divided>删除</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </div>
          </template>
        </div>
      </div>
    </div>
    <template v-else-if="listing">
      <div v-if="!rows.length" class="file-state">
        <app-icon name="FolderOpened" />
        <span>{{ search ? '没有匹配的文件或目录' : '当前目录为空' }}</span>
        <small v-if="writable && !search">将文件拖到这里，或点击「上传文件」</small>
      </div>
      <div v-else class="entries" :class="{ tiles: viewMode === 'tiles' }">
        <div v-if="viewMode !== 'tiles'" class="file-row headings">
          <button type="button" class="file-header" @click="toggleSort('name')">名称<span v-if="sort === 'name'" class="sort-indicator">{{ sortDirection === 'asc' ? '↑' : '↓' }}</span></button>
          <button type="button" class="file-header type-header" @click="toggleSort('type')">类型<span v-if="sort === 'type'" class="sort-indicator">{{ sortDirection === 'asc' ? '↑' : '↓' }}</span></button>
          <button type="button" class="file-header bytes" @click="toggleSort('size')">大小<span v-if="sort === 'size'" class="sort-indicator">{{ sortDirection === 'asc' ? '↑' : '↓' }}</span></button>
          <button type="button" class="file-header date" @click="toggleSort('modified')">修改日期<span v-if="sort === 'modified'" class="sort-indicator">{{ sortDirection === 'asc' ? '↑' : '↓' }}</span></button>
          <span class="operation-header">操作</span>
        </div>
        <div v-for="entry in pageRows" :key="entry.name" class="file-row" :class="{ folder: entry.directory }" @contextmenu.prevent="emitContext(entry, path, $event)">
          <button type="button" class="file-name" :title="entry.name"
            :disabled="busy || (referencePicker && !entry.directory && !acceptFile(entry.name, accept))" @click="open(entry)">
            <app-icon :name="fileIcon(entry)" /><span>{{ entry.name }}</span>
          </button>
          <span class="file-type">{{ fileType(entry) }}</span>
          <span class="bytes">{{ entry.directory ? '—' : fileSize(entry.size) }}</span>
          <time class="date">{{ entry.modified ? dayjs(entry.modified).format('YYYY-MM-DD HH:mm') : '—' }}</time>
          <div class="actions">
            <el-button v-if="entry.directory" link type="primary" :disabled="busy" @click="open(entry)">打开</el-button>
            <template v-else-if="picker || referencePicker">
              <el-button link type="primary" :disabled="busy || !acceptFile(entry.name, accept)" @click="select(entry)">选择</el-button>
              <el-button v-if="picker" link type="primary" :disabled="busy" @click="download(entry)">下载</el-button>
            </template>
            <template v-else>
              <el-button v-if="previewType(entry.name)" link type="primary" :disabled="busy" @click="open(entry)">预览</el-button>
              <el-button link type="primary" :disabled="busy" @click="download(entry)">下载</el-button>
            </template>
            <template v-if="viewMode === 'list' && !referencePicker">
              <el-button link :disabled="busy" @click="handle('copy', entry)">复制路径</el-button>
              <el-button v-if="writable" link :disabled="busy" @click="handle('move', entry)">重命名</el-button>
              <el-button v-if="listing.deletable" link type="danger" :disabled="busy" @click="handle('delete', entry)">删除</el-button>
            </template>
            <el-dropdown v-if="viewMode !== 'list' && !referencePicker" trigger="click" :disabled="busy" @command="command => handle(command, entry)">
              <el-button link :aria-label="'更多操作 ' + entry.name" :disabled="busy"><app-icon name="MoreFilled" /></el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="!entry.directory" command="preview">预览</el-dropdown-item>
                  <el-dropdown-item v-if="picker && !entry.directory" command="download">下载</el-dropdown-item>
                  <el-dropdown-item command="copy">复制路径</el-dropdown-item>
                  <el-dropdown-item v-if="writable" command="move">重命名或移动</el-dropdown-item>
                  <el-dropdown-item v-if="listing.deletable" command="delete" divided>删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </div>
      </div>
      <footer>
        <span>{{ rows.length }} 项 <template v-if="writable"> · 可拖放上传，单文件上限 {{ fileSize(listing.maxBytes) }}</template></span>
        <el-pagination v-if="rows.length > pageSize" v-model:current-page="page" size="small" layout="prev,pager,next" :pager-count="5" :page-size="pageSize" :total="rows.length" />
      </footer>
    </template>
    <div v-if="dragging" class="drop-layer">松开文件，上传至当前目录</div>
    <el-dialog v-model="previewVisible" title="SFTP 文件预览" width="900px" append-to-body destroy-on-close @closed="releasePreview">
      <div v-if="preview" class="preview">
        <strong>{{ preview.name }} · {{ fileSize(preview.size) }}</strong>
        <div v-if="previewMessage" role="status">{{ previewMessage }}</div>
        <pre v-else-if="previewText !== null">{{ previewText }}</pre>
        <img v-else-if="previewUrl && previewType(preview.name).startsWith('image/')" :src="previewUrl" :alt="preview.name" />
        <iframe v-else-if="previewUrl" :src="previewUrl" title="PDF 文件预览" />
      </div>
      <template #footer>
        <el-button @click="previewVisible = false">关闭</el-button>
        <el-button v-if="preview" :disabled="busy" @click="download(preview)">下载</el-button>
        <el-button v-if="picker && preview && acceptFile(preview.name, accept)" type="primary" :disabled="busy" @click="select(preview)">选择此文件</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import { changeFile, getFile, listFiles, uploadFile } from '@/api/sftpFiles'
import { acceptFile, fileIcon, fileRows, fileSize, fileType, previewType, validPath } from './fileDisplay'
import AppIcon from '@/components/common/AppIcon.vue'

const props = defineProps({
  source: { type: [String, Number], required: true },
  projectId: { type: [String, Number], default: null },
  initialPath: { type: String, default: '' },
  picker: Boolean,
  referencePicker: Boolean,
  contextMenu: Boolean,
  projectFolder: Boolean,
  accept: { type: String, default: '' },
})
const emit = defineEmits(['select', 'busy', 'pick', 'listed', 'contextmenu'])
const listing = shallowRef(null)
const path = ref('')
const parts = computed(() => path.value ? path.value.split('/') : [])
const writable = computed(() => !props.referencePicker && Boolean(listing.value?.writable))
const search = ref('')
const sort = ref('name')
const viewMode = ref('list')
const sortDirection = ref('asc')
const page = ref(1)
const pageSize = 60
const rows = computed(() => fileRows(listing.value?.entries || [], search.value, sort.value, sortDirection.value))
const pageRows = computed(() => rows.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch([search, sort], () => { page.value = 1 })

const input = ref(null)
const transfer = ref('')
const progress = ref(0)
const dragging = ref(false)
const error = ref('')
const loading = ref(false)
const columnEntries = ref([])
const columnLoading = ref(false)
const columnError = ref('')
let columnRequestId = 0
const busy = ref(false)
watch(busy, value => emit('busy', value), { flush: 'sync' })
const controller = shallowRef(null)
const previewVisible = ref(false)
const preview = ref(null)
const previewUrl = ref('')
const previewText = ref(null)
const previewMessage = ref('')
const relative = name => path.value ? path.value + '/' + name : name
const createFolderLabel = computed(() => props.projectFolder && path.value === 'ai' ? '新建项目' : '新建目录')
const createFolderHint = computed(() => props.projectFolder && path.value === 'ai'
  ? '在个人 AI 目录下新建项目文件夹'
  : '在当前目录下新建文件夹')
const columnPath = (parent, name) => parent ? parent + '/' + name : name
const reference = (entry, parent = path.value) => (listing.value?.prefix || columnEntries.value[0]?.prefix || '') + columnPath(parent, entry.name)
const columnRows = column => fileRows(column.entries || [], column.path === path.value ? search.value : '', sort.value, sortDirection.value)
function emitContext(entry, parent, event) {
  if (!props.contextMenu) return
  emit('contextmenu', {
    entry,
    parent,
    clientX: event.clientX,
    clientY: event.clientY,
    source: String(props.source),
    projectId: props.projectId == null ? null : String(props.projectId),
    writable: writable.value,
    deletable: Boolean(listing.value?.deletable),
  })
}

function resetSortDirection() {
  sortDirection.value = sort.value === 'name' || sort.value === 'type' ? 'asc' : 'desc'
}

function toggleSort(field) {
  if (sort.value === field) sortDirection.value = sortDirection.value === 'asc' ? 'desc' : 'asc'
  else {
    sort.value = field
    resetSortDirection()
  }
}

function setViewMode(mode) {
  viewMode.value = mode
  if (mode === 'columns' && props.source) syncColumns(path.value)
}

function updateColumn(directory, data) {
  const next = { ...data, path: directory, entries: data.entries || [] }
  const index = columnEntries.value.findIndex(column => column.path === directory)
  if (index >= 0) {
    columnEntries.value = [...columnEntries.value.slice(0, index), next]
    return
  }
  const parent = directory.includes('/') ? directory.slice(0, directory.lastIndexOf('/')) : ''
  const parentIndex = columnEntries.value.findIndex(column => column.path === parent)
  if (parentIndex >= 0) {
    columnEntries.value = [...columnEntries.value.slice(0, parentIndex + 1), next]
    return
  }
  syncColumns(directory)
}

async function syncColumns(target) {
  if (!props.source) return
  const requestId = ++columnRequestId
  const signal = begin()
  columnLoading.value = true
  columnError.value = ''
  const segments = target ? target.split('/') : []
  const paths = ['']
  for (let index = 1; index <= segments.length; index++) paths.push(segments.slice(0, index).join('/'))
  const next = []
  try {
    for (const directory of paths) {
      if (signal.aborted) return
      const data = directory === target && listing.value && path.value === target
        ? listing.value
        : (await listFiles(props, directory, signal)).data
      next.push({ ...data, path: directory, entries: data.entries || [] })
    }
    if (!signal.aborted && requestId === columnRequestId) columnEntries.value = next
  } catch (failure) {
    if (!signal.aborted && requestId === columnRequestId) columnError.value = failure.message || '层级目录读取失败'
  } finally {
    if (!signal.aborted && requestId === columnRequestId) columnLoading.value = false
  }
}

function begin() {
  controller.value?.abort()
  controller.value = new AbortController()
  return controller.value.signal
}

async function load(directory) {
  if (viewMode.value === 'columns') {
    columnRequestId++
    columnLoading.value = false
    columnError.value = ''
  }
  const signal = begin()
  if (path.value !== directory) search.value = ''
  path.value = directory
  page.value = 1
  listing.value = null
  loading.value = true
  error.value = ''
  try {
    const response = await listFiles(props, directory, signal)
    if (!signal.aborted) {
      listing.value = response.data
      emit('listed', directory, response.data.entries.filter(item => item.directory).map(item => item.name))
      if (viewMode.value === 'columns') updateColumn(directory, response.data)
    }
  } catch (failure) {
    if (!signal.aborted) error.value = failure.message || '目录读取失败'
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

function releasePreview() {
  if (previewUrl.value) URL.revokeObjectURL(previewUrl.value)
  previewUrl.value = ''
  previewText.value = null
  preview.value = null
}

function select(entry, parent = path.value) {
  previewVisible.value = false
  if (props.referencePicker) {
    const sftp = {
      source: String(props.source),
      projectId: props.projectId == null ? null : String(props.projectId),
      path: columnPath(parent, entry.name),
    }
    return emit('pick', { name: entry.name, size: entry.size, sftp })
  }
  emit('select', reference(entry, parent))
}

async function open(entry, parent = path.value) {
  const fullPath = columnPath(parent, entry.name)
  if (entry.directory) return load(fullPath)
  if (props.referencePicker) return select(entry, parent)
  releasePreview()
  preview.value = entry
  previewVisible.value = true
  const type = previewType(entry.name)
  if (!type || entry.size > 10 * 1024 ** 2) {
    previewMessage.value = type ? '超过 10 MB，请下载后查看' : '暂不支持此格式的在线预览，请下载后查看'
    return
  }
  const signal = begin()
  previewMessage.value = '正在读取文件…'
  try {
    const { data } = await getFile(props, fullPath, true, signal)
    if (signal.aborted || !previewVisible.value || !preview.value) return
    if (type === 'text/plain') {
      const text = await data.slice(0, 512 * 1024).text()
      if (signal.aborted || !previewVisible.value || !preview.value) return
      previewText.value = data.size > 512 * 1024 ? text + '\n… 仅展示前 512 KB' : text
    } else {
      previewUrl.value = URL.createObjectURL(new Blob([data], { type }))
    }
    previewMessage.value = ''
  } catch (failure) {
    if (!signal.aborted) previewMessage.value = failure.message || '预览失败'
  }
}

async function download(entry, parent = path.value) {
  const signal = begin()
  busy.value = true
  try {
    const { data } = await getFile(props, columnPath(parent, entry.name), false, signal)
    if (signal.aborted) return
    const a = document.createElement('a')
    a.href = URL.createObjectURL(data)
    a.download = entry.name
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1000)
  } catch { /* 请求层统一显示错误。 */ }
  finally { busy.value = false }
}

async function handle(command, entry, parent = path.value) {
  if (command === 'preview') return open(entry, parent)
  if (command === 'download') return download(entry, parent)
  if (command === 'copy') {
    const value = reference(entry, parent)
    try {
      await navigator.clipboard.writeText(value)
      ElMessage.success('已复制路径')
    } catch {
      await ElMessageBox.prompt('请手动复制路径', '复制路径', { inputValue: value }).catch(() => {})
    }
    return
  }
  return change(command, entry, parent)
}

async function change(action, entry, parent = path.value) {
  if (!writable.value) return
  const signal = begin()
  const current = entry ? columnPath(parent, entry.name) : ''
  busy.value = true
  try {
    let destination
    if (action === 'delete') {
      await ElMessageBox.confirm('确认删除“' + current + '”？只能删除文件或空目录，删除后无法恢复。', '删除确认',
        { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
    } else {
      const create = action === 'mkdir'
      const { value } = await ElMessageBox.prompt(create ? createFolderHint.value : '填写从根目录开始的相对路径，目标目录须已存在',
        create ? createFolderLabel.value : '重命名或移动', {
          inputValue: current, inputValidator: name => Boolean(name && validPath(name) && (!create || !name.includes('/')) && name !== current) || '请输入有效的新名称或路径',
        })
      destination = value
    }
    if (signal.aborted) return
    await changeFile(props, action, current || relative(destination), current ? destination : undefined)
    if (!signal.aborted) await load(path.value)
  } catch { /* 用户取消或请求已提示。 */ }
  finally { busy.value = false }
}

function drop(event) {
  dragging.value = false
  if (writable.value && !busy.value) upload(event.dataTransfer.files)
}

async function upload(files) {
  const queue = Array.from(files)
  if (input.value) input.value.value = ''
  if (!queue.length || !writable.value || busy.value) return
  const signal = begin()
  busy.value = true
  let uploaded = 0
  try {
    for (const file of queue) {
      if (signal.aborted) break
      if (!file.size || file.size > listing.value.maxBytes) {
        ElMessage.warning(file.name + ' 为空或超过上传上限')
        continue
      }
      transfer.value = '上传 ' + (uploaded + 1) + '/' + queue.length + ' · ' + file.name
      progress.value = 0
      await uploadFile(props, path.value, file, signal, ({ loaded, total }) => {
        if (!signal.aborted && total) progress.value = Math.floor(100 * loaded / total)
      })
      uploaded++
    }
    if (uploaded) ElMessage.success('已上传 ' + uploaded + ' 个文件')
  } catch { /* 请求已提示，重新读取远端状态。 */ }
  finally {
    transfer.value = ''
    busy.value = false
    if (controller.value?.signal === signal) await load(path.value)
  }
}

function dispose() {
  columnRequestId++
  controller.value?.abort()
  controller.value = null
  previewVisible.value = false
  releasePreview()
}
watch(() => [props.source, props.projectId, props.initialPath], () => {
  dispose()
  search.value = ''
  listing.value = null
  columnEntries.value = []
  columnError.value = ''
  columnLoading.value = false
  loading.value = false
  if (props.source) load(props.initialPath)
}, { immediate: true })
onBeforeUnmount(dispose)
onDeactivated(() => { previewVisible.value = false })
defineExpose({ openDirectory: load, open, download, handle, change })
watch(viewMode, mode => { if (mode === 'columns' && props.source) syncColumns(path.value) })
</script>

<style scoped src="./sftpClient.css"></style>
