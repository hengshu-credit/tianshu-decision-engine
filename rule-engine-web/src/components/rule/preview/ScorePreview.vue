<template>
  <div class="score-preview">
    <div class="score-headline">
      <span class="base" :class="{ changed: baseChanged }">基础分 <b>{{ initialScore }}</b></span>
      <span class="counts"><template v-if="advanced">{{ definitionModel.dimensionGroups?.length || 0 }} 个维度组 · </template>{{ rows.length }} 个评分项</span>
      <span v-if="resultField" class="target" :class="{ changed: targetChanged }">结果字段 <content-reference :value="resultField" wrap /></span>
      <span v-if="running && verified" class="hit-count">命中 {{ hitCount }} 项</span>
      <span v-if="running" class="total">最终得分 <b>{{ displayScore(total) ?? '未记录' }}</b></span>
    </div>
    <div ref="scroll" class="score-scroll" tabindex="0" :aria-label="advanced ? '复杂评分卡明细' : '评分卡明细'">
      <table class="sc-table" :class="{ advanced, running }">
        <thead>
          <tr>
            <th v-if="advanced" scope="col" rowspan="2" class="group-column">维度组</th>
            <th v-if="advanced" scope="col" rowspan="2" class="order-column">顺序</th>
            <th scope="col" rowspan="2" class="condition-column">评估条件</th>
            <th scope="colgroup" :colspan="advanced ? 4 : 3" class="calc">分值计算</th>
            <th v-if="running" scope="colgroup" colspan="3">本次执行</th>
          </tr>
          <tr>
            <th scope="col" class="calc">原始分</th>
            <th v-if="advanced" scope="col">组权重</th>
            <th scope="col">{{ advanced ? '维度权重' : '权重' }}</th>
            <th scope="col">加权分</th>
            <template v-if="running">
              <th scope="col">状态</th><th scope="col">计入分</th><th scope="col">累计分</th>
            </template>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.key" :class="[row.status, { 'group-start': row.groupSpan }]">
            <template v-if="row.groupSpan">
              <th scope="rowgroup" :rowspan="row.groupSpan" class="group-name" :class="{ changed: row.labelChanged, extended: row.groupSpan > 4 }">
                <span>{{ row.group.groupLabel || row.group.groupName || '未命名组' }}
                  <small>{{ row.groupSpan }} 个评分项</small>
                </span>
              </th>
            </template>
            <td v-if="advanced"><span class="order">{{ row.order }}</span></td>
            <td class="evaluation" :class="{ changed: row.conditionChanged || row.fieldChanged }">
              <div class="condition-line">
                <template v-if="!row.formulaText">
                  <content-reference v-if="row.field" :value="row.field" :mode="running ? 'trace' : 'configuration'" wrap />
                  <span v-else>{{ row.label || '—' }}</span>
                  <span class="comparison" :title="row.operator">
                    <b>{{ row.symbol }}</b><strong v-if="row.hasValue">{{ row.threshold }}</strong>
                  </span>
                </template>
                <span v-else class="formula">{{ row.formulaText }}</span>
                <span v-if="running && !row.unconditional && !row.compound && ['hit', 'miss'].includes(row.status)" class="reading">
                  实际值 <b>{{ row.record?.inputValue ?? '未记录' }}</b>
                </span>
              </div>
            </td>
            <td class="numeric calc" :class="{ changed: row.pointsChanged }">{{ signed(row.score) }}</td>
            <td v-if="row.groupSpan" class="group-weight" :rowspan="row.groupSpan" :class="{ changed: row.groupChanged, extended: row.groupSpan > 4 }"><span>× {{ row.group.weight ?? 1 }}</span></td>
            <td v-if="row.fieldSpan" class="dimension-weight" :rowspan="row.fieldSpan" :class="{ changed: row.weightChanged, extended: row.fieldSpan > 4 }"><span>× {{ row.weight }}</span></td>
            <td class="numeric weighted" :class="{ changed: row.groupChanged || row.pointsChanged || row.weightChanged }"
              :title="row.formula"><strong :class="{ minus: row.weighted < 0 }">{{ signed(displayScore(row.weighted)) }}</strong></td>
            <template v-if="running">
              <td class="state"><span>{{ stateLabels[row.status] }}</span></td>
              <td class="numeric">{{ row.status === 'hit' ? signed(displayScore(row.record.score)) : row.status === 'missing' ? '—' : '0' }}</td>
              <td class="numeric">{{ displayScore(row.subtotal) ?? '—' }}</td>
            </template>
          </tr>
          <tr v-if="!rows.length"><td :colspan="(advanced ? 7 : 4) + (running ? 3 : 0)">暂无评分项</td></tr>
        </tbody>
        <tfoot v-if="resultRow && !levelRows.length"><tr><th :colspan="advanced ? 9 : 6">{{ resultRow.dimension }}</th><td>{{ resultRow.subtotalDisplay }}</td></tr></tfoot>
      </table>
    </div>
    <section v-if="subScores.length" class="score-parts" aria-label="各维度原始子分">
      <strong>未加权子分</strong>
      <span v-for="part in subScores" :key="part.index">
        {{ part.label }} → <content-reference :value="part.operand" :mode="running ? 'trace' : 'configuration'" wrap />
        <b v-if="running">{{ part.value ?? '未记录' }}</b>
      </span>
    </section>
    <section v-if="levelRows.length" class="level-summary" aria-label="等级判定">
      <h4>等级判定 <span v-if="!levelCode">未启用</span>
        <span v-else>{{ levelCode }}<template v-if="running"> · {{ output?.[levelCode] ?? resultRow?.subtotalDisplay ?? '未记录' }}</template></span>
      </h4>
      <div v-for="(row, index) in levelRows" :key="index" class="level-line" :class="row.status">
        <span>{{ index + 1 }}</span><span>{{ row.condition }}</span><span>→ {{ row.result }}</span>
        <span v-if="running && levelCode">{{ row.actual }}</span>
        <strong v-if="running && levelCode">{{ stateLabels[row.status] }}</strong>
      </div>
    </section>
    <div class="score-note">
      <span v-if="advanced">组得分 = 组权重 × 各维度（原始分 × 维度权重）之和。每个维度按顺序取首个满足项，全部未命中计 0 分。</span>
      <span v-else>加权分 = 原始分 × 权重。仅命中项计入总分。</span>
    </div>
    <section class="score-formula" :class="{ 'advanced-formula': advanced }" aria-label="计算公式预览">
      <h4>计算公式预览</h4>
      <div class="expression" :class="{ many: visibleTerms.length > 3 }">
        <strong class="formula-start">
          <span class="formula-literal">{{ resultName }}</span>
          <span v-if="running && verified && !visibleTerms.length" class="formula-total"> = {{ displayScore(total) }}</span>
          <template v-else> = <span class="formula-literal" :class="{ changed: baseChanged }">{{ initialScore }}</span></template>
        </strong>
        <span v-for="term in visibleTerms" :key="term.key" class="term">
          <b>+</b>
          <span class="operand" :class="{ changed: term.changed, 'is-hit': running, multiple: term.dimensions.length > 1 }">
            <small v-if="term.label">{{ term.label }}</small>
            <code>
              <span v-if="advanced" class="group-factor" :class="{ 'weight-change': term.groupChanged }" title="组权重"><template
                v-if="term.groupWeight !== 1 || term.groupChanged"><span class="formula-literal">{{ term.groupWeight }}</span> × </template>(</span>
              <template v-for="(dimension, i) in term.dimensions" :key="dimension.key">
                <span v-if="i" class="plus"> + </span>
                <span class="formula-dimension">
                  <span :class="{ 'branch-hit': running }">
                    <template v-if="!advanced && !running">满足（</template>
                    <template v-for="(token, j) in dimension.condition" :key="j"><br v-if="token.breakBefore">{{ token.text }}<template
                      v-if="token.actual != null">(<b class="formula-reading" title="实际值">{{ token.actual }}</b>)</template></template>
                    <template v-if="!advanced && !running">）时计 </template>
                    <template v-if="running"> → </template>
                    <span v-if="dimension.score != null" :class="{ 'formula-literal': !running, chosen: running, 'term-value': running && verified && !term.calculated }">{{ dimension.score }}</span>
                  </span>
                  <span v-if="dimension.weight !== 1 || dimension.weightChanged" class="dimension-factor"
                    :class="{ 'weight-change': dimension.weightChanged }" :title="advanced ? '维度权重' : '权重'"> × <span :class="{ 'formula-literal': !advanced }">{{ dimension.weight }}</span></span>
                </span>
              </template>
              <span v-if="advanced">)</span>
            </code>
            <span v-if="running && verified && term.calculated" class="term-result">= <strong class="term-value">{{ displayScore(term.value) }}</strong></span>
          </span>
        </span>
        <strong v-if="running && verified && visibleTerms.length" class="formula-total">= {{ displayScore(total) }}</strong>
        <span v-if="running && !verified" class="formula-warning">执行记录不足或与配置不一致，无法还原完整算式。</span>
      </div>
    </section>
  </div>
