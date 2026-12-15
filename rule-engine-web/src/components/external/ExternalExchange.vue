<template>
  <section class="external-exchange" :aria-label="title">
    <header>
      <strong>{{ title }}</strong>
      <el-tag v-if="preview && request.networkCalled === false" size="small" type="info">未发送</el-tag>
      <el-tag v-if="outcome" size="small" :type="outcome === '成功' ? 'success' : 'danger'">{{ outcome }}</el-tag>
      <span v-if="historical">仅查看已保存的记录，不重新请求外部服务</span>
      <span v-if="auth && result.message">{{ result.message }}</span>
    </header>
    <div v-if="facts.length" class="facts">
      <div v-for="fact in facts" :key="fact.label" :class="{ wide: fact.wide }">
        <span>{{ fact.label }}</span><b>{{ fact.text }}</b>
      </div>
    </div>
    <div v-if="preview" class="exchange-requests">
      <div v-for="step in requests" :key="step.id" class="request-step">
        <div class="request-line">
          <b v-if="step.name">{{ step.name }}</b>
          <el-tag v-if="step.method" size="small">{{ step.method }}</el-tag>
          <code v-if="step.url">{{ step.url }}</code>
          <span v-if="step.contentType">{{ step.contentType }}</span>
          <span v-if="step.sampleOnly">仅使用样例</span>
        </div>
        <div v-if="step.error" class="validation-error">{{ step.error }}</div>
        <dl v-if="step.fields.length">
          <div v-for="field in step.fields" :key="field.key">
            <dt><span>{{ field.location }}</span> <code>{{ field.name }}</code></dt>
            <dd>
              <preview-code-editor v-if="field.structured" :value="field.text" :label="field.location + ' · ' + field.name" />
              <template v-else>{{ field.text }}</template>
            </dd>
          </div>
        </dl>
      </div>
    </div>
    <p v-if="!facts.length && !requests.length && !outcome && !result.message">本条记录未保留可展示的调用信息。</p>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import { decodeObject, externalText, maskExternal, publicUrl } from '@/utils/externalPreview'

const props = defineProps({
  mode: { type: String, required: true },
  data: { type: [Object, String], required: true },
})
const request = computed(() => decodeObject(props.data) || {})
const historical = computed(() => props.mode === 'history')
const preview = computed(() => props.mode === 'preview')
const auth = computed(() => props.mode === 'auth' || request.value.actionType === 'AUTH_TEST')
const result = computed(() => {
  const raw = historical.value ? decodeObject(request.value.responseBody) : request.value
  return raw && typeof raw === 'object' && !Array.isArray(raw) ? raw : {}
})
const title = computed(() => {
  if (historical.value) return auth.value ? '鉴权记录回溯' : '调用记录回溯'
  if (preview.value) return '请求组装预览'
  return auth.value ? '鉴权结果' : '调用结果摘要'
})
const outcome = computed(() => {
  if (preview.value) return ''
  const value = request.value.success
  return [true, 1].includes(value) ? '成功' : [false, 0].includes(value) ? '失败' : ''
})

const cacheLabels = {
  HIT: '命中缓存', MISS: '未命中', STALE: '使用过期缓存', DISABLED: '未启用', COALESCED: '合并同一请求',
  REFRESH: '刷新缓存', BYPASS: '绕过缓存', CACHE_KEY_INCOMPLETE: '缓存键不完整，已跳过缓存',
}
const flag = value => [true,1].includes(value) ? '是' : [false,0].includes(value) ? '否' : undefined
const facts = computed(() => {
  if (preview.value) return []
  const row = request.value
  const data = result.value
  const status = historical.value ? {} : data.status || {}
  const facts = []
  function fact(label, value, unit = '') {
    if (value !== undefined && value !== null && value !== '' && typeof value !== 'object') {
      const text = externalText('', value) + unit
      facts.push({ label, text, wide: text.length > 28 })
    }
  }
  if (auth.value) {
    if (data.authType) fact('鉴权方式', externalText('authType', data.authType))
    fact('数据源编码', data.datasourceCode ?? row.targetCode)
    fact('令牌地址', publicUrl(data.tokenUrl ?? row.requestUrl))
    fact('取值路径', data.tokenPath)
    fact('有效期路径', data.expiresInPath)
    fact('令牌有效期', data.expiresInSeconds, ' 秒')
    fact('写入位置', data.configPreview?.location || data.configPreview?.header)
  }
  if (historical.value) {
    fact('调用时间', row.createTime)
    fact('记录版本', row.targetVersion)
    fact('调用方式', row.requestMethod)
    fact('是否请求供应商', flag(row.providerRequest))
    fact('请求成功', flag(row.requestSuccess))
    fact('响应缓存', cacheLabels[row.cacheStatus] || row.cacheStatus)
    fact('令牌缓存', cacheLabels[row.tokenCacheStatus] || row.tokenCacheStatus)
    fact('请求序号', row.attemptNo)
    fact('熔断状态', row.circuitState)
  }
  fact('HTTP 状态', row.responseStatus ?? (!historical.value || auth.value ? data.response?.httpStatus : undefined) ?? status.httpStatus)
  fact('耗时', row.costTimeMs, ' ms')
  fact('调用结果', status.outcome)
  fact('已发出请求', flag(status.requestIssued))
  fact('请求次数', status.attemptCount)
  fact('重试次数', status.retryCount)
  fact('是否计费', flag(status.billed))
  fact('是否熔断', flag(status.circuitOpen))
  return facts
})

