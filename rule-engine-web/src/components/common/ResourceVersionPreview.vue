<template>
  <div class="version-preview-summary" :class="{ 'is-comparing': comparing }">
    <div class="preview-title">
      <strong>{{ api ? (comparing ? '接口对比' : '接口预览') : (comparing ? '业务内容对比' : '业务内容预览') }}</strong>
      <el-select v-if="!api && detailRows.length >= 3" :model-value="''" placeholder="定位配置项" aria-label="定位配置项"
        filterable size="small" class="preview-jump" @change="jumpTo">
        <el-option v-for="row in detailRows" :key="row.key" :label="(row.right || row.left).title" :value="row.key" />
      </el-select>
      <template v-if="comparing">
        <el-tag :type="changeCount || warning ? 'warning' : 'info'" size="small">{{ statusText }}</el-tag>
        <template v-if="external && changeCount">
          <span v-for="item in counts" :key="item.status" class="change-total" :class="item.status">{{ item.label }} {{ item.count }}</span>
        </template>
        <el-checkbox v-if="changeCount && !warning" v-model="changesOnly">只看差异</el-checkbox>
      </template>
    </div>
    <api-overview v-if="api && identity" ref="overview" :panes="apiPanes" @show-billing="showBilling" />
    <div v-else-if="external && identity" class="external-identity">
      <strong>{{ identity.name || identity.code || (resourceType === 'EXTERNAL_API' ? 'API 接口' : '外数数据源') }}</strong>
      <code v-if="identity.name && identity.code">{{ identity.code }}</code>
      <el-tag v-if="identity.method" size="small">{{ identity.method }}</el-tag>
      <code v-if="identity.url">{{ identity.url }}</code>
      <span v-if="identity.datasourceId != null">数据源 #{{ identity.datasourceId }}</span>
      <span v-if="identity.auth && identity.auth !== '未配置'">{{ identity.auth }}</span>
    </div>
    <version-preview-region v-if="!api || !identity" label="版本说明">
      <div class="business-preview-head pane-grid">
        <div v-for="pane in panes" :key="pane.side">
          <span>{{ pane.caption }}</span><strong>{{ pane.label }}</strong>
          <small v-if="pane.byline">{{ pane.byline }}</small>
          <p v-if="pane.note">{{ pane.note }}</p>
        </div>
      </div>
    </version-preview-region>
    <p v-if="external && comparing && (left.protected || right.protected)" class="credential-note">
      凭据仅展示配置状态。两侧都已配置时，无法从快照判断凭据值是否相同。
    </p>
    <el-alert v-if="warning" :title="warning" type="warning" :closable="false" show-icon />
    <nav v-if="api && activeGroups.length > 1" class="api-groups" aria-label="筛选接口配置">
      <button v-for="group in [{ key: '', title: '全部' }, ...activeGroups]" :key="group.key" type="button"
        :aria-pressed="apiGroup === group.key" @click="apiGroup = group.key">
        {{ group.title }}<span v-if="group.changes">{{ group.changes }}</span>
      </button>
    </nav>
    <template v-for="row in displaySections" :key="row.key">
      <section v-if="row === basicSection" class="preview-section">
        <h4>基本信息</h4>
        <version-preview-region label="基本信息">
          <dl class="basic-fields">
            <div v-for="basic in basicRows" :key="basic.key" class="basic-field" :class="'is-' + basic.status">
              <dt>{{ (basic.right || basic.left).title }} <el-tag v-if="comparing && basic.status !== 'same'" size="small" :type="tagType[basic.status]">{{ changeLabel[basic.status] }}</el-tag></dt>
              <dd v-for="pane in panes" :key="pane.side"><span v-if="comparing" class="narrow-version-label">{{ pane.label }}</span>{{ basic[pane.side]?.nodes[0].text ?? '此版本未配置' }}</dd>
            </div>
          </dl>
        </version-preview-region>
      </section>
      <section v-else :ref="element => registerSection(row.key, element)"
        class="preview-section business-preview-row" :class="'is-' + row.status" :data-section="row.key">
        <h4>
          <button type="button" class="section-toggle" :aria-expanded="!folded.has(row.key)" @click="toggleSection(row.key)">
            <span aria-hidden="true">{{ folded.has(row.key) ? '▸' : '▾' }}</span>{{ (row.right || row.left).title }}
          </button>
          <el-tag v-if="comparing && row.status !== 'same'" :type="tagType[row.status]" size="small">{{ changeLabel[row.status] }}</el-tag>
          <small v-else-if="api && row.hint" class="api-hint">{{ row.hint }}</small>
        </h4>
        <rule-preview v-if="isDesigner(row)" v-show="!folded.has(row.key)" :row="row" :panes="row.left ? panes : panes.slice(-1)"
          :comparing="comparing && !!row.left" :left="left.designer" :right="right.designer"
          :original-catalog="originalCatalog" :modified-catalog="modifiedCatalog" />
        <external-steps v-else-if="api && row.key === 'steps'" v-show="!folded.has(row.key)"
          :section="row" :panes="apiPanes" :comparing="comparing" :changes-only="filterChanges" />
        <version-preview-region v-else v-show="!folded.has(row.key)" :label="(row.right || row.left).title"
          :expanded="api && ['requestRules','response','exceptions','retryRules','billing'].includes(row.key)">
          <external-section v-if="isExternalSection(row)" :section="row" :panes="panes" :comparing="comparing"
            :changes-only="filterChanges" @reveal-auth="overview?.revealAuth($event)" />
          <div v-else class="pane-grid">
            <version-config-section v-for="pane in panes" :key="pane.side" :section="row[pane.side]"
              :catalog="pane.side === 'left' ? originalCatalog : modifiedCatalog"
              :version-label="comparing ? pane.label : ''" absent-label="此版本未配置" />
          </div>
        </version-preview-region>
      </section>
    </template>
    <el-empty v-if="!rows.length && !warning" description="此快照暂无业务配置" :image-size="64" />
  </div>
