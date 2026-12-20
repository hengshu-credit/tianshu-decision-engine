<template>
  <section class="sftp-workspace" aria-label="SFTP 文件管理">
    <div class="workspace-body" :class="{ 'show-directory': directoryOpen || !active }">
      <aside class="directory" aria-label="文件目录">
        <div class="directory-title">
          <span>目录</span>
          <button type="button" class="icon-button" aria-label="刷新目录列表" :disabled="busy" @click="refreshLocations">
            <app-icon name="Refresh" />
          </button>
        </div>
        <div class="directory-list" :aria-busy="loading">
          <div v-for="root in locations" :key="root.key" class="root">
            <div class="directory-row" :class="{ current: activeKey === root.key && !path, connected: activeKey === root.key }">
              <button type="button" class="arrow" :disabled="busy" :aria-expanded="activeKey === root.key && expanded.has('')"
                :aria-label="(activeKey === root.key && expanded.has('') ? '折叠' : '展开') + root.name"
                @click="activeKey === root.key ? toggle('') : connect(root, false)">
                <app-icon :name="activeKey === root.key && expanded.has('') ? 'CaretBottom' : 'CaretRight'" />
              </button>
              <button type="button" class="directory-link" :disabled="busy" :title="root.name + ' · ' + root.detail"
                :aria-label="root.name" :aria-current="activeKey === root.key && !path ? 'location' : undefined" @click="connect(root)">
                <app-icon :name="root.icon" />
                <span>{{ root.name }}</span>
                <small v-if="root.tag">{{ root.tag }}</small>
              </button>
            </div>
            <template v-if="root.key === activeKey">
              <div v-for="node in branches" :key="node.path" class="directory-row branch" :class="{ current: path === node.path }"
                :style="{ paddingLeft: Math.min(node.depth, 6) * 14 + 'px' }">
                <button v-if="children.get(node.path)?.length !== 0" type="button" class="arrow"
                  :aria-label="(expanded.has(node.path) ? '折叠' : '展开') + node.name" :aria-expanded="expanded.has(node.path)"
                  :disabled="busy" @click="toggle(node.path)">
                  <app-icon :name="expanded.has(node.path) ? 'CaretBottom' : 'CaretRight'" />
                </button>
                <span v-else class="arrow" />
                <button type="button" class="directory-link" :title="node.path" :disabled="busy"
                  :aria-current="node.path === path ? 'location' : undefined" :aria-label="'进入目录 ' + node.name"
                  @click="openDirectory(node.path)">
                  <app-icon :name="node.path === path ? 'FolderOpened' : 'Folder'" /><span>{{ node.name }}</span>
                </button>
              </div>
            </template>
          </div>
          <template v-for="group in pages" :key="group.label">
            <span v-if="group.loading.value" class="list-note">正在读取{{ group.label }}…</span>
            <button v-else-if="group.error.value || group.more.value" type="button" class="more" @click="group.load()">
              {{ group.error.value ? group.label + '读取失败，重试' : '加载更多' + group.label }}
            </button>
          </template>
          <p v-if="!locations.length && !loading && !pages.some(group => group.error.value)" class="list-note">暂无可访问的目录</p>
        </div>
      </aside>
      <sftp-client ref="client" :source="active?.source || ''" :project-id="active?.projectId"
        :initial-path="active?.key === 'personal' ? personalInitialPath : ''"
        :reference-picker="referencePicker" :context-menu="contextMenuEnabled"
        :project-folder="personalProjectCreation && active?.key === 'personal'" :accept="accept"
        @pick="$emit('pick', $event)" @busy="busy = $event" @listed="listed" @contextmenu="openContextMenu">
        <template #heading="{ loaded, writable }">
          <header v-if="active" class="location-heading">
            <button type="button" class="directory-toggle" :disabled="busy" :aria-expanded="directoryOpen" @click="directoryOpen = !directoryOpen">
              <app-icon name="FolderOpened" />{{ directoryOpen ? '收起目录' : '目录' }}
            </button>
            <div class="location-name">
              <div><strong>{{ active.name }}</strong>
                <el-tag v-if="loaded" disable-transitions size="small" :type="writable ? 'success' : 'info'">{{ writable ? '可读写' : '只读' }}</el-tag>
              </div>
              <p v-if="!referencePicker">{{ active.detail }}</p>
            </div>
          </header>
        </template>
      </sftp-client>
    </div>
    <AiContextMenu :model-value="contextMenuState" @close="contextMenuState = null" @select="selectContextMenu" />
  </section>
