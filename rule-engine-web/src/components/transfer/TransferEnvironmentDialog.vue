<template>
  <el-dialog v-model="visible" :title="exporting ? '配置敏感信息导出' : '配置目标环境凭据'"
    width="92vw" class="transfer-environment-dialog" append-to-body destroy-on-close
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" @closed="reset">
    <div class="environment-body" :inert="busy">
      <p class="hint">{{ exporting
        ? '默认不导出。选择“源值”将使用所选版本的已存内容，填写替代值只影响本次加密包。请分开传递口令和文件。'
        : '留空保留目标已有凭据。首次导入可使用包内值或填写新值，缺少必要凭据仅能保存草稿。重新配置将替换本轮选择。' }}</p>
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
            <el-input v-if="row.mode === 'edit'" v-model="row.value" :type="row.multiline ? 'textarea' : 'password'"
              :rows="3" :show-password="false" autocomplete="new-password" :aria-label="row.label + ' 新值'"
              :placeholder="row.json ? '填写完整 JSON 配置' : '填写' + row.label" class="secret-value" />
            <span v-else-if="row.mode === 'copy'">{{ exporting ? '加密写入配置包' : '解密后绑定' }}</span>
            <span v-else>{{ exporting ? '由目标环境配置' : row.configured ? '已有配置，保留' : '尚未绑定' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="其他" min-width="135">
          <template #default="{ row }">
            <span>{{ row.resource.destinationCode || (row.resource.sourceVersion ? 'v' + row.resource.sourceVersion : '—') }}</span>
            <div class="muted">{{ row.json ? 'JSON 配置' : row.multiline ? '支持多行' : '不回显原值' }}</div>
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
      <el-button type="primary" :loading="busy" @click="confirm">{{ exporting ? '加密并下载' : '应用到核对表' }}</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import request from '@/api/request'

const emit = defineEmits(['export', 'bind'])
const visible = ref(false), exporting = ref(false), busy = ref(false)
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
function open(resources, isExport = false) {
  reset()
  exporting.value = isExport
  rows.value = resources.flatMap(resource => (resource.credentialFields || []).map(name => {
    const source = !!resource.sourceConfigured?.includes(name)
    const json = name.endsWith('Config')
    return {
      id: (resource.rowId || resource.key) + '|' + name, resource, name, source, json,
      module: modules[resource.resourceType], label: labels[name] || '回调签名 · 步骤 ' + (Number(name.split('/')[3]) + 1),
      multiline: json || ['privateKey', 'knownHosts', 'sshPrivateKey'].includes(name),
      configured: resource.configuredPaths?.includes(name.startsWith('/') ? name : '/' + name),
      available: isExport ? source : !!resource.packageFields?.includes(name), mode: 'omit', value: '',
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
  const groups = new Map()
  for (const row of selected.value) {
    const r = row.resource
    if (row.mode === 'edit') {
      const message = r.resourceCode + ' · ' + row.label
      if (!row.value.trim()) { error.value = message + ' 需要填写新值'; return }
      if (row.json) {
        try {
          const parsed = JSON.parse(row.value)
          if (!parsed || typeof parsed !== 'object') throw new Error()
        } catch { error.value = message + ' 需要有效的 JSON 对象或数组'; return }
      }
    }
    const id = r.rowId || r.key
    if (!groups.has(id)) groups.set(id, { key: r.key, member: r.member || '', salt: r.credentialSalt, values: {}, usePackage: [] })
    const group = groups.get(id)
    if (row.mode === 'copy' && !exporting.value) group.usePackage.push(row.name)
    else group.values[row.name] = row.mode === 'copy' ? '' : row.value
  }
  busy.value = true
  try {
    if (exporting.value) {
      emit('export', { passphrase: password.value, rows: Object.fromEntries([...groups].map(([id, group]) => [id, group.values])) })
    } else {
      const tokens = groups.size ? (await request({ url: '/rule/transfer/environment/bind', method: 'post',
        data: { passphrase: requiresPassword.value ? password.value : '', rows: [...groups.values()] }, inlineError: true })).data : {}
      emit('bind', tokens)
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
