<template>
  <section class="ts-plugin-manager" aria-label="dsh-market 插件市场">
    <div class="ts-plugin-toolbar">
      <div>
        <strong>dsh-market 插件市场</strong>
        <small>浏览社区插件目录。安装前会再次确认，并由当前 Harness profile 管理器执行。</small>
      </div>
      <button type="button" :disabled="marketLoading" @click="loadMarket(true)">
        <app-icon name="Refresh" />刷新
      </button>
    </div>
    <div class="ts-market-toolbar">
      <input v-model.trim="marketQuery" placeholder="搜索 dsh-market 插件" @keydown.enter="loadMarket(true)" />
      <select v-model="marketCategory" aria-label="插件分类" @change="loadMarket(true)">
        <option value="">全部分类</option>
        <option v-for="category in marketCategories" :key="category.id" :value="category.id">{{ category.label }}</option>
      </select>
      <button type="button" :disabled="marketLoading" @click="loadMarket(true)">搜索</button>
      <span v-if="marketTotal">共 {{ marketTotal }} 个结果</span>
    </div>
    <p v-if="marketError" class="ts-plugin-error" role="alert">{{ marketError }}</p>
    <p v-else-if="marketLoading && !marketPlugins.length" class="ts-plugin-empty">正在读取 dsh-market 目录…</p>
    <p v-else-if="!marketPlugins.length" class="ts-plugin-empty">没有匹配的插件。</p>
    <div v-else class="ts-plugin-list">
      <article v-for="plugin in marketPlugins" :key="plugin.name" class="ts-plugin-card ts-market-card">
        <header>
          <div>
            <strong>{{ plugin.title || plugin.name }}</strong>
            <small>{{ plugin.name }} · {{ plugin.version || '未标注版本' }} · {{ plugin.categoryLabel || '未分类' }}</small>
            <p>{{ plugin.description || '暂无插件说明' }}</p>
          </div>
          <button type="button" :disabled="busy || marketLoading || !model" @click="installMarket(plugin)">安装</button>
        </header>
        <small v-if="plugin.dshEngine">兼容 DSH {{ plugin.dshEngine }}</small>
        <small v-if="plugin.homepage"><a :href="plugin.homepage" target="_blank" rel="noreferrer">查看插件详情</a></small>
        <small v-if="!model" class="ts-plugin-readonly">安装前请先选择对话模型。</small>
      </article>
    </div>
    <small class="ts-plugin-note">目录来自 dsh-market 社区索引。第三方插件可能包含构建脚本，请只安装可信来源。</small>
  </section>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { aiPluginAction, aiPluginMarket } from '@/api/assistant'

const FALLBACK_MARKET_URLS = [
  'https://dshmarket.com/index.json',
  'https://cdn.jsdelivr.net/npm/dsh-plugin-catalog/index.json',
]
const props = defineProps({
  model: { type: String, default: '' },
  reasoningEffort: { type: String, default: '' },
  busy: { type: Boolean, default: false },
})
const marketQuery = ref('')
const marketCategory = ref('')
const marketCategories = ref([])
const marketPlugins = ref([])
const marketTotal = ref(0)
const marketLoading = ref(false)
const marketError = ref('')

function text(value, fallback = '') {
  if (value == null || value === '') return fallback
  if (typeof value !== 'object') return String(value)
  return text(value.zh, '') || text(value.en, '') || text(value.title, '') || fallback
}

function normalizeIndex(raw) {
  const categories = Object.entries(raw?.metadata?.categories || {}).map(([id, value]) => ({ id, label: text(value, id) }))
  const categoryMap = new Map(categories.map(item => [item.id, item.label]))
  const plugins = (Array.isArray(raw?.plugins) ? raw.plugins : []).map(item => {
    const version = Array.isArray(item.versions) ? item.versions[0] : null
    const source = version?.source || {}
    const repository = item.repository?.url || ''
    const sourceType = String(source.type || '').toLowerCase()
    return {
      name: text(item.name),
      title: text(item.title, text(item.name)),
      description: text(item.description),
      homepage: text(item.homepage),
      repository,
      category: text(item.metadata?.category),
      categoryLabel: categoryMap.get(text(item.metadata?.category)) || text(item.metadata?.category, '未分类'),
      version: text(version?.version),
      installSpec: sourceType === 'npm' ? text(item.name) : repository,
      dshEngine: text(version?.engines?.dsh),
    }
  }).filter(item => item.name && item.installSpec)
  return { categories, plugins, total: plugins.length, updated: text(raw?.updated) }
}

