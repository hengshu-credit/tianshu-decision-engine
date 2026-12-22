<template>
  <el-popover :visible="true" virtual-triggering :virtual-ref="anchor" placement="bottom-start"
    :teleported="false" :show-arrow="false" :width="230" :offset="3" :popper-options="placementOptions"
    :popper-style="{ maxWidth: 'calc(100% - 8px)', padding: '8px', backgroundColor: 'var(--tianshu-bg-elevated)', borderColor: 'var(--tianshu-border)' }">
    <div :id="id" ref="menu" class="fp-filter-menu" role="dialog" :aria-label="'筛选' + label"
      @keydown.esc.prevent.stop="$emit('close', true)">
      <input ref="input" v-model="draft" :aria-label="'搜索' + label + '候选值'" placeholder="搜索候选值或输入筛选内容"
        @keydown.enter="submitInput" @keydown.down.prevent="focusChoice(0)" />
      <div class="fp-filter-actions">
        <button type="button" :disabled="!draft.trim()" @click="apply(draft.trim(), false)">按输入筛选</button>
        <button type="button" :disabled="!applied" @click="apply('', false)">清除此列</button>
      </div>
      <div ref="choices" class="fp-filter-choices" :aria-label="label + '候选值'" role="group">
        <button v-for="(value, index) in visibleChoices" :key="value" type="button" class="fp-filter-choice"
          :title="value" :aria-pressed="!!applied?.exact && applied.value === value"
          @keydown.down.prevent="focusChoice(index + 1)" @keydown.up.prevent="focusChoice(index - 1)"
          @click="apply(value, true)">{{ value }}</button>
        <button v-if="visibleChoices.length < matches.length" type="button" @click="showMore">显示更多候选值</button>
        <span v-if="!matches.length">没有匹配的候选值</span>
      </div>
    </div>
  </el-popover>
</template>

<script>
// 对高基数的名称和编码分批显示候选。搜索始终针对全部不同值。
const batchSize = 50
export default {
  name: 'FieldPickerColumnMenu',
  props: {
    id: { type: String, required: true },
    anchor: { type: Object, required: true },
    label: { type: String, required: true },
    choices: { type: Array, required: true },
    applied: { type: Object, default: null },
  },
  emits: ['apply', 'close'],
  data() { return { draft: this.applied?.value || '', limit: batchSize } },
  computed: {
    placementOptions() {
      const boundary = this.anchor.closest('.fp-panel')
      return { modifiers: [
        { name: 'flip', options: { boundary, padding: 4 } },
        { name: 'preventOverflow', options: { boundary, padding: 4, tether: false, altAxis: true } },
      ] }
    },
    matches() {
      const keyword = this.draft.trim().toLowerCase()
      return keyword ? this.choices.filter(value => value.toLowerCase().includes(keyword)) : this.choices
    },
    visibleChoices() { return this.matches.slice(0, this.limit) },
  },
  watch: { draft() { this.limit = batchSize; if (this.$refs.choices) this.$refs.choices.scrollTop = 0 } },
  mounted() {
    this.$nextTick(() => { this.$refs.input?.focus(); this.$refs.input?.select() })
    document.addEventListener('pointerdown', this.outside, true)
    document.addEventListener('focusin', this.outside, true)
  },
  beforeUnmount() {
    document.removeEventListener('pointerdown', this.outside, true)
    document.removeEventListener('focusin', this.outside, true)
  },
  methods: {
    apply(value, exact) { this.$emit('apply', value ? { value, exact } : null) },
    submitInput(event) {
      if (event.isComposing || event.keyCode === 229) return
      event.preventDefault()
      this.apply(this.draft.trim(), false)
    },
    outside(event) {
      if (!this.anchor.contains(event.target) && !this.$refs.menu?.contains(event.target)) this.$emit('close', false)
    },
    focusChoice(index) {
      if (index < 0) this.$refs.input?.focus()
      else this.$refs.choices?.querySelectorAll('button')[index]?.focus()
    },
    showMore() {
      const next = this.limit
      this.limit += batchSize
      this.$nextTick(() => this.focusChoice(next))
    },
  },
}
</script>

<style scoped>
.fp-filter-menu { display:flex; flex-direction:column; gap:6px; min-width:0; color:var(--tianshu-text-primary); font-size:12px; }
.fp-filter-menu input,.fp-filter-menu button { box-sizing:border-box; color:var(--tianshu-text-primary); font:inherit; border:1px solid var(--tianshu-border); border-radius:0; background:var(--tianshu-bg-surface); }
.fp-filter-menu input { width:100%; min-width:0; height:28px; padding:0 6px; }
.fp-filter-menu input::placeholder { color:var(--tianshu-text-tertiary); }
.fp-filter-menu button { cursor:pointer; }
.fp-filter-menu button:disabled { cursor:default; color:var(--tianshu-text-tertiary); background:var(--tianshu-bg-muted); }
.fp-filter-menu :is(input,button):focus-visible { outline:2px solid var(--el-color-primary); outline-offset:-2px; }
.fp-filter-actions { display:flex; flex-wrap:wrap; gap:6px; }
.fp-filter-actions button { min-height:26px; padding:2px 6px; }
.fp-filter-actions button:not(:disabled):hover { color:var(--tianshu-primary-text); background:var(--tianshu-primary-soft-hover-bg); border-color:var(--el-color-primary); }
.fp-filter-choices { display:flex; flex-direction:column; overflow:auto; max-height:min(158px,28vh); border-top:1px solid var(--tianshu-border-subtle); }
.fp-filter-choices button { display:block; flex:none; min-height:26px; padding:4px 6px; border:0; text-align:left; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.fp-filter-choice[aria-pressed="true"] { background:var(--tianshu-bg-active); color:var(--tianshu-primary-text); }
.fp-filter-choices button:is(:hover,:focus-visible) { background:var(--tianshu-primary-soft-hover-bg); color:var(--tianshu-primary-text); }
.fp-filter-choices span { padding:4px; color:var(--tianshu-text-secondary); }
</style>