</template>

<script>
import { scoreConditionRoot } from '@/utils/decisionConditionTree'
import ContentReference from '@/components/common/ContentReference.vue'
import { formatConditionTreeDescription } from '@/utils/expressionDisplay'
import { findConditionOperator } from '@/constants/conditionOperators'
import { thresholdCondition, normalizeScorecardLevelVar } from '@/utils/scorecardLevel'
import { operandDisplay } from '@/utils/operand'
import { scoreComparison, scoreTerms, verifiedTotal } from './scoreFormula'

function fieldOf(item, legacy) {
  if (item?.operand || item?.leftOperand) return item.operand || item.leftOperand
  if (item?.varCode || item?._varId != null) return item
  if (legacy?.condVar) return { varCode: legacy.condVar, varLabel: legacy.conditionLabel, varType: legacy.condVarType, _varId: legacy._varId, _refType: legacy._refType }
  return null
}

function changed(lane, ...keys) {
  return lane && (['added', 'removed'].includes(lane.status) || lane.fields.some(f => keys.includes(f.key) && f.status !== 'unchanged'))
}

// 沿用设计器的权重展示精度。实际得分与追踪的核对仍使用原始值。
function displayScore(value) {
  const n = Number(value)
  return Number.isFinite(n) && !Number.isInteger(n) ? Number(n.toPrecision(15)) : value
}

