<template>
  <el-tour
    v-if="demo && open && !opening"
    v-model="open"
    v-model:current="current"
    class="ts-ai-tour"
    :target-area-clickable="false"
    :scroll-into-view-options="{ block: 'center', inline: 'nearest', behavior: 'instant' }"
  >
    <el-tour-step
      v-for="(step, index) in topic.steps"
      :key="index"
      :target="target"
      :title="demo.title"
      :next-button-props="nextButton(index)"
    >
      <p v-if="index === 0">{{ topic.why }}</p>
      <p>{{ step }}</p>
      <small v-if="!target">此步骤在当前页面没有可定位的控件，请按说明核对。</small>
    </el-tour-step>
    <template #indicators="{ current: position, total }">
      <span>演示 {{ position + 1 }} / {{ total }}</span>
    </template>
  </el-tour>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useStore } from 'vuex'
import { availableDemo } from './engineDemos'
import { engineTopics } from './engineTopics'
import { routeProjectId } from '@/utils/projectContext'

const route = useRoute()
const router = useRouter()
const store = useStore()
const current = ref(0)
const open = ref(false)
const opening = ref(false)
const target = shallowRef()
const demo = computed(() => {
  const projectId = routeProjectId(route, store.state.currentProject)
  const entry = availableDemo(route.path, projectId ? { projectId } : undefined)
  return entry && entry.id === route.query.aiGuide ? entry : null
})
const topic = computed(() => engineTopics[route.path])
const view = () => router.currentRoute.value.matched.at(-1)?.instances.default

// 只在当前页的固定区域按真实控件文字定位。链接不接受选择器、输入值或指令。
function byText(root, selector, text) {
  return Array.from(root?.querySelectorAll(selector) || []).find(el =>
    el.textContent.trim() === text && el.getClientRects().length)
}
const field = (root, label) => byText(root, '.el-form-item__label', label)?.closest('.el-form-item')

function locate(index) {
  const main = document.querySelector('.layout-main')
  if (!main) return
  const button = text => byText(main, 'button', text)
  const tab = text => byText(main, '[role=tab]', text)
  switch (demo.value?.id) {
    case 'create-rule': {
      const dialog = view()?.$refs.formRef?.$el?.closest('.el-dialog')
      return [dialog?.querySelector('.el-dialog__title') || button('新建规则'), field(dialog, '作用范围'),
        field(dialog, '模型类型'), dialog?.querySelector('.el-dialog__footer')][index]
    }
    case 'offline-test':
      return [main.querySelector('[aria-label="执行模式"]') || tab('单笔测试'),
        field(main, '筛选范围'), main.querySelector('.input-mode-toolbar'), button('执行测试')][index]
    case 'trace':
      return [tab('执行明细'), field(main, 'Trace ID'), button('查询'), button('详情')][index]
    case 'lineage':
      return [field(main, '节点类型'), field(main, '起点'), field(main, '方向'), button('生成血缘图')][index]
  }
}

function position() {
  const el = locate(current.value)
  if (el?.getClientRects().length) {
    el.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' })
    target.value = el
  } else target.value = undefined
}

// 仅当用户选择查看空表单时走原页面的打开逻辑。保留已打开的表单，绝不填值或调用提交。
async function showRuleForm() {
  const page = view()
  if (demo.value?.id !== 'create-rule' || !page?.handleCreate || !locate(0) || page.dialogVisible || page.creating) return
  // 等弹窗拿到焦点、完成入场后再挂载下一步，让 Element Plus 正确分配浮层顺序和焦点。
  opening.value = true
  try {
    page.handleCreate()
    await nextTick()
    const overlay = page.$refs.formRef?.$el?.closest('.el-overlay')
    const animations = overlay?.getAnimations({ subtree: true }).filter(a => a.effect.getComputedTiming().endTime < Infinity) || []
    await Promise.allSettled(animations.map(animation => animation.finished))
    if (open.value && page === view()) position()
  } finally {
    opening.value = false
  }
}

function nextButton(index) {
  if (index === topic.value.steps.length - 1) return { children: '结束演示' }
  if (demo.value.id === 'create-rule' && !index) return { children: '查看新建表单', onClick: showRuleForm }
  return { children: '下一步' }
}

onMounted(() => {
  if (!demo.value) return
  position()
  open.value = true
})
onBeforeUnmount(() => { open.value = false })
watch(current, () => { if (!opening.value) position() }, { flush: 'post' })
</script>

<style>
.el-tour.ts-ai-tour {
  --el-tour-width: min(352px, calc(100vw - 24px));
  --el-tour-bg-color: var(--tianshu-bg-elevated);
  --el-tour-title-text-color: var(--tianshu-text-primary);
  --el-tour-text-color: var(--tianshu-text-primary);
}
.ts-ai-tour .el-tour__body {
  max-height: calc(100dvh - 24px);
  overflow: auto;
  line-height: 1.65;
  display: grid;
  gap: 8px;
}
.ts-ai-tour p { margin: 0; }
.ts-ai-tour small, .ts-ai-tour .el-tour-indicators { color: var(--tianshu-text-secondary); font-size: 12px; }
</style>
