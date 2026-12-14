<template>
  <div class="script-diff">
    <div class="diff-tools">
      <span v-if="changes.length">共 {{ changes.length }} 行差异</span>
      <span v-else>两版源码一致</span>
      <el-switch v-model="references" active-text="显示引用名称与版本" />
      <el-checkbox v-if="changes.length" v-model="only">只看差异</el-checkbox>
    </div>
    <div class="config-panes" :class="{ paired: !single }" :style="{ '--rows': rows.length + 1 }">
      <section v-for="side in single ? ['after'] : ['before', 'after']" :key="side"
        class="config-only highlight" :class="side">
        <div class="version-label">{{ side === 'before' ? leftLabel : rightLabel }}</div>
        <pre class="ql-script-preview__code"><span v-for="(row, i) in rows" :key="i" class="code-row"
          :class="{ changed: row.changed && row[side], gap: !row[side] }"><span class="line-number" aria-hidden="true" :data-label="row[side]?.number"></span><span class="sign" aria-hidden="true" :data-label="row.changed && row[side] ? side === 'before' ? '−' : '+' : ''"></span><code v-if="row[side]"><template v-for="(token, j) in row[side].tokens" :key="j"><component
            :is="token.changed ? (side === 'before' ? 'del' : 'ins') : 'span'"><span v-if="references && token.parts"
            class="content-ref"><span v-for="part in token.parts" :key="part.key" :class="contentPartClass(part)"
              :title="part.title" :data-content-part="part.key" :data-label="part.key !== 'code' ? part.text : undefined">{{ part.key === 'code' ? token.text : '' }}</span></span><template v-else>{{ token.text }}</template></component></template>{{ row[side].ending }}</code></span></pre>
      </section>
    </div>
    <div v-if="bindings.length" class="binding-diff">
      <strong>变量引用变化</strong>
      <div v-for="field in bindings" :key="field.id">
        {{ field.name }} · {{ field.label }}
        <span class="inline-change"><del>{{ field.leftText }}</del> → <ins>{{ field.rightText }}</ins></span>
      </div>
    </div>
  </div>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import DiffMatchPatch from 'diff-match-patch'
import { contentPartClass } from '@/utils/contentReference'
import { normalizeQlEditorReferences } from '@/utils/qlEditorIntelligence'
import { historicalBindingReferences } from '@/utils/versionSnapshot'
import { collectQlScriptReferences, qlReferenceDisplayParts } from '@/utils/qlScriptReferences'
import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'

const props = defineProps({ before: Object, after: Object, single: Boolean, leftLabel: String, rightLabel: String,
  leftCatalog: Object, rightCatalog: Object })
const references = ref(true)
const only = ref(false)
watch(() => [props.before, props.after], () => { only.value = false })
const bindings = computed(() => {
  const diff = buildRuleVersionDiff({ modelType: 'SCRIPT', leftModelJson: props.before, rightModelJson: props.after })
  return diff.script.refLanes.flatMap(lane => lane.fields.filter(f => f.status !== 'unchanged')
    .map(f => ({ ...f, id: lane.key + f.key, name: (lane.right || lane.left).title })))
})

// 先按原始行对齐，再按词元比较。完整保留数值和运算符，引用色块不参与源码差异。
function align(before, after) {
  const ids = new Map()
  const encode = items => items.map(item => {
    if (!ids.has(item.text)) ids.set(item.text, String.fromCharCode(ids.size + 1))
    return ids.get(item.text)
  }).join('')
  // 超长单行或超大脚本避免词元编号碰撞，保留两侧原文由完整代码对比查看。
  if (before.length + after.length > 60000) return Array.from({ length: Math.max(before.length, after.length) },
    (_, i) => ({ before: before[i], after: after[i], changed: before[i]?.text !== after[i]?.text }))
  const ops = new DiffMatchPatch().diff_main(encode(before), encode(after), false)
  const output = []
  let l = 0, r = 0, a = 0, b = 0
  function flush() {
    while (a < l || b < r) output.push({ changed: true, before: a < l ? before[a++] : null, after: b < r ? after[b++] : null })
  }
  for (const [op, sequence] of ops) {
    if (op === -1) l += sequence.length
    else if (op === 1) r += sequence.length
    else {
      flush()
      for (let i = 0; i < sequence.length; i++) output.push({ before: before[l++], after: after[r++] })
      a = l
      b = r
    }
  }
  flush()
  return output
}

