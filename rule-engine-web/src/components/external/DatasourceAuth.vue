<template>
  <section class="auth-details" aria-label="数据源鉴权配置" :aria-busy="loading">
    <div v-if="loading" role="status">正在读取数据源鉴权配置…</div>
    <div v-else-if="failed" role="alert">
      无法读取数据源鉴权配置，请检查访问权限或对应修订是否可用。
      <el-button link type="primary" @click="load">重试</el-button>
    </div>
    <template v-else-if="source">
      <header>
        <strong>{{ source.datasourceName || '数据源 #' + source.datasourceId }}</strong>
        <code v-if="source.datasourceCode">{{ source.datasourceCode }}</code>
        <el-tag size="small" :type="differs('authType') ? 'warning' : 'primary'">{{ externalText('authType', source.authType) }}</el-tag>
        <span v-if="source.source === 'DEPENDENCY'">依赖快照 · v{{ source.versionNo }} · 修订 {{ source.revisionNo }}</span>
        <span v-else-if="version?.id" class="current">当前数据源配置 · 未取得依赖快照，仅供参考</span>
        <span v-else>当前数据源配置</span>
      </header>
      <div v-if="source.baseUrl" class="base-url" :class="{ different: differs('baseUrl') }">基础地址 <code>{{ publicUrl(source.baseUrl) }}</code></div>
      <div v-if="source.invalid" class="current">该修订的鉴权配置无法解析。</div>
      <div v-else-if="source.authType === 'NONE'">该数据源不附加鉴权信息。</div>
      <div v-else-if="source.configured === false" class="current">该数据源未保存鉴权参数。</div>
      <template v-else>
        <div v-for="group in groups" :key="group.name" class="auth-group">
          <h5>{{ group.name }}</h5>
          <dl>
            <div v-for="([name,value],index) in group.rows" :key="index" :class="{ different: differs(group.name + '/' + name) }">
              <dt>{{ name }}</dt><dd>{{ value }}</dd>
            </div>
          </dl>
        </div>
        <small>仅展示取值方式和配置状态，凭据、脚本和样例内容已隐藏。</small>
      </template>
    </template>
  </section>
</template>
<script setup>
import { computed, inject, ref, watch } from 'vue'
import { getDatasourceAuthPreview } from '@/api/datasource'
import { externalText, publicUrl } from '@/utils/externalPreview'

const props = defineProps({ api: { type: Object, required: true }, version: Object, other: Map })
const emit = defineEmits(['loaded'])
const fetchAuth = inject('datasourceAuthPreview', (id, params) => getDatasourceAuthPreview(id, params))
const source = ref(null)
const failed = ref(false)
const loading = ref(false)
let attempt = 0
async function load() {
  const current = ++attempt
  const id = String(props.api.datasourceId)
  const version = props.version
  const params = !version?.id ? {} : version.draftSnapshotJson != null || version.submittedSnapshotJson != null
    ? { requestId: version.id } : { apiVersionId: version.id }
  loading.value = true
  failed.value = false
  source.value = null
  try {
    const { data } = await fetchAuth(id, params)
    if (current !== attempt) return
    if (!data || String(data.datasourceId) !== id || !['CURRENT', 'DEPENDENCY'].includes(data.source)) {
      failed.value = true
      return
    }
    source.value = data
  } catch {
    if (current === attempt) failed.value = true
  } finally {
    if (current === attempt) loading.value = false
  }
}
watch(() => [props.api, props.version], load, { immediate: true })

const inputKinds = { LITERAL: '固定值（已保护）', REFERENCE: '字段引用', FUNCTION: '函数', PATH: '路径', OPERATION: '表达式',
  ACCESS: '取值表达式', CAST: '类型转换', ARRAY: '数组', PROTECTED: '已配置（值受保护）', EMPTY: '未配置' }
const names = { username: '用户名', password: '密码', token: 'Token', value: 'Key 取值',
  headers: '请求头', body: '请求体', scriptVariables: '脚本变量' }
function inputRow(input) {
  const [scope, ...path] = input.path.split('.')
  const name = [names[scope] || scope, path.join('.')].filter(Boolean).join(' · ')
  const types = { VARIABLE: '变量', CONSTANT: '常量', DATA_OBJECT: '对象字段', MODEL_OUTPUT: '模型输出' }
  const ref = input.kind === 'REFERENCE' && input.refId != null && input.refType
    ? ' · ' + (types[input.refType] || input.refType) + ' #' + input.refId : ''
  return [name, (inputKinds[input.kind] || '已保护') + ref]
}

