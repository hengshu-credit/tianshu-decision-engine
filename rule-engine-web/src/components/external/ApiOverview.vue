<template>
  <div class="api-overview external-identity" :class="{ paired: panes.length === 2 && panes.every(pane => pane.api) }">
    <div v-for="pane in panes" :key="pane.side" class="api-pane" :class="pane.side">
      <div class="version">
        <span>{{ pane.caption }}</span><strong>{{ pane.label }}</strong>
        <span v-if="pane.byline">{{ pane.byline }}</span>
      </div>
      <template v-if="pane.api">
        <div class="api-heading">
          <strong>{{ pane.api.name || pane.api.code || 'API 接口' }}</strong>
          <code v-if="pane.api.name && pane.api.code">{{ pane.api.code }}</code>
          <span v-if="pane.api.requestMode">{{ externalText('requestMode', pane.api.requestMode) }}</span>
          <span v-if="pane.api.status != null" class="status" :class="{ active: pane.api.status === 1 }">
            {{ externalText('status', pane.api.status) }}
          </span>
        </div>
        <div v-if="pane.api.method || pane.api.url || pane.api.contentType" class="endpoint">
          <el-tag v-if="pane.api.method" size="small">{{ pane.api.method }}</el-tag>
          <code>{{ pane.api.url }}</code>
          <span v-if="pane.api.contentType">{{ pane.api.contentType }}</span>
        </div>
        <div class="api-auth">
          <span v-if="pane.api.datasourceId != null">
            {{ pane.api.datasourceName || '数据源' }} <code v-if="pane.api.datasourceCode">{{ pane.api.datasourceCode }}</code>
            #{{ pane.api.datasourceId }}
          </span>
          <span>接口鉴权</span>
          <button v-if="pane.api.authMode === 'INHERIT' && validId(pane.api.datasourceId)" type="button"
            class="auth-toggle" :aria-controls="panelId + pane.side" :aria-expanded="!!opened[pane.side]"
            :title="opened[pane.side] ? '收起数据源鉴权配置' : '展开数据源鉴权配置'"
            :ref="element => triggers[pane.side] = element" @click="toggle(pane.side)">
            继承数据源
            <svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true"><path d="m3 6 5 5 5-5" fill="none" stroke="currentColor" stroke-width="1.6" /></svg>
          </button>
          <span v-else-if="pane.api.authMode === 'INHERIT'">继承数据源（缺少有效的数据源 ID）</span>
          <strong v-else>{{ externalText('authMode', pane.api.authMode) }}</strong>
          <span v-if="pane.api.tokenRefreshAheadSeconds != null">提前刷新 {{ pane.api.tokenRefreshAheadSeconds }} 秒</span>
          <button v-if="pane.api.billingMode" type="button" class="billing-link" title="查看计费规则和条件" @click="$emit('show-billing')">
            {{ billingModes[pane.api.billingMode][0] }}<template v-if="pane.api.unitPrice != null && pane.api.billingMode !== 'OFF'"> · {{ pane.api.unitPrice }} 元/次</template> ↘
          </button>
        </div>
        <div :id="panelId + pane.side">
          <datasource-auth v-if="opened[pane.side]" :api="pane.api" :version="pane.version"
            :other="loaded[pane.side === 'left' ? 'right' : 'left']" @loaded="loaded[pane.side] = $event" />
        </div>
      </template>
      <span v-else class="empty">此版本未配置接口</span>
      <p v-if="pane.note">{{ pane.note }}</p>
    </div>
  </div>
</template>

<script setup>
import { nextTick, ref, useId, watch } from 'vue'
import { billingModes, externalText } from '@/utils/externalPreview'
import DatasourceAuth from './DatasourceAuth.vue'

const props = defineProps({ panes: { type: Array, required: true } })
defineEmits(['show-billing'])
const panelId = useId()
const opened = ref({})
const loaded = ref({})
const triggers = {}
function toggle(side) {
  opened.value[side] = !opened.value[side]
  if (!opened.value[side]) delete loaded.value[side]
}
async function revealAuth(side) {
  if (!triggers[side]) return
  opened.value[side] = true
  await nextTick()
  triggers[side]?.focus({ preventScroll: true })
  triggers[side]?.scrollIntoView({ block: 'start' })
}
defineExpose({ revealAuth })
const validId = id => /^[1-9]\d*$/.test(String(id))
watch(() => props.panes, () => { opened.value = {}; loaded.value = {} })
</script>

<style scoped>
.api-overview { display: grid; grid-template-columns: minmax(0,1fr); gap: 12px; font-size: 13px; line-height: 1.6; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.paired { grid-template-columns: repeat(2,minmax(0,1fr)); }
.api-pane { min-width: 0; padding: 12px 16px; border: 1px solid var(--tianshu-border-subtle); border-radius: 6px; }
.version, .api-heading, .endpoint, .api-auth, .auth-toggle { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 12px; }
.version { margin-bottom: 6px; font-size: 12px; }
.version strong { color: var(--tianshu-primary-text); }
.api-heading strong, .api-heading code { font-size: 16px; color: var(--tianshu-text-primary); }
.api-heading code { color: var(--tianshu-text-secondary); }
.status { color: var(--tianshu-text-tertiary); }
.status.active { color: var(--tianshu-success-text); }
.status::before { content: ''; display: inline-block; width: 6px; height: 6px; margin-right: 5px; border-radius: 50%; background: currentColor; vertical-align: 2px; }
.endpoint { margin-top: 6px; }
.endpoint code { color: var(--tianshu-text-primary); }
.endpoint span:last-child, .empty { color: var(--tianshu-text-tertiary); }
.api-auth { padding-top: 10px; margin-top: 10px; border-top: 1px solid var(--tianshu-border-subtle); gap: 6px 10px; }
.billing-link { color: var(--tianshu-primary-text); background: none; font: inherit; cursor: pointer; margin-left: auto; padding: 4px 0; border: 0; overflow-wrap: anywhere; }
.billing-link:hover { text-decoration: underline; }
@container version-preview (max-width: 770px) { .billing-link { margin-left: 0; } }
.api-auth > span:first-child:not(:only-child) { margin-right: 8px; }
.auth-toggle { gap: 6px; border: 1px solid var(--el-color-primary-light-7); border-radius: 4px; background: var(--tianshu-primary-soft-bg); padding: 3px 8px; font: inherit; color: var(--tianshu-primary-text); cursor: pointer; scroll-margin-top: 32px; }
.auth-toggle[aria-expanded=true] svg { transform: rotate(180deg); }
.auth-toggle:hover, .auth-toggle[aria-expanded=true] { border-color: var(--el-color-primary); }
p { margin: 8px 0 0; white-space: pre-wrap; }
@container version-preview (min-width: 900px) {
  .api-overview:not(.paired) .version { float: right; max-width: 45%; justify-content: flex-end; margin-left: 12px; }
  .api-auth { clear: both; }
}
@container version-preview (max-width: 760px) {
  .paired { grid-template-columns: minmax(0,1fr); }
  .api-pane { padding: 10px; }
}
</style>
