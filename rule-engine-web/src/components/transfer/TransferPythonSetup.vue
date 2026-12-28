<template>
  <section class="python-setup" :aria-label="'Python 环境 ' + definition.name">
    <div class="setup-title">
      <strong>{{ definition.name }} · Python {{ definition.pythonVersion }}</strong>
      <el-tag size="small" :type="selected ? 'success' : 'warning'">{{ state }}</el-tag>
    </div>
    <p>{{ destination }} · {{ definition.profile }} · {{ definition.dependencies?.length || 0 }} 项锁定依赖</p>
    <el-select v-if="definition.runtimeEnabled && definition.baseCompatible !== false"
      :model-value="selection.id || 'NEW'" filterable aria-label="目标 Python 环境" :disabled="disabled" @change="choose">
      <el-option v-for="item in candidates" :key="item.id" :value="item.id" :label="candidateLabel(item)" />
      <el-option v-if="selection.pending" :value="selection.pending.id"
        :label="'待发布 · ' + selection.pending.name + ' · ' + selection.pending.id.slice(0, 12)" />
      <el-option v-if="selection.id && !selected && !pending" disabled :value="selection.id" :label="'不可用 · ' + selection.id.slice(0, 12)" />
      <el-option value="NEW" label="在目标范围新建环境" :disabled="!canBuild" />
    </el-select>
    <p v-if="selected">复用{{ scopeLabel(selected) }}的已发布版本，不修改已有环境。{{ matchingLabel(selected) }}。</p>
    <details>
      <summary>核对环境定义及依赖清单</summary>
      <p>环境摘要 {{ definition.envDigest }}</p>
      <p>运行基座 {{ definition.baseProfileDigest }}</p>
      <p>直接依赖</p>
      <pre>{{ definition.requirements?.join('\n') || '无' }}</pre>
      <p>锁定版本</p>
      <pre>{{ definition.dependencies?.join('\n') || '无' }}</pre>
      <template v-if="definition.missing?.length">
        <p>最接近的目标环境仍缺少的版本</p>
        <pre>{{ definition.missing.join('\n') }}</pre>
      </template>
    </details>
    <p v-if="!definition.runtimeEnabled">请先启用目标 Python Runtime。</p>
    <p v-else-if="definition.baseCompatible === false">运行基座不匹配，请先部署匹配的解释器和运行基座。</p>
    <template v-else-if="pending">
      <p v-if="pending.approvalId">请在审批管理中核对申请 {{ pending.approvalId }}，通过后重新预检。</p>
      <p v-else>在{{ scopeLabel(pending) }}发布此版本后，请重新预检。{{ canPublish ? '' : '请联系有权限的管理员提交发布审批。' }}</p>
      <el-button v-if="canPublish && !pending.approvalId" size="small" :loading="publishing" :disabled="disabled" @click="publish">提交环境发布审批</el-button>
    </template>
    <p v-else-if="selection.id && !selected" role="alert">所选版本未发布或已不可用，请重新预检或选择其他版本。</p>
    <template v-else-if="!selection.id && canBuild">
      <p>在目标端按 Python {{ definition.pythonVersion }} 和全部锁定版本重建，校验通过后提交发布审批。断网时请提前登记所需 Wheel。填写新名称可创建独立版本。</p>
      <div class="actions">
        <el-input :model-value="selection.name" :disabled="disabled" maxlength="100" aria-label="新环境名称" placeholder="新环境名称"
          @update:model-value="selection = { ...selection, name: $event }" />
        <el-button :loading="building" :disabled="disabled || !selection.name.trim()" size="small" type="primary" @click="build">补齐依赖并构建</el-button>
      </div>
    </template>
    <p v-else-if="!selection.id">请联系有权限的管理员在目标范围构建并发布环境。</p>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <el-button link type="primary" :disabled="disabled" @click="$emit('recheck')">重新预检</el-button>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { buildPythonEnvironment, createPythonEnvironmentPublication, getPythonEnvironmentJob } from '@/api/pythonModel'
import { submitGovernanceRequest } from '@/api/governance'
import { hasPermission } from '@/security/permissionState'
import { matchesPythonBuild, pythonCandidates } from './transferPython'

