<template>
  <section class="ts-plugin-manager" aria-label="Harness 插件管理">
    <div class="ts-plugin-toolbar">
      <div>
        <strong>DeepSeek Harness 插件</strong>
        <small>使用原生 profile 管理器，变更会影响当前账户的 AI profile。</small>
      </div>
      <button type="button" :disabled="loading || !model" @click="load">
        <app-icon name="Refresh" />刷新
      </button>
    </div>
    <p v-if="!model" class="ts-plugin-empty">请先选择对话模型。</p>
    <p v-else-if="error" class="ts-plugin-error" role="alert">{{ error }}</p>
    <p v-else-if="loading && !bundles.length" class="ts-plugin-empty">正在读取插件 profile…</p>
    <p v-else-if="!bundles.length" class="ts-plugin-empty">当前 profile 没有可展示的 bundle。</p>
    <div v-else class="ts-plugin-list">
      <article v-for="bundle in bundles" :key="bundle.name" class="ts-plugin-card">
        <header>
          <div>
            <strong>{{ bundle.meta?.title?.zh || bundle.meta?.title?.en || bundle.meta?.title || bundle.name }}</strong>
            <small>{{ bundle.version || '未安装' }} · {{ bundle.meta?.description?.zh || bundle.meta?.description?.en || bundle.description || 'Harness bundle' }}</small>
          </div>
          <div class="ts-plugin-actions">
            <button
              v-if="bundle.installed && bundle.removable"
              type="button"
              class="danger"
              :disabled="busy || loading"
              @click="removeBundle(bundle)"
            >移除</button>
            <button
              v-if="bundle.installed"
              type="button"
              :disabled="busy || loading || bundle.readOnlyReason"
              @click="toggleBundle(bundle)"
            >{{ bundle.enabled ? '停用' : '启用' }}</button>
          </div>
        </header>
        <small v-if="bundle.readOnlyReason" class="ts-plugin-readonly">{{ bundle.readOnlyReason }}</small>
        <div v-if="bundle.rows?.length" class="ts-plugin-rows">
          <div v-for="row in bundle.rows" :key="row.entryId || row.id" class="ts-plugin-row">
            <div>
              <b>{{ row.rowId || row.entryId }}</b>
              <small>{{ row.moduleName || row.name }} · {{ row.fiberPhase || '未加载' }}</small>
            </div>
            <button
              type="button"
              :disabled="busy || loading || !row.entryId || row.readOnlyReason || !bundle.enabled"
              @click="toggleRow(row)"
            >{{ row.enabled ? '停用' : '启用' }}</button>
          </div>
        </div>
      </article>
    </div>
    <div class="ts-plugin-install">
      <input v-model.trim="spec" :disabled="busy || loading || !model" placeholder="输入 bundle 包名、Git URL 或本地目录" />
      <button type="button" :disabled="busy || loading || !model || !spec" @click="installBundle">安装 bundle</button>
    </div>
    <small class="ts-plugin-note">安装包可能执行宿主构建脚本。脚本批准和版本豁免请通过助手对话明确确认。</small>
  </section>
</template>

<script setup>
import { onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { aiPluginAction, aiPlugins } from '@/api/assistant'

const props = defineProps({
  model: { type: String, default: '' },
  reasoningEffort: { type: String, default: '' },
  busy: { type: Boolean, default: false },
})
const bundles = ref([])
const loading = ref(false)
const error = ref('')
const spec = ref('')

async function load() {
  if (!props.model) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await aiPlugins(props.model, props.reasoningEffort)
    bundles.value = Array.isArray(data?.entries) ? data.entries : []
  } catch (failure) {
    error.value = failure?.message || '插件清单读取失败'
  } finally {
    loading.value = false
  }
}

async function confirm(title, message) {
  try {
    await ElMessageBox.confirm(message, title, { confirmButtonText: '确认', cancelButtonText: '取消', type: 'warning' })
    return true
  } catch {
    return false
  }
}

async function action(payload) {
  loading.value = true
  try {
    const { data } = await aiPluginAction({
      model: props.model,
      reasoningEffort: props.reasoningEffort || undefined,
      permissionMode: 'danger-full-access',
      confirmed: true,
      ...payload,
    })
    if (data?.nextStep) ElMessage.info(data.nextStep)
    await load()
    return data
  } catch (failure) {
    error.value = failure?.message || '插件操作失败'
    throw failure
  } finally {
    loading.value = false
  }
}

async function toggleBundle(bundle) {
  if (!(await confirm(bundle.enabled ? '停用插件 bundle' : '启用插件 bundle', `确认${bundle.enabled ? '停用' : '启用'} ${bundle.name}？`))) return
  await action({ action: 'set_bundle', target: bundle.name, enabled: !bundle.enabled })
}

async function toggleRow(row) {
  if (!(await confirm(row.enabled ? '停用插件条目' : '启用插件条目', `确认${row.enabled ? '停用' : '启用'} ${row.entryId}？`))) return
  await action({ action: 'set_plugin', target: row.entryId, enabled: !row.enabled })
}

async function installBundle() {
  if (!(await confirm('安装 Harness 插件', `确认安装 ${spec.value}？安装过程可能运行宿主构建脚本。`))) return
  await action({ action: 'install_bundle', target: spec.value })
  spec.value = ''
}

async function removeBundle(bundle) {
  if (!(await confirm('移除 Harness 插件', `确认移除 ${bundle.name}？`))) return
  await action({ action: 'remove_bundle', target: bundle.name })
}

watch(() => [props.model, props.reasoningEffort], load)
onMounted(load)
</script>

<style scoped>
.ts-plugin-manager { display: flex; flex-direction: column; gap: 12px; min-height: 0; }
.ts-plugin-toolbar, .ts-plugin-card header, .ts-plugin-row, .ts-plugin-install { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.ts-plugin-toolbar small, .ts-plugin-card small, .ts-plugin-note { display: block; color: var(--tianshu-text-secondary); margin-top: 4px; }
.ts-plugin-toolbar button, .ts-plugin-actions button, .ts-plugin-row button, .ts-plugin-install button { border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; background: var(--tianshu-bg-surface); padding: 6px 10px; cursor: pointer; }
.ts-plugin-actions, .ts-plugin-install { flex-wrap: wrap; }
.ts-plugin-card { border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; padding: 12px; }
.ts-plugin-rows { margin-top: 10px; border-top: 1px solid var(--tianshu-border-subtle); }
.ts-plugin-row { padding: 8px 0; border-bottom: 1px solid var(--tianshu-border-subtle); }
.ts-plugin-row:last-child { border-bottom: 0; }
.ts-plugin-row b { display: block; font-size: 12px; }
.ts-plugin-install input { flex: 1 1 260px; min-width: 0; border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; padding: 8px 10px; background: var(--tianshu-bg-surface); color: inherit; }
.ts-plugin-error { color: var(--tianshu-danger); }
.ts-plugin-empty, .ts-plugin-readonly { color: var(--tianshu-text-secondary); }
.danger { color: var(--tianshu-danger); }
</style>
