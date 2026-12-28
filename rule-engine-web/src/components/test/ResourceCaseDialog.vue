<template>
  <el-dialog v-model="visible" :title="title" width="min(1040px, 95vw)" append-to-body destroy-on-close
    :close-on-click-modal="false" :before-close="close" class="resource-case-dialog">
    <el-form label-position="top" :disabled="saving" @submit.prevent>
      <div v-if="!fixedOwner" class="case-picker">
        <el-form-item label="用例类型">
          <el-select :model-value="type" aria-label="用例类型" @change="switchType">
            <el-option v-for="kind in kinds" :key="kind" :value="kind" :label="caseKinds[kind]" />
          </el-select>
        </el-form-item>
        <el-form-item :label="'所属' + caseKinds[type]" required>
          <remote-filter-select :key="type" :value="owner?.ownerId" :fetch-options="owners" :selected-option="owner"
            option-value-key="ownerId" option-label-key="displayName" :aria-label="'所属' + caseKinds[type]"
            :is-option-disabled="item => !canEditCase(item)" placeholder="按资源名称或编码搜索" @change="choose" />
        </el-form-item>
      </div>
      <div v-if="owner" class="case-owner">
        <el-tag size="small">{{ caseKinds[type] }}</el-tag>
        <strong>{{ owner.resourceName }}</strong><code>{{ owner.code }}</code>
        <span>{{ caseScope(owner) }}</span><span>资源 ID {{ owner.ownerId }}</span>
        <el-tag v-if="!editable" type="info" size="small">只读</el-tag>
      </div>
    </el-form>
    <api-scenario-panel v-if="owner && type === 'RULE'" :key="owner.ownerId" :read-only="!editable"
      :rule="{ ...owner, id: owner.ownerId, ruleName: owner.resourceName, ruleCode: owner.code }"
      :initial-scenario-id="caseId" @saved="emit('changed')" @deleted="emit('changed')" />
    <el-form v-else-if="owner" label-position="top" :disabled="!editable || saving" @submit.prevent>
      <div class="case-fields">
        <el-form-item label="用例名称" required>
          <el-input v-model="draft.name" maxlength="128" aria-label="用例名称" placeholder="例如 低收入申请" />
        </el-form-item>
        <el-form-item label="用例编码" required>
          <el-input v-model="draft.code" maxlength="64" aria-label="用例编码" placeholder="在所属资源内唯一" />
        </el-form-item>
        <el-form-item v-if="type === 'VARIABLE' && (owner.projectId || draft.contextDefinitionId)" label="统计上下文规则">
          <remote-filter-select :key="owner.ownerId" v-model:value="draft.contextDefinitionId" :fetch-options="contextRules"
            :selected-option="contextRule" option-value-key="ownerId" option-label-key="displayName"
            aria-label="统计上下文规则" placeholder="可选，仅限同项目规则" />
        </el-form-item>
      </div>
      <div class="case-editors" :key="type + ':' + owner.ownerId">
        <section>
          <h4>输入参数</h4>
          <code-input v-model="draft.paramsJson" label="用例输入 JSON" :height="252" />
          <div v-if="inputError" class="case-error" role="alert">{{ inputError }}</div>
          <div v-else class="case-help">使用 JSON 对象传入参数，字段名区分大小写。</div>
        </section>
        <section>
          <h4>预期断言
            <el-button v-if="outcomeCheck" :disabled="draft.paramsJson !== outcomeInput || draft.contextDefinitionId !== outcomeContext"
              type="primary" link size="small" @click="useOutcome">采用本次输出</el-button>
          </h4>
          <code-input v-model="draft.expectedJson" label="预期断言 JSON" :height="252" />
          <div v-if="checkError" class="case-error" role="alert">{{ checkError }}</div>
          <div v-else class="case-help">全部断言满足时用例通过。path 按层填写字段名或数组下标。</div>
          <details class="case-help">
            <summary>断言写法</summary>
            <div><code>eq</code> 等于指定值，可填对象、数组或 null。</div>
            <div><code>between</code> 数值区间，<code>value: [0, 100]</code> 包含上下界。</div>
            <div><code>reportPath</code> 校验征信报告路径，无需 value。</div>
          </details>
        </section>
      </div>
    </el-form>
    <template #footer>
      <el-button :disabled="saving" @click="close()">{{ editable && type !== 'RULE' ? '取消' : '关闭' }}</el-button>
      <el-button v-if="editable && type !== 'RULE'" type="primary" :loading="saving"
        :disabled="!!inputError || !!checkError" @click="save">保存用例</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, onBeforeUnmount, onDeactivated } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getResourceCase, saveResourceCase, deleteResourceCase, testCatalog } from '@/api/testData'