function filterMarket(snapshot) {
  const query = marketQuery.value.toLowerCase()
  const plugins = snapshot.plugins
    .filter(item => !marketCategory.value || item.category === marketCategory.value)
    .filter(item => !query || [item.name, item.title, item.description, item.categoryLabel, item.repository].join(' ').toLowerCase().includes(query))
  return { ...snapshot, plugins: plugins.slice(0, 24), total: plugins.length }
}

function applyMarket(snapshot) {
  const filtered = filterMarket(snapshot)
  marketCategories.value = filtered.categories
  marketPlugins.value = filtered.plugins
  marketTotal.value = filtered.total
}

async function loadFallbackMarket() {
  let lastError
  for (const url of FALLBACK_MARKET_URLS) {
    try {
      const response = await fetch(url, { headers: { Accept: 'application/json' } })
      if (!response.ok) throw Error('HTTP ' + response.status)
      return normalizeIndex(await response.json())
    } catch (failure) {
      lastError = failure
    }
  }
  throw lastError || Error('市场目录不可用')
}

async function loadMarket(refresh = false) {
  marketLoading.value = true
  marketError.value = ''
  try {
    const { data } = await aiPluginMarket({
      query: marketQuery.value || undefined,
      category: marketCategory.value || undefined,
      limit: 24,
      refresh: refresh || undefined,
    })
    marketCategories.value = Array.isArray(data?.categories) ? data.categories : []
    marketPlugins.value = Array.isArray(data?.plugins) ? data.plugins : []
    marketTotal.value = Number(data?.total || marketPlugins.value.length)
  } catch (primaryError) {
    try {
      applyMarket(await loadFallbackMarket())
    } catch (fallbackError) {
      marketError.value = primaryError?.message || fallbackError?.message || 'dsh-market 目录读取失败'
    }
  } finally {
    marketLoading.value = false
  }
}

async function installMarket(plugin) {
  if (!props.model) return ElMessage.info('请先选择对话模型')
  const target = plugin.installSpec || plugin.name || plugin.repository
  try {
    await ElMessageBox.confirm(
      `确认安装 ${plugin.title || plugin.name}？\n安装源：${target}`,
      '安装 dsh-market 插件',
      { confirmButtonText: '确认安装', cancelButtonText: '取消', type: 'warning' },
    )
    await aiPluginAction({
      model: props.model,
      reasoningEffort: props.reasoningEffort || undefined,
      permissionMode: 'danger-full-access',
      confirmed: true,
      action: 'install_bundle',
      target,
    })
    ElMessage.success('插件安装请求已提交，请按提示刷新或重启 Harness profile')
  } catch (failure) {
    if (!['cancel', 'close'].includes(failure)) ElMessage.error(failure?.message || '插件安装失败')
  }
}

onMounted(() => loadMarket())
</script>

<style scoped>
.ts-plugin-manager { display: flex; flex-direction: column; gap: 12px; min-height: 0; }
.ts-plugin-toolbar, .ts-plugin-card header { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
.ts-plugin-toolbar small, .ts-plugin-card small, .ts-plugin-note { display: block; color: var(--tianshu-text-secondary); margin-top: 4px; }
.ts-plugin-toolbar button { border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; background: var(--tianshu-bg-surface); padding: 6px 10px; cursor: pointer; }
.ts-plugin-card { border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; padding: 12px; }
.ts-plugin-card header > div { min-width: 0; flex: 1; }
.ts-plugin-card p { margin: 5px 0 0; line-height: 1.5; }
.ts-plugin-error { color: var(--tianshu-danger); }
.ts-plugin-empty, .ts-plugin-readonly { color: var(--tianshu-text-secondary); }
.ts-market-toolbar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.ts-market-toolbar input, .ts-market-toolbar select { min-width: 0; flex: 1 1 190px; border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; padding: 8px 10px; background: var(--tianshu-bg-surface); color: inherit; }
.ts-market-toolbar select { flex: 0 1 150px; }
.ts-market-toolbar button { border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; background: var(--tianshu-bg-surface); padding: 7px 12px; cursor: pointer; }
.ts-market-toolbar span { color: var(--tianshu-text-secondary); font-size: 12px; }
.ts-market-card header > button { flex: none; border: 1px solid var(--el-color-primary); border-radius: 8px; color: var(--tianshu-primary-text); background: var(--tianshu-primary-soft-bg); padding: 6px 11px; cursor: pointer; }
.ts-market-card a { color: var(--tianshu-primary-text); }
</style>
