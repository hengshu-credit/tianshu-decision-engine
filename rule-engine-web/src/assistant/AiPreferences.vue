<template>
  <Teleport to="body">
    <dialog
      ref="modal"
      class="ts-ai-options"
      :class="{ 'is-session-menu': s.dialog === 'actions' }"
      :aria-label="heading"
      @cancel.prevent="dismiss"
      @click="onBackdrop"
      @keydown.esc.stop
    >
      <header>
        <h2>{{ heading }}</h2>
        <button type="button" aria-label="关闭窗口" @click="dismiss"><app-icon name="Close" /></button>
      </header>
      <template v-if="s.dialog === 'actions' && selected">
        <section class="ts-session-actions">
          <strong>{{ selected.title }}</strong>
          <button v-if="selected.messages.length" @click="exportConversation(selected)">导出为 Markdown</button>
          <button v-if="selected.persisted" @click="copy(selected)">复制会话链接</button>
          <button
            v-if="selected.persisted && selected.id !== s.conversation && !s.archived"
            @click="reference(selected)"
          >
            引用到当前会话
          </button>
          <button v-if="selected.messages.length" :disabled="busy" @click="toggleArchive(selected)">
            {{ selected.archived ? '恢复会话' : '归档会话' }}
          </button>
          <button class="danger" :disabled="busy" @click="confirmRemoval(selected)">删除会话</button>
          <small v-if="selected.persisted"
            >链接仅供本人在当前权限下使用。粘贴到其他会话并发送，可引用全部已保存问答。</small
          >
          <small v-else>此会话仅在当前页面保留，尚无可分享的历史记录。</small>
          <input v-if="link" readonly :value="link" aria-label="会话链接" @focus="$event.target.select()" />
          <small role="status">{{ feedback }}</small>
        </section>
      </template>
      <template v-else-if="s.dialog === 'search' || s.dialog === 'archive'">
        <nav aria-label="会话分类">
          <button :aria-pressed="!archived" @click="s.dialog = 'search'">最近会话</button>
          <button :aria-pressed="archived" @click="s.dialog = 'archive'">归档聊天</button>
        </nav>
        <div class="ts-find">
          <input
            ref="search"
            v-model="query"
            type="search"
            placeholder="搜索会话标题、问题或回答"
            aria-label="搜索历史会话"
          />
        </div>
        <input
          v-if="link"
          class="ts-session-link-preview"
          readonly
          :value="link"
          aria-label="会话链接"
          @focus="$event.target.select()"
        />
        <div class="ts-ai-results">
          <p v-if="feedback" role="alert">{{ feedback }}</p>
          <p v-if="s.historyError">历史记录暂时不可用，可在助手配置中刷新。</p>
          <p v-else-if="!rows.length">没有匹配的会话</p>
          <div
            v-for="r in rows"
            :key="r.id"
            class="ts-result"
            tabindex="0"
            @contextmenu.prevent="openSessionContextMenu($event, r)"
            @keydown="keyboardSessionContextMenu($event, r)"
          >
            <button type="button" :disabled="busy" @click="choose(r.id)">
              <strong>{{ r.title }}</strong>
              <small v-if="query.trim() && r.excerpt !== r.title">{{ r.excerpt }}</small>
            </button>
            <time v-if="r.updated">{{ new Date(r.updated).toLocaleDateString('zh-CN') }}</time>
          </div>
        </div>
        <footer>
          <span>{{ rows.length }} 条会话</span>
          <button class="primary" :disabled="busy" @click="createChat"><app-icon name="Plus" />新建会话</button>
        </footer>
      </template>
      <template v-else-if="s.dialog === 'settings'">
        <nav aria-label="助手设置分类">
          <button v-for="name in tabs" :key="name" :aria-pressed="tab === name" @click="selectTab(name)">
            {{ name }}
          </button>
        </nav>
        <section class="ts-pref-page" :key="tab">
          <template v-if="tab === '展示偏好'">
            <label v-for="(name, id) in choices" :key="id"
              ><span>{{ name }}</span>
              <input type="checkbox" role="switch" v-model="draft[id]" />
            </label>
            <label class="ts-pref-field">
              <span>
                <strong>Office / PDF 预览大小上限</strong>
                <small>仅影响新打开的文件，范围 1 至 50 MiB。</small>
              </span>
              <span class="ts-pref-number">
                <input v-model.number="draft.officeMaxMiB" type="number" min="1" max="50" step="1" aria-label="Office 预览大小上限" />
                <em>MiB</em>
              </span>
            </label>
            <label class="ts-pref-field">
              <span>
                <strong>Office 临时副本清理时间</strong>
                <small>从最近一次访问开始计时，范围 5 至 1440 分钟。</small>
              </span>
              <span class="ts-pref-number">
                <input v-model.number="draft.officeCleanupMinutes" type="number" min="5" max="1440" step="5" aria-label="Office 临时副本清理时间" />
                <em>分钟</em>
              </span>
            </label>
            <p>会话按当前账户及权限版本隔离，最多保留 30 天内最近 120 轮问答。关闭记录仅影响后续问答。</p>
          </template>
          <AiPluginManager
            v-if="tab === '插件管理'"
            :model="draft.model || s.model"
            :reasoning-effort="draft.effort || s.effort"
            :busy="busy"
          />
          <AiExtensionCenter
            v-else
            :tab="tab"
            :draft="draft"
            :busy="busy"
            @editing="editing = $event"
            @select-model="setDefault"
          >
            <div v-if="tab === '对话模型'" class="ts-defaults">
              <label
                >默认模型
                <el-select v-model="draft.model" aria-label="默认模型" :teleported="false" @change="draft.effort = effortFor(model)">
                  <el-option v-if="!available.length" label="暂无可用模型" value="" />
                  <el-option-group
                    v-for="group in groupModels(available)"
                    :key="group.provider"
                    :label="group.provider"
                  >
                    <el-option v-for="m in group.items" :key="m.key" :label="m.name" :value="m.key" />
                  </el-option-group>
                </el-select>
              </label>
              <label
                >默认思考强度
                <el-select v-model="draft.effort" aria-label="默认思考强度" :teleported="false" :disabled="!levels.length">
                  <el-option v-if="!levels.length" label="模型默认" value="" />
                  <el-option v-for="level in levels" :key="level" :label="effortLabel(level)" :value="level" />
                </el-select>
              </label>
            </div>
          </AiExtensionCenter>
        </section>
        <footer v-if="!editing && tab !== '插件管理'">
          <button :disabled="s.loading || busy" @click="emit('refresh')">
            <app-icon name="Refresh" />刷新服务配置
          </button>
          <span></span><button @click="dismiss">取消</button
          ><button class="primary" :disabled="busy" @click="save">保存设置</button>
        </footer>
      </template>
    </dialog>
    <AiContextMenu
      :model-value="sessionContextMenu"
      @close="sessionContextMenu = null"
      @select="selectSessionContext"
    />
    <dialog
      v-if="removing"
      ref="confirmation"
      class="ts-ai-options ts-delete-session"
      aria-label="确认删除会话"
      @cancel.prevent="cancelRemoval"
      @keydown.esc.stop
    >
      <header><h2>确认删除会话</h2></header>
      <p>将永久删除「{{ removing?.title }}」及其临时文件。会话链接将失效，删除后无法恢复。</p>
      <footer>
        <button autofocus :disabled="busy" @click="cancelRemoval">取消</button>
        <button class="danger" :disabled="busy" @click="remove">确认删除</button>
      </footer>
    </dialog>
  </Teleport>
