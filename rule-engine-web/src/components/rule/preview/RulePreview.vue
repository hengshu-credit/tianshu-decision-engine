<template>
  <div class="rule-preview">
    <div v-if="canSwitch || comparing" class="preview-controls">
      <el-button v-if="canSwitch" link type="primary" @click="canvas = !canvas">
        {{ canvas ? type === 'TREE' ? '返回分支树' : '返回决策表' : '查看画布' }}
      </el-button>
      <template v-if="comparing">
        <el-radio-group v-if="showCanvas" v-model="active" size="small">
          <el-radio-button value="left">基准画布</el-radio-button>
          <el-radio-button value="right">对比画布</el-radio-button>
        </el-radio-group>
        <el-button v-else link type="primary" @click="single = !single">{{ single ? '左右对比' : '仅看对比版本' }}</el-button>
      </template>
    </div>
    <div v-if="rules && !comparing" class="rule-policy">{{ policyText }}</div>
    <div v-if="showCanvas && changes.length" class="graph-changes">
      <button v-for="c in changes" :key="c.kind + c.id" @click="locate(c)">
        <el-tag :type="changeTone[c.status]">{{ changeLabels[c.status] }}{{ c.kind === 'edge' ? '连线' : '节点' }}</el-tag>
        {{ c.title }}
        <span v-if="c.fields.length && c.status === 'modified'">
          {{ c.fields[0].label }} <del>{{ c.fields[0].leftText }}</del> → <ins>{{ c.fields[0].rightText }}</ins>
        </span>
      </button>
    </div>
    <div v-else-if="!showCanvas && type !== 'SCRIPT' && fields.length" class="field-summary">
      <details :open="fields.length <= 5">
        <summary>查看 {{ fields.length }} 项变更</summary>
        <div v-for="(field, i) in fields" :key="i">
          <el-tag :type="changeTone[field.status]">{{ changeLabels[field.status] }}</el-tag>
          {{ field.path }} · {{ field.label }}
          <del>{{ field.leftText }}</del> → <ins>{{ field.rightText }}</ins>
        </div>
      </details>
    </div>
    <script-diff v-if="type === 'SCRIPT' && comparing" :before="left.model" :after="right.model" :single="single"
      :left-catalog="originalCatalog" :right-catalog="modifiedCatalog" :left-label="panes[0].label" :right-label="panes[1].label" />
    <template v-else-if="showCanvas">
      <div class="business-preview-card">
        <div v-if="comparing" class="side-title">{{ panes.find(p => p.side === active)?.label }}</div>
        <rule-canvas ref="view" snapshot :model-data="drawings[active]" :model-type="type"
          :side="active === 'left' ? 'before' : 'after'" :changes="changes" :initial="initial" />
        <details v-if="currentSection.nodes.length" class="graph-details">
          <summary>{{ type === 'TABLE' ? '规则配置' : '节点配置' }}（{{ currentSection.nodes.length }}）</summary>
          <version-business-node v-for="(item, i) in currentSection.nodes" :key="i" :node="item" />
        </details>
      </div>
    </template>
    <div v-else class="model-panes" :class="{ paired: comparing && !single, scores: type.startsWith('SCORE') }">
      <section v-for="pane in visible" :key="pane.side" class="business-preview-card" :class="pane.side">
        <div v-if="comparing" class="side-title">{{ pane.label }}</div>
        <rule-rows v-if="rules" :effective-type="type" :trace-rule-rows="pane.rows" />
        <matrix-preview v-else-if="type.startsWith('CROSS')" :model-type="type" :definition-model="pane.model"
          :lanes="lanes" :side="pane.side" />
        <score-preview v-else-if="type.startsWith('SCORE')" :model-type="type" :definition-model="pane.model"
          :lanes="lanes" :settings="scoreSettings" :side="pane.side" />
        <template v-else-if="pane.tree">
          <decision-tree-trace-node :node="pane.tree" is-root />
          <details v-if="type === 'EXPERIMENT'" class="graph-details">
            <summary>完整分组配置</summary>
            <version-business-node v-for="(node, i) in pane.section.nodes" :key="i" :node="node" bare />
          </details>
        </template>
        <version-config-section v-else :section="pane.section" :catalog="pane.catalog" />
      </section>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, provide, ref, watch } from 'vue'
import { decisionTableGraph } from '@/utils/previewGraph'
import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'
import { changeLabels, changeTone, compareGraph } from './previewChanges'
import { experimentTree, snapshotRows, snapshotTree } from './configModel'
import RuleRows from './RuleRows.vue'
import RuleCanvas from './RuleCanvas.vue'
import MatrixPreview from './MatrixPreview.vue'
import ScorePreview from './ScorePreview.vue'
import ScriptDiff from './ScriptDiff.vue'
import DecisionTreeTraceNode from '@/components/common/DecisionTreeTraceNode.vue'
import VersionBusinessNode from '@/components/common/VersionBusinessNode.vue'
import VersionConfigSection from '@/components/common/VersionConfigSection.vue'