export default {
  components: { ContentReference },
  props: {
    modelType: String, definitionModel: Object, running: Boolean, settings: Object,
    levelTrace: { type: Array, default: () => [] },
    records: { type: Array, default: () => [] }, lanes: { type: Array, default: () => [] }, side: String, output: { default: null },
  },
  computed: {
    advanced() { return this.modelType === 'SCORE_ADV' },
    initialScore() { return this.definitionModel.initialScore ?? 0 },
    baseChanged() { return changed(this.settings, 'initialScore') },
    targetChanged() { return changed(this.settings, 'resultVar') },
    hitCount() { return this.rows.filter(row => row.status === 'hit').length },
    resultField() { return fieldOf(this.definitionModel.resultVar) },
    resultName() { return this.resultField?.code || this.resultField?.varCode || '总分' },
    terms() { return scoreTerms(this.rows, this.advanced, this.running) },
    visibleTerms() { return this.terms.filter(term => term.dimensions.length) },
    subScores() {
      if (!this.advanced) return []
      return (this.definitionModel.dimensionGroups || []).flatMap((group, gi) =>
        (group.dimensions || []).flatMap((dim, di) => {
          const operand = dim.subScoreOperand
          if (!operand) return []
          const index = (gi + 1) + '.' + (di + 1)
          return [{ index, label: dim.varLabel || '维度 ' + index, operand, value: this.output?.[operand.code || operand.value] }]
        }))
    },
    levelCode() {
      const field = normalizeScorecardLevelVar(this.definitionModel)
      return field.operand?.code || field.varCode
    },
    levelRows() {
      return (this.definitionModel.thresholds || []).map((row, index) => ({
        condition: thresholdCondition(row),
        result: row.resultOperand ? operandDisplay(row.resultOperand) : row.result ?? '未配置',
        status: this.running ? 'missing' : '',
        ...this.levelTrace[index],
      }))
    },
    resultRow() { return this.records.find(row => row.isResult) },
    stateLabels() { return { hit: '✓ 命中', miss: '未命中', skipped: '— 跳过', missing: '未记录' } },
    total() {
      const code = this.resultField?.code ?? this.resultField?.varCode
      return (code && this.output?.[code]) ?? (this.rows.length ? this.rows.at(-1)?.subtotal : this.records.find(row => row.initial)?.score)
    },
    rows() {
      const model = this.definitionModel
      const list = []
      const indexKey = this.side + 'Index'
      const lookup = lanes => new Map((lanes || []).filter(lane => lane[indexKey] != null).map(lane => [lane[indexKey], lane]))
      const root = lookup(this.lanes)
      if (this.advanced) {
        for (const [gi, group] of (model.dimensionGroups || []).entries()) {
          const first = list.length
          const header = root.get(gi)
          const dims = lookup(header?.children)
          for (const [di, dim] of (group.dimensions || []).entries()) {
            const rules = dim.rules || []
            const dimension = dims.get(di)
            const details = lookup(dimension?.children)
            rules.forEach((rule, i) => {
              const lane = details.get(i)
              const root = scoreConditionRoot(rule)
              const conditions = root.children || []
              const compound = root.op === 'OR' || conditions.some(child => child.type === 'group')
              const condition = conditions[0] || {}
              const field = fieldOf(dim)
              const left = fieldOf(condition)
              const same = field && left && (field.refId ?? field._varId) != null &&
                String(field.refId ?? field._varId) === String(left.refId ?? left._varId) &&
                (field.refType ?? field._refType) === (left.refType ?? left._refType)
              const formulaText = !conditions.length ? '无条件' : conditions.length === 1 && same ? ''
                : formatConditionTreeDescription(root)
              list.push({ group, weight: dim.weight ?? 1, field, fieldSpan: i ? 0 : rules.length, label: dim.varLabel,
                order: i + 1, key: [gi, di, i].join('/'), score: rule.score ?? 0, condition, conditions: compound ? [] : conditions, formulaText, unconditional: !conditions.length, compound: compound || conditions.length > 1,
                groupChanged: changed(header, 'weight'), labelChanged: changed(header, 'label'), fieldChanged: changed(dimension, 'operand'),
                pointsChanged: changed(lane, 'score'), weightChanged: changed(dimension, 'weight'),
                conditionChanged: changed(lane, 'op') || lane?.children.some(c => c.status !== 'unchanged') })
            })
          }
          if (list.length > first) list[first].groupSpan = list.length - first
        }
      } else {
        for (const [i, item] of (model.scoreItems || []).entries()) {
          const lane = root.get(i)
          const field = fieldOf(item, item)
          list.push({ key: i, fieldSpan: 1, field, label: item.conditionLabel || item.label,
            condition: { ...item, operator: item.condOperator || item.operator },
            formulaText: !field || !(item.condOperator || item.operator) ? item.condition || '无条件' : '',
            weight: item.weight ?? 1, score: item.score ?? 0, pointsChanged: changed(lane, 'score'),
            weightChanged: changed(lane, 'weight'), fieldChanged: changed(lane, 'leftOperand'),
            conditionChanged: changed(lane, 'operator', 'condition', 'rightOperand') })
        }
      }
      // 只在完整编译顺序可还原时逐行关联，缺失追踪不能把下一项的分数挪到上一行。
      const records = this.records.filter(item => !item.isResult && !item.initial)
      let subtotal = this.initialScore
      return list.map((row, i) => {
        const c = row.condition
        const option = findConditionOperator(c.operator, c.leftOperand?.valueType || c.varType || c.condVarType, c.leftOperand || c)
        const operator = option?.label || c.operator
        // 编译器先合并组、维度权重，再乘原始分。执行记录中的 score 已经加权。
        const groupWeight = row.group?.weight ?? 1
        const weighted = row.score * (groupWeight * row.weight)
        const factors = this.advanced ? [row.score, groupWeight, row.weight] : [row.score, row.weight]
        const record = records.length === list.length ? records[i] : null
        const status = !this.running ? '' : record?.status || (record?.hit == null ? 'missing' : record.hit ? 'hit' : 'miss')
        if (status === 'hit') subtotal = record.subtotalDisplay
        if (status === 'missing') subtotal = null
        const value = option?.noValue ? '' : c.rightOperand ? operandDisplay(c.rightOperand) : c.condValue ?? c.value ?? '—'
        return { ...row, operator, ...scoreComparison(c, operator, value), hasValue: !option?.noValue,
          weighted, record, status, subtotal, formula: factors.join(' × ') + ' = ' + displayScore(weighted) }
      })
    },
    verified() { return verifiedTotal(this.terms, this.initialScore, this.total) },
  },
  mounted() {
    this.locateResult()
    if (typeof ResizeObserver !== 'undefined') {
      this.sizeObserver = new ResizeObserver(() => this.locateResult())
      this.sizeObserver.observe(this.$refs.scroll)
    }
  },
  beforeUnmount() { this.sizeObserver?.disconnect() },
  watch: {
    rows: { flush: 'post', handler() { this.locatedRows = null; this.locateResult() } },
  },
  methods: {
    displayScore,
    signed(value) { return value > 0 ? '+' + value : String(value) },
    locateResult() {
      const scroll = this.$refs.scroll
      if (!scroll?.clientHeight) return
      const header = scroll.querySelector('thead').offsetHeight
      scroll.style.setProperty('--score-header-height', header + 'px')
      // 抽屉和页签首次可见时只定位表格内部，不改变页面或其他版本的滚动位置。
      if (this.locatedRows === this.rows) return
      this.locatedRows = this.rows
      const cell = scroll.querySelector(this.running ? 'tbody tr.hit' : 'tbody .changed')
      const target = cell?.closest('tr')
      scroll.scrollTop = 0
      if (!target || scroll.scrollHeight <= scroll.clientHeight) return
      const rect = target.getBoundingClientRect()
      const offset = rect.top - scroll.getBoundingClientRect().top
      if (offset + rect.height > scroll.clientHeight) {
        scroll.scrollTop = offset - header - Math.max(0, (scroll.clientHeight - header - rect.height) / 2)
      }
    },
  },
}
</script>