</template>
<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AiExtensionCenter from './AiExtensionCenter.vue'
import AiPluginManager from './AiPluginManager.vue'
import AiContextMenu from './AiContextMenu.vue'
import { archiveConversation, assistant, deleteConversation, forkConversation, refreshEngine, rebuildCatalog } from './session'
import { conversationLink, exportConversation } from './conversationFiles'
import { listSessions, savePreferences, updateSessionMetadata } from './sessions'
import { officeCleanupMinutes, officeMaxMiB } from './office'
import { effortFor, effortLabel, groupModels, orderedEfforts } from './modelOptions.mjs'
const s = assistant()
const props = defineProps({ busy: Boolean })
const busy = computed(() => props.busy)
const emit = defineEmits(['resume', 'new', 'refresh'])
const modal = ref(),
  search = ref(),
  query = ref(''),
  confirmation = ref(),
  removing = ref(),
  feedback = ref(''),
  link = ref(''),
  draft = ref({}),
  tab = ref('展示偏好')
const editing = ref(false)
const sessionContextMenu = ref(null)
function selectTab(name) {
  if (tab.value === name) return
  editing.value = false
  tab.value = name
}
function setDefault(key) {
  draft.value.model = key
  draft.value.effort = effortFor(model.value)
}
const tabs = ['展示偏好', '对话模型', 'Skills', 'MCP', '插件管理']
const choices = {
  summary: '显示分析依据',
  steps: '显示执行步骤',
  expanded: '默认展开依据与步骤',
  enter: '按 Enter 发送，Shift + Enter 换行',
  history: '保存会话记录',
}
const available = computed(() => [
  ...s.systemModels.filter((m) => !draft.value.disabledModels?.includes(m.key)),
  ...s.personalModels,
])
const model = computed(() => available.value.find((m) => m.key === draft.value.model))
const levels = computed(() => orderedEfforts(model.value?.efforts))
const archived = computed(() => s.dialog === 'archive')
const heading = computed(
  () =>
    ({
      search: '搜索历史会话',
      archive: '归档聊天',
      actions: '会话操作',
      settings: '助手配置',
    })[s.dialog],
)
const rows = computed(() => listSessions(s, query.value, archived.value))
const selected = computed(() => listSessions(s, '', null).find((r) => r.id === s.actionId))
function sessionContextItems(row) {
  return [
    { key: 'open', label: '打开会话', icon: 'ChatLineSquare' },
    { key: 'pin', label: row.pinned ? '取消置顶' : '置顶会话', icon: 'StarFilled' },
    { key: 'rename', label: '重命名会话', icon: 'Edit' },
    { key: 'fork', label: '分叉会话', icon: 'Connection' },
    ...(row.messages.length ? [{ key: 'export', label: '导出为 Markdown', icon: 'Download' }] : []),
    ...(row.persisted ? [{ key: 'copy', label: '复制会话链接', icon: 'Link' }] : []),
    ...(row.persisted && row.id !== s.conversation && !s.archived
      ? [{ key: 'reference', label: '引用到当前会话', icon: 'Connection' }]
      : []),
    ...(row.messages.length
      ? [{ key: 'archive', label: row.archived ? '恢复会话' : '归档会话', icon: row.archived ? 'RefreshLeft' : 'FolderOpened' }]
      : []),
    { separator: true, key: 'separator' },
    { key: 'delete', label: '删除会话', icon: 'Delete', danger: true },
  ]
}
function openSessionContextMenu(event, row) {
  if (busy.value || !row) return
  const rect = event.currentTarget?.getBoundingClientRect?.()
  sessionContextMenu.value = {
    title: row.title,
    row,
    container: modal.value,
    x: event.clientX || rect?.left || 8,
    y: event.clientY || rect?.bottom || 8,
    items: sessionContextItems(row),
  }
}
function keyboardSessionContextMenu(event, row) {
  if (event.key !== 'ContextMenu' && !(event.shiftKey && event.key === 'F10')) return
  event.preventDefault()
  openSessionContextMenu({ currentTarget: event.currentTarget, clientX: 0, clientY: 0 }, row)
}
async function selectSessionContext(key) {
  const row = sessionContextMenu.value?.row
  sessionContextMenu.value = null
  if (!row) return
  if (key === 'open') return choose(row.id)
  if (key === 'pin') return updateSessionMetadata(s, row.id, { pinned: !row.pinned })
  if (key === 'rename') return renameSession(row)
  if (key === 'fork') {
    if (forkConversation(s, row.id)) {
      dismiss()
      ElMessage.success('已创建分叉会话')
    }
    return
  }
  if (key === 'export') return exportConversation(row)
  if (key === 'copy') return copy(row)
  if (key === 'reference') return reference(row)
  if (key === 'archive') return toggleArchive(row)
  if (key === 'delete') return confirmRemoval(row)
}
async function renameSession(row) {
  try {
    const { value } = await ElMessageBox.prompt('请输入会话名称。', '重命名会话', {
      inputValue: row.title,
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValidator: (value) => String(value || '').trim().length > 0 || '会话名称不能为空',
    })
    updateSessionMetadata(s, row.id, { title: String(value).trim() })
  } catch (error) {
    if (!['cancel', 'close'].includes(error)) feedback.value = '重命名失败，请重试'
  }
}
async function toggleArchive(row) {
  try {
    await archiveConversation(s, row.id, !row.archived)
    if (s.dialog === 'actions') dismiss()
  } catch {
    feedback.value = row.archived ? '恢复失败，请刷新后重试' : '归档失败，请刷新后重试'
  }
}
async function copy(row) {
  link.value = conversationLink(row.id)
  try {
    await navigator.clipboard.writeText(link.value)
    feedback.value = '会话链接已复制'
  } catch {
    feedback.value = '请选择上方链接复制'
  }
}
function reference(row) {
  const url = conversationLink(row.id)
  if (s.text.length + url.length + 2 > 16000) {
    feedback.value = '输入内容过长，请先缩短当前草稿'
    return
  }
  if (!s.text.includes(url)) s.text += (s.text ? '\n' : '') + url + '\n'
  dismiss()
}
function dismiss() {
  sessionContextMenu.value = null
  modal.value?.close()
  s.dialog = ''
}
function createChat() {
  dismiss()
  emit('new')
}