function lines(model, catalog) {
  const source = (model.script || '').replace(/\r\n?/g, '\n')
  const refs = Array.isArray(model.scriptVarRefs) ? model.scriptVarRefs : []
  const options = normalizeQlEditorReferences(catalog?.references ?? historicalBindingReferences(refs))
  const matches = collectQlScriptReferences(source, options, catalog?.functions || [], refs, catalog?.versionReferences || [])
  const byStart = new Map(matches.map(m => [m.start, m]))
  let base = 0
  return source.split('\n').map((text, i) => {
    const tokens = []
    const token = /[\p{L}_$][\p{L}\p{N}_$]*|\d+(?:\.\d+)?|>=|<=|==|!=|&&|\|\||\s+|./uy
    let pos = 0
    while (pos < text.length) {
      const ref = byStart.get(base + pos)
      token.lastIndex = pos
      const value = ref && ref.end > base + pos ? text.slice(pos, ref.end - base) : token.exec(text)?.[0] || text[pos]
      tokens.push({ text: value, parts: ref && qlReferenceDisplayParts(ref) })
      pos += value.length
    }
    base += text.length + 1
    return { text, tokens, number: i + 1, ending: base <= source.length ? '\n' : '' }
  })
}
const allRows = computed(() => {
  const pairs = align(lines(props.before, props.leftCatalog), lines(props.after, props.rightCatalog))
  for (const row of pairs) {
    if (!row.changed) continue
    const tokens = align(row.before?.tokens || [], row.after?.tokens || [])
    for (const pair of tokens) {
      if (pair.before) pair.before.changed = pair.changed
      if (pair.after) pair.after.changed = pair.changed
    }
  }
  return pairs
})
const changes = computed(() => allRows.value.filter(row => row.changed))
const rows = computed(() => only.value ? changes.value : allRows.value)
</script>
<style scoped>
.diff-tools { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; margin: 10px 0 4px; font-size: 12px; color: var(--tianshu-text-secondary); }
.diff-tools > span { margin-right: auto; }
.config-panes { display: grid; gap: 0 12px; grid-template-columns: minmax(0,1fr); }
.config-panes.paired { grid-template-columns: repeat(2,minmax(0,1fr)); }
@container version-preview (max-width: 800px) { .config-panes.paired { grid-template-columns: minmax(0,1fr); } }
.ql-script-preview__code { display: grid; grid-row: span calc(var(--rows) - 1); grid-template-rows: subgrid; min-width: 0; margin: 0; white-space: normal; }
.line-number::before,.sign::before { content: attr(data-label); }
.inline-change del { color: var(--tianshu-danger-text); }
.inline-change ins { color: var(--tianshu-success-text); }
.config-only { display: grid; grid-template-rows: subgrid; grid-row: span var(--rows); align-self: stretch; }
.version-label { font-size: 13px; margin: 8px 0; font-weight: 600; }
.code-row { display: grid; grid-template-columns: 36px 21px minmax(0, 1fr); padding: 4px 8px 4px 0; font: 13px/22px Consolas, monospace; background: var(--tianshu-bg-soft); border-inline: 1px solid var(--tianshu-border-subtle); }
.code-row:first-child { border-top: 1px solid var(--tianshu-border-subtle); }
.code-row:last-child { border-bottom: 1px solid var(--tianshu-border-subtle); }
.line-number, .sign { color: var(--tianshu-text-tertiary); text-align: center; user-select: none; }
.line-number { border-right: 1px solid var(--tianshu-border); }
.sign { font-weight: 700; font-size: 16px; }
code { font: inherit; white-space: pre-wrap; overflow-wrap: anywhere; tab-size: 4; }
.content-ref { flex-wrap: wrap; }
.content-ref [data-label]::before { content: attr(data-label); user-select: none; }
.before .changed { background: var(--tianshu-danger-bg); }
.after .changed { background: var(--tianshu-success-bg); }
.before .changed .sign { color: var(--tianshu-danger-text); }
.after .changed .sign { color: var(--tianshu-success-text); }
.changed :is(del,ins) { font-weight: 700; border-radius: 3px; padding: 2px 3px; }
.changed del { color: var(--tianshu-danger-text); background: var(--tianshu-danger-border); }
.changed ins { color: var(--tianshu-success-text); background: var(--tianshu-success-border); text-underline-offset: 3px; }
.gap { background: var(--tianshu-bg-muted); }
.binding-diff { font-size: 13px; margin-top: 12px; }
</style>
