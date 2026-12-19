<template>
  <section v-if="!compact || browsing" class="ts-scenarios" aria-label="场景清单">
    <div class="ts-scenes-top">
      <div class="ts-scenes-tools uiue-search-container uiue-filter-toolbar">
        <input
          v-model="query"
          type="search"
          aria-label="搜索场景"
          placeholder="搜索场景、问题或编号"
          @keydown.esc.stop="query = ''"
        />
        <div class="ts-scenes-filter">
          <el-select
            v-model="priority"
            aria-label="场景优先级"
            placeholder="全部优先级"
            :teleported="false"
            placement="bottom-end"
            size="small"
            class="ts-scene-priority"
          >
            <el-option label="全部优先级" value="ALL" />
            <el-option v-for="p in ['P0', 'P1', 'P2']" :key="p" :label="p" :value="p" />
          </el-select>
          <button v-if="compact" type="button" @click="browsing = false">返回推荐</button>
        </div>
      </div>
      <nav aria-label="场景分类">
        <button
          v-for="(count, label) in counts"
          :key="label"
          type="button"
          :aria-pressed="theme === label"
          @click="theme = label"
        >
          {{ label }} <span>{{ count }}</span>
        </button>
      </nav>
    </div>
    <div ref="list" class="ts-scenes-list">
      <div v-if="visible.length" class="ts-scenes-grid">
        <section v-for="group in visible" :key="group.id" :data-group="group.id" :data-kind="group.theme">
          <h3>
            <span><app-icon :name="group.icon" /></span>{{ group.name }}
          </h3>
          <button
            v-for="item in group.items"
            :key="item.id"
            type="button"
            :data-scenario="item.id"
            :title="item.question"
            @click="select(item.question)"
          >
            <span>{{ item.label }}</span
            ><app-icon name="ArrowRight" />
          </button>
        </section>
      </div>
      <div v-else class="ts-scenes-none">
        <app-icon name="Search" />没有匹配的场景
        <button type="button" @click="reset">清除筛选</button>
      </div>
    </div>
  </section>
  <section v-else class="ts-suggestions" aria-label="当前页面推荐问题">
    <div class="ts-suggestions-page"><app-icon name="Location" />{{ title }}</div>
    <div v-if="position" class="ts-suggestion-detail" :title="position">{{ position }}</div>
    <div class="ts-suggestions-head">
      <h3>推荐问题</h3>
      <button v-if="questions.length > 5" type="button" @click="offset = (offset + 5) % questions.length">
        <app-icon name="Refresh" />换一组
      </button>
    </div>
    <button v-for="q in pageQuestions" :key="q" class="ts-suggestion" type="button" @click="select(q)">
      <span>{{ q }}</span
      ><app-icon name="TopRight" />
    </button>
    <button class="ts-suggestions-all" type="button" @click="browsing = true">
      <app-icon name="Grid" />全部场景 <app-icon name="ArrowRight" />
    </button>
  </section>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { themes } from './catalog.mjs'
import { filterScenarios, recommendations } from './scenarios'
import './scenarios.css'

const props = defineProps({
  compact: Boolean,
  name: String,
  path: String,
  title: String,
  position: String,
  detail: String,
  selected: Object,
})
const emit = defineEmits(['choose'])
const query = ref('')
const priority = ref('ALL')
const theme = ref('全部')
const list = ref()
const browsing = ref(false)
const offset = ref(0)
const matching = computed(() => filterScenarios(query.value, priority.value === 'ALL' ? '' : priority.value))
const counts = computed(() => {
  const result = Object.fromEntries(['全部', ...Object.keys(themes)].map((label) => [label, 0]))
  for (const group of matching.value) {
    result.全部 += group.items.length
    result[group.theme] += group.items.length
  }
  return result
})
const visible = computed(() => matching.value.filter((g) => theme.value === '全部' || g.theme === theme.value))
const questions = computed(() => recommendations(props.name, props.path, props.selected, props.position))
const pageQuestions = computed(() => {
  const all = questions.value
  return all.slice(offset.value).concat(all.slice(0, offset.value)).slice(0, 5)
})
watch([query, priority, theme], () => {
  if (!counts.value[theme.value]) theme.value = '全部'
  if (list.value) list.value.scrollTop = 0
})
watch(
  () => [props.path, props.selected, props.position],
  () => {
    offset.value = 0
    browsing.value = false
  },
)
function reset() {
  query.value = ''
  priority.value = 'ALL'
  theme.value = '全部'
}
function select(question) {
  emit('choose', question)
  browsing.value = false
}
</script>
