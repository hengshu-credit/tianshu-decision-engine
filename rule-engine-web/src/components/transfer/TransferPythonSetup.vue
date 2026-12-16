<template>
  <section class="python-setup" :aria-label="'Python 环境 ' + definition.name">
    <div class="setup-title">
      <strong>{{ definition.name }} · Python {{ definition.pythonVersion }}</strong>
      <el-tag size="small" :type="definition.active ? 'success' : 'warning'">{{ state }}</el-tag>
    </div>
    <p>{{ destination }} · {{ definition.profile }} · {{ definition.dependencies.length }} 项锁定依赖</p>
    <details>
      <summary>核对环境定义及依赖清单</summary>
      <p>环境摘要 {{ definition.envDigest }}</p>
      <p>运行基座 {{ definition.baseProfileDigest }}</p>
      <p>直接依赖</p>
      <pre>{{ definition.requirements.join('\n') || '无' }}</pre>
      <p>锁定版本</p>
      <pre>{{ definition.dependencies.join('\n') || '无' }}</pre>
      <template v-if="definition.missing?.length">
        <p>目标环境目录中未找到的版本</p>
        <pre>{{ definition.missing.join('\n') }}</pre>
      </template>
    </details>
    <template v-if="!definition.active">
      <p v-if="!definition.runtimeEnabled">请先启用目标 Python Runtime。</p>
      <p v-else-if="definition.baseCompatible === false">运行基座不匹配，请先部署匹配的解释器和运行基座。</p>
      <template v-else>
        <p v-if="!candidate">按源端模板和直接依赖在目标受管包源构建。仅使用目标环境配置的凭据。构建后须核对摘要并审批发布。</p>
        <p v-else>重新预检通过后可继续送审。新模型以草稿导入。</p>
        <div class="actions">
          <el-button v-if="!candidate && canBuild" :loading="building" :disabled="busy" size="small" type="primary" @click="build">补齐依赖并构建</el-button>
          <el-button v-if="candidate && canPublish && !requested" size="small" :loading="publishing" :disabled="busy" @click="publish">提交环境发布审批</el-button>
          <el-button v-if="candidate || requested" link type="primary" :disabled="busy || publishing" @click="$emit('recheck')">重新预检</el-button>
        </div>
      </template>
    </template>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { buildPythonEnvironment, createPythonEnvironmentPublication, getPythonEnvironmentJob } from '@/api/pythonModel'
import { submitGovernanceRequest } from '@/api/governance'
import { hasPermission } from '@/security/permissionState'

const props = defineProps({ definition: { type: Object, required: true }, busy: Boolean })
defineEmits(['recheck'])
const building = ref(false)
const publishing = ref(false)
const requested = ref(false)
const message = ref('')
const error = ref('')
const built = ref('')
const candidate = computed(() => built.value || props.definition.availableVersion)
const owner = computed(() => props.definition.availableVersion ? props.definition.availableOwner : props.definition.projectId)
const destination = computed(() => owner.value ? '目标项目 #' + owner.value : '目标全局环境')
const canBuild = computed(() => hasPermission('model:python-code') && hasPermission('model:upload', { projectId: owner.value }))
const canPublish = computed(() => hasPermission('model:python-code') && hasPermission({ allOf: ['model:edit', 'model:submit', 'approval:submit'], projectId: owner.value }))
const state = computed(() => {
  if (props.definition.active) return '已匹配发布版本'
  if (requested.value) return '已提交发布'
  if (candidate.value) return '已有匹配环境，待复核发布'
  if (building.value) return '构建中'
  return '待补齐'
})
let disposed = false
let timer
onBeforeUnmount(() => { disposed = true; clearTimeout(timer) })
async function follow(job) {
  if (disposed) return
  if (['RUNNING', 'PENDING'].includes(job?.state) && job.jobId) {
    message.value = '构建任务 ' + job.jobId + (job.state === 'PENDING' ? ' 正在排队' : ' 正在构建')
    timer = setTimeout(async () => {
      try { await follow((await getPythonEnvironmentJob(job.jobId, owner.value)).data) }
      catch (cause) { fail(cause) }
    }, 2000)
    return
  }
  const env = job?.environment
  if (job?.state !== 'READY' || !env?.id) throw new Error(job?.detail || '环境构建失败，请检查目标受管包源和离线 Wheel')
  if (env.envDigest !== props.definition.envDigest || env.baseProfileDigest !== props.definition.baseProfileDigest
    || String(env.projectId || '') !== String(owner.value || '')) {
    throw new Error('构建结果与源环境的摘要、基座或目标范围不一致。请核对锁定版本，当前结果不能用于迁移。')
  }
  built.value = env.id
  message.value = '环境构建完成，摘要核对通过。'
  building.value = false
}
function fail(cause) {
  building.value = false
  error.value = cause.message || '环境构建状态读取失败，请在 Python 环境管理中核对'
}
async function build() {
  if (building.value || disposed || !canBuild.value) return
  const env = props.definition
  try {
    await ElMessageBox.confirm('将在' + destination.value + '构建“' + env.name + '”，需要从目标受管包源获取依赖。请先核对来源和清单。', '补齐 Python 依赖', { confirmButtonText: '开始构建' })
  } catch { return }
  if (disposed || props.busy || building.value) return
  building.value = true
  message.value = error.value = ''
  try {
    await follow((await buildPythonEnvironment({ projectId: owner.value || null, name: env.name,
      profile: env.profile, requirements: env.requirements })).data)
  } catch (cause) { fail(cause) }
}
async function publish() {
  if (!candidate.value || publishing.value || !canPublish.value || disposed) return
  publishing.value = true
  error.value = ''
  try {
    const { data } = await createPythonEnvironmentPublication(candidate.value, owner.value)
    if (data.status === 'EDITING') await submitGovernanceRequest(data.id, '发布迁移所需的 Python 环境', data.snapshotDigest)
    requested.value = true
    message.value = '请在审批管理中核对申请 ' + data.id + '，通过后重新预检。'
  } catch (cause) { error.value = cause.message || '环境发布申请失败' }
  finally { publishing.value = false }
}
</script>

<style scoped>
.python-setup { margin: 12px 0; padding: 12px; border: 1px solid var(--el-border-color-light); border-radius: 8px; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.setup-title, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.setup-title strong { margin-right: auto; }
p { margin: 6px 0; color: var(--el-text-color-secondary); }
summary { color: var(--el-color-primary); cursor: pointer; }
pre { max-height: 160px; overflow: auto; white-space: pre-wrap; margin: 4px 0; }
[role="alert"] { color: var(--el-color-danger); }
</style>
