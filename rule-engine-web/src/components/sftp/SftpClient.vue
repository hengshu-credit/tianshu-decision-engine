<template>
  <section class="file-client" aria-label="SFTP 网页客户端" :aria-busy="loading || busy"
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
          <el-button size="small" :disabled="busy" @click="change('mkdir')"><app-icon name="FolderAdd" />新建目录</el-button>
          <el-button type="primary" size="small" :disabled="busy" @click="input.click()"><app-icon name="Upload" />上传文件</el-button>
          <input ref="input" type="file" multiple hidden aria-label="上传到当前目录" @change="upload($event.target.files)" />
        </template>
      </div></div>
    </div>
    <div v-if="source" class="location">
      <el-button text size="small" aria-label="返回上级" :disabled="!path || busy" @click="load(parts.slice(0,-1).join('/'))"><app-icon name="Top" /></el-button>
      <nav aria-label="当前路径">
        <button type="button" :disabled="busy" @click="load('')"><app-icon name="Folder" /> 根目录</button>
        <template v-for="(part, i) in parts" :key="i">
          <span>/</span><button type="button" :disabled="busy" @click="load(parts.slice(0,i+1).join('/'))">{{ part }}</button>
        </template>
      </nav>
      <el-tag v-if="listing && !$slots.heading" disable-transitions size="small" :type="writable ? 'success' : 'info'">{{ writable ? '可读写' : '只读' }}</el-tag>
      <el-select v-model="sort" aria-label="排序方式" size="small" class="file-order">
        <el-option label="名称排序" value="name" /><el-option label="最近修改" value="modified" /><el-option label="大小优先" value="size" />
      </el-select>
      <el-button text size="small" :aria-label="tiles ? '列表视图' : '网格视图'" @click="tiles = !tiles">
        <app-icon :name="tiles ? 'List' : 'Grid'" />
      </el-button>
    </div>
    <div v-if="transfer" class="transfer" role="status">
      <span>{{ transfer }}</span><el-progress :percentage="progress" /><el-button link @click="controller?.abort()">取消上传</el-button>
    </div>
    <div v-if="!source" class="file-state"><app-icon name="FolderOpened" />从目录中选择文件位置</div>
    <div v-else-if="loading" class="file-state" role="status">正在读取目录…</div>
    <div v-else-if="error" class="file-state" role="alert">
      {{ error }}<el-button size="small" @click="load(path)">重试</el-button>
    </div>
    <template v-else-if="listing">
      <div v-if="!rows.length" class="file-state">
        <app-icon name="FolderOpened" />
        <span>{{ search ? '没有匹配的文件或目录' : '当前目录为空' }}</span>
        <small v-if="writable && !search">将文件拖到这里，或点击「上传文件」</small>
      </div>
      <div v-else class="entries" :class="{ tiles }">
        <div v-if="!tiles" class="file-row headings"><span>名称</span><span class="bytes">大小</span><span class="date">修改时间</span><span>操作</span></div>
        <div v-for="entry in pageRows" :key="entry.name" class="file-row" :class="{ folder: entry.directory }">
          <button type="button" class="file-name" :title="entry.name"
            :disabled="busy || (referencePicker && !entry.directory && !acceptFile(entry.name, accept))" @click="open(entry)">
            <app-icon :name="fileIcon(entry)" /><span>{{ entry.name }}</span>
          </button>
          <span class="bytes">{{ entry.directory ? '—' : fileSize(entry.size) }}</span>
          <time class="date">{{ entry.modified ? dayjs(entry.modified).format('YYYY-MM-DD HH:mm') : '—' }}</time>
          <div class="actions">
            <el-button v-if="entry.directory" link type="primary" :disabled="busy" @click="open(entry)">打开</el-button>
            <el-button v-else-if="picker || referencePicker" link type="primary" :disabled="busy || !acceptFile(entry.name, accept)"
              @click="select(entry)">选择</el-button>
            <template v-else>
              <el-button v-if="previewType(entry.name)" class="quick-preview" link type="primary" :disabled="busy" @click="open(entry)">预览</el-button>
              <el-button link type="primary" :disabled="busy" @click="download(entry)">下载</el-button>
            </template>
            <el-dropdown v-if="!referencePicker" trigger="click" :disabled="busy" @command="command => handle(command, entry)">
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
import { acceptFile, fileIcon, fileRows, fileSize, previewType, validPath } from './fileDisplay'
import AppIcon from '@/components/common/AppIcon.vue'

