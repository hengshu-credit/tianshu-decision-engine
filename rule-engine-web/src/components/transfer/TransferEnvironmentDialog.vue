<template>
  <el-dialog v-model="visible" :title="exporting ? '配置敏感信息导出' : '配置目标环境凭据'"
    width="92vw" class="transfer-environment-dialog" append-to-body destroy-on-close
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" @closed="reset">
    <div class="environment-body" :inert="busy">
      <el-alert v-if="retry" type="warning" :title="reason" :closable="false" />
      <p class="hint">{{ exporting
        ? '默认不导出。选择“源值”将使用所选版本的已存内容，填写替代值只影响本次加密包。请分开传递口令和文件。'
        : '选择“沿用已填”可保留本轮已填字段。重新选择“包内值”可更正口令。缺少必要凭据时只能显式选择保存草稿。' }}</p>
      <div class="uiue-search-container uiue-filter-toolbar environment-filters">
        <el-input v-model="search" placeholder="搜索模块、名称、编码或字段" aria-label="搜索凭据" clearable />
        <el-checkbox v-model="onlyAvailable">{{ exporting ? '仅看已配置' : '仅看包内可用' }}</el-checkbox>
        <div class="batch">
          <el-button @click="chooseAvailable">{{ exporting ? '选用匹配项源值' : '选用匹配项包内值' }}</el-button>
          <el-button @click="clearMatched">重置匹配项</el-button>
        </div>
      </div>
      <el-table :data="pageRows" row-key="id" border height="min(44vh, 480px)" empty-text="没有匹配的凭据字段">
        <el-table-column label="模块" width="115" prop="module" />
        <el-table-column label="内容" min-width="168">
          <template #default="{ row }">
            <strong>{{ row.resource.resourceName || row.resource.resourceCode }}</strong>
            <div class="muted">{{ row.resource.resourceCode }} · {{ row.label }}</div>
          </template>
        </el-table-column>
        <el-table-column label="选项" width="146">
          <template #default="{ row }">
            <el-select v-model="row.mode" :aria-label="row.label + ' 处理选项'" @change="row.value = ''">
              <el-option v-if="row.filled" value="retain" label="沿用已填" />
              <el-option value="omit" :label="exporting ? '不导出' : '保留目标'" />
              <el-option value="copy" :label="exporting ? '源值' : '包内值'" :disabled="!row.available" />
              <el-option value="edit" :label="exporting ? '替代值' : '填写新值'" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="导出环境" width="142">
          <template #default="{ row }">
            <span>{{ row.resource.sourceProjectCode || row.resource.member || '所选资源' }}</span>
            <div class="muted">{{ row.source ? '已配置' : '未配置' }}{{ !exporting && row.available ? ' · 已加密' : '' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="目标环境" min-width="234">
          <template #default="{ row }">
            <div v-if="!exporting && row.resource.targetCode && row.resource.targetCode !== row.resource.resourceCode" class="muted">{{ row.resource.targetCode }}</div>
            <el-input v-if="row.mode === 'edit'" v-model="row.value" :type="row.multiline ? 'textarea' : 'password'"
              :rows="3" :show-password="false" autocomplete="new-password" :aria-label="row.label + ' 新值'"
              :placeholder="row.json ? '填写完整 JSON 配置' : '填写' + row.label" class="secret-value" />
            <span v-else-if="row.mode === 'retain'">已加密，继续使用</span>
            <span v-else-if="row.mode === 'copy'">{{ exporting ? '加密写入配置包' : '解密后绑定' }}</span>
            <span v-else>{{ exporting ? '由目标环境配置' : row.configured ? '已有配置，保留' : '尚未绑定' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="其他" min-width="135">
          <template #default="{ row }">
            <span>{{ row.resource.destinationCode || (row.resource.sourceVersion ? 'v' + row.resource.sourceVersion : '—') }}</span>
            <div class="muted">{{ row.json ? 'JSON 配置' : row.multiline ? '支持多行' : '不回显原值' }}</div>
            <div v-if="row.showMissing" class="missing">缺少{{ row.resource.credentialMissing.join('、') }}</div>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination v-model:current-page="page" layout="total, prev, pager, next" :page-size="30" :total="filtered.length" />
      <div v-if="requiresPassword" class="passphrase">
        <el-input v-model="password" type="password" autocomplete="new-password" aria-label="迁移口令"
          :placeholder="exporting ? '设置迁移口令，至少 12 个字符' : '输入导出时设置的迁移口令'" maxlength="256" />
        <el-input v-if="exporting" v-model="repeat" type="password" autocomplete="new-password"
          aria-label="确认迁移口令" placeholder="再次输入迁移口令" maxlength="256" />
      </div>
      <el-alert v-if="error" :closable="false" :title="error" type="error" />
    </div>
    <template #footer>
      <span class="summary">已选 {{ selected.length }} 个字段</span>
      <el-button :disabled="busy" @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="busy" @click="confirm">{{ exporting ? '加密并下载' : retry ? '补填并重新提交' : '应用到核对表' }}</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import request from '@/api/request'

const emit = defineEmits(['export', 'bind'])
const visible = ref(false), exporting = ref(false), busy = ref(false)
const retry = ref(false), reason = ref('')
const rows = ref([]), search = ref(''), onlyAvailable = ref(false), page = ref(1)
const password = ref(''), repeat = ref(''), error = ref('')
const modules = { DATABASE: '数据库', SFTP: 'SFTP', EXTERNAL_DATASOURCE: '外数数据源', EXTERNAL_API: '外数接口' }
const labels = { password: '密码', privateKey: '私钥', passphrase: '私钥口令', knownHosts: '主机指纹',
  sshPassword: 'SSH 密码', sshPrivateKey: 'SSH 私钥', sshPassphrase: 'SSH 私钥口令',
  authConfig: '数据源鉴权', authApiConfig: '接口鉴权', headerConfig: '请求头', asyncCallbackConfig: '异步回调' }
const filtered = computed(() => rows.value.filter(row => (!onlyAvailable.value || row.available) &&
  [row.module, row.label, row.resource.resourceCode, row.resource.resourceName, row.name].join(' ').toLowerCase().includes(search.value.trim().toLowerCase())))
const pageRows = computed(() => filtered.value.slice((page.value - 1) * 30, page.value * 30))
const selected = computed(() => rows.value.filter(row => row.mode !== 'omit'))
const requiresPassword = computed(() => exporting.value || selected.value.some(row => row.mode === 'copy'))
watch([search, onlyAvailable], () => { page.value = 1 })

function reset() {
  rows.value = []
  password.value = repeat.value = error.value = search.value = ''
  onlyAvailable.value = false
  page.value = 1
}
function open(resources, isExport = false, resubmit = false, message = '') {
  reset()
  retry.value = resubmit
  reason.value = message
  exporting.value = isExport
  rows.value = resources.flatMap(resource => (resource.credentialFields || []).map(name => {
    const source = !!resource.sourceConfigured?.includes(name)
    const json = name.endsWith('Config')
    const filled = !!resource.previous && resource.filled?.includes(name)
    return {
      id: (resource.rowId || resource.key) + '|' + name, resource, name, source, json,
      showMissing: resubmit && resources.length > 1 && resource.credentialMissing?.length && name === resource.credentialFields[0],
      module: modules[resource.resourceType], label: labels[name] || '回调签名 · 步骤 ' + (Number(name.split('/')[3]) + 1),
      multiline: json || ['privateKey', 'knownHosts', 'sshPrivateKey'].includes(name),
      configured: resource.configuredPaths?.includes(name.startsWith('/') ? name : '/' + name),
      available: isExport ? source : !!resource.packageFields?.includes(name), filled, mode: filled ? 'retain' : 'omit', value: '',
    }
  }))
  visible.value = true
}
function chooseAvailable() {
  for (const row of filtered.value) if (row.available && row.mode === 'omit') row.mode = 'copy'
}
function clearMatched() {
  for (const row of filtered.value) { row.mode = 'omit'; row.value = '' }
}
async function confirm() {
  if (busy.value) return
  error.value = ''
  if (exporting.value && !selected.value.length) { error.value = '请选择要加密导出的字段'; return }
  if (requiresPassword.value && (!password.value.trim() || password.value.length < 12)) { error.value = '迁移口令至少需要 12 个字符'; return }
  if (exporting.value && password.value !== repeat.value) { error.value = '两次输入的迁移口令不一致'; return }
  if (retry.value) {
    const edited = new Set(selected.value.filter(row => row.mode !== 'retain').map(row => row.resource.rowId))
    const missing = rows.value.find(row => !edited.has(row.resource.rowId))
    if (missing) {
      error.value = missing.resource.resourceCode + ' 请填写缺少的凭据或重新选择包内值'
      return
    }
  }
  const groups = new Map()
  for (const row of selected.value) {
    const r = row.resource
    if (row.mode === 'edit') {
      const message = r.resourceCode + ' · ' + row.label
      if (!row.value.trim()) { error.value = message + ' 需要填写新值'; return }
      if (row.json) {
        try {
          const parsed = JSON.parse(row.value)
          if (!parsed || typeof parsed !== 'object' || !Object.keys(parsed).length || (Array.isArray(parsed) && row.name !== 'headerConfig')) throw new Error()
        } catch { error.value = message + ' 需要有效的 JSON 对象或数组'; return }
      }
    }
    const id = r.rowId || r.key
    if (!groups.has(id)) groups.set(id, { key: r.key, member: r.member || '', salt: r.credentialSalt,
      previous: r.previous, retain: [], values: {}, usePackage: [] })
    const group = groups.get(id)
    if (row.mode === 'retain') group.retain.push(row.name)
    else if (row.mode === 'copy' && !exporting.value) group.usePackage.push(row.name)
    else group.values[row.name] = row.mode === 'copy' ? '' : row.value
  }
  busy.value = true
  try {
    if (exporting.value) {
      emit('export', { passphrase: password.value, rows: Object.fromEntries([...groups].map(([id, group]) => [id, group.values])) })
    } else {
      const originals = new Map(rows.value.map(row => [row.resource.rowId, row.resource.filled?.length]))
      const unchanged = ([id, group]) => !group.usePackage.length && !Object.keys(group.values).length &&
        group.retain.length === originals.get(id)
      const changes = [...groups].filter(entry => !unchanged(entry)).map(([, group]) => group)
      const tokens = changes.length ? (await request({ url: '/rule/transfer/environment/bind', method: 'post',
        data: { passphrase: requiresPassword.value ? password.value : '', rows: changes }, inlineError: true })).data : {}
      for (const [id, group] of [...groups].filter(unchanged)) tokens[id] = group.previous
      const fields = Object.fromEntries([...groups].map(([id, group]) => [id, [...group.retain, ...group.usePackage, ...Object.keys(group.values)]]))
      emit('bind', tokens, fields, retry.value)
    }
    visible.value = false
    password.value = repeat.value = ''
    rows.value = []
  } catch (failure) { error.value = failure.message || '配置失败，请重试' }
  finally { busy.value = false }
}
defineExpose({ open })
</script>

<style scoped>
.environment-body { display: grid; gap: 16px; min-width: 0; }
.missing { font-size: 12px; color: var(--el-color-warning); overflow-wrap: anywhere; }
.hint, .muted, .summary { color: var(--el-text-color-secondary); font-size: 13px; line-height: 1.6; }
.hint { margin: 0; }
.environment-filters, .batch, .passphrase { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.environment-filters .el-input { max-width: 300px; }
.batch { margin-left: auto; }
.batch .el-button { margin: 0; }
.passphrase .el-input { max-width: 360px; flex: 1 1 240px; }
.summary { margin-right: 16px; }
.secret-value :deep(textarea) { -webkit-text-security: disc; }
.environment-body > * { min-width: 0; }
</style>