</template>
<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { buildResourcePreview, pairPreviewSections } from '@/utils/resourceVersionPreview'
import VersionConfigSection from './VersionConfigSection.vue'
import ExternalSection from '@/components/external/ExternalSection.vue'
import ApiOverview from '@/components/external/ApiOverview.vue'
import ExternalSteps from '@/components/external/ExternalSteps.vue'
import { apiPreviewGroups, buildExternalPreview, compareExternalRows, isExternalResource, simpleApiSections } from '@/utils/externalPreview'
import RulePreview from '@/components/rule/preview/RulePreview.vue'
import VersionPreviewRegion from './VersionPreviewRegion.vue'

const props = defineProps({
  resourceType: { type: String, required: true }, snapshot: { type: [String, Object], required: true },
  original: { type: [String, Object], default: '' }, comparing: Boolean, editing: Boolean,
  originalLabel: { type: String, default: '基准版本' }, modifiedLabel: { type: String, default: '当前版本' },
  originalVersion: { type: Object, default: null }, modifiedVersion: { type: Object, default: null },
  originalCatalog: { type: Object, default: null }, modifiedCatalog: { type: Object, default: null },
})
const tagType = { added: 'success', removed: 'danger', changed: 'warning' }
const changeLabel = { added: '新增', removed: '移除', changed: '已修改' }
const api = computed(() => props.resourceType === 'EXTERNAL_API')
const apiGroup = ref('')
const overview = ref(null)
const changesOnly = ref(true)
watch(changesOnly, () => { apiGroup.value = '' })
const folded = ref(new Set())
const sections = new Map()
function registerSection(key, element) {
  if (element) sections.set(key, element)
  else sections.delete(key)
}
function toggleSection(key) {
  if (folded.value.has(key)) folded.value.delete(key)
  else folded.value.add(key)
}
async function showBilling() {
  if (filterChanges.value) {
    changesOnly.value = false
    await nextTick()
  }
  apiGroup.value = 'billing'
  await jumpTo('billing')
}
async function jumpTo(key) {
  folded.value.delete(key)
  await nextTick()
  sections.get(key)?.querySelector('.section-toggle')?.focus({ preventScroll: true })
  sections.get(key)?.scrollIntoView?.({ block: 'start' })
}
watch(() => [props.original, props.snapshot, props.comparing, props.originalLabel, props.modifiedLabel], () => {
  apiGroup.value = ''
  changesOnly.value = true
  folded.value.clear()
})

function versionNotes(version) {
  if (!version) return {}
  const actor = version.publishBy || version.createBy || version.applicant
  const time = version.publishTime || version.createTime
  return { byline: [actor, time && String(time).replace('T', ' ')].filter(Boolean).join(' · '), note: version.changeSummary || version.changeLog }
}