const props = defineProps({
  source: { type: [String, Number], required: true },
  projectId: { type: [String, Number], default: null },
  initialPath: { type: String, default: '' },
  picker: Boolean,
  referencePicker: Boolean,
  accept: { type: String, default: '' },
})
const emit = defineEmits(['select', 'busy', 'pick', 'listed'])
const listing = shallowRef(null)
const path = ref('')
const parts = computed(() => path.value ? path.value.split('/') : [])
const writable = computed(() => !props.referencePicker && Boolean(listing.value?.writable))
const search = ref('')
const sort = ref('name')
const tiles = ref(false)
const page = ref(1)
const pageSize = 60
const rows = computed(() => fileRows(listing.value?.entries || [], search.value, sort.value))
const pageRows = computed(() => rows.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch([search, sort], () => { page.value = 1 })

const input = ref(null)
const transfer = ref('')
const progress = ref(0)
const dragging = ref(false)
const error = ref('')
const loading = ref(false)
const busy = ref(false)
watch(busy, value => emit('busy', value), { flush: 'sync' })
const controller = shallowRef(null)
const previewVisible = ref(false)
const preview = ref(null)
const previewUrl = ref('')
const previewText = ref(null)
const previewMessage = ref('')
const relative = name => path.value ? path.value + '/' + name : name
const reference = entry => listing.value.prefix + relative(entry.name)

function begin() {
  controller.value?.abort()
  controller.value = new AbortController()
  return controller.value.signal
}

async function load(directory) {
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

function select(entry) {
  previewVisible.value = false
  if (props.referencePicker) {
    const sftp = {
      source: String(props.source),
      projectId: props.projectId == null ? null : String(props.projectId),
      path: relative(entry.name),
    }
    return emit('pick', { name: entry.name, size: entry.size, sftp })
  }
  emit('select', reference(entry))
}

async function open(entry) {
  if (entry.directory) return load(relative(entry.name))
  if (props.referencePicker) return select(entry)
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
    const { data } = await getFile(props, relative(entry.name), true, signal)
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

async function download(entry) {
  const signal = begin()
  busy.value = true
  try {
    const { data } = await getFile(props, relative(entry.name), false, signal)
    if (signal.aborted) return
    const a = document.createElement('a')
    a.href = URL.createObjectURL(data)
    a.download = entry.name
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1000)
  } catch { /* 请求层统一显示错误。 */ }
  finally { busy.value = false }
}

async function handle(command, entry) {
  if (command === 'preview') return open(entry)
  if (command === 'download') return download(entry)
  if (command === 'copy') {
    const value = reference(entry)
    try {
      await navigator.clipboard.writeText(value)
      ElMessage.success('已复制路径')
    } catch {
      await ElMessageBox.prompt('请手动复制路径', '复制路径', { inputValue: value }).catch(() => {})
    }
    return
  }
  return change(command, entry)
}

async function change(action, entry) {
  if (!writable.value) return
  const signal = begin()
  const current = entry ? relative(entry.name) : ''
  busy.value = true
  try {
    let destination
    if (action === 'delete') {
      await ElMessageBox.confirm('确认删除“' + current + '”？只能删除文件或空目录，删除后无法恢复。', '删除确认',
        { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
    } else {
      const create = action === 'mkdir'
      const { value } = await ElMessageBox.prompt(create ? '在当前目录下新建文件夹' : '填写从根目录开始的相对路径，目标目录须已存在',
        create ? '新建目录' : '重命名或移动', {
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
  controller.value?.abort()
  controller.value = null
  previewVisible.value = false
  releasePreview()
}
watch(() => [props.source, props.projectId, props.initialPath], () => {
  dispose()
  search.value = ''
  listing.value = null
  loading.value = false
  if (props.source) load(props.initialPath)
}, { immediate: true })
onBeforeUnmount(dispose)
onDeactivated(() => { previewVisible.value = false })
defineExpose({ openDirectory: load })
</script>

<style scoped src="./sftpClient.css"></style>
