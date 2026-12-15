<template>
  <div class="step-content">
    <div class="step-line">
      <template v-if="!callback">
        <el-tag v-if="meta.requestMethod" size="small">{{ meta.requestMethod }}</el-tag>
        <code v-if="meta.endpointUrl">{{ meta.endpointUrl }}</code>
        <span v-if="meta.contentType">{{ meta.contentType }}</span>
        <span v-if="meta.apiConfigId != null">关联 API #{{ meta.apiConfigId }}</span>
      </template>
      <template v-else>回调地址 <code>{{ hook.url || '未配置' }}</code></template>
    </div>
    <div class="step-line">
      <span>鉴权方式</span>
      <template v-if="callback">
        <strong>回调签名</strong><code>{{ hook.signatureHeader || '未配置签名头' }}</code>
        <span>签名密钥 · {{ meta.credentialState || '受保护' }}</span>
      </template>
      <button v-else-if="sourceAuth" class="show-auth" type="button" :aria-expanded="expanded" @click="expanded = !expanded">
        沿用接口 · 继承数据源 {{ expanded ? '▴' : '▾' }}
      </button>
      <strong v-else>{{ authText }}</strong>
      <span v-if="!callback && !inherit && meta.credentialState">鉴权参数 · {{ meta.credentialState }}</span>
    </div>
    <datasource-auth v-if="sourceAuth && expanded" :api="pane.api" :version="pane.version" />
    <div class="step-line"><span>执行条件</span><external-condition v-if="hasCondition(meta.when)" :condition="meta.when" /><strong v-else>无条件执行</strong></div>

    <h5 v-if="request.length">请求字段</h5>
    <external-section v-if="request.length" :section="section(request)" :panes="[pane]" />
    <external-bodies :bodies="bodies" />

    <div v-if="pane.api.billingStep != null && String(pane.api.billingStep) === rows[0].path[1]" class="charge">
      <strong>本步计费条件</strong> 提交成功且原始响应 <code>{{ pane.api.billingFlagPath }}</code> 为布尔值 <code>true</code> 时计费一次
    </div>
    <h5>成功与异常判断</h5>
    <dl class="decisions">
      <div v-for="test in tests" :key="test.name">
        <dt>{{ test.name }}</dt>
        <dd><external-condition v-if="hasCondition(test.tree)" :condition="test.tree" /><span v-else>{{ test.empty }}</span></dd>
      </div>
    </dl>
    <template v-if="!callback">
      <h5>按条件处理响应</h5>
      <external-section v-if="response.length" :section="section(response, '按顺序采用首个匹配分支，未命中时保留响应体。')" :panes="[pane]" />
      <p v-else>{{ meta.apiConfigId ? '没有本步骤的响应分支，请核对关联 API 的配置。' : '未设置响应分支，保留响应体。' }}</p>
    </template>
    <external-backoff v-if="meta.type === 'HTTP' && inheritedRetry" :plan="inheritedRetry" />
    <template v-for="group in policies" :key="group.name">
      <h5>{{ group.name }}</h5>
      <external-backoff v-if="group.defaultPoll" :plan="group.defaultPoll" />
      <external-section :section="section(group.rows)" :panes="[pane]" />
    </template>
  </div>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import { externalText } from '@/utils/externalPreview'
import { hasCondition } from '@/utils/apiExecution'
import ExternalCondition from './ExternalCondition.vue'
import ExternalBodies from './ExternalBodies.vue'
import ExternalBackoff from './ExternalBackoff.vue'
import ExternalSection from './ExternalSection.vue'
import DatasourceAuth from './DatasourceAuth.vue'

const props = defineProps({ rows: Array, pane: Object })
const expanded = ref(false)
watch(() => props.rows, () => { expanded.value = false })
const section = (rows, note) => ({ key: rows.every(row => row.field.startsWith('retry')) ? 'retry' : 'step', right: { externalRows: rows, note } })
const meta = computed(() => Object.fromEntries(props.rows.filter(row => row.path.length === 3).map(row => [row.field, row.value])))
const hook = computed(() => Object.fromEntries(props.rows.filter(row => row.path[2] === 'callback').map(row => [row.field,row.value])))
const callback = computed(() => meta.value.type === 'CALLBACK')
const inherit = computed(() => meta.value.authMode === 'INHERIT' || (!meta.value.authMode && !meta.value.apiConfigId))
const sourceAuth = computed(() => inherit.value && props.pane.api.authMode === 'INHERIT' && /^[1-9]\d*$/.test(props.pane.api.datasourceId))
const authText = computed(() => {
  const step = meta.value
  if (inherit.value) return '沿用接口 · ' + externalText('authMode', props.pane.api.authMode)
  if (step.authMode === 'API') return '引用鉴权 API #' + (step.authApiConfigId ?? '未配置')
  if (!step.authMode && step.apiConfigId) return '沿用关联 API #' + step.apiConfigId
  return externalText('authMode', step.authMode)
})
const clean = row => ({ ...row, context: '' })
const request = computed(() => callback.value ? [] : props.rows.filter(row => row.path[2] === 'requestFields').map(clean))
const response = computed(() => props.rows.filter(row => row.path[2] === 'responseBranches' &&
  !['sortOrder','name'].includes(row.field) && row.value !== undefined && row.value !== '')
  .map(row => ({ ...row, context: row.context.slice(props.rows[0].context.length + 3) })))