const groups = computed(() => {
  const item = source.value
  if (!item || item.invalid || item.configured === false || item.authType === 'NONE') return []
  const token = ['OAUTH2','TOKEN_API'].includes(item.authType)
  const fields = (item.inputs || []).map(inputRow)
  const policy = ['缺失值处理', externalText('nullPolicy', item.nullPolicy || 'FAIL')]
  if (!token) {
    const rows = item.authType === 'API_KEY' ? [
      ['放置位置', item.location === 'QUERY' ? 'Query 参数' : '请求头'], ['Key 名称', item.name || '未配置'],
    ] : []
    if (item.authType === 'CUSTOM') rows.push(['自定义配置', item.configured ? '已配置（值受保护）' : '未配置'])
    return [{ name: '鉴权参数', rows: [...rows, ...fields, policy] }]
  }
  const header = item.tokenPlacement !== 'SCRIPT_ONLY'
  const extract = [
    ['Token 路径', item.tokenPath || '按默认路径提取'], ['有效期路径', item.expiresInPath || '使用缓存时间'],
    ['数据源缓存时间', item.tokenCacheSeconds == null ? '未配置' : item.tokenCacheSeconds + ' 秒'],
    ['接口缓存时间', props.api.tokenCacheSeconds > 0 ? props.api.tokenCacheSeconds + ' 秒（优先）' : '沿用数据源'],
    ['写入方式', header ? '写入请求头' : '仅供请求脚本使用'],
  ]
  if (header) extract.push(['请求头名称', item.tokenHeaderName ?? 'Authorization'], ['Token 前缀', item.tokenPrefix || '无前缀'])
  extract.push(['响应处理脚本', item.hasScript ? '已配置' : '未配置'], ['响应样例', item.hasSample ? '已配置' : '未配置'])
  return [
    { name: '令牌请求', rows: [
      ['Token 地址', publicUrl(item.tokenUrl) || '未配置'], ['请求方法', item.method || 'POST'],
      ['内容格式', item.contentType || 'application/json'], policy,
    ] },
    { name: '请求参数', rows: fields.length ? fields : [['请求头与请求体', '未配置']] },
    { name: '令牌提取与写入', rows: extract },
  ]
})
// 仅两侧都有确定的依赖修订时比较公开字段。当前配置不参与历史差异判断。
const comparable = computed(() => {
  if (source.value?.source !== 'DEPENDENCY' || source.value.invalid) return undefined
  const fields = new Map([['authType', source.value.authType], ['baseUrl', source.value.baseUrl]])
  for (const group of groups.value) {
    for (const [name,value] of group.rows) fields.set(group.name + '/' + name, value)
  }
  return fields
})
watch(comparable, fields => emit('loaded', fields))
function differs(key) {
  return props.other && comparable.value && props.other.get(key) !== comparable.value.get(key)
}
</script>

<style scoped>
.auth-details { container: inherited-auth / inline-size; margin-top: 10px; padding: 12px; background: var(--tianshu-bg-soft); border-radius: 4px; font-size: 13px; overflow-wrap: anywhere; }
header { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; }
header strong, dd { color: var(--tianshu-text-primary); }
header span, .base-url, small { font-size: 12px; }
.base-url, small { display: block; margin-top: 6px; }
.current { color: var(--tianshu-warning-text); }
.auth-group { margin: 12px 0; }
h5 { margin: 0 0 6px; font-size: 13px; font-weight: 600; color: var(--tianshu-primary-text); }
dl { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 1px; margin: 0; padding: 1px; background: var(--tianshu-border-subtle); }
dl > div { display: grid; grid-template-columns: minmax(112px,34%) minmax(0,1fr); gap: 8px; padding: 7px 10px; background: var(--tianshu-bg-surface); }
dt, dd { margin: 0; white-space: pre-wrap; }
.left .different { background: var(--tianshu-danger-bg); box-shadow: inset 3px 0 var(--tianshu-danger-border); }
.right .different { background: var(--tianshu-success-bg); box-shadow: inset 3px 0 var(--tianshu-success-border); }
@container inherited-auth (min-width: 731px) {
  dl > div:last-child:nth-child(odd) { grid-column: 1 / -1; grid-template-columns: minmax(112px, 16.7%) minmax(0,1fr); }
}
@container inherited-auth (max-width: 730px) { dl { grid-template-columns: minmax(0,1fr); } }
@container inherited-auth (max-width: 360px) { dl > div { grid-template-columns: minmax(0,1fr); gap: 2px; } }
</style>