function requestView(step, id) {
  const callback = step.type === 'CALLBACK'
  const message = callback ? step.callback || {} : step.request || step
  const fields = []
  for (const [key, location] of [['headers', '请求头'], ['query', '查询参数'], ['body', '请求体']]) {
    if (!Object.hasOwn(message, key)) continue
    const value = maskExternal(key === 'body' ? decodeObject(message[key]) : message[key])
    const pairs = value && typeof value === 'object' && !Array.isArray(value) ? Object.entries(value) : [['$', value]]
    for (const [name, raw] of pairs) {
      const text = typeof raw === 'object' || typeof raw === 'boolean' ? JSON.stringify(raw, null, 2) : externalText('', raw)
      fields.push({ key: key + '/' + name, name, text, location, structured: raw != null && typeof raw === 'object' })
    }
  }
  return { id, name: id ? (callback ? '等待回调 · ' : '请求步骤 · ') + id : '',
    method: message.method, url: publicUrl(message.url), contentType: message.contentType,
    fields, sampleOnly: step.sampleOnly, error: step.validationError }
}
const requests = computed(() => {
  if (!preview.value) return []
  const value = request.value
  if (value.steps && typeof value.steps === 'object') {
    return Object.entries(value.steps).filter(([, step]) => step && typeof step === 'object').map(([id, step]) => requestView(step, id))
  }
  const step = requestView(value, '')
  return step.method || step.url || step.fields.length || step.error ? [step] : []
})
</script>
<style scoped>
.external-exchange { container: exchange / inline-size; min-width: 0; max-width: 100%; padding: 12px; border: 1px solid var(--tianshu-border-subtle); border-radius: 6px; margin: 12px 0; color: var(--tianshu-text-primary); font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
header, .request-line { display: flex; align-items: center; gap: 6px 12px; flex-wrap: wrap; }
header > span:not(.el-tag), p, .request-line > span:not(.el-tag), .facts span, dt span { color: var(--tianshu-text-tertiary); }
.facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%,155px),1fr)); gap: 10px; padding-top: 12px; }
.facts > div { display: grid; gap: 4px; align-content: start; border-left: 2px solid var(--tianshu-info-border); padding-left: 10px; min-width: 0; }
@container exchange (min-width: 350px) { .facts .wide { grid-column: span 2; } }
.request-step { margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--tianshu-border-subtle); }
code { color: var(--tianshu-primary-text); }
dl { margin: 10px 0 0; }
dl > div { display: grid; grid-template-columns: minmax(150px, 32%) minmax(0,1fr); border: 1px solid var(--tianshu-border-subtle); }
dl > div + div { border-top: 0; }
dt, dd { padding: 6px 10px; }
dt { background: var(--tianshu-bg-soft); }
dt span { margin-right: 8px; }
dd { margin: 0; white-space: pre-wrap; min-width: 0; font: inherit; }
.validation-error { color: var(--tianshu-danger-text); margin-top: 6px; }
@container exchange (max-width: 480px) { dl > div { grid-template-columns: minmax(0,1fr); } }
</style>
