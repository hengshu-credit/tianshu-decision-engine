import { createApp, nextTick } from 'vue'
import { confirmDesignerPathsCanClose } from '@/utils/designerLeaveGuard'
import { RouterView, isNavigationFailure } from 'vue-router'
import { provideGlobalConfig, ElMessage } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import '@/styles/index.scss'
import '@/styles/element-override.scss'
import '@/styles/compact-workbench.scss'
import '@/styles/theme-tokens.scss'
import '@/styles/theme-components.scss'
import '@/styles/theme-buttons.scss'
import '@/styles/management-tables.scss'
import '@/styles/scrollbars.scss'
import '@/styles/content-reference.scss'
import '../../rule-preview/offlineMonaco.js'
import WorkspaceUi from '@/plugins/workspaceUi'
import ElementTabFocusGuard from '@/plugins/elementTabFocusGuard'
import permissionDirective from '@/directives/permission'
import MonacoEditor from '@/components/MonacoEditor.vue'
import store from '@/store'
import request from '@/api/request'
import router from './router.js'
import { adapter, snapshot } from './fixtures.js'
import { locationFor, sample } from './context.mjs'
import views from 'virtual:engine-views'
import { installPicker } from '@/assistant/picker.js'
import '@/assistant/picker.css'

request.defaults.adapter = adapter
for (const route of views) router.addRoute(route)

const send = (type, data = {}) =>
  window.parent.postMessage({ channel: 'tianshu:engine-preview', type, ...data }, '*')
const picker = installPicker(router, send)
let mounted = false
let opening = false
async function open(action) {
  if (opening) return send('error', { message: '正在切换，请稍候' })
  opening = true
  try {
    const target = locationFor(action, sample, snapshot())
    const current = router.currentRoute.value
    const sameDesigner =
      current.name === 'DecisionFlow' &&
      target.name === current.name &&
      current.params.id === target.params.id &&
      current.query.sourceId === target.query.sourceId &&
      current.query.sourceType === target.query.sourceType
    if (!sameDesigner && current.fullPath !== router.resolve(target).fullPath) {
      const result = await router.push(target)
      if (isNavigationFailure(result)) return send('error', { message: '已保留当前页面，未切换目标' })
    }
    if (!mounted) {
      const app = createApp(RouterView)
      app.component('MonacoEditor', MonacoEditor)
      app.directive('permission', permissionDirective)
      app.use(store)
      provideGlobalConfig({ size: 'small', locale: zhCn }, app, true)
      app.use(WorkspaceUi)
      app.use(ElementTabFocusGuard)
      app.use(router)
      app.mount('#app')
      mounted = true
    }
    await nextTick()
    if (target.name === 'DecisionFlow') {
      const designer = router.currentRoute.value.matched.at(-1).instances.default
      await designer.draftGuardPromise
      for (let i = 0; i < 120 && !designer.contentLoaded; i++)
        await new Promise((resolve) => requestAnimationFrame(resolve))
      if (
        !designer.contentLoaded ||
        String(designer.viewRevision?.id) !== sample.revisionId ||
        designer.viewRevision.lockVersion !== sample.lockVersion
      )
        throw Error('修订已改变，请返回规则详情核对')
      if (action === 'condition' && sameDesigner) {
        if (!designer.lf?.getEdgeModelById(sample.edgeId)) throw Error('当前画布中已找不到原分支')
        // 重复选择会触发编辑器回填。返回同一条连线时保留用户正在输入的内容。
        if (designer.activeElement?.id !== sample.edgeId) {
          await designer.locateGraphElement({ baseType: 'edge', elementId: sample.edgeId })
        }
      }
      if (!sameDesigner) {
        await nextTick()
        await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)))
        if (designer.miniMapVisible) designer.toggleMiniMap()
        designer.lf?.resize()
        designer.lf?.fitView(58, 58)
        designer.updateZoom()
      }
      if (action === 'test') await designer.handleTest()
    }
    // 窄屏聚焦天枢原有属性区的起点，让条件值和字段名保持可见。
    const editor = action === 'condition' && document.querySelector('.flow-property .edge-properties-editor')
    if (editor) {
      const condition = editor.querySelector('.cond-builder')
      const panel = editor.closest('.flow-property')
      if (condition && condition.getBoundingClientRect().bottom > panel.getBoundingClientRect().bottom)
        condition.scrollIntoView({ block: 'center', inline: 'nearest', container: 'nearest' })
    }
    send('opened', { action, focusLeft: editor ? editor.getBoundingClientRect().left : 0 })
  } catch (e) {
    send('error', { message: e.message })
  } finally {
    opening = false
  }
}
router.beforeEach((to, from) => {
  if (!to.matched.length) {
    ElMessage.info('此入口需在已连接的天枢控制台使用')
    return false
  }
  if (from.path !== to.path && from.matched.length) return confirmDesignerPathsCanClose([from.path])
})
router.onError(() => ElMessage.warning('当前离线样例没有加载该入口。'))
router.afterEach((to, from, failure) => {
  if (!failure) send('route', { name: to.name })
})
window.addEventListener('message', (event) => {
  if (event.source !== window.parent || event.data?.channel !== 'tianshu:assistant-preview') return
  if (event.data.type === 'pick') return picker.begin(event.data.id)
  if (event.data.type === 'cancel-pick') return picker.cancel()
  open(event.data.action)
})
window.addEventListener('keydown', (event) => {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'j' && !event.defaultPrevented) {
    event.preventDefault()
    send('toggle')
  }
})
send('ready')
