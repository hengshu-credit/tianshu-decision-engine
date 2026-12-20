import { nextTick, onBeforeUnmount, onMounted, watch } from 'vue'
import { useStore } from 'vuex'
import { contextFor } from './session'
import { hasPermission } from '@/security/permissionState'

const LAST_SOURCE_PREFIX = 'tianshu:ai:last-source:'

function label(value) {
  return String(value || '')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/[\w.+-]+@[\w.-]+/g, '•••')
    .slice(0, 76)
}
const visible = (el) => !!el.getClientRects().length && getComputedStyle(el).visibility !== 'hidden'

function browserSessionStorage() {
  try {
    return typeof window !== 'undefined' ? window.sessionStorage : null
  } catch {
    return null
  }
}

function sourceStorageKey(s) {
  return LAST_SOURCE_PREFIX + String(s.key || '')
}

function writeLastSource(s, source) {
  if (!source?.fullPath) return
  try {
    browserSessionStorage()?.setItem(sourceStorageKey(s), JSON.stringify({ fullPath: source.fullPath }))
  } catch {
    /* 存储被禁用时仍保留当前页面中的返回入口。 */
  }
}

function readLastSource(s, router) {
  let saved
  try {
    saved = JSON.parse(browserSessionStorage()?.getItem(sourceStorageKey(s)) || 'null')
  } catch {
    saved = null
  }
  if (!saved?.fullPath) return null
  let target
  try {
    target = router.resolve(saved.fullPath)
  } catch {
    return null
  }
  if (
    !target ||
    target.name === 'AiWorkbench' ||
    target.name === 'Login' ||
    target.matched?.length < 2 ||
    (target.meta?.permission && !hasPermission(target.meta.permission))
  ) return null
  return {
    name: target.name,
    path: target.path,
    fullPath: target.fullPath,
    title: target.meta?.title || '天枢页面',
    pageTitle: target.meta?.title || '天枢页面',
    position: '',
    context: contextFor(target),
  }
}

export { LAST_SOURCE_PREFIX, readLastSource, writeLastSource }
function activeTabs(root) {
  return [
    ...root.querySelectorAll(
      '[role="tab"][aria-selected="true"], .el-tabs__item.is-active, .el-radio-button.is-active, [aria-current="page"]',
    ),
  ]
    .filter((el) => visible(el) && !el.closest('.ts-ai-chat,.ts-ai-side,.el-pagination,[data-sensitive]'))
    .map((el) => label(el.innerText))
    .filter((text) => text && text.length <= 32)
}

// 路由、工作区页签、页面内页签是不同状态。保持详情 ID 和所在版本，绝不把整张表单作为上下文。
export function usePageLocation(s, route, router) {
  const store = useStore()
  let frame, observer
  const currentTab = () => store.getters['workspaceTabs/tabs']?.find((t) => t.fullPath === route.fullPath)
  function update() {
    if (route.name === 'AiWorkbench') return
    const main = document.querySelector('.layout-main')
    if (!main) return
    const view = router.currentRoute.value.matched.at(-1)?.instances?.default
    const dialog = [...document.querySelectorAll('.el-dialog,.el-drawer')]
      .reverse()
      .find(
        (el) =>
          visible(el) &&
          !el.matches('.ts-ai-dialog,.ts-office-window,.theme-settings-drawer') &&
          !el.closest('.ts-ai-chat'),
      )
    const section = dialog && label(dialog.querySelector('.el-dialog__title,.el-drawer__title')?.textContent)
    const title = route.meta.title || '天枢页面'
    const id = route.params.id || route.params.ruleId || route.params.experimentId
    const detail = label(currentTab()?.detailTitle)
    const identifier = id && /^\d+$/.test(String(id)) ? '#' + id : ''
    const parts = [detail, identifier]
    if (route.path.startsWith('/designer/')) {
      const version = main.querySelector(
        '.designer-version-toolbar .el-select__selected-item:not(.is-transparent)',
      )?.textContent
      const node = view?.activeElement
      parts.push(
        label(version || view?.viewRevisionLabel),
        label(node?.properties?.nodeName || node?.properties?.conditionName),
      )
    }
    parts.push(...activeTabs(main))
    if (section && !/密码|令牌|密钥|secret|token|验证码/i.test(section))
      parts.push(section, ...activeTabs(dialog))
    const position = [...new Set(parts.filter((p) => p && p !== title))].join(' / ')
    const pageTitle = title + (detail ? ' · ' + detail : identifier ? ' ' + identifier : '')
    const fullTitle = position ? title + ' · ' + position : title
    if (s.source?.fullPath !== route.fullPath || s.source.title !== fullTitle) {
      s.source = {
        name: route.name,
        path: route.path,
        fullPath: route.fullPath,
        title: fullTitle,
        pageTitle,
        position,
        context: contextFor(route),
      }
      writeLastSource(s, s.source)
    }
  }
  function schedule() {
    if (frame || route.name === 'AiWorkbench' || !s.drawer) return
    frame = requestAnimationFrame(() => {
      frame = 0
      update()
    })
  }
  function observe() {
    observer?.disconnect()
    if (route.name === 'AiWorkbench' || !s.drawer) return
    update()
    const main = document.querySelector('.layout-main')
    if (main)
      observer?.observe(main, {
        subtree: true,
        childList: true,
        characterData: true,
        attributes: true,
        attributeFilter: ['class', 'aria-selected', 'aria-current'],
      })
    observer?.observe(document.body, { childList: true })
  }
  watch(
    () => route.fullPath,
    () => {
      if (route.name === 'AiWorkbench') {
        if (!s.source) s.source = readLastSource(s, router)
        s.drawer = false
        return
      }
      if (s.source?.fullPath !== route.fullPath) {
        s.refs = []
        if (!s.referencedPage) s.page = false
      }
      s.source = {
        name: route.name,
        path: route.path,
        fullPath: route.fullPath,
        title: route.meta.title,
        context: contextFor(route),
      }
      writeLastSource(s, s.source)
      nextTick(update)
    },
    { immediate: true },
  )
  watch(() => [s.drawer, route.fullPath], observe, { flush: 'post' })
  watch(() => currentTab()?.detailTitle, update, { flush: 'post' })
  onMounted(() => {
    observer = new MutationObserver(schedule)
    document.addEventListener('click', schedule, true)
    observe()
    update()
  })
  onBeforeUnmount(() => {
    observer?.disconnect()
    cancelAnimationFrame(frame)
    document.removeEventListener('click', schedule, true)
  })
}