const panes = computed(() => {
  const current = { side: 'right', label: props.modifiedLabel, caption: props.comparing ? '右侧 · 对比版本' : props.editing ? '预览来源' : '所选版本',
    ...versionNotes(props.modifiedVersion) }
  return props.comparing ? [{ side: 'left', label: props.originalLabel, caption: '左侧 · 基准版本', ...versionNotes(props.originalVersion) }, current] : [current]
})
const external = computed(() => isExternalResource(props.resourceType))
const preview = snapshot => external.value ? buildExternalPreview(snapshot, props.resourceType) : buildResourcePreview(snapshot, props.resourceType)
const left = computed(() => props.comparing ? preview(props.original) : { sections: [] })
const right = computed(() => preview(props.snapshot))
const identity = computed(() => right.value.identity || left.value.identity)
const apiPanes = computed(() => panes.value.map(pane => ({
  ...pane, api: pane.side === 'left' ? left.value.identity : right.value.identity,
  version: pane.side === 'left' ? props.originalVersion : props.modifiedVersion,
})))
function isExternalSection(row) {
  return external.value && (!row.left || row.left.externalRows) && (!row.right || row.right.externalRows)
}
const warning = computed(() => [
  left.value.warning && '左侧：' + left.value.warning,
  right.value.warning && (props.comparing ? '右侧：' : '') + right.value.warning,
].filter(Boolean).join(' '))
const rows = computed(() => props.comparing
  ? pairPreviewSections(left.value.sections, right.value.sections)
  : right.value.sections.map(section => ({ key: section.key, right: section, status: 'same' })))
