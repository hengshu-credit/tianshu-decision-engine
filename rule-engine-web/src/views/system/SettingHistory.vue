<template>
  <el-table ref="table" :data="entries" border class="setting-history" row-key="id">
    <el-table-column v-if="!compact" prop="time" label="时间" width="184" />
    <el-table-column v-if="!compact" prop="username" label="操作人" min-width="110" />
    <el-table-column v-if="!compact" label="配置位置" width="145">
      <template #default="{ row }">
        <el-button v-if="row.tab" link type="primary" @click="$emit('locate', row.tab)">{{ row.location }}</el-button>
        <span v-else>{{ row.location }}</span>
        <span v-if="row.targetVersion" class="secondary">{{ row.targetVersion }}</span>
      </template>
    </el-table-column>
    <el-table-column label="变更内容" :min-width="compact ? 140 : 300">
      <template #default="{ row }">
        <div v-if="compact" class="location">
          <el-button v-if="row.tab" link type="primary" @click="$emit('locate', row.tab)">{{ row.location }}</el-button>
          <span v-else>{{ row.location }}</span>
          <span v-if="row.targetVersion" class="secondary">{{ row.targetVersion }}</span>
          <span class="result">{{ row.result }}</span>
        </div>
        <span>{{ row.operation }}</span>
        <span v-if="row.reference" class="secondary">{{ row.reference }}</span>
        <div v-if="row.fields.length" class="changes">
          <button v-for="field in row.fields" :key="field" type="button" :title="'定位到' + field"
                  @click="$emit('locate', row.tab, field)">{{ field }}</button>
          <span v-if="row.total" class="secondary">共 {{ row.total }} 项</span>
        </div>
        <span v-else-if="row.note" class="secondary">{{ row.note }}</span>
        <div v-if="compact" class="metadata">{{ row.time }} · {{ row.username || '—' }}</div>
      </template>
    </el-table-column>
    <el-table-column v-if="!compact" prop="result" label="结果" width="86" />
  </el-table>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'

const props = defineProps({ records: { type: Array, required: true } })
defineEmits(['locate'])

const table = ref(null)
const compact = ref(false)
let observer
let resizeFrame
onMounted(() => {
  if (typeof ResizeObserver === 'undefined') return
  observer = new ResizeObserver(([{ contentRect }]) => {
    cancelAnimationFrame(resizeFrame)
    if (!contentRect.width) return
    const narrow = contentRect.width < 825
    if (narrow !== compact.value) resizeFrame = requestAnimationFrame(() => { compact.value = narrow })
  })
  observer.observe(table.value.$el)
})
onBeforeUnmount(() => {
  observer?.disconnect()
  cancelAnimationFrame(resizeFrame)
})

const groups = new Map([
  ['1', ['brand', '基本信息']], ['2', ['mail', '通知邮箱']],
  ['3', ['access', '登录与安全']], ['4', ['codes', '对外结果码']],
])
const legacyActions = { SUBMIT: '提交审批', APPROVE: '审批', REJECT: '驳回审批', CANCEL: '撤销申请' }
const results = { SUCCESS: '成功', FAILED: '失败', DENIED: '拒绝' }

function entry(row) {
  const summary = row.changeSummary || ''
  const path = row.requestPath || ''
  const time = row.createTime ? String(row.createTime).replace('T', ' ').slice(0, 19) : '—'
  const item = { ...row, time, result: results[row.outcome] || row.outcome, location: row.targetName || '—', operation: summary || '—', fields: [] }
  // 内部通知沿用了基本信息的 ID，不属于配置表单。
  if (row.action === 'NOTIFY' || path.endsWith('/notifications')) return item
  const group = groups.get(String(row.targetId))
  if (!group) return item
  item.tab = group[0]
  item.location = group[1]
  if (path.endsWith('/mail/test')) item.operation = '发送测试邮件'
  else if (path.endsWith('/assets')) item.operation = '上传图片'
  else if (path.endsWith('/fonts')) item.operation = '上传字体文件'
  else if (summary.includes('系统配置「')) {
    item.operation = legacyActions[row.action] || (path.endsWith('/drafts') || path.endsWith('/draft') ? '保存草稿' : '保存配置')
    item.note = '历史记录未保存具体字段'
  } else {
    // 新摘要只含固定的操作、申请单号和字段标签。其他格式保留原文。
    const parts = summary.split(' · ')
    if (parts.length < 2 || !['保存配置', '保存草稿', '提交审批', '审批通过并生效', '审批未生效', '驳回审批', '撤销申请'].includes(parts[0])) return item
    item.operation = parts.shift()
    if (/^申请单 #\d+$/.test(parts[0])) item.reference = parts.shift()
    const detail = parts.join(' · ')
    if (detail === '无字段变化') item.note = detail
    else if (detail) {
      item.total = detail.match(/等 (\d+) 项$/)?.[1]
      item.fields = detail.replace(/等 \d+ 项$/, '').split('、')
    }
  }
  return item
}

const entries = computed(() => props.records.map(entry))
</script>

<style scoped>
.metadata, .secondary { color: var(--tianshu-text-secondary); font-size: 12px; }
.secondary { margin-left: 8px; }
.location { display: flex; align-items: center; flex-wrap: wrap; margin-bottom: 4px; }
.location .el-button { padding-left: 0; }
.result { margin-left: auto; }
.metadata { margin-top: 4px; overflow-wrap: anywhere; }
.changes { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 16px; margin-top: 4px; }
.changes button {
  background: none;
  color: var(--el-color-primary);
  cursor: pointer;
  font: inherit;
  text-align: left;
  padding: 0;
  border: none;
  white-space: normal;
  overflow-wrap: anywhere;
}
.changes button:hover, .changes button:focus-visible { text-decoration: underline; text-underline-offset: 3px; }
</style>