const props = defineProps({ definition: { type: Object, required: true }, busy: Boolean })
const selection = defineModel({ type: Object, required: true })
defineEmits(['recheck'])
const building = ref(false)
const publishing = ref(false)
const message = ref('')
const error = ref('')
const disabled = computed(() => props.busy || building.value || publishing.value)
const candidates = computed(() => pythonCandidates(props.definition))
const selected = computed(() => candidates.value.find(item => item.id === selection.value.id))
const pending = computed(() => selection.value.pending?.id === selection.value.id ? selection.value.pending : null)
const scopeLabel = item => item.projectId ? '项目 #' + item.projectId : '全局环境'
const matchingLabel = item => item.exact ? '完全匹配' : '满足锁定依赖' + (item.extraCount ? '，另有 ' + item.extraCount + ' 项依赖' : '')
const candidateLabel = item => [item.name, scopeLabel(item), matchingLabel(item), item.id.slice(0, 12)].join(' · ')
const destination = computed(() => '目标' + scopeLabel(props.definition))
const canBuild = computed(() => hasPermission('model:python-code') && hasPermission('model:upload', { projectId: props.definition.projectId }))
const canPublish = computed(() => pending.value && hasPermission('model:python-code') && hasPermission({ allOf: ['model:edit', 'model:submit', 'approval:submit'], projectId: pending.value.projectId }))
const state = computed(() => {
  if (selected.value) return '已匹配发布版本'
  if (pending.value?.approvalId) return '已提交发布'
  if (pending.value) return '已有匹配环境，待复核发布'
  if (building.value) return '构建中'
  return '待补齐'
})
function choose(id) {
  if (disabled.value) return
  message.value = error.value = ''
  selection.value = { ...selection.value, id: id === 'NEW' ? '' : id }
}
let disposed = false
let timer
onBeforeUnmount(() => { disposed = true; clearTimeout(timer) })
async function follow(job) {
  if (disposed) return
  if (['RUNNING', 'PENDING'].includes(job?.state) && job.jobId) {
    message.value = '构建任务 ' + job.jobId + (job.state === 'PENDING' ? ' 正在排队' : ' 正在构建')
    timer = setTimeout(async () => {
      try { await follow((await getPythonEnvironmentJob(job.jobId, props.definition.projectId)).data) }
      catch (cause) { fail(cause) }
    }, 2000)
    return
  }
  const env = job?.environment
  if (job?.state !== 'READY' || !env?.id) throw new Error(job?.detail || '环境构建失败，请检查目标受管包源和离线 Wheel')
  if (!matchesPythonBuild(props.definition, env)) {
    throw new Error('构建结果与源环境的依赖、基座或目标范围不一致。请核对锁定版本，当前结果不能用于迁移。')
  }
  if (candidates.value.some(item => item.id === env.id)) throw new Error('已存在相同的发布版本，请更换新环境名称或直接选择该版本。')
  selection.value = { ...selection.value, id: env.id, pending: { id: env.id, name: env.name || selection.value.name, projectId: env.projectId ?? null } }
  message.value = '环境构建完成，基座与依赖核对通过。'
  building.value = false
}
function fail(cause) {
  building.value = false
  error.value = cause.message || '环境构建状态读取失败，请在 Python 环境管理中核对'
}
async function build() {
  if (disabled.value || disposed || selection.value.id || !canBuild.value) return
  const env = props.definition
  const name = selection.value.name.trim()
  if (!name || !env.runtimeEnabled || env.baseCompatible === false) return
  try {
    await ElMessageBox.confirm(`将在${destination.value}构建“${name}”，使用 Python ${env.pythonVersion} 和 ${env.dependencies.length} 项锁定依赖。目标端缺少指定版本时构建会失败。`, '补齐 Python 依赖', { confirmButtonText: '开始构建' })
  } catch { return }
  if (disposed || disabled.value || selection.value.id || env !== props.definition || !canBuild.value) return
  building.value = true
  message.value = error.value = ''
  try {
    await follow((await buildPythonEnvironment({ projectId: env.projectId || null, name,
      profile: env.profile, requirements: env.requirements, pythonVersion: env.pythonVersion,
      lockedDependencies: env.dependencies })).data)
  } catch (cause) { fail(cause) }
}
async function publish() {
  const version = pending.value
  if (!version || version.approvalId || disabled.value || !canPublish.value || disposed) return
  publishing.value = true
  message.value = error.value = ''
  try {
    const { data } = await createPythonEnvironmentPublication(version.id, version.projectId)
    if (data.status === 'EDITING') await submitGovernanceRequest(data.id, '发布迁移所需的 Python 环境', data.snapshotDigest)
    if (!disposed) selection.value = { ...selection.value, pending: { ...version, approvalId: data.id } }
  } catch (cause) { error.value = cause.message || '环境发布申请失败' }
  finally { publishing.value = false }
}
</script>

<style scoped>
.python-setup { margin: 12px 0; padding: 12px; border: 1px solid var(--el-border-color-light); border-radius: 8px; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.setup-title, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.setup-title strong { margin-right: auto; }
.actions .el-input { flex: 1 1 200px; min-width: 0; }
.python-setup > .el-button { margin: 8px 12px 0 0; }
p { margin: 6px 0; color: var(--el-text-color-secondary); }
summary { color: var(--el-color-primary); cursor: pointer; }
pre { max-height: 160px; overflow: auto; white-space: pre-wrap; margin: 4px 0; }
[role="alert"] { color: var(--el-color-danger); }
</style>