function onBackdrop(e) {
  if (e.target !== modal.value) return
  const r = modal.value.getBoundingClientRect()
  if (e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom) dismiss()
}
function choose(id) {
  dismiss()
  emit('resume', id)
}
async function confirmRemoval(row) {
  removing.value = row
  await nextTick()
  confirmation.value?.showModal()
}
function cancelRemoval() {
  confirmation.value.close()
  removing.value = null
}
async function remove() {
  try {
    await deleteConversation(s, removing.value.id)
    cancelRemoval()
    if (s.dialog === 'actions') dismiss()
  } catch {
    cancelRemoval()
    feedback.value = '删除失败，请重试'
  }
}
function save() {
  draft.value.officeMaxMiB = officeMaxMiB(draft.value)
  draft.value.officeCleanupMinutes = officeCleanupMinutes(draft.value)
  const reloadEngine = s.settings.builtinMcp !== draft.value.builtinMcp
  if (!model.value) setDefault(available.value[0]?.key || '')
  s.settings = JSON.parse(JSON.stringify(draft.value))
  savePreferences(s)
  if (!s.settings.skills && !s.skill.startsWith('builtin/')) s.skill = ''
  rebuildCatalog(s)
  if (reloadEngine && s.extensionsEnabled) refreshEngine(s)
  if (!s.messages.length && model.value) {
    s.model = model.value.key
    s.effort = effortFor(model.value, draft.value.effort)
  }
  dismiss()
}
watch(
  () => s.dialog,
  async (value) => {
    if (!value) return
    removing.value = null
    query.value = ''
    feedback.value = ''
    link.value = ''
    tab.value = '展示偏好'
    editing.value = false
    draft.value = JSON.parse(JSON.stringify(s.settings))
    if (!model.value) draft.value.model = s.model
    draft.value.effort = effortFor(model.value, draft.value.effort || s.effort)
    await nextTick()
    if (!modal.value || !s.dialog) return
    if (!modal.value.open) modal.value.showModal()
    search.value?.focus()
  },
  { immediate: true },
)
</script>
<style>
dialog.ts-ai-options {
  position: fixed;
  inset: 0;
  margin: auto;
  box-sizing: border-box;
  width: min(756px, 94vw);
  height: min(714px, 88dvh);
  min-width: min(340px, 92vw);
  min-height: min(360px, 78dvh);
  max-width: 96vw;
  max-height: 92dvh;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 16px;
  padding: 0;
  resize: both;
  overflow: hidden;
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-text-primary);
  box-shadow: var(--tianshu-shadow-large);
  font: inherit;
  font-size: 14px;
  transition: none;
  animation: none;
}
.ts-ai-options nav button {
  flex: 1;
  white-space: nowrap;
}
.ts-defaults {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  padding: 12px;
  background: var(--tianshu-bg-muted);
  border-radius: 10px;
  margin-bottom: 12px;
}
.ts-pref-page .ts-defaults label {
  flex: 1 1 225px;
  border: none;
  padding: 0;
  min-width: 0;
}
.ts-defaults select {
  flex: 1;
  max-width: 65%;
}
dialog.ts-ai-options[open] {
  display: flex;
  flex-direction: column;
}
.ts-ai-options::backdrop {
  background: var(--tianshu-mask);
}
.ts-ai-options header,
.ts-ai-options footer,
.ts-result,
.ts-pref-page label,
.ts-ai-options nav {
  display: flex;
  align-items: center;
  gap: 10px;
}
.ts-ai-options header,
.ts-ai-options footer {
  padding: 16px 22px;
  flex: none;
}
.ts-ai-options header {
  border-bottom: 1px solid var(--tianshu-border-subtle);
  justify-content: space-between;
}
.ts-ai-options h2 {
  font-weight: 600;
  font-size: 18px;
  margin: 0;
}
.ts-ai-options button,
.ts-ai-options input,
.ts-ai-options select {
  font: inherit;
  color: inherit;
  border-radius: 8px;
  border: 1px solid var(--tianshu-border);
  background: var(--tianshu-bg-surface);
  padding: 8px 12px;
}
.ts-ai-options button {
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
}
.ts-ai-options button:disabled {
  opacity: 0.55;
  cursor: default;
}
.ts-ai-options nav {
  background: var(--tianshu-bg-muted);
  margin: 18px 22px 0;
  padding: 4px;
  border-radius: 10px;
  gap: 4px;
  flex-wrap: wrap;
}
.ts-ai-options nav button,
.ts-ai-options header button,
.ts-result button,
.ts-ai-options footer button:first-child:not(.primary) {
  background: transparent;
  border-color: transparent;
}
.ts-ai-options nav button[aria-pressed='true'] {
  background: var(--tianshu-bg-surface);
  box-shadow: var(--tianshu-shadow-small);
  color: var(--tianshu-primary-text);
  font-weight: 600;
}
.ts-pref-page,
.ts-ai-results {
  min-height: 0;
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
  margin: 8px 22px 14px;
  scrollbar-gutter: stable;
}
.ts-pref-page label,
.ts-result {
  border-bottom: 1px solid var(--tianshu-border-subtle);
  justify-content: space-between;
  padding: 14px 0;
  overflow-wrap: anywhere;
}
.ts-pref-page .el-select {
  width: min(62%, 340px);
  min-width: 180px;
}
.ts-pref-page .el-select__wrapper {
  min-height: 36px;
  border-radius: 8px;
  background: var(--tianshu-bg-surface);
  box-shadow: 0 0 0 1px var(--tianshu-border) inset;
}
.ts-pref-page input[type='checkbox'] {
  width: 17px;
  height: 17px;
  flex: none;
  accent-color: var(--el-color-primary);
}
.ts-pref-page .ts-pref-field {
  align-items: flex-start;
  gap: 16px;
}
.ts-pref-page .ts-pref-field > span:first-child {
  display: grid;
  gap: 4px;
  min-width: 0;
}
.ts-pref-page .ts-pref-field strong { font-weight: 500; }
.ts-pref-page .ts-pref-field small { display: block; }
.ts-pref-number {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex: none;
}
.ts-pref-number input {
  width: 92px;
  min-height: 36px;
  text-align: right;
}
.ts-pref-number em { color: var(--tianshu-text-tertiary); font-style: normal; white-space: nowrap; }
.ts-ai-options .ts-pref-page p,
.ts-ai-options small,
.ts-ai-options time,
.ts-ai-options footer span {
  color: var(--tianshu-text-tertiary);
  font-size: 13px;
  line-height: 1.7;
}
.ts-ai-options footer {
  border-top: 1px solid var(--tianshu-border-subtle);
  flex-wrap: wrap;
}
.ts-ai-options footer span {
  flex: 1;
}
.ts-ai-options .primary {
  background: var(--tianshu-brand-background);
  color: var(--tianshu-brand-foreground);
  border-color: transparent;
}
.ts-ai-options button:hover:not(.primary) {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
}
.ts-ai-options .danger {
  color: var(--tianshu-danger-text);
}
.ts-find {
  padding: 18px 22px 6px;
}
.ts-find input {
  box-sizing: border-box;
  width: 100%;
  height: 38px;
}
.ts-session-link-preview {
  display: block;
  box-sizing: border-box;
  width: calc(100% - 44px);
  height: 34px;
  margin: 4px 22px 8px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ts-result {
  padding: 5px 0;
}
.ts-result:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 3px;
  border-radius: 6px;
}
.ts-result button:first-child {
  flex: 1;
  display: grid;
  min-width: 0;
  justify-content: stretch;
  gap: 3px;
  text-align: left;
}
.ts-result strong,
.ts-result small {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
dialog.ts-ai-options.is-session-menu,
dialog.ts-delete-session {
  width: min(420px, 94vw);
  height: auto;
  min-height: 0;
}
.ts-session-actions,
.ts-delete-session p {
  margin: 20px 22px;
  display: grid;
  gap: 10px;
  overflow: auto;
  overflow-wrap: anywhere;
  line-height: 1.6;
}
.ts-session-actions input {
  min-width: 0;
  width: 100%;
  box-sizing: border-box;
}
.ts-delete-session footer {
  justify-content: flex-end;
}
.ts-delete-session footer .danger {
  background: var(--tianshu-danger-bg);
}
@media (max-width: 560px) {
  .ts-result time {
    display: none;
  }
}
@media (max-width: 480px) {
  .ts-ai-options header,
  .ts-ai-options footer,
  .ts-find {
    padding: 12px;
  }
  .ts-ai-options nav,
  .ts-pref-page,
  .ts-ai-results {
    margin-inline: 12px;
  }
  .ts-ai-options button {
    padding: 7px 6px;
    font-size: 13px;
  }
}
</style>