</template>

<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import SftpClient from '@/components/sftp/SftpClient.vue'
import AppIcon from '@/components/common/AppIcon.vue'
import AiContextMenu from '@/assistant/AiContextMenu.vue'
import { useFileLocations } from './fileLocations'

const props = defineProps({
  initial: { type: Object, default: null },
  projectId: { type: [Number, String], default: null },
  referencePicker: Boolean,
  accept: { type: String, default: '' },
  builtinEnabled: { type: Boolean, default: true },
  externalEnabled: { type: Boolean, default: true },
  personalInitialPath: { type: String, default: '' },
  personalProjectCreation: Boolean,
  contextMenu: Boolean,
})
defineEmits(['pick'])
const { initial, locations, pages } = useFileLocations(props)
const activeKey = ref(initial.value?.key)
const active = computed(() => locations.value.find(item => item.key === activeKey.value))
const loading = computed(() => pages.some(group => group.loading.value))
const directoryOpen = ref(false)
const busy = ref(false)
const client = ref(null)
const path = ref('')
const children = reactive(new Map())
const expanded = reactive(new Set())
const contextMenuState = ref(null)
const contextMenuEnabled = computed(() => Boolean(props.contextMenu))

function refreshLocations() {
  for (const group of pages) group.load(true)
}
onMounted(refreshLocations)

function connect(root, close = true) {
  if (close) directoryOpen.value = false
  if (root.key === activeKey.value) {
    openDirectory('')
    return
  }
  activeKey.value = root.key
}
watch(initial, root => { if (root) connect(root) })
watch(() => active.value?.key, () => {
  path.value = ''
  children.clear()
  expanded.clear()
}, { flush: 'sync' })

// 复用右侧已读取的目录，不递归扫描服务器，也不缓存文件内容。
function listed(directory, names) {
  path.value = directory
  const next = new Set(names)
  for (const name of children.get(directory) || []) {
    if (next.has(name)) continue
    const removed = directory ? directory + '/' + name : name
    for (const key of children.keys()) {
      if (key === removed || key.startsWith(removed + '/')) {
        children.delete(key)
        expanded.delete(key)
      }
    }
  }
  children.set(directory, names.sort((a, b) => a.localeCompare(b, 'zh-CN', { numeric: true })))
  expanded.add(directory)
  let parent = directory
  while (parent) {
    parent = parent.slice(0, Math.max(0, parent.lastIndexOf('/')))
    expanded.add(parent)
  }
}

const branches = computed(() => {
  const result = []
  function append(parent, depth) {
    if (!expanded.has(parent)) return
    for (const name of children.get(parent) || []) {
      const full = parent ? parent + '/' + name : name
      result.push({ name, path: full, depth })
      append(full, depth + 1)
    }
  }
  append('', 1)
  return result
})

function openDirectory(directory) {
  directoryOpen.value = false
  client.value.openDirectory(directory)
}

function toggle(directory) {
  if (expanded.has(directory)) expanded.delete(directory)
  else if (children.has(directory)) expanded.add(directory)
  else client.value.openDirectory(directory)
}

function openContextMenu(payload) {
  if (!contextMenuEnabled.value || !payload?.entry) return
  const entry = payload.entry
  const items = entry.directory
    ? [{ key: 'open', label: '打开目录', icon: 'FolderOpened' }]
    : [
        { key: 'preview', label: '预览文件', icon: 'View' },
        { key: 'download', label: '下载文件', icon: 'Download' },
        { key: 'copy', label: '复制文件路径', icon: 'CopyDocument' },
      ]
  if (!entry.directory && payload.writable)
    items.push({ separator: true, key: 'separator' }, { key: 'move', label: '重命名或移动', icon: 'Edit' })
  if (payload.deletable)
    items.push({ separator: true, key: 'delete-separator' }, { key: 'delete', label: '删除', icon: 'Delete', danger: true })
  contextMenuState.value = {
    title: entry.name,
    x: payload.clientX,
    y: payload.clientY,
    file: { ...entry, sftp: { source: payload.source, projectId: payload.projectId, path: payload.parent ? payload.parent + '/' + entry.name : entry.name } },
    items,
    context: payload,
  }
}

