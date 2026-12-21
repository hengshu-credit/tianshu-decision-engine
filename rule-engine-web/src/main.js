import { createApp, defineAsyncComponent } from 'vue'
import { provideGlobalConfig } from 'element-plus'
import { PUBLIC_AUTH_PATHS } from '@/router/authGuard'
import { loadWorkspaceUi } from '@/router/navigationState'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import App from './App.vue'
import router from './router'
import { initializeSystemBrand } from '@/system/systemBrand'
import store from './store'
import ElementTabFocusGuard from '@/plugins/elementTabFocusGuard'
import { enablePlaceholderSelection } from '@/plugins/placeholderSelection'
import permissionDirective from '@/directives/permission'
import { installBrowserDiagnostics } from '@/security/browserDiagnostics'
import { recordTabVisit } from '@/security/operationActivity'
import './styles/index.scss'

// 覆盖 Element Plus 主题色为主色 #2639E9
import './styles/element-override.scss'
import './styles/compact-workbench.scss'
import './styles/theme-tokens.scss'
import './styles/theme-components.scss'
import './styles/theme-buttons.scss'
import './styles/layout-menus.scss'
import './styles/management-tables.scss'
import './styles/scrollbars.scss'
import './styles/content-reference.scss'
import { bootstrapLocalTheme } from '@/theme/themeRuntime'

// 挂载前先应用浏览器保存的主题，避免工作台首帧使用另一套颜色。
bootstrapLocalTheme(window.localStorage, document.documentElement)

// 全局注册 Monaco Editor 组件
const app = createApp(App)
app.onUnmount(installBrowserDiagnostics(router))

app.component('MonacoEditor', defineAsyncComponent(() => import('@/components/MonacoEditor.vue')))
app.directive('permission', permissionDirective)
document.addEventListener('click', event => recordTabVisit(event, router.currentRoute.value))
app.use(store)
provideGlobalConfig({ size: 'small', locale: zhCn }, app, true)
let workspaceUi
// 公开登录相关页面跳过工作台依赖。并发导航复用同一个加载任务，失败时清空以便下次重试。
router.beforeEach(to => {
  if (PUBLIC_AUTH_PATHS.has(to.path)) return
  if (!workspaceUi) {
    // 此守卫位于身份校验之后，与首个工作台页面并行下载完整组件库。
    to.matched.forEach(record => record.components?.default?.preload?.())
    workspaceUi = loadWorkspaceUi().then(({ default: plugin }) => {
      app.use(plugin)
    }).catch(error => { workspaceUi = null; throw error })
  }
  return workspaceUi
})
app.use(router)
app.use(ElementTabFocusGuard)
app.onUnmount(enablePlaceholderSelection())
// base-select 将键盘焦点交给 option。第一次 Esc 只收起列表，保留外层字段选择器或试算弹窗。
function keepPickerEscape(event) {
  if (event.key === 'Escape' && event.target instanceof HTMLOptionElement && event.target.closest('select:open')) {
    event.stopPropagation()
  }
}
window.addEventListener('keydown', keepPickerEscape, true)
app.onUnmount(() => window.removeEventListener('keydown', keepPickerEscape, true))
app.mount('#app')
// 先绘制可操作的首屏，再启用完整品牌字体。慢网下载期间沿用系统字体。
router.isReady().then(() => {
  requestAnimationFrame(() => requestAnimationFrame(() => {
    const font = document.getElementById('engine-default-font')
    if (font) font.media = 'all'
  }))
}).catch(() => { /* 初次导航失败时仍可使用系统字体显示错误。 */ })
app.onUnmount(initializeSystemBrand(router))