<style scoped>
.score-parts, .score-parts > span { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; min-width: 0; overflow-wrap: anywhere; }
.score-parts { gap: 12px; padding: 12px; background: var(--tianshu-bg-soft); }
.score-parts b { color: var(--tianshu-primary-text); }
.level-summary { margin: 12px 0; border: 1px solid var(--tianshu-border-subtle); border-radius: 6px; }
.level-summary h4 { margin: 0; padding: 10px 12px; background: var(--tianshu-bg-soft); }
.level-summary h4 span { margin-left: 12px; color: var(--tianshu-primary-text); }
.level-line { display: grid; grid-template-columns: 24px 2fr 1fr 1fr auto; align-items: center; gap: 8px; padding: 8px 12px; overflow-wrap: anywhere; border-top: 1px solid var(--tianshu-border-subtle); }
.level-line.hit { color: var(--tianshu-success-text); background: var(--tianshu-success-bg); }
.level-line.skipped { color: var(--tianshu-text-tertiary); }
@media (max-width: 720px) { .level-line { display: flex; flex-wrap: wrap; } }
.score-preview { min-width: 0; max-width: 1520px; margin: 12px auto; font-size: 13px; }
.score-headline { padding: 12px 16px; border: 1px solid var(--tianshu-border-subtle); border-bottom: 0; border-radius: 6px 6px 0 0; background: var(--tianshu-bg-soft); }
.score-headline .counts { font-size: 12px; }
.score-headline .target { margin-left: auto; }
.score-headline .base b, .score-headline .total b { font-size: 20px; }
.group-name { text-align: left; padding-left: 16px; }
.group-name small { display: block; margin-top: 6px; color: var(--tianshu-text-tertiary); font-weight: 400; }
.group-column { width: 13%; }
.condition-column { width: 46%; }
.advanced .condition-column, .running .condition-column { width: 34%; }
.advanced.running .condition-column { width: 30%; }
.order-column { width: 6%; }
.order { font: 12px Consolas, monospace; color: var(--tianshu-text-secondary); }
.sc-table .calc { border-left: 2px solid var(--tianshu-border); }
.sc-table .group-start > * { border-top: 2px solid var(--tianshu-border); }
.sc-table .weighted strong { color: var(--tianshu-primary-text); font-size: 14px; }
.sc-table .weighted strong.minus { color: var(--tianshu-danger-text); }
.sc-table .weighted.changed strong { color: inherit; }
.sc-table tbody :is(th, td).changed { background: var(--preview-fill); box-shadow: inset 0 0 0 1px var(--preview-accent); }
.sc-table .hit .state span { display: inline-block; border: 1px solid var(--tianshu-success-border); border-radius: 4px; padding: 1px 6px; }
.state { white-space: nowrap; }
.sc-table tbody tr:hover td:not(.changed) { box-shadow: inset 0 -2px var(--tianshu-info-border); }
.score-headline, .score-note { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 20px; color: var(--tianshu-text-secondary); }
.score-headline > span { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.score-headline b { font-size: 16px; color: var(--tianshu-text-primary); }
.score-headline .total b, .formula-total { color: var(--tianshu-success-text); }
.score-scroll { overflow: auto; max-width: 100%; max-height: clamp(240px, 34vh, 480px); }
.sc-table thead { position: sticky; top: 0; z-index: 2; }
.sc-table .extended { vertical-align: top; }
.sc-table .extended > span { display: block; position: sticky; top: calc(var(--score-header-height, 80px) + 10px); }
.score-headline .changed, .formula-start .changed {
  background: var(--preview-fill);
  box-shadow: inset 0 0 0 1px var(--preview-accent);
  border-radius: 4px;
  padding: 2px 6px;
}
.sc-table { width: 100%; min-width: 560px; border-collapse: collapse; font-size: 13px; font-variant-numeric: tabular-nums; }
.advanced { min-width: 714px; }
.running { min-width: 830px; }
.advanced.running { min-width: 1060px; }
.formula { white-space: pre-wrap; overflow-wrap: anywhere; }
th,td { border: 1px solid var(--tianshu-border-subtle); text-align: center; vertical-align: middle; padding: 11px 10px; }
th { font-weight: 600; }
thead th { padding-block: 10px; white-space: nowrap; color: var(--tianshu-text-secondary); background: var(--tianshu-bg-soft); }
thead tr:first-child th { color: var(--tianshu-text-primary); background: var(--tianshu-bg-muted); }
tbody th,td[rowspan]:not([rowspan="1"]) { background: var(--tianshu-bg-soft); }
.evaluation { min-width: 260px; text-align: left; overflow-wrap: anywhere; }
.condition-line { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 10px; }
.comparison { display: inline-flex; gap: 8px; align-items: baseline; }
.comparison b { color: var(--tianshu-text-secondary); }
.comparison strong { color: var(--tianshu-text-primary); }
.reading { font-size: 12px; color: var(--tianshu-text-secondary); }
.reading b { color: var(--tianshu-text-primary); }
.numeric { text-align: right; padding-right: 18px; }
.weighted { font-weight: 600; }
.hit td:not([rowspan]), .hit td[rowspan="1"] { background: var(--tianshu-success-bg); }
.hit .state { color: var(--tianshu-success-text); font-weight: 600; }
.skipped td { background: var(--tianshu-bg-soft); color: var(--tianshu-text-tertiary); }
.score-note { font-size: 12px; line-height: 1.6; padding: 10px 14px; background: var(--tianshu-bg-soft); border: 1px solid var(--tianshu-border-subtle); border-top: 0; }
.score-formula {
  --score-hit-line: color-mix(in srgb, var(--tianshu-success-text) 60%, var(--tianshu-success-border));
  --score-dimension-text: var(--tianshu-primary-text);
  margin-top: 16px; padding: 14px 16px; border-radius: 6px;
  background: var(--tianshu-warning-bg);
  border: 1px solid var(--tianshu-warning-border);
}
/* 深色下公式底色与审批差异色叠加，维度文字需要比普通表面更亮。 */
[data-theme="dark"] .score-formula {
  --score-dimension-text: color-mix(in srgb, var(--tianshu-primary-text) 65%, var(--tianshu-text-primary));
}
.score-formula h4 { font-size: 14px; margin: 0 0 12px; color: var(--tianshu-text-primary); }
.expression, .term { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; line-height: 1.65; overflow-wrap: anywhere; }
.term { min-width: 0; max-width: 100%; flex-wrap: nowrap; }
.formula-start, .term > b, .plus, .group-factor { color: var(--tianshu-text-secondary); }
.formula-literal { background: rgba(0, 0, 0, 0.05); color: var(--tianshu-warning-text); padding: 1px 5px; border-radius: 3px; font-family: Consolas, monospace; }
.operand {
  min-width: 0; border-radius: 4px; padding: 5px 9px; overflow-wrap: anywhere;
  background: var(--tianshu-designer-alt-bg);
  border: 1px solid var(--tianshu-designer-alt-border);
  color: var(--tianshu-warning-text);
}
.operand.changed { border-color: var(--preview-accent); background: var(--preview-fill); }
.operand small { display: block; font-weight: 600; font-size: 12px; }
.operand code { font: 13px/1.8 Consolas, monospace; }
.advanced-formula .formula-dimension { color: var(--score-dimension-text); }
.operand.is-hit:not(.multiple) { border-color: var(--score-hit-line); }
.multiple.is-hit .formula-dimension {
  display: inline-block;
  max-width: 100%;
  border: 1px solid var(--score-hit-line);
  border-radius: 4px;
  padding: 1px 5px;
  margin-block: 2px;
  box-sizing: border-box;
}
.group-factor, .dimension-factor { white-space: nowrap; }
.weight-change { font-weight: 700; text-decoration: underline; text-underline-offset: 3px; }
.formula-reading { color: var(--score-dimension-text); }
.chosen { font-weight: 700; color: var(--tianshu-success-text); background: var(--tianshu-success-bg); padding: 1px 3px; border-radius: 3px; }
.expression.many { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 390px), 1fr)); }
.many > :not(.term) { grid-column: 1 / -1; }
.many .operand { flex: 1; }
.term-result, .formula-total { white-space: nowrap; font-variant-numeric: tabular-nums; }
.term-result { color: var(--tianshu-text-secondary); margin-inline-start: 8px; }
.term-result .term-value { color: var(--tianshu-text-primary); font-size: 14px; }
.formula-total { font-size: 17px; }
.formula-warning { color: var(--tianshu-warning-text); }
</style>