const bodies = computed(() => {
  const step = meta.value
  const sample = response.value.find(row => row.field === 'sample')
  const list = []
  if (!callback.value) {
    const hasBody = request.value.some(row => ['JSON','FORM','FORM_DATA','BODY'].includes(row.value.location))
    list.push({ label: '请求体', value: step.requestSample, origin: '步骤样例',
      empty: hasBody ? '未保存样例，请按上方字段映射查看请求体。'
        : step.apiConfigId ? '未保存样例，请核对关联 API。' : '未配置请求体字段。' })
  }
  const direct = Object.hasOwn(step,'responseSample')
  list.push({ label: callback.value ? '回调响应体' : '响应体', value: direct ? step.responseSample : sample?.value,
    origin: direct ? '步骤样例' : sample?.context + ' · 样例', empty: '未保存响应样例。' })
  return list
})
const tests = computed(() => {
  if (callback.value) {
    const config = hook.value
    const match = (tree, value) => hasCondition(tree) ? tree
      : config.statusPath && value != null && value !== '' ? { path: config.statusPath, operator: '==', value } : null
    return [
      { name: '成功条件', tree: match(config.successCondition, config.successValue), empty: '未配置' },
      { name: '失败条件', tree: match(config.failureCondition, config.failureValue), empty: '未配置' },
      { name: '失败处理', empty: config.failureMode === 'CONTINUE' ? '继续等待回调' : '结束本次调用' },
    ]
  }
  const step = meta.value
  const tree = key => hasCondition(step[key + 'Tree']) ? step[key + 'Tree'] : step[key]
  const fallback = step.apiConfigId ? '未单独配置，请核对关联 API' : '未设置额外条件'
  return [
    { name: '异常条件', tree: tree('exceptionCondition'), empty: fallback },
    { name: '成功条件', tree: tree('successCondition'), empty: fallback },
    { name: '业务重试条件', tree: tree('retryCondition'), empty: step.apiConfigId ? fallback : '未配置' },
  ]
})
const handled = new Set(['@order','@credential','name','type','when','requestMethod','endpointUrl','contentType','apiConfigId','authMode',
  'authApiConfigId','requestFields','requestSample','responseSample','responseBranches','callback','poll',
  'exceptionCondition','successCondition','retryCondition','exceptionConditionTree','successConditionTree','retryConditionTree'])
const inheritedRetry = computed(() => {
  if (props.rows.some(row => row.backoff && !row.backoff.plan.poll)) return null
  const plan = props.rows.find(row => row.stepRetry)?.stepRetry
  return plan?.count === 0 ? null : plan
})
const policies = computed(() => {
  const groups = [
    { name: '轮询与终止', rows: [] }, { name: '重试策略', rows: [] }, { name: '其他设置', rows: [] },
  ]
  for (const row of props.rows) {
    const key = row.path[2]
    if (row.value == null || row.value === '' || key === 'authApiConfig') continue
    if (key === 'poll') {
      if (row.defaultPoll) groups[0].defaultPoll = row.defaultPoll
      if (row.field === 'failure' && !hasCondition(row.value)) continue
      const value = row.field === 'maxAttempts' && row.value === 0 ? '不限次数，受等待超时约束' : row.value
      groups[0].rows.push({ ...clean(row), value })
    } else if (!callback.value && key.startsWith('retry') && !handled.has(key)) groups[1].rows.push(clean(row))
    else if (!handled.has(key)) groups[2].rows.push(clean(row))
  }
  return groups.filter(group => group.rows.length)
})
</script>
<style scoped>
.step-content { padding: 12px 14px 16px; }
.step-line { display: flex; gap: 6px 12px; flex-wrap: wrap; align-items: center; margin-bottom: 8px; }
.step-line > span:not(.el-tag) { color: var(--tianshu-text-secondary); }
.show-auth { cursor: pointer; font: inherit; padding: 0; background: transparent; border: none; color: var(--tianshu-primary-text); }
.charge { margin-top: 10px; padding: 7px 12px; border-inline-start: 3px solid var(--tianshu-warning-border); background: var(--tianshu-warning-bg); }
.charge strong { margin-right: 8px; color: var(--tianshu-warning-text); }
h5 { font-size: 13px; margin: 14px 0 6px; }
.bodies { margin-top: 14px; }
p { margin: 0; background: var(--tianshu-bg-soft); padding: 9px 12px; border-radius: 4px; color: var(--tianshu-text-secondary); }
.decisions { margin: 0; border: 1px solid var(--tianshu-border-subtle); border-radius: 5px; }
.decisions > div { display: grid; grid-template-columns: minmax(132px,22%) minmax(0,1fr); }
.decisions > div + div { border-top: 1px solid var(--tianshu-border-subtle); }
dt,dd { margin: 0; padding: 7px 12px; align-content: center; }
dt { color: var(--tianshu-text-secondary); background: var(--tianshu-bg-soft); }
@container version-preview (max-width: 680px) { .decisions > div { grid-template-columns: minmax(0,1fr); } }
</style>
