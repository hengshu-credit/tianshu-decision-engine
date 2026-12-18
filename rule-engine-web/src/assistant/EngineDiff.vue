<template>
  <div class="change-set" :class="{ 'model-diff': model }">
    <div v-if="changes.length > 8" class="filters">
      <input type="search" placeholder="按字段或配置项搜索" aria-label="搜索变更" v-model="query" />
      <span>{{ rows.length }} / {{ changes.length }} 项</span>
    </div>
    <div class="diff-scroll" tabindex="0" aria-label="配置变更对照">
      <table aria-label="变更前后对照">
        <colgroup>
          <col v-if="model" class="col-object" />
          <col class="col-name" />
          <col />
          <col />
        </colgroup>
        <thead>
          <tr>
            <th v-if="model" scope="col">字段 / 范围</th>
            <th scope="col">{{ model ? '配置项' : '字段 / 路径' }}</th>
            <th scope="col">原值</th>
            <th scope="col" class="new-head">新值</th>
          </tr>
        </thead>
        <tbody v-for="group in groups" :key="group.key">
          <tr v-for="(row, i) in group.items" :key="row.index">
            <th v-if="model && !i" scope="rowgroup" :rowspan="group.items.length" class="field">
              <span class="tag" :class="row.kind">{{ row.kindLabel }}</span>
              <code v-if="row.name">{{ row.name }}</code>
            </th>
            <th scope="row" class="attribute" :title="row.source">{{ row.label }}</th>
            <td
              v-for="side in ['before', 'after']"
              :key="side"
              :class="side"
              :data-title="side === 'before' ? '原值' : '新值'"
            >
              <pre v-if="code" class="snippet">{{ row[side] }}</pre>
              <span v-else-if="row[side] == null || row[side] === '' || row[side] === '未绑定'" class="muted">{{
                empty(row[side])
              }}</span>
              <span v-else-if="typeof row[side] === 'boolean'" class="boolean" :class="{ yes: row[side] }">
                <app-icon :name="row[side] ? 'CircleCheck' : 'Remove'" />{{ row[side] ? '是' : '否' }}
              </span>
              <span
                v-else-if="row.key === 'executionTimeoutMs' && Number.isFinite(Number(row[side]))"
                :title="row[side] + ' 毫秒'"
                class="amount"
              >
                {{ Number(row[side]) / 1000 }} 秒
                <small>（{{ Number(row[side]).toLocaleString('zh-CN') }} ms）</small>
              </span>
              <span v-else-if="row.key === 'binding' && binding(row[side])" class="ref-value">
                <code v-if="binding(row[side]).name">{{ binding(row[side]).name }}</code>
                <span class="tag">{{ binding(row[side]).type }} #{{ binding(row[side]).id }}</span>
              </span>
              <div v-else-if="row.key === 'tiers' && Array.isArray(row[side])" class="pairs">
                <div v-for="(tier, n) in row[side]" :key="n">
                  <small>{{ tier.end == null ? '剩余笔数' : '至第 ' + tier.end + ' 笔' }}</small
                  ><strong>{{ tier.price }} 元/笔</strong>
                </div>
              </div>
              <div v-else-if="structured(row[side])" class="pairs objects">
                <div v-for="(v, key) in row[side]" :key="key">
                  <code>{{ key }}</code
                  ><span class="muted">=</span><strong>{{ display(v) }}</strong>
                </div>
                <span v-if="!Object.keys(row[side]).length" class="muted">空对象</span>
              </div>
              <span v-else class="value">{{ valueLabel(row.key, row[side]) }}</span>
            </td>
          </tr>
        </tbody>
      </table>
      <p v-if="!rows.length" class="muted">没有匹配的变更</p>
    </div>
  </div>
