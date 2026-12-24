<template>
  <section v-if="checks.length" aria-label="目标环境复核">
    <h3>目标环境复核</h3>
    <el-table :data="checks" size="small">
      <el-table-column prop="resource" label="资源名称" min-width="140" />
      <el-table-column prop="type" label="资源类型" width="120" />
      <el-table-column prop="scope" label="目标范围" min-width="120" />
      <el-table-column prop="field" label="复核项" min-width="170" />
      <el-table-column prop="status" label="检测状态" width="110" />
      <el-table-column prop="message" label="核对依据" min-width="160" />
    </el-table>
  </section>
</template>

<script setup>
import { computed } from 'vue'
const props = defineProps({ resources: { type: Array, default: () => [] }, projectName: { type: String, default: '' } })
const types = { MODEL: '模型', VARIABLE: '变量', DATABASE: '数据库', SFTP: 'SFTP 数据源', EXTERNAL_DATASOURCE: '外数数据源', EXTERNAL_API: '外数 API', FUNCTION: '函数' }
const states = { BOUND: '已绑定', MISSING: '确认缺失', UNKNOWN: '无法检查' }
const fields = { '/password': '密码', '/privateKey': '私钥', '/knownHosts': '主机指纹', '/passphrase': '私钥口令',
  '/authConfig': '数据源鉴权', '/authApiConfig': '接口鉴权', '/headerConfig': '请求头', '/asyncCallbackConfig': '异步回调',
  '/sshPassword': 'SSH 密码', '/sshPrivateKey': 'SSH 私钥', '/sshPassphrase': 'SSH 私钥口令' }
const checks = computed(() => props.resources.filter(item => item.selectedAction !== 'SKIP').flatMap(item => {
  const scope = String(item.destinationProjectId) === '0' ? '全局'
    : item.destinationName || item.destinationCode || props.projectName || (item.destinationProjectId ? '项目 #' + item.destinationProjectId : '待确定')
  const rows = item.environmentChecks || (item.requiredEnvironmentFields || []).map(field => ({ field, status: 'UNKNOWN' }))
  return rows.map(row => ({ resource: item.resourceName || item.resourceCode || item.key, type: types[item.resourceType] || item.resourceType,
    scope, field: fields[row.field] || row.field, status: states[row.status] || states.UNKNOWN, message: row.message || '需在目标环境核对' }))
}))
</script>
