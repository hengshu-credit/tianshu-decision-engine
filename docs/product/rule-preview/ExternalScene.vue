<template>
  <div class="external-scene">
    <div v-if="api && (configuration || mode === 'request' || mode === 'response')" class="scene-tools">
      <span>示例接口</span>
      <el-radio-group v-model="asyncMode" aria-label="示例接口">
        <el-radio-button :value="false">同步查询</el-radio-button>
        <el-radio-button :value="true">多步异步</el-radio-button>
      </el-radio-group>
    </div>
    <version-snapshot-panel v-if="configuration" :resource-type="type" :snapshot="current"
      :original="base" :comparing="mode !== 'preview'" original-label="v1 · 修订 3"
      :original-version="baseline" :modified-version="selected"
      :modified-label="mode === 'approval' ? '待审稿' : 'v2 · 修订 1'" />
    <external-exchange v-else-if="mode === 'request'" mode="preview" :data="asyncMode ? sample.asyncPreview : sample.preview" />
    <template v-else-if="mode === 'response'">
      <div class="scene-tools">
        <span>{{ asyncMode ? '响应步骤' : '响应样例' }}</span>
        <el-radio-group v-model="example">
          <el-radio-button v-for="(item,i) in examples" :key="item.id" :value="i">{{ item.name }}</el-radio-button>
        </el-radio-group>
      </div>
      <external-response :data="asyncMode ? sample.stepResponses[example] : example === 0 ? sample.response : sample.noData"
        :branches="asyncMode ? examples[example].responseBranches : examples" />
    </template>
    <template v-else-if="mode === 'replay'">
      <div v-if="api" class="scene-tools">
        <span>留存情况</span>
        <el-radio-group v-model="history" aria-label="留存情况">
          <el-radio-button v-for="(item,i) in sample.history" :key="i" :value="i">{{ item.label }}</el-radio-button>
        </el-radio-group>
      </div>
      <div class="scene-tools">模块追踪 ID <code>{{ record.traceId }}</code>
        <template v-if="record.callId">调用 ID <code>{{ record.callId }}</code></template>
      </div>
      <external-exchange mode="history" :data="record" />
      <external-call-trace v-if="api" :key="history" :steps="sample.history[history].steps" />
    </template>
    <template v-else-if="api">
      <external-exchange mode="invoke" :data="sample.invoke" />
      <external-call-trace :steps="sample.invoke.traceSteps" />
    </template>
    <external-exchange v-else mode="auth" :data="sample.auth" />
  </div>
</template>
<script setup>
import { computed, provide, ref, watch } from 'vue'
import VersionSnapshotPanel from '@/components/common/VersionSnapshotPanel.vue'
import ExternalExchange from '@/components/external/ExternalExchange.vue'
import ExternalResponse from '@/components/external/ExternalResponse.vue'
import ExternalCallTrace from '@/components/common/ExternalCallTrace.vue'

const props = defineProps({ sample: Object, type: String, mode: String })
const asyncMode = defineModel('asyncMode', { type: Boolean, default: false })
const history = ref(0)
const example = ref(0)
watch(asyncMode, () => { example.value = 0 })
const examples = computed(() => asyncMode.value ? props.sample.asyncConfig.executionConfig.steps : props.sample.after.executionConfig.responseBranches)
const api = computed(() => props.type === 'EXTERNAL_API')
const baseline = { id: '8' }
const selected = computed(() => props.mode === 'approval' ? { id: '901', draftSnapshotJson: '{}' } : { id: '9' })
provide('datasourceAuthPreview', async (id, params) => {
  const source = props.sample.inheritedAuth
  if (id !== source?.datasourceId) return { data: null }
  const data = params.apiVersionId === baseline.id
    ? { ...source, versionNo: 1, revisionNo: 3, tokenCacheSeconds: 1800, tokenUrl: '/v1/oauth/token' } : source
  return { data }
})
const configuration = computed(() => ['preview', 'approval', 'diff'].includes(props.mode))
const current = computed(() => asyncMode.value ? props.sample.asyncConfig : props.sample.after)
const base = computed(() => asyncMode.value ? props.sample.oldAsync : props.sample.before)
const record = computed(() => api.value ? props.sample.history[history.value].data : props.sample.authLog)
</script>
<style scoped>
.scene-tools { overflow-wrap: anywhere; }
.scene-tools code { color: var(--tianshu-primary-text); }
</style>