</template>
<script setup>
import { computed, ref } from 'vue'
import { pricingTypes, standards, tierBases } from '@/views/billing/billingControl'
import { isExactNumber, stringifyExactJson, parseExactJson } from '@/utils/exactJson'
const props = defineProps({ changes: { type: Array, required: true }, model: Boolean, code: Boolean })
const query = ref('')
const labels = {
  projectCode: '项目编码',
  projectName: '项目名称',
  listName: '名单库名称',
  listType: '名单类别',
  listCode: '名单编码',
  varLabel: '字段名称',
  varType: '字段类型',
  varCode: '字段编码',
  defaultValue: '默认值',
  varSource: '取值来源',
  unitPrice: '单价',
  currency: '币种',
  chargeType: '计费方式',
  name: '名称',
  code: '编码',
  description: '说明',
  method: '计价方式',
  standard: '计费标准',
  tiers: '价格档位',
  basis: '阶梯依据',
  singleSessionEnabled: '单会话登录',
  registrationEnabled: '开放注册',
  passwordRecoveryEnabled: '密码找回',
  fieldLabel: '显示名称',
  fieldType: '字段类型',
  recordResult: '记录字段结果',
  executionTimeoutMs: '执行超时',
  preloadOnStartup: '启动预加载',
  testParams: '测试入参',
  testInput: '测试入参',
  environmentVersionId: '环境版本 ID',
  target: '执行入口',
  inputMode: '入参模式',
  workers: '工作进程数',
  warmupCases: '预热验分用例',
  inputSchema: '输入契约',
  outputSchema: '输出契约',
  entrypoint: '执行入口',
  kind: '入口类型',
  scope: '作用范围',
  modelType: '模型类型',
  script: '脚本',
  paramsJson: '参数',
  binding: '变量绑定',
  status: '状态',
  modelName: '模型名称',
  modelCode: '模型编码',
}
const enumLabels = {
  method: pricingTypes,
  standard: standards,
  basis: tierBases,
  listType: { BLACK: '黑名单', GREY: '灰名单', WHITE: '白名单', OTHER: '其他' },
  chargeType: { COUNT: '按次', SUCCESS: '按成功笔数', DURATION: '按时长' },
  preloadOnStartup: { 0: '关闭', 1: '开启' },
  inputMode: { PAYLOAD: '整笔对象', PARAMETERS: '函数参数' },
  kind: { FUNCTION: '函数', FACTORY: '工厂' },
  scope: { GLOBAL: '全局', PROJECT: '项目' },
  varSource: { INPUT: '输入变量', CONSTANT: '常量', API: '外数接口', DB: '数据库', LIST: '名单' },
}
const refLabels = {
  VARIABLE: '变量',
  CONSTANT: '常量',
  DATA_OBJECT: '对象字段',
  DATA_OBJECT_ROOT: '数据对象',
  MODEL: '模型',
  MODEL_OUTPUT: '模型输出',
}
function binding(val) {
  const m = /^(?:(.*?) · )?([A-Z_]+) #(\d+)$/.exec(String(val))
  return m ? { name: m[1], type: refLabels[m[2]] || m[2], id: m[3] } : null
}
function empty(val) {
  return val === '未绑定' ? val : val === null ? '空值' : val === '' ? '空字符串' : '未设置'
}
function structured(val) {
  return val && typeof val === 'object' && !isExactNumber(val) && !Array.isArray(val)
}
function display(value) {
  if (value == null) return empty(value)
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (typeof value === 'object') return stringifyExactJson(value)
  return String(value)
}
function valueLabel(key, value) {
  const labels = Object.hasOwn(enumLabels, key) ? enumLabels[key] : {}
  return Object.hasOwn(labels, value) ? labels[value] : display(value)
}
function normalize(raw, key) {
  if (typeof raw === 'string' && ['testParams', 'testInput', 'paramsJson'].includes(key)) {
    try {
      return parseExactJson(raw)
    } catch {
      return raw
    }
  }
  return raw
}
function describe(change, index) {
  const source = change.path?.join(' › ') || change.field || ''
  const match =
    /^(INPUT|OUTPUT):(.+?)(?: · (fieldLabel|fieldType|defaultValue|recordResult|sourceOperand|targetOperand))?$/.exec(
      source,
    )
  const key = match ? match[3] || 'binding' : source.replace(/^\$\./, '')
  const kind = match ? match[1] : ['testParams', 'testInput'].includes(key) ? 'sample' : 'runtime'
  const kindLabel = { INPUT: '输入', OUTPUT: '输出', sample: '测试', runtime: '运行设置' }[kind]
  const label =
    match && key === 'binding'
      ? kind === 'OUTPUT'
        ? '输出目标'
        : '入参来源'
      : change.label || (Object.hasOwn(labels, key) ? labels[key] : key)
  return {
    index,
    source,
    key,
    kind,
    kindLabel,
    name: match?.[2] || '',
    label,
    before: normalize(change.before, key),
    after: normalize(change.after, key),
  }
}
const rows = computed(() =>
  props.changes
    .map(describe)
    .filter((row) =>
      [row.label, row.source, row.kindLabel].join(' ').toLowerCase().includes(query.value.trim().toLowerCase()),
    ),
)
const groups = computed(() => {
  const data = new Map()
  for (const row of rows.value) {
    const key = props.model ? row.kind + ':' + row.name : 'all'
    if (!data.has(key)) data.set(key, { key, items: [] })
    data.get(key).items.push(row)
  }
  return Array.from(data.values())
})
</script>
<style scoped>
.change-set {
  container: changes / inline-size;
  min-width: 0;
  margin: 12px 0 14px;
  font-size: 13px;
  line-height: 1.55;
  color: var(--tianshu-text-primary);
}
.filters {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.filters input {
  padding: 8px 12px;
  max-width: 100%;
  width: 270px;
  border: 1px solid var(--tianshu-border);
  border-radius: 8px;
  color: inherit;
  background: var(--tianshu-bg-surface);
}
.diff-scroll {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 10px;
  max-height: min(460px, 52dvh);
  overflow: auto;
  background: var(--tianshu-bg-surface);
}
table {
  width: 100%;
  border-spacing: 0;
  table-layout: fixed;
  border-collapse: separate;
  text-align: left;
  color: inherit;
}
.col-object {
  width: 25%;
}
.col-name {
  width: 29%;
}
.model-diff .col-name {
  width: 18%;
}
th,
td {
  padding: 11px 15px;
  text-align: left;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  overflow-wrap: anywhere;
  vertical-align: middle;
}
thead th {
  background: var(--tianshu-bg-muted);
  position: sticky;
  top: 0;
  z-index: 1;
  font-size: 12px;
  color: var(--tianshu-text-secondary);
  font-weight: 600;
}
.new-head,
.after strong,
.yes {
  color: var(--tianshu-primary-text);
}
.after {
  background: color-mix(in srgb, var(--tianshu-primary-soft-bg) 40%, transparent);
  font-weight: 500;
}
.field {
  border-right: 1px solid var(--tianshu-border-subtle);
  font-weight: 500;
}
.field code {
  display: block;
  margin-top: 5px;
}
.amount small,
.pairs small {
  display: inline;
  margin: 0;
  white-space: nowrap;
}
.pairs.objects > div {
  justify-content: flex-start;
  gap: 5px;
}
.attribute {
  font-weight: 500;
}
.before {
  color: var(--tianshu-text-secondary);
}
tbody:last-child tr:last-child > * {
  border-bottom: none;
}
tbody:last-child .field {
  border-bottom: none;
}
code,
.amount {
  font-variant-numeric: tabular-nums;
}
code {
  font:
    12px/1.55 ui-monospace,
    Consolas,
    monospace;
  color: inherit;
  overflow-wrap: anywhere;
}
.muted,
small,
.filters span {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  font-weight: 400;
}
p.muted {
  text-align: center;
}
.tag,
.boolean,
.ref-value {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}
.tag {
  padding: 2px 7px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-muted);
  border-radius: 5px;
  font-size: 12px;
  font-weight: 500;
}
.tag.INPUT,
.tag.sample,
.ref-value .tag {
  background: var(--tianshu-primary-soft-bg);
  color: var(--tianshu-primary-text);
}
.tag.OUTPUT {
  color: var(--tianshu-success-text, var(--el-color-success));
  background: var(--el-color-success-light-9);
}
.pairs {
  display: grid;
  gap: 5px;
}
.pairs > div {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 5px 10px;
}
.pairs strong {
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}
.snippet,
.value {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.snippet {
  margin: 0;
  font:
    12px/1.65 ui-monospace,
    Consolas,
    monospace;
  max-height: 260px;
  overflow: auto;
}
@container changes (max-width:650px) {
  table,
  tbody,
  tr,
  td,
  th {
    display: block;
    width: 100%;
    box-sizing: border-box;
  }
  thead,
  colgroup {
    display: none;
  }
  tbody + tbody {
    border-top: 1px solid var(--tianshu-border);
  }
  .field,
  .attribute,
  td {
    padding: 7px 12px;
    border: 0;
  }
  .field {
    display: flex;
    align-items: center;
    gap: 8px;
    background: var(--tianshu-bg-muted);
    padding-block: 10px;
  }
  .field code {
    margin: 0;
  }
  .attribute {
    font-weight: 600;
  }
  td {
    display: grid;
    grid-template-columns: 36px minmax(0, 1fr);
    gap: 6px;
  }
  td::before {
    content: attr(data-title);
    font-size: 12px;
    color: var(--tianshu-text-tertiary);
  }
  tr + tr {
    border-top: 1px solid var(--tianshu-border-subtle);
  }
  .pairs > div {
    justify-content: flex-start;
  }
}
</style>