import { canEditCase, caseKinds, caseScope, parseCaseInput, parseCaseChecks } from '@/utils/resourceTestCases'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { formatJsonText } from '@/utils/formatJsonText'
import CodeInput from '@/components/common/CodeInput.vue'
import ApiScenarioPanel from '@/components/rule/ApiScenarioPanel.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'

defineProps({ kinds: { type: Array, default: () => [] } })
const emit = defineEmits(['changed'])
const visible = ref(false), saving = ref(false), fixedOwner = ref(false)
const owner = ref(null), type = ref(''), caseId = ref(null), contextRule = ref(null)
const draft = ref({}), baseline = ref('')
const outcomeCheck = ref('')
const outcomeInput = ref(''), outcomeContext = ref(null)
const editable = computed(() => canEditCase(owner.value))
const title = computed(() => {
  if (type.value === 'RULE' && owner.value) return '规则测试用例'
  if (!caseId.value) return '新增测试用例'
  return editable.value ? '编辑测试用例' : '测试用例详情'
})
const dirty = computed(() => owner.value && type.value !== 'RULE' && JSON.stringify(draft.value) !== baseline.value)
function validate(parse, value) {
  try { parse(value); return '' } catch (e) { return e.message }
}
const inputError = computed(() => validate(parseCaseInput, draft.value.paramsJson))
const checkError = computed(() => validate(parseCaseChecks, draft.value.expectedJson))
let session = 0
let filter = {}
const candidates = new Map()
async function choices(kind, { query, pageNum }, scope) {
  const { data } = await testCatalog(kind, { ...scope, cases: false, keyword: query, page: pageNum })
  return { ...data, records: data.records.map(row => ({
    ...row, type: kind, displayName: row.resourceName + ' (' + row.code + ') · ' + caseScope(row),
  })) }
}
async function owners(params) {
  const ticket = session
  const data = await choices(type.value, params, filter)
  if (ticket !== session) return { records: [], total: 0 }
  for (const row of data.records) candidates.set(String(row.ownerId), row)
  return data
}
function contextRules(params) {
  if (!owner.value?.projectId) return { records: [], total: 0 }
  return choices('RULE', params, { scope: 'PROJECT', projectId: owner.value.projectId })
}
function pretty(text) {
  try { return formatJsonText(text) } catch { return text }
}
function useOutcome() {
  draft.value.expectedJson = outcomeCheck.value
}
function initialize(row, details, copy = false) {
  owner.value = row
  contextRule.value = null
  if (!row || row.type === 'RULE') return
  const root = row.type === 'API' ? 'body' : 'output'
  outcomeCheck.value = ''
  if (details?.outcome) {
    try {
      const result = typeof details.outcome === 'string' ? parseExactJson(details.outcome) : details.outcome
      if (result?.success !== false && result?.[root] !== undefined) {
        outcomeCheck.value = stringifyExactJson([{ path: [root], op: 'eq', value: result[root] }], 2)
      }
    } catch { /* 无法无损提取时保留手工断言。 */ }
  }
  const { name = '', code = '', paramsJson = '{}', expectedJson, contextDefinitionId, contextRuleName, contextRuleCode, versionToken } = details || {}
  if (contextDefinitionId) {
    contextRule.value = { ownerId: contextDefinitionId, displayName: contextRuleName
      ? contextRuleName + ' (' + contextRuleCode + ')' : '规则 #' + contextDefinitionId }
  }
  draft.value = {
    name: copy ? name + ' - 副本' : name, code: copy ? '' : code,
    paramsJson: pretty(paramsJson),
    expectedJson: expectedJson == null ? stringifyExactJson([{ path: [root], op: 'eq', value: true }], 2) : pretty(expectedJson),
    contextDefinitionId: row.type === 'VARIABLE' ? contextDefinitionId ?? null : null,
    versionToken: copy ? undefined : versionToken,
  }
  outcomeInput.value = draft.value.paramsJson
  outcomeContext.value = draft.value.contextDefinitionId
  baseline.value = JSON.stringify(draft.value)
}
async function discard() {
  if (saving.value) return false
  if (!dirty.value) return true
  return ElMessageBox.confirm('当前用例的修改尚未保存，确定放弃修改？', '未保存提醒',
    { confirmButtonText: '放弃修改', cancelButtonText: '继续编辑', type: 'warning' }).then(() => true, () => false)
}
async function switchType(kind) {
  if (kind === type.value || !await discard()) return
  session++
  type.value = kind
  candidates.clear()
  owner.value = null
}
async function choose(id) {
  const next = candidates.get(String(id))
  if ((id && !canEditCase(next)) || !await discard()) return
  initialize(next || null)
}
async function close() {
  if (await discard()) {
    session++
    visible.value = false
  }
}
function create(kind, row = null, details = null, scope = {}) {
  session++
  filter = scope
  candidates.clear()
  type.value = kind
  fixedOwner.value = !!row
  caseId.value = null
  initialize(row, details)
  visible.value = true
}
async function open(row, copy = false) {
  const ticket = ++session
  try {
    const details = row.type === 'RULE' ? null : (await getResourceCase(row.type, row.ownerId, row.id)).data
    if (ticket !== session) return
    fixedOwner.value = true
    type.value = row.type
    caseId.value = copy ? null : row.id
    initialize(row, details, copy)
    visible.value = true
  } catch (e) { if (ticket === session) ElMessage.error(e.message || '读取用例失败') }
}
async function save() {
  if (saving.value || !editable.value || inputError.value || checkError.value) return
  if (!draft.value.name?.trim() || !draft.value.code?.trim()) return ElMessage.warning('请填写用例名称和编码')
  const ticket = session
  saving.value = true
  try {
    const { data } = await saveResourceCase(type.value, owner.value.ownerId, caseId.value, {
      ...draft.value, contextDefinitionId: draft.value.contextDefinitionId || null,
    })
    if (ticket !== session) return
    visible.value = false
    ElMessage.success('测试用例已保存')
    emit('changed', { id: caseId.value ?? data?.id, ownerId: owner.value.ownerId, type: type.value })
  } catch (e) { if (ticket === session) ElMessage.error(e.message || '保存用例失败') }
  finally { saving.value = false }
}
async function remove(row) {
  if (!canEditCase(row)) return
  const ticket = ++session
  try {
    const { data } = await getResourceCase(row.type, row.ownerId, row.id)
    if (ticket !== session) return
    await ElMessageBox.confirm('删除「' + row.resourceName + '」下的用例「' + data.name + '」？', '删除确认', { type: 'warning' })
    if (ticket !== session) return
    await deleteResourceCase(row.type, row.ownerId, row.id, data.versionToken)
    if (ticket === session) {
      ElMessage.success('测试用例已删除')
      emit('changed', { removed: true, id: row.id, ownerId: row.ownerId, type: row.type })
    }
  } catch (e) { if (ticket === session && e !== 'cancel' && e !== 'close') ElMessage.error(e.message || '删除用例失败') }
}
onBeforeUnmount(() => { session++ })
onDeactivated(() => { if (!visible.value) session++ })
defineExpose({ create, open, remove })
</script>

<style scoped>
.case-owner { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; padding: 12px; margin-bottom: 16px; border-radius: 4px; background: var(--tianshu-bg-muted); font-size: 13px; overflow-wrap: anywhere; }
.case-owner span, .case-help { color: var(--tianshu-text-secondary); }
.case-fields, .case-editors, .case-picker { display: grid; gap: 0 16px; grid-template-columns: repeat(auto-fit, minmax(min(248px, 100%), 1fr)); }
.case-picker { grid-template-columns: 1fr 2fr; }
.case-editors { gap: 16px; grid-template-columns: repeat(auto-fit, minmax(min(360px, 100%), 1fr)); }
.case-editors section, .case-picker > * { min-width: 0; }
h4 { display: flex; align-items: center; justify-content: space-between; min-height: 24px; margin: 0 0 8px; font-size: 14px; color: var(--tianshu-text-primary); }
.case-error, .case-help { font-size: 12px; margin-top: 8px; line-height: 1.6; overflow-wrap: anywhere; }
.case-error { color: var(--el-color-danger); }
summary { cursor: pointer; color: var(--el-color-primary); }
@media (max-width: 560px) { .case-picker { grid-template-columns: minmax(0, 1fr); } }
</style>