async function selectContextMenu(key) {
  const current = contextMenuState.value
  contextMenuState.value = null
  if (!current?.context) return
  const { entry, parent } = current.context
  if (key === 'open') return client.value?.openDirectory(parent ? parent + '/' + entry.name : entry.name)
  return client.value?.handle(key, entry, parent)
}
</script>

<style scoped>
.sftp-workspace {
  container: workspace / inline-size;
  display: flex;
  flex: 1 1 auto;
  min-height: 380px;
  min-width: 0;
}
.workspace-body {
  display: grid;
  grid-template-columns: clamp(220px, 23%, 288px) minmax(0, 1fr);
  grid-template-rows: minmax(0, 1fr);
  width: 100%;
  min-width: 0;
  gap: 20px;
}
.directory {
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  color: var(--el-text-color-primary);
}
.directory-title, .directory-row, .directory-link, .location-heading, .location-name > div {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.directory-title { padding: 12px 12px 12px 16px; border-bottom: 1px solid var(--el-border-color-lighter); font-size: 14px; font-weight: 600; justify-content: space-between; }
.directory-list { flex: 1; min-height: 0; overflow: auto; padding: 8px; }
button { border: 0; background: none; color: inherit; cursor: pointer; padding: 0; font: inherit; }
button:disabled { cursor: default; opacity: .55; }
button:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: -2px; }
.icon-button, .arrow { display: inline-grid; place-items: center; flex: none; width: 24px; height: 28px; color: var(--el-text-color-secondary); border-radius: 4px; }
.icon-button:hover, .arrow:hover { color: var(--el-color-primary); background: var(--el-fill-color); }
.directory-row { border-radius: 6px; gap: 0; padding: 0 8px 0 2px; margin-bottom: 2px; font-size: 13px; }
.directory-row:hover { background: var(--el-fill-color); }
.directory-row.connected { color: var(--tianshu-primary-text); }
.directory-row.current { background: var(--tianshu-primary-soft-active-bg); color: var(--tianshu-primary-text); font-weight: 600; }
.directory-link { flex: 1; min-height: 38px; text-align: left; }
.directory-link .el-icon { flex: none; font-size: 17px; }
.directory-link span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.directory-link small { margin-left: auto; color: var(--el-text-color-secondary); white-space: nowrap; font-weight: 400; font-size: 12px; }
.branch .directory-link { min-height: 32px; }
.branch .el-icon { color: var(--tianshu-primary-text); }
.arrow .el-icon { color: inherit; font-size: 12px; }
.more, .list-note { display: block; padding: 10px; color: var(--el-text-color-secondary); font-size: 13px; }
.more { color: var(--tianshu-primary-text); }
.location-heading { flex: none; padding: 4px 0 12px; gap: 12px; }
.location-name { min-width: 0; }
.location-name strong { font-size: 16px; line-height: 24px; overflow-wrap: anywhere; }
.location-name p { margin: 4px 0 0; color: var(--el-text-color-regular); font-size: 13px; line-height: 20px; overflow-wrap: anywhere; }
.directory-toggle { display: none; }
@container workspace (max-width: 780px) {
  .workspace-body { display: flex; flex-direction: column; gap: 12px; }
  .directory { display: none; max-height: min(35vh, 300px); flex: none; }
  .show-directory .directory { display: flex; }
  .directory-toggle { display: inline-flex; flex: none; align-items: center; gap: 4px; min-height: 32px; padding: 0 8px; color: var(--tianshu-primary-text); background: var(--tianshu-primary-soft-bg); border-radius: 4px; }
  .location-heading { align-items: flex-start; }
  .location-name strong { font-size: 14px; }
  .location-name p { font-size: 12px; }
  .workspace-body :deep(.file-client) { min-height: 340px; }
}
</style>
