<template>
  <section class="ts-engine-action" :aria-label="title">
    <div class="ea-row">
      <strong><app-icon name="Operation" />{{ title }}</strong>
      <span class="ea-kind">{{ actionNames[tool?.mode] || '操作' }}</span>
    </div>
    <p v-if="!tool" class="ea-warning">工具已停用或权限已变化，不能继续操作。</p>
    <template v-else>
      <p v-if="action.running" role="status">{{ action.status }}</p>
      <p v-else-if="!done">{{ notice }}</p>
      <p v-if="action.error" role="alert" class="ea-warning">{{ action.error }}</p>
      <details :open="!done && !prepared && !action.result">
        <summary>操作参数 · {{ tool.tool }}</summary>
        <div v-if="tool.mode === 'review'" class="ea-decision">
          <label
            >审批单 ID<input
              type="text"
              :inputmode="tool.tool === 'prepare_review' ? 'numeric' : 'text'"
              v-model.trim="decision.id"
              :disabled="locked || done || !!prepared"
          /></label>
          <label>
            审批决定
            <el-select
              v-model="decision.decision"
              aria-label="审批决定"
              :teleported="false"
              size="small"
              class="ea-decision-select"
              :disabled="locked || done || !!prepared"
            >
              <el-option label="请选择" value="" />
              <el-option :label="tool.tool === 'prepare_review' ? '通过并生效' : '通过测试申请'" value="APPROVE" />
              <el-option label="驳回" value="REJECT" />
            </el-select>
          </label>
          <label
            >审核意见<textarea
              v-model="decision.comment"
              rows="3"
              maxlength="500"
              :disabled="locked || done || !!prepared"
            />
          </label>
        </div>
        <textarea
          v-else
          v-model="text"
          aria-label="引擎操作参数"
          :disabled="locked || done || !!prepared"
          rows="6"
          spellcheck="false"
          maxlength="48000"
        />
        <label class="ea-model-file" v-if="tool.tool === 'prepare_model_upload' && !done">
          选择模型原件
          <input
            type="file"
            accept=".pmml,.xml,.onnx,.py,.zip,.tar,.tar.gz"
            aria-label="选择模型原件"
            :disabled="locked || !!prepared"
            @change="file = $event.target.files[0]"
          />
        </label>
        <div v-if="['prepare_model_upload', 'prepare_model_bind'].includes(tool.tool) && !done">
          <label class="ea-model-file"
            >字段表（可选）<input
              type="file"
              aria-label="选择模型字段表"
              accept=".csv,.tsv,.json,.xlsx"
              :disabled="locked || !!prepared"
              @change="sheet = $event.target.files[0]"
          /></label>
          <p>
            第一张表以 direction、fieldName 为表头，引用需提供 refType 和 varId。未指定 ID
            时仅建议唯一同名且类型兼容的候选。<button type="button" @click="template">下载字段模板</button>
          </p>
        </div>
        <input
          v-if="tool.mode === 'import'"
          type="file"
          accept=".zip"
          aria-label="选择迁移包"
          :disabled="locked || done || !!prepared"
          @change="file = $event.target.files[0]"
        />
      </details>
      <div v-if="prepared && !done" class="ea-review">
        <strong>待确认 · 尚未执行</strong>
        <p v-if="prepared.preview.unmatched?.length" class="ea-warning">
          未自动绑定，保留原配置 ·
          {{
            prepared.preview.unmatched
              .map((k) => k.replace(/^INPUT:/, '输入字段 ').replace(/^OUTPUT:/, '输出字段 '))
              .join('、')
          }}
        </p>
        <p v-if="tool.mode === 'review'" class="ea-warning">
          {{ prepared.preview.decision }} · {{ prepared.preview.type }} · 申请人
          {{ prepared.preview.applicant }}
        </p>
        <p v-if="tool.tool === 'prepare_python_patch'">
          {{ prepared.preview.path }} · {{ prepared.preview.reason }}
        </p>
        <template v-if="renderedChanges.length">
          <p>{{ subject }}</p>
          <EngineDiff
            :changes="renderedChanges"
            :model="modelDiff"
            :code="tool.tool === 'prepare_python_patch'"
          />
          <details>
            <summary>完整变更与版本信息</summary>
            <pre>{{ format(prepared.preview) }}</pre>
          </details>
        </template>
        <pre v-else>{{ format(prepared.preview) }}</pre>
        <p v-if="prepared.blocked" class="ea-warning">{{ prepared.blocked }}</p>
        <label v-if="!prepared.blocked"
          ><input
            type="checkbox"
            v-model="acknowledged"
            :disabled="locked"
          />已核对目标、变更和影响，确认仅执行本次操作</label
        >
      </div>
      <div v-if="action.result" class="ea-result">
        <strong>{{ action.status }}</strong>
        <p v-if="action.result.analysis?.firstError" class="ea-warning">
          首个异常 · {{ action.result.analysis.firstError.path }} ·
          {{ action.result.analysis.firstError.errorMessage || action.result.analysis.firstError.status }}
        </p>
        <p v-if="action.result.analysis?.hotspots?.length">
          耗时靠前（含子步骤） ·
          {{ action.result.analysis.hotspots.map((t) => (t.label || t.path) + ' ' + t.ms + ' ms').join(' / ') }}
        </p>
        <template v-if="action.result.analysis?.steps">
          <p>
            本页 {{ action.result.analysis.steps.length }} 步 · 已扫描
            {{ action.result.analysis.totalVisited }} 步 · 总耗时
            {{ action.result.executeTimeMs ?? '未记录' }} ms
          </p>
          <div class="ea-table">
            <table>
              <thead>
                <tr>
                  <th>序号</th>
                  <th>类型</th>
                  <th>步骤</th>
                  <th>结果</th>
                  <th>耗时 ms</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="step in action.result.analysis.steps" :key="step.index" :title="step.path">
                  <td>{{ step.index }}</td>
                  <td>{{ { frame: '规则', event: '事件', expression: '表达式' }[step.tree] }}</td>
                  <td>{{ step.nodeName || step.token || step.label || step.type || step.ruleName || '—' }}</td>
                  <td>
                    {{
                      short(step.result ?? step.value ?? step.status ?? step.matched ?? step.hit ?? step.output)
                    }}
                  </td>
                  <td>
                    {{ step.durationMs ?? step.elapsedMs ?? step.costTimeMs ?? step.executeTimeMs ?? '—' }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <details :open="!action.result.analysis?.steps">
          <summary>查看引擎回执</summary>
          <pre>{{ format(action.result) }}</pre>
        </details>
      </div>
      <section v-if="action.changes?.length" class="ea-changes" aria-label="引擎变更记录">
        <div class="ea-row"><strong>本轮修改的引擎内容</strong><button type="button" :disabled="locked || action.changes.every((item) => item.restored)" @click="restoreAll">整体复原</button></div>
        <div v-for="change in action.changes" :key="change.id" class="ea-change">
          <div><strong>{{ change.label }}</strong><small>{{ change.resourceType || change.tool }}<template v-if="change.resourceId"> · #{{ change.resourceId }}</template></small><details v-if="change.before || change.after"><summary>查看前后摘要</summary><pre>{{ format(change.before) }}
→
{{ format(change.after) }}</pre></details></div>
          <button type="button" :disabled="locked || change.restored" @click="restoreOne(change)">{{ change.restored ? '已复原' : '复原此项' }}</button>
        </div>
      </section>
      <p v-if="error" role="alert" class="ea-warning">{{ error }}</p>
      <div class="ea-row">
        <button v-if="!done && !prepared && !action.running" :disabled="locked" @click="preview">
          {{ pending ? '处理中…' : isRead ? '查询并查看结果' : automatic(s) ? '校验并执行' : '预览操作' }}
        </button>
        <template v-if="prepared && !done">
          <button :disabled="locked" @click="reset">返回修改</button>
          <button
            v-if="!prepared.blocked"
            class="ea-primary"
            :disabled="locked || !acknowledged"
            @click="execute"
          >
            {{ pending ? '执行中…' : confirmLabel }}
          </button>
        </template>
        <template v-if="action.result">
          <button :disabled="locked" @click="attach">引用结果继续分析</button>
          <button v-if="nextModel" :disabled="locked" @click="emit('append', { next: nextModel.packet })">
            {{ nextModel.label }}
          </button>
          <button v-if="destination" :disabled="locked" @click="router.push(destination.path)">
            {{ destination.label }}
          </button>
          <button
            v-if="isRead && Number.isInteger(action.result.analysis?.nextOffset)"
            :disabled="locked"
            @click="nextPage"
          >
            下一页
          </button>
          <button
            v-if="action.completed && tool.tool !== 'prepare_ledger' && ledger && !action.ledgerCreated"
            :disabled="locked"
            @click="record"
          >
            据此起草台账
          </button>
        </template>
      </div>
    </template>
  </section>
</template>
<script setup>
import { computed, ref, shallowRef, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import EngineDiff from './EngineDiff.vue'
import { assistant, allowed } from './session'
import { markSessionRun } from './sessions'
import { actionNames, automatic, canUseTool, isQuery } from './engineGuide'
import { prepareAction, commitAction, restoreEngineChange } from './engineActions'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
const props = defineProps({ action: { type: Object, required: true } })
const emit = defineEmits(['follow', 'append'])
const s = assistant()
const tool = computed(
  () => s.tools.find((t) => t.engine && t.tool === props.action.tool && (canUseTool(s, t) || props.action.automatic)),
)
const ledger = computed(() => s.tools.some((t) => t.engine && t.tool === 'prepare_ledger'))
const title = computed(() => tool.value?.label || props.action.tool)
const text = ref(stringifyExactJson(props.action.args, 2)),
  pending = ref(false),
  error = ref(''),
  prepared = shallowRef(),
  file = shallowRef(),
  acknowledged = ref(false)
const done = computed(() => !!(props.action.result || props.action.started))
const sheet = shallowRef()
const decision = ref({ ...props.action.args })
function template() {
  const contents =
    '\uFEFFdirection,fieldName,refType,varId,fieldLabel,fieldType,defaultValue,sampleValue,recordResult\r\n'
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([contents], { type: 'text/csv;charset=utf-8' }))
  link.download = 'tianshu-model-fields.csv'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 30000)
}
const nextModel = computed(() => {
  const a = props.action,
    r = a.result
  if (!a.completed || !r?.id) return null
  const modelId = r.resourceId || a.args.modelId
  if (!modelId) return null
  const args = { modelId: String(modelId), draftId: String(r.id) }
  if (a.tool === 'prepare_model_upload')
    return {
      label: '继续自动绑定字段',
      packet: {
        tool: 'prepare_model_bind',
        args: { ...args, fields: a.fieldRows || [], settings: {}, testInput: {} },
      },
    }
  if (['prepare_model_bind', 'prepare_python_config', 'prepare_python_patch'].includes(a.tool))
    return {
      label: '试算此草稿',
      packet: {
        tool: 'prepare_model_trial',
        args: { ...args, params: a.testInputJson ? parseExactJson(a.testInputJson) : {} },
      },
    }
  if (a.tool === 'prepare_python_workspace')
    return { label: '查看模型契约', packet: { tool: 'inspect_model_contract', args } }
  return null
})
const locked = computed(() => pending.value || s.controller || s.authorizing || s.officePending || s.engineBusy)
const lifetime = new AbortController()
const router = useRouter()
const modelDiff = computed(() =>
  ['prepare_model_bind', 'prepare_model', 'prepare_python_config'].includes(tool.value?.tool),
)
const renderedChanges = computed(() => {
  const p = prepared.value?.preview
  if (Array.isArray(p?.changes)) return p.changes
  if (!Array.isArray(p?.diff?.fields)) return []
  return p.diff.fields
    .filter((f) => f && f.changed && f.key)
    .map((f) => ({
      field: f.key,
      label: f.label,
      before: f.sensitive ? '已隐藏' : f.leftValue,
      after: f.sensitive ? '受保护内容已变更' : f.rightValue,
    }))
})
const subject = computed(() => {
  const d = prepared.value?.preview || {}
  return [
    d.section,
    d.projectId
      ? '项目 #' + d.projectId
      : d.type === 'PROJECT'
        ? '新项目'
        : d.scope === 'GLOBAL' || d.projectId === 0
          ? '全局配置'
          : '',
    d.id && '资源 #' + d.id,
    d.accountId && '目标账户 #' + d.accountId,
    d.ruleId && '规则 #' + d.ruleId,
    d.modelId && '模型 #' + d.modelId,
    d.draftId && '草稿 #' + d.draftId,
    d.revisionId && '修订 #' + d.revisionId,
    d.saveMode,
  ]
    .filter(Boolean)
    .join(' · ')
})
const destination = computed(() => {
  const { tool: name, args, result: r } = props.action
  if (!r) return null
  if (r.mode && r.id && ['OFFLINE', 'PRODUCTION'].includes(r.mode)) return { label: '打开规则测试', path: '/test' }
  const id =
    r.approvalRequestId || r.governanceRequestId || (r.requestNo || name === 'prepare_review' ? r.id : null)
  if (id && /^\d+$/.test(id)) return { label: '查看审批单', path: '/approval/' + id }
  if (name === 'prepare_ledger' && /^\d+$/.test(r.id))
    return { label: '打开台账草稿', path: '/ledger/articles/' + r.id + '/edit' }
  const ruleId = name === 'prepare_rule' ? r.id : args.ruleId
  if (ruleId && /^\d+$/.test(ruleId)) return { label: '打开规则详情', path: '/rule/' + ruleId }
  return null
})
onBeforeUnmount(() => lifetime.abort())
const isRead = computed(() => isQuery(tool.value))
const notice = computed(
  () =>
    ({
      prepare_resume_import: '只恢复原方案的失败步骤。请先确认修复依据和外部调用风险，不能重复提交迁移包。',
      prepare_test_review: '审批仅决定生产测试申请能否执行。不会发起调用。请核对业务入参、项目和申请人。',
      prepare_model_upload:
        '原件仅发送给天枢上传服务。上传成功后读取模型契约，再核对字段表映射。Python 模型可能触发隔离预热及验分。',
      prepare_model_bind: '按模型原始契约比对字段表。检查引用 ID、类型、未绑定字段及样例后保存草稿。',
      prepare_model_trial: '执行模型草稿测试。请检查样例、模型依赖及潜在外部调用。',
      inspect_python_source:
        '只读取指定版本和文件片段。引用到对话并发送时，代码会交给当前模型，请先确认有权共享。',
      prepare_python_patch:
        '只修改可编辑草稿。请逐行核对差异，保存会触发原生扫描和运行环境校验，可能执行修改后的代码。',
      prepare_python_config: '仅更新 Python 模型草稿。入口和契约变更会触发原生检查及候选预热。',
    })[tool.value?.tool] ||
    {
      read: '按当前账户权限查询。结果先在本页展示，确认引用后才会发送给模型。',
      inspect: '读取天枢原页面数据，核对后可选择是否交给模型。',
      draft: '核对当前版本后写入草稿或待处理批次，不会自动发布。',
      create: '将创建业务资源，提交前请核对项目与编码。',
      check: '预检会更新校验报告和依赖记录，不会送审。',
      live: '按原审批执行一笔生产测试。可能产生外部数据、进件日志及费用。提交后禁止重复调用。',
      submit: '本操作仅提交审批，不执行审批决定或生产试算。',
      review:
        '通过审批可能立即改变生产配置。请独立核对提交快照、影响范围和校验报告，Python 发布还需检查预热结果。',
      test: '使用原生离线测试，批次保存在测试记录中，不计入生产进件。',
      export: '迁移文件会下载到当前电脑，包含依赖，请妥善保管。',
      import: '选择本机 ZIP 或填写个人 ai/ 下的 packagePath。仅预检请设 previewOnly 为 true。冲突和覆盖请在迁移页处理。',
    }[tool.value?.mode],
)
const confirmLabel = computed(
  () =>
    ({
      draft: '保存草稿',
      create: '确认创建',
      trial: '核对模型试算',
      test: '执行离线测试',
      check: '执行预检',
      live: '核对生产联调',
      submit: tool.value.tool === 'prepare_resume_import' ? '继续执行原计划' : '提交审批',
      review: decision.value.decision === 'APPROVE' ? (tool.value.tool === 'prepare_review' ? '确认通过并生效' : '通过测试申请') : '确认驳回',
      export: '下载迁移包',
      import: '提交迁移计划',
    })[tool.value.mode],
)
const format = (o) => stringifyExactJson(o, 2)
const short = (value) =>
  value == null ? '—' : String(typeof value === 'object' ? format(value) : value).slice(0, 80)