const props = defineProps({
  row: Object, panes: Array, left: Object, right: Object, comparing: Boolean, originalCatalog: Object, modifiedCatalog: Object,
})
const active = ref('right')
const single = ref(false)
const canvas = ref(false)
const view = ref(null)
const initial = ref('')
const type = computed(() => props.right.type)
const rules = computed(() => ['TABLE', 'RULE_SET'].includes(type.value))
const currentSection = computed(() => props.row[active.value])
const policyText = computed(() => {
  const model = props.right.model
  if (type.value === 'RULE_SET') return '执行模式 · ' + (model.executionMode === 'PARALLEL' ? '并行全部运行' : '串行命中退出')
  const policy = (model.hitPolicy || 'FIRST').toUpperCase()
  return '命中策略 · ' + ({ FIRST: '首次命中', ALL: '全部执行', UNIQUE: '唯一命中' }[policy] || policy)
})
provide('versionScriptCatalog', computed(() => active.value === 'left' ? props.originalCatalog : props.modifiedCatalog))
const graphType = computed(() => ['FLOW', 'TREE'].includes(type.value))
const drawings = computed(() => {
  const drawing = value => type.value === 'TABLE' ? decisionTableGraph(value.model) : value.model
  return { left: props.comparing && drawing(props.left), right: drawing(props.right) }
})
const changes = computed(() => {
  if (!props.comparing || !(graphType.value || type.value === 'TABLE' && canvas.value)) return []
  return compareGraph(type.value === 'TABLE' ? 'TREE' : type.value, drawings.value.left, drawings.value.right)
})
const diff = computed(() => {
  if (!props.comparing || ['EXPERIMENT','SCRIPT'].includes(type.value)) return null
  return buildRuleVersionDiff({ modelType: type.value, leftModelJson: props.left.model, rightModelJson: props.right.model })
})
const lanes = computed(() => diff.value?.sections.find(s => 'rule:' + s.key === props.row.key)?.lanes || [])
const scoreSettings = computed(() => type.value.startsWith('SCORE')
  ? diff.value?.sections.find(s => s.key === 'settings')?.lanes?.[0] : null)
const fields = computed(() => {
  const result = []
  function collect(lane, parent) {
    if (lane.status === 'unchanged') return
    const title = (lane.right || lane.left).title
    const path = parent ? parent + ' / ' + title : title
    if (lane.status !== 'modified') {
      result.push({ path, label: '整项', status: lane.status, leftText: lane.left?.title || '—', rightText: lane.right?.title || '—' })
      return
    }
    lane.fields.filter(f => f.status !== 'unchanged').forEach(field => result.push({ ...field, path }))
    lane.children.forEach(child => collect(child, path))
  }
  if (scoreSettings.value) collect(scoreSettings.value, '')
  for (const lane of lanes.value) collect(lane, '')
  return result
})
const visible = computed(() => props.panes.filter(p => !single.value || p.side === 'right').map(p => {
  const model = props[p.side].model
  const section = props.row[p.side]
  const other = props.comparing ? props[p.side === 'left' ? 'right' : 'left'].model : null
  const tree = type.value === 'TREE' ? snapshotTree(model, section, changes.value)
    : type.value === 'EXPERIMENT' ? experimentTree(model, other, p.side) : null
  return { ...p, section, model, tree, rows: rules.value ? snapshotRows(section, model, lanes.value, p.side) : [],
    catalog: p.side === 'left' ? props.originalCatalog : props.modifiedCatalog }
}))
const canSwitch = computed(() => (type.value === 'TREE' && visible.value.every(p => p.tree)) ||
  (type.value === 'TABLE' && !!drawings.value.right && (!props.comparing || !!drawings.value.left)))
const showCanvas = computed(() => graphType.value && !canSwitch.value || canSwitch.value && canvas.value)
watch(() => [props.left, props.right], () => {
  active.value = 'right'
  single.value = false
  canvas.value = false
  initial.value = ''
})
async function locate(c) {
  if (c.status === 'removed') active.value = 'left'
  if (c.status === 'added') active.value = 'right'
  initial.value = c.id
  await nextTick()
  view.value?.select(c.id)
}
</script>

<style scoped>
.rule-preview, .business-preview-card { min-width: 0; overflow-wrap: anywhere; }
.model-panes { display: grid; gap: 12px; grid-template-columns: minmax(0,1fr); }
.paired { grid-template-columns: repeat(2,minmax(0,1fr)); }
.left { --preview-accent: var(--tianshu-danger-border); --preview-fill: var(--tianshu-danger-bg); }
.right { --preview-accent: var(--tianshu-success-border); --preview-fill: var(--tianshu-success-bg); }
.side-title { margin: 4px 0 10px; padding: 6px 10px; font-size: 13px; font-weight: 600; background: var(--tianshu-bg-soft); border-left: 3px solid var(--el-color-primary); }
.preview-controls, .graph-changes, .graph-changes button, .field-summary details > div { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.preview-controls { margin-bottom: 10px; }
.graph-changes, .field-summary { margin-bottom: 12px; background: var(--tianshu-bg-soft); border: 1px solid var(--tianshu-border-subtle); padding: 10px 12px; border-radius: 6px; font-size: 13px; max-height: 220px; overflow: auto; }
.field-summary details > div { margin-top: 6px; }
.graph-changes button { border: none; padding: 4px; color: inherit; font: inherit; background: transparent; text-align: left; cursor: pointer; min-width: 0; }
.graph-changes button:hover { color: var(--tianshu-primary-text); }
.graph-changes button span { overflow-wrap: anywhere; min-width: 0; }
del { color: var(--tianshu-danger-text); background: var(--tianshu-danger-bg); }
ins { color: var(--tianshu-success-text); background: var(--tianshu-success-bg); }
.rule-policy { font-size: 12px; margin: 6px 0; color: var(--tianshu-text-secondary); }
summary { cursor: pointer; }
.graph-details { margin-top: 12px; font-size: 13px; }
@container version-preview (min-width: 1300px) and (max-width: 1540px) {
  .paired.scores :deep(.sc-table.advanced) { min-width: 630px; }
  .paired.scores :deep(.sc-table :is(th, td)) { padding-inline: 6px; }
  .paired.scores :deep(.evaluation) { min-width: 220px; }
}
@container version-preview (width < 1300px) { .paired.scores { grid-template-columns: minmax(0,1fr); } }
@container version-preview (max-width: 960px) { .paired { grid-template-columns: minmax(0,1fr); } }
</style>
