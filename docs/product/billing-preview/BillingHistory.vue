<template>
  <ResourceWorkspaceDrawer v-model="visible" title="版本管理" size="min(960px, 100vw)" destroy-on-close>
    <div class="billing-history" v-if="visible">
      <div class="line history-heading">
        <strong>{{ title }}</strong>
        <el-tag v-if="latest" type="success">当前 V{{ latest.number }}</el-tag>
        <el-button link type="primary" v-if="openItem" @click="jump(openItem.id)"
          >{{ openItem.status }} · {{ openItem.id }}</el-button
        >
      </div>
      <el-radio-group
        v-if="choices.length > 1"
        class="history-choices"
        v-model="selectedChoice"
        aria-label="版本对象"
        @change="selectChoice"
      >
        <el-radio-button v-for="(entry, i) in choices" :key="entry.type" :value="i">{{
          entry.type
        }}</el-radio-button>
      </el-radio-group>
      <el-tabs v-model="tab">
        <el-tab-pane name="versions" label="版本与对比">
          <div class="history-tool line">
            <label
              >查看版本<el-select v-model="number" aria-label="查看版本" @change="setBaseline">
                <el-option v-for="v in versions" :key="v.number" :value="v.number" :label="label(v)" /> </el-select
            ></label>
            <label
              >对照基准<el-select v-model="base" aria-label="对照基准" clearable placeholder="仅看快照">
                <el-option
                  v-for="v in versions"
                  :key="v.number"
                  :value="v.number"
                  :label="label(v)"
                  :disabled="v.number === number"
                /> </el-select
            ></label>
            <el-button v-if="baseline" @click="swap">交换左右</el-button>
            <el-button v-if="current.requestId" @click="jump(current.requestId)">查看审批</el-button>
            <el-button v-if="current.number !== latest.number" type="primary" @click="restore"
              >恢复此版本</el-button
            >
          </div>
          <p class="muted">{{ current.summary }} · {{ current.actor }} · {{ current.time }}</p>
          <ChangeTable
            :before="baseline?.fields"
            :after="current.fields"
            :left="label(baseline)"
            :right="label(current)"
          />
          <div class="history-caption">发布历史</div>
          <el-table border :data="versions" show-overflow-tooltip>
            <el-table-column label="版本" width="104"
              ><template #default="{ row }">{{ label(row) }}</template></el-table-column
            >
            <el-table-column label="变更说明" prop="summary" min-width="185" />
            <el-table-column label="发布人" prop="actor" width="115" />
            <el-table-column label="发布时间" prop="time" width="165" />
            <el-table-column label="审批单号" width="115"
              ><template #default="{ row }"
                ><el-button v-if="row.requestId" link type="primary" @click="jump(row.requestId)">{{
                  row.requestId
                }}</el-button></template
              ></el-table-column
            >
            <el-table-column fixed="right" label="操作" width="164">
              <template #default="{ row }"
                ><el-button type="primary" link @click="preview(row)">预览</el-button>
                <el-button v-if="row.number !== latest.number" type="primary" link @click="compare(row)"
                  >对比</el-button
                >
                <el-button v-if="row.number !== latest.number" link type="primary" @click="restoreRow(row)"
                  >恢复</el-button
                ></template
              >
            </el-table-column>
          </el-table>
        </el-tab-pane>
        <el-tab-pane name="events" label="变更记录">
          <el-table :data="events" border show-overflow-tooltip empty-text="此配置尚未发生变更">
            <el-table-column label="时间" prop="time" width="165" />
            <el-table-column label="操作人" prop="actor" width="120" />
            <el-table-column label="操作" prop="action" width="150" />
            <el-table-column label="说明" prop="comment" min-width="190" />
            <el-table-column label="审批单号" fixed="right" width="120"
              ><template #default="{ row }"
                ><el-button link type="primary" @click="jump(row.requestId)">{{
                  row.requestId
                }}</el-button></template
              ></el-table-column
            >
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </div>
  </ResourceWorkspaceDrawer>
</template>
<script setup>
import { ref, computed } from 'vue'
import ResourceWorkspaceDrawer from '@/components/common/ResourceWorkspaceDrawer.vue'
import { resourceKey, fullName } from './model.mjs'
import ChangeTable from './ChangeTable.vue'
const props = defineProps({ state: Object })
const emit = defineEmits(['restore', 'approval'])
const choices = ref([]),
  selectedChoice = ref(0)
const visible = ref(false),
  key = ref(''),
  title = ref(''),
  kind = ref(''),
  tab = ref('versions'),
  number = ref(1),
  base = ref(null)
const versions = computed(() => props.state.versions[key.value] || [])
const latest = computed(() => versions.value[0])
const current = computed(() => versions.value.find((v) => v.number === number.value))
const baseline = computed(() => versions.value.find((v) => v.number === base.value))
const events = computed(() => props.state.events.filter((e) => e.key === key.value))
const openItem = computed(() =>
  props.state.reviews.find((item) => item.key === key.value && ['草稿', '待审批'].includes(item.status))
)
function label(v) {
  return v ? 'V' + v.number + (v === latest.value ? ' · 当前' : '') : ''
}
function setBaseline() {
  base.value = number.value === latest.value.number ? versions.value[1]?.number : null
}
function open(type, row, section = 'versions') {
  choices.value = [{ type, row }]
  if (type === '账户授权' && row.q) {
    const active = row.q.checks.find((c) => c.chosen)
    if (active) choices.value.push({ type: '调用策略', row: active })
    if (row.q.plan) choices.value.push({ type: '计价方案', row: row.q.plan })
  }
  selectedChoice.value = 0
  selectChoice(0)
  tab.value = section
  visible.value = true
}
function selectChoice(index) {
  const { type, row } = choices.value[index]
  key.value = resourceKey(type, row)
  kind.value = type
  title.value = type + ' · ' + fullName(row)
  number.value = latest.value.number
  setBaseline()
}
function preview(row) {
  number.value = row.number
  base.value = null
}
function compare(row) {
  number.value = latest.value.number
  base.value = row.number
}
function swap() {
  const n = number.value
  number.value = base.value
  base.value = n
}
function restore() {
  restoreRow(current.value)
}
function restoreRow(row) {
  visible.value = false
  emit('restore', kind.value, row)
}
function jump(id) {
  visible.value = false
  emit('approval', id)
}
defineExpose({ open })
</script>
<style scoped>
.billing-history {
  padding: 0 4px 12px;
  min-width: 0;
}
.history-heading {
  margin: 0 0 18px;
}
.history-choices {
  margin-bottom: 12px;
}
.history-heading strong,
.history-caption {
  font-size: 16px;
}
.history-caption {
  font-weight: 600;
  margin: 24px 0 12px;
}
.history-tool {
  margin: 4px 0 12px;
}
.history-tool label {
  display: flex;
  align-items: center;
  gap: 8px;
}
.history-tool .el-select {
  width: 148px;
}
.history-tool .el-button {
  margin: 0;
}
.billing-history :deep(.el-table .cell) {
  white-space: nowrap;
}
</style>