function reset() {
  prepared.value = null
  acknowledged.value = false
  error.value = ''
}
function guard() {
  if (
    lifetime.signal.aborted ||
    !allowed() ||
    assistant() !== s ||
    s.archived ||
    !tool.value ||
    !s.messages.some((m) => m.engineAction === props.action)
  )
    throw Error('身份、会话或工具已变化，请重新核对')
}
async function run(task) {
  if (locked.value) return
  pending.value = true
  error.value = ''
  s.engineBusy = true
  try {
    guard()
    await task()
  } catch (e) {
    error.value = e.message || '引擎操作未完成'
  } finally {
    pending.value = false
    s.engineBusy = false
  }
}
function actionContext() {
  const mode = s.permissionMode
  return {
    tool: tool.value,
    signal: lifetime.signal,
    guard: () => {
      guard()
      if (s.permissionMode !== mode) throw Error('授权模式已变化，请重新核对')
    },
    markRun: () => markSessionRun(s),
    update: Object.assign((patch) => emit('append', { error: '', ...patch }), {
      turnId: props.action.turnId,
      recordChange: (change) => saveChange(change),
    }),
  }
}
async function saveChange(change) {
  if (!s.historyEnabled || !s.settings.history) return
  try {
    const { saveTurnChange } = await import('@/api/assistant')
    await saveTurnChange(s.conversation, { turnId: props.action.turnId, change, local: false })
  } catch (e) {
    emit('append', { journalError: e.message || '变更记录保存失败' })
  }
}
async function restoreOne(change) {
  if (locked.value || change.restored) return
  try {
    await restoreEngineChange(change)
    const restored = { ...change, restored: '已复原' }
    emit('append', { changes: props.action.changes.map((item) => item.id === change.id ? restored : item) })
    const { saveTurnChange } = await import('@/api/assistant')
    await saveTurnChange(s.conversation, { turnId: props.action.turnId, change: restored, local: false })
  } catch (e) {
    emit('append', { error: e.message || '复原失败，请刷新后核对引擎状态' })
  }
}
async function restoreAll() {
  for (const change of props.action.changes || []) if (!change.restored) await restoreOne(change)
}
function preview() {
  if (done.value) return
  return run(async () => {
    const args = tool.value.mode === 'review' ? { ...decision.value } : JSON.parse(text.value)
    if (tool.value.tool === 'prepare_model_trial') args.params = parseExactJson(text.value).params || {}
    const context = actionContext()
    const plan = await prepareAction({ ...context, args, file: file.value, sheet: sheet.value })
    if (plan && automatic(s) && !plan.blocked) await commitAction(plan, context)
    else prepared.value = plan
  })
}
function execute() {
  if (!acknowledged.value || !prepared.value || prepared.value.blocked || done.value) return
  return run(async () => {
    await commitAction(prepared.value, actionContext())
    prepared.value = null
  })
}
function attach() {
  guard()
  emit('follow', { title: title.value, tool: tool.value.tool, result: props.action.result })
}
function nextPage() {
  guard()
  emit('append', {
    next: {
      tool: props.action.tool,
      args: { ...props.action.args, offset: props.action.result.analysis.nextOffset },
    },
  })
}
function record() {
  guard()
  const a = props.action
  const projectId = a.args.projectId || a.change?.projectId || a.result?.projectId || ''
  const title = '操作记录 · ' + tool.value.label
  const body = [
    '## ' + title,
    '操作时间 ' + a.completed,
    '操作状态 ' + a.status,
    '请在发布或审批后补充最终结果。',
    '### 变更摘要',
    format(a.change || {}).slice(0, 2400),
    '### 引擎回执',
    format(a.result).slice(0, 1500),
  ].join('\n\n')
  emit('append', {
    ledgerCreated: true,
    next: { tool: 'prepare_ledger', args: { projectId, title, category: 'WORK', body, eventIds: [] } },
  })
}
</script>
<style scoped>
.ea-model-file,
.ea-decision label {
  display: flex;
  flex-wrap: wrap;
  gap: 9px;
  align-items: center;
  margin: 10px 0;
  font-size: 13px;
}
.ea-model-file input,
.ea-decision input {
  min-width: 0;
  max-width: 100%;
  border-radius: 7px;
  background: var(--tianshu-bg-surface);
  border: 1px solid var(--tianshu-border);
  padding: 7px;
  color: inherit;
}
.ea-decision :deep(.ea-decision-select) {
  min-width: 180px;
  max-width: 100%;
}
.ea-decision :deep(.ea-decision-select .el-select__wrapper) {
  min-height: 34px;
  border-radius: 7px;
  background: var(--tianshu-bg-surface);
  box-shadow: 0 0 0 1px var(--tianshu-border) inset;
  color: var(--tianshu-text-primary);
}
.ts-engine-action {
  background: var(--tianshu-bg-surface);
  border: 1px solid var(--tianshu-border-subtle);
  border-left: 3px solid var(--el-color-primary);
  padding: 14px 16px;
  border-radius: 10px;
  margin: 10px 0;
  min-width: 0;
  overflow-wrap: anywhere;
}
.ea-row,
.ea-row strong,
.ea-review label {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ea-kind {
  margin-left: auto;
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
  font-size: 12px;
  padding: 3px 8px;
  border-radius: 6px;
}
.ea-changes { margin-top: 10px; padding: 10px; border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; background: var(--tianshu-bg-muted); }
.ea-change { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding-top: 8px; margin-top: 8px; border-top: 1px solid var(--tianshu-border-subtle); }
.ea-change > div { min-width: 0; display: grid; gap: 2px; }
.ea-change small { color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.ts-engine-action p,
.ts-engine-action summary,
.ea-review label {
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  margin: 9px 0;
}
.ts-engine-action pre,
.ts-engine-action textarea,
.ea-table {
  width: 100%;
  min-width: 0;
  margin: 9px 0;
  max-height: 290px;
  overflow: auto;
  background: var(--tianshu-bg-muted);
  font-size: 13px;
  padding: 9px;
  border-radius: 6px;
  border: 1px solid var(--tianshu-border-subtle);
  color: inherit;
}
.ts-engine-action pre,
.ts-engine-action textarea {
  white-space: pre-wrap;
  word-break: break-word;
  resize: vertical;
  font-family: monospace;
}
.ts-engine-action button {
  border: 1px solid var(--tianshu-border);
  border-radius: 7px;
  padding: 7px 12px;
  font: inherit;
  font-size: 13px;
  cursor: pointer;
  color: var(--tianshu-primary-text);
  background: var(--tianshu-bg-surface);
}
.ts-engine-action button:disabled {
  opacity: 0.52;
  cursor: not-allowed;
}
.ts-engine-action .ea-primary {
  background: var(--tianshu-brand-background);
  color: var(--tianshu-brand-foreground);
}
.ts-engine-action .ea-warning {
  color: var(--tianshu-danger-text);
}
.ts-engine-action summary {
  cursor: pointer;
}
.ea-table table {
  width: 100%;
  text-align: left;
  min-width: 430px;
  border-collapse: collapse;
}
.ea-table td,
.ea-table th {
  padding: 5px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
</style>