const counts = computed(() => {
  const deltas = external.value ? rows.value.flatMap(row => compareExternalRows(row.left?.externalRows, row.right?.externalRows)) : rows.value
  return ['added', 'changed', 'removed'].map(status => ({
    status, label: status === 'changed' ? '修改' : changeLabel[status], count: deltas.filter(r => r.status === status).length,
  })).filter(item => item.count)
})
const changeCount = computed(() => counts.value.reduce((sum, item) => sum + item.count, 0))
const statusText = computed(() => {
  if (warning.value) return '部分内容无法预览'
  if (external.value && !changeCount.value && (left.value.protected || right.value.protected)) return '公开配置一致'
  return changeCount.value ? `${changeCount.value} 项配置有变化` : api.value ? '接口配置一致' : '预览内容一致'
})
const filterChanges = computed(() => !!(changesOnly.value && props.comparing && changeCount.value && !warning.value))
const visibleRows = computed(() => filterChanges.value ? rows.value.filter(row => row.status !== 'same') : rows.value)
const isBasic = row => (!row.left || row.left.basic) && (!row.right || row.right.basic)
const basicRows = computed(() => visibleRows.value.filter(isBasic))
function isDesigner(row) {
  const designer = right.value.designer
  if (!row.right || !designer || (props.comparing && row.left && left.value.designer?.type !== designer.type)) return false
  const { type, model } = designer
  switch (row.key) {
    case 'rule:rules': return Array.isArray(model.rules)
    case 'rule:nodes': return Boolean(model.nodes?.length || model.logicflow?.nodes?.length)
    case 'rule:cells': return type === 'CROSS' || Boolean(model.rowDimensions?.length && model.colDimensions?.length)
    case 'rule:scoreItems': return Array.isArray(model.scoreItems)
    case 'rule:dimensionGroups': return Array.isArray(model.dimensionGroups)
    case 'rule:script': return props.comparing && !!row.left && typeof model.script === 'string' && typeof left.value.designer?.model.script === 'string'
    case 'groups': return type === 'EXPERIMENT' && model.groups.length > 0
    default: return false
  }
}
const detailRows = computed(() => {
  const details = visibleRows.value.filter(row => !isBasic(row))
  if (api.value) {
    if (!props.comparing) return simpleApiSections(details)
    const order = apiPreviewGroups.flatMap(group => group.sections)
    return details.sort((a,b) => order.indexOf(a.key) - order.indexOf(b.key))
  }
  // 单独调整基础分、分段、连线或分流方式时，对比仍须保留完整的规则视图。
  const primary = primaryRow.value
  const showContext = details.some(r => r.key.startsWith('rule:')) ||
    (primary?.key === 'groups' && basicRows.value.some(r => ['routingMode', 'testRoutingMode'].includes(r.key)))
  const rest = details.filter(row => row !== primary)
  return [
    ...(primary && (details.includes(primary) || showContext) ? [primary] : []),
    ...rest.filter(row => row.key.startsWith('rule:')),
    ...rest.filter(row => !row.key.startsWith('rule:')),
  ]
})
const primaryRow = computed(() => rows.value.find(row => isDesigner(row) || row.key === 'rule:script'))
const activeGroups = computed(() => apiPreviewGroups.flatMap(group => {
  const items = detailRows.value.filter(row => group.sections.includes(row.key))
  if (!items.length) return []
  const changes = props.comparing ? items.reduce((sum,row) => sum + compareExternalRows(row.left?.externalRows, row.right?.externalRows)
    .filter(field => field.status !== 'same').length, 0) : 0
  return [{ ...group, changes }]
}))
const shownDetails = computed(() => {
  if (!api.value || !apiGroup.value) return detailRows.value
  const group = activeGroups.value.find(item => item.key === apiGroup.value)
  return group ? detailRows.value.filter(row => group.sections.includes(row.key)) : detailRows.value
})
// 版本和审批先呈现实际规则，保留原有基本信息、输入输出和技术详情。
const basicSection = Object.freeze({ key: 'preview:basic' })
const displaySections = computed(() => {
  const sections = [...shownDetails.value]
  if (basicRows.value.length) sections.splice(primaryRow.value && sections[0] === primaryRow.value ? 1 : 0, 0, basicSection)
  return sections
})
</script>
<style scoped>
.version-preview-summary {
  container: version-preview / inline-size;
  margin: 16px 0;
  color: var(--tianshu-text-primary);
  min-width: 0;
}
.api-groups { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; padding: 14px 0 10px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.api-groups button { border: 0; border-radius: 4px; background: transparent; padding: 6px 12px; color: var(--tianshu-text-secondary); font: inherit; font-size: 13px; cursor: pointer; }
.api-groups button:hover { color: var(--tianshu-primary-text); }
.api-groups button[aria-pressed=true] { color: var(--tianshu-primary-text); background: var(--tianshu-primary-soft-bg); font-weight: 600; }
.api-groups span { margin-left: 6px; font-variant-numeric: tabular-nums; font-size: 12px; }
.api-hint { font-size: 12px; font-weight: 400; color: var(--tianshu-text-secondary); }
.external-identity:not(.api-overview) { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; margin-bottom: 12px; font-size: 13px; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.external-identity:not(.api-overview) strong,
.external-identity:not(.api-overview) strong + code { color: var(--tianshu-text-primary); font-size: 15px; }
.external-identity code { color: var(--tianshu-primary-text); }
.preview-title, .preview-section h4 { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.preview-title { margin-bottom: 12px; font-size: 16px; }
.change-total, .credential-note { font-size: 12px; color: var(--tianshu-text-secondary); }
.change-total.added { color: var(--tianshu-success-text); }
.change-total.removed { color: var(--tianshu-danger-text); }
.change-total.changed { color: var(--tianshu-warning-text); }
.credential-note { margin: 8px 0 0; }
.preview-title .el-checkbox { margin-left: auto; }
.preview-jump { width: 150px; max-width: 100%; }
.section-toggle { display: inline-flex; align-items: center; gap: 6px; padding: 3px 0; background: none; border: none; color: inherit; font: inherit; cursor: pointer; text-align: left; }
.section-toggle span { color: var(--el-color-primary); }
.business-preview-head small { margin-left: 12px; font-size: 12px; color: var(--tianshu-text-secondary); }
.business-preview-head p { margin: 6px 0 0; font-size: 13px; white-space: pre-wrap; }
.pane-grid { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; }
.is-comparing .pane-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.business-preview-head > div { padding: 10px 14px; border-left: 3px solid var(--el-color-primary); background: var(--tianshu-bg-soft); font-size: 14px; overflow-wrap: anywhere; }
.business-preview-head span { margin-right: 12px; font-size: 12px; color: var(--tianshu-text-secondary); }
.preview-section { margin-top: 16px; }
.preview-section h4 { margin: 0; padding: 8px 0; font-size: 14px; }
.business-preview-card { padding: 12px; border: 1px solid var(--tianshu-border-subtle); border-radius: 4px; }
.is-changed .business-preview-card { border-color: var(--tianshu-warning-border); }
.is-added .business-preview-card { border-color: var(--tianshu-success-border); }
.is-removed .business-preview-card { border-color: var(--tianshu-danger-border); }
.basic-fields { margin: 0; font-size: 13px; }
.basic-field { display: grid; grid-template-columns: minmax(100px, 20%) minmax(0, 1fr); gap: 12px; padding: 8px 0; border-bottom: 1px solid var(--tianshu-border-subtle); line-height: 1.6; }
.is-comparing .basic-field { grid-template-columns: minmax(100px, 20%) repeat(2, minmax(0, 1fr)); }
.basic-field dt { color: var(--tianshu-text-secondary); }
.basic-field dd { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.basic-field dt .el-tag { margin-left: 4px; }
.basic-field dt { overflow-wrap: anywhere; }
.narrow-version-label { display: none; }
@container version-preview (max-width: 640px) {
  .is-comparing .pane-grid { grid-template-columns: minmax(0, 1fr); }
  .narrow-version-label { display: block; font-size: 12px; color: var(--tianshu-text-secondary); margin: 0 0 6px; }
  .is-comparing .basic-field { grid-template-columns: minmax(0, 1fr); gap: 8px; }
}
</style>
