<template>
  <section ref="viewport" class="catalog" aria-label="助手使用场景">
    <div class="catalog-inner">
      <div class="catalog-heading">
        <div>
          <h1>天枢助手能帮你做什么？</h1>
          <p>
            从配置规则到排查异常，查看 {{ groups.length }} 类场景下的
            {{ all.length }} 项任务。选择一项，了解怎么问、需要什么依据、能得到什么结果。
          </p>
        </div>
        <button class="btn" @click="download"><AppIcon name="Download" />下载清单</button>
      </div>
      <div class="catalog-filters uiue-search-container uiue-filter-toolbar">
        <input
          v-model="query"
          type="search"
          class="catalog-search"
          aria-label="搜索场景"
          placeholder="搜索场景、问题或编号"
          @keydown.esc.stop="query = ''"
        />
        <div class="row filters">
          <select v-model="priority" aria-label="建议优先级">
            <option value="">全部优先级</option>
            <option v-for="p in ['P0', 'P1', 'P2']" :key="p">{{ p }}</option>
          </select>
          <label><input v-model="demoOnly" type="checkbox" />只看可演示项</label>
        </div>
      </div>
      <nav class="catalog-tabs" aria-label="场景分类">
        <button
          v-for="(count, label) in counts"
          :key="label"
          :aria-pressed="theme === label"
          @click="theme = label"
        >
          {{ label }} <span>{{ count }}</span>
        </button>
      </nav>
      <div class="group-grid">
        <section v-for="group in visible" :key="group.id" class="scenario-group" :data-theme="group.theme">
          <h2>
            <i><AppIcon :name="group.icon" /></i>{{ group.name }}
          </h2>
          <button
            v-for="item in group.items"
            :key="item.id"
            class="task"
            :data-task="item.id"
            :aria-label="item.label"
            @click="open(item)"
          >
            <span>{{ item.label }}</span
            ><small v-if="item.demo">可演示</small><AppIcon name="ArrowRight" />
          </button>
        </section>
      </div>
      <div v-if="!visible.length" class="catalog-empty">
        <AppIcon name="Search" />
        <h2>没有匹配的场景</h2>
        <button class="btn" @click="clear">清除筛选</button>
      </div>
      <p class="footnote">优先级为评审建议。演示仅使用本地模拟数据，其他场景展示需求设计。</p>
    </div>
    <dialog ref="detail" class="scenario-dialog" @close="selected = null">
      <template v-if="selected">
        <header class="spread">
          <strong class="row"><AppIcon :name="selected.icon" />{{ selected.category }}</strong>
          <button aria-label="关闭场景" @click="detail.close()"><AppIcon name="Close" /></button>
        </header>
        <section>
          <div class="row wrapping">
            <h2>{{ selected.label }}</h2>
            <span class="pill">{{ selected.id }} · {{ selected.priority }}</span>
          </div>
          <h3>可以这样问</h3>
          <blockquote>{{ selected.question }}</blockquote>
          <h3>要核对什么</h3>
          <p>{{ selected.source }}</p>
          <h3>助手应交付什么</h3>
          <p>{{ selected.result }}</p>
          <div class="info">
            {{
              selected.demo
                ? '离线演示 · ' + selected.demo[1]
                : '规划场景 · 当前展示需求，尚未接入真实数据或操作。'
            }}
          </div>
        </section>
        <footer>
          <button class="btn" @click="copy">{{ copyLabel }}</button>
          <button v-if="selected.demo" class="btn primary" :disabled="!!u.busy" @click="launch">
            <AppIcon name="VideoPlay" />{{ selected.demo[0] }}
          </button>
        </footer>
      </template>
    </dialog>
  </section>
</template>
<script setup>
import { computed, inject, nextTick, ref, watch } from 'vue'
import text from '../2026-12-17-tianshu-ai-scenarios.md?raw'
import { themes, readCatalog, openDemo } from './scenarios.mjs'
import './catalog.css'
const u = inject('demo')
const groups = readCatalog(text)
const all = groups.flatMap((g) => g.items)
const theme = ref('全部'),
  query = ref(''),
  priority = ref(''),
  demoOnly = ref(false)
const selected = ref(null),
  detail = ref(),
  viewport = ref(),
  copyLabel = ref('复制提问')
const matching = computed(() => {
  const tokens = query.value.trim().toLowerCase().split(/\s+/)
  return groups
    .map((group) => ({
      ...group,
      items: group.items.filter((item) => {
        if ((demoOnly.value && !item.demo) || (priority.value && priority.value !== item.priority)) return false
        const search = [item.id, item.label, item.question, item.source, item.result, item.category, group.theme]
          .join(' ')
          .toLowerCase()
        return tokens.every((t) => search.includes(t))
      }),
    }))
    .filter((g) => g.items.length)
})
const counts = computed(() =>
  Object.fromEntries(
    ['全部', ...Object.keys(themes)].map((k) => [
      k,
      matching.value.reduce((sum, g) => sum + (k === '全部' || g.theme === k ? g.items.length : 0), 0),
    ]),
  ),
)
const visible = computed(() => matching.value.filter((g) => theme.value === '全部' || g.theme === theme.value))
watch([query, priority, demoOnly, theme], () => {
  viewport.value.scrollTop = 0
})
watch([query, priority, demoOnly], () => {
  if (!counts.value[theme.value]) theme.value = '全部'
})
function clear() {
  query.value = ''
  priority.value = ''
  theme.value = '全部'
  demoOnly.value = false
}
async function open(item) {
  selected.value = item
  copyLabel.value = '复制提问'
  await nextTick()
  detail.value.showModal()
}
function launch() {
  const id = selected.value.id
  detail.value.close()
  openDemo(u, id)
}
async function copy() {
  const item = selected.value
  try {
    await navigator.clipboard.writeText(item.question)
    if (item === selected.value) copyLabel.value = '已复制'
  } catch {
    if (item !== selected.value) return
    window.getSelection().selectAllChildren(detail.value.querySelector('blockquote'))
    copyLabel.value = '已选中，请手动复制'
  }
}
function download() {
  const a = document.createElement('a')
  a.href = URL.createObjectURL(new Blob([text], { type: 'text/markdown;charset=utf-8' }))
  a.download = '天枢 AI 助手使用场景清单.md'
  a.click()
  setTimeout(() => URL.revokeObjectURL(a.href), 2000)
}
</script>
