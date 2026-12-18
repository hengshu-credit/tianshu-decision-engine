import { createStore } from 'vuex'
import workspaceTabs, {
  WORKSPACE_TABS_STORAGE_KEY,
  readWorkspaceTabs
} from '@/store/modules/workspaceTabs'

function createTestStore() {
  return createStore({ modules: { workspaceTabs } })
}

function tab(fullPath, title) {
  return {
    fullPath,
    path: fullPath.split('?')[0],
    name: title || fullPath,
    title: title || fullPath
  }
}

beforeEach(() => {
  window.sessionStorage.clear()
})

describe('workspaceTabs store', () => {
  test('SFTP 配置和文件目录共用缓存，查询日志及其他项目独立', async () => {
    const store = createTestStore()
    const key = store.getters['workspaceTabs/viewKey']
    const config = '/sftp?projectId=3'
    const files = '/sftp?tab=files&projectId=3'
    await store.dispatch('workspaceTabs/open', tab(config))
    await store.dispatch('workspaceTabs/open', tab(files))
    expect(store.getters['workspaceTabs/tabs'].map(item => item.fullPath)).toEqual([files])
    expect(key(files)).toBe(key(config))
    expect(key(files)).not.toBe(key('/sftp/logs?projectId=3'))
    expect(key(files)).not.toBe(key('/sftp?tab=files&projectId=4'))
    expect(key('/sftp?tab=files')).toBe(key('/sftp'))
  })

  test('台账内部切换复用工作区和刷新版本，同时隔离其他项目及事件筛选', async () => {
    const store = createTestStore()
    const first = '/ledger?projectId=3'
    const second = '/ledger?projectId=3&tab=articles'
    await store.dispatch('workspaceTabs/open', tab(first))
    await store.dispatch('workspaceTabs/refresh', first)
    const key = store.getters['workspaceTabs/viewKey'](first)
    await store.dispatch('workspaceTabs/open', tab(second))
    expect(store.getters['workspaceTabs/tabs'].map(item => item.fullPath)).toEqual([second])
    expect(store.getters['workspaceTabs/viewKey'](second)).toBe(key)
    for (const other of ['/ledger?projectId=4&tab=articles', '/ledger?projectId=3&eventIds=7']) {
      await store.dispatch('workspaceTabs/open', tab(other))
      expect(store.getters['workspaceTabs/viewKey'](other)).not.toBe(key)
    }
    expect(store.getters['workspaceTabs/tabs']).toHaveLength(3)
  })

  test('异步业务标题只更新对应页签，切换回来和刷新恢复后仍保留', async() => {
    const store = createTestStore()
    const detail = tab('/rule/7', '规则详情')
    await store.dispatch('workspaceTabs/open', detail)
    await store.dispatch('workspaceTabs/open', tab('/rule/8', '规则详情'))
    await store.dispatch('workspaceTabs/updateDetailTitle', { ...detail, detailTitle: '授信准入规则' })

    expect(store.state.workspaceTabs.tabs[0].detailTitle).toBe('授信准入规则')
    expect(store.state.workspaceTabs.tabs[1].detailTitle).toBeUndefined()
    expect(store.state.workspaceTabs.activePath).toBe('/rule/8')
    await store.dispatch('workspaceTabs/open', detail)
    expect(store.state.workspaceTabs.tabs[0].detailTitle).toBe('授信准入规则')
    const cached = readWorkspaceTabs()
    await store.dispatch('workspaceTabs/restore', { cachedTabs: cached.tabs, currentTab: detail })
    expect(store.state.workspaceTabs.tabs[0].detailTitle).toBe('授信准入规则')
  })

  test('设计器更换版本后接收标题，但不恢复已关闭的页签', async() => {
    const store = createTestStore()
    const original = tab('/designer/table/7?sourceType=VERSION&sourceId=1', '决策表设计器')
    const current = tab('/designer/table/7?sourceType=REVISION&sourceId=2', '决策表设计器')
    await store.dispatch('workspaceTabs/open', original)
    await store.dispatch('workspaceTabs/open', current)
    await store.dispatch('workspaceTabs/updateDetailTitle', { ...original, detailTitle: '授信准入规则' })
    expect(store.state.workspaceTabs.tabs).toEqual([{ ...current, detailTitle: '授信准入规则' }])
    await store.dispatch('workspaceTabs/close', { operation: 'current', targetPath: current.fullPath })
    await store.dispatch('workspaceTabs/updateDetailTitle', { ...original, detailTitle: '迟到的标题' })
    expect(store.state.workspaceTabs.tabs).toEqual([])
  })

  test('打开相同 fullPath 只激活而不重复', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/open', tab('/rule', '规则管理'))
    await store.dispatch('workspaceTabs/open', tab('/rule', '规则管理'))

    expect(store.getters['workspaceTabs/tabs']).toHaveLength(1)
    expect(store.getters['workspaceTabs/activePath']).toBe('/rule')
  })

  test('同一路径的不同查询参数保留为不同页签', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/open', tab('/rule?page=1'))
    await store.dispatch('workspaceTabs/open', tab('/rule?page=2'))

    expect(store.getters['workspaceTabs/tabs'].map(item => item.fullPath)).toEqual([
      '/rule?page=1',
      '/rule?page=2'
    ])
  })

  test('同一规则设计器切换版本时复用页签并保留最新来源地址', async() => {
    const store = createTestStore()
    await store.dispatch(
      'workspaceTabs/open',
      tab('/designer/script/45?sourceType=VERSION&sourceId=15')
    )
    await store.dispatch(
      'workspaceTabs/open',
      tab('/designer/script/45?sourceType=REVISION&sourceId=75')
    )

    expect(store.getters['workspaceTabs/tabs'].map(item => item.fullPath)).toEqual([
      '/designer/script/45?sourceType=REVISION&sourceId=75'
    ])
    expect(store.getters['workspaceTabs/activePath']).toBe(
      '/designer/script/45?sourceType=REVISION&sourceId=75'
    )
  })

  test('同一规则设计器切换版本时复用同一个缓存视图实例', () => {
    const store = createTestStore()
    const viewKey = store.getters['workspaceTabs/viewKey']

    expect(viewKey('/designer/script/45?sourceType=VERSION&sourceId=15'))
      .toBe('/designer/script/45::0')
    expect(viewKey('/designer/script/45?sourceType=REVISION&sourceId=75'))
      .toBe('/designer/script/45::0')
  })

  test('打开和关闭后把页签与活动路径写入 sessionStorage', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/open', tab('/project', '项目管理'))
    await store.dispatch('workspaceTabs/open', tab('/rule', '规则管理'))
    await store.dispatch('workspaceTabs/close', {
      operation: 'current',
      targetPath: '/rule'
    })

    expect(JSON.parse(window.sessionStorage.getItem(WORKSPACE_TABS_STORAGE_KEY))).toEqual({
      tabs: [tab('/project', '项目管理')],
      activePath: '/project'
    })
  })

  test('恢复有效缓存并始终加入当前浏览器路由', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/restore', {
      cachedTabs: [tab('/project', '项目管理'), tab('/rule', '规则管理')],
      currentTab: tab('/variable', '变量管理')
    })

    expect(store.getters['workspaceTabs/tabs'].map(item => item.fullPath)).toEqual([
      '/project',
      '/rule',
      '/variable'
    ])
    expect(store.getters['workspaceTabs/activePath']).toBe('/variable')
  })

  test('恢复时去除重复和缺少 fullPath 的缓存项', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/restore', {
      cachedTabs: [tab('/rule'), tab('/rule'), { title: '无效' }],
      currentTab: tab('/rule')
    })

    expect(store.getters['workspaceTabs/tabs']).toEqual([tab('/rule')])
  })

  test('恢复同一设计器的多个历史来源时以当前来源替换旧页签', async() => {
    const store = createTestStore()
    const current = tab('/designer/script/45?sourceType=REVISION&sourceId=75')
    await store.dispatch('workspaceTabs/restore', {
      cachedTabs: [
        tab('/designer/script/45?sourceType=VERSION&sourceId=15'),
        tab('/designer/script/45?sourceType=VERSION&sourceId=16')
      ],
      currentTab: current
    })

    expect(store.getters['workspaceTabs/tabs']).toEqual([current])
    expect(store.getters['workspaceTabs/activePath']).toBe(current.fullPath)
  })

  test.each([
    ['current', '/b', ['/a', '/c'], '/c'],
    ['left', '/b', ['/b', '/c'], '/b'],
    ['right', '/b', ['/a', '/b'], '/b'],
    ['others', '/b', ['/b'], '/b'],
    ['all', '/b', [], '/dashboard']
  ])('%s 操作更新页签并返回下一路径', async(operation, targetPath, expectedTabs, nextPath) => {
    const store = createTestStore()
    for (const path of ['/a', '/b', '/c']) {
      await store.dispatch('workspaceTabs/open', tab(path))
    }
    await store.dispatch('workspaceTabs/activate', '/b')

    const result = await store.dispatch('workspaceTabs/close', { operation, targetPath })

    expect(store.getters['workspaceTabs/tabs'].map(item => item.fullPath)).toEqual(expectedTabs)
    expect(store.getters['workspaceTabs/activePath']).toBe(nextPath)
    expect(result.nextPath).toBe(nextPath)
  })

  test('刷新只增加目标页签的视图版本', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/open', tab('/rule'))
    await store.dispatch('workspaceTabs/open', tab('/project'))
    await store.dispatch('workspaceTabs/refresh', '/rule')

    expect(store.getters['workspaceTabs/viewKey']('/rule')).toBe('/rule::1')
    expect(store.getters['workspaceTabs/viewKey']('/project')).toBe('/project::0')
  })

  test('刷新版本不写入会话缓存', async() => {
    const store = createTestStore()
    await store.dispatch('workspaceTabs/open', tab('/rule'))
    await store.dispatch('workspaceTabs/refresh', '/rule')

    const cached = JSON.parse(window.sessionStorage.getItem(WORKSPACE_TABS_STORAGE_KEY))
    expect(cached).not.toHaveProperty('refreshVersions')
  })

  test.each([null, '', '{bad', '{"tabs":"bad"}'])(
    '读取损坏缓存 %s 时返回空状态',
    value => {
      const storage = { getItem: vi.fn(() => value) }
      expect(readWorkspaceTabs(storage)).toEqual({ tabs: [], activePath: '' })
    }
  )

  test('存储不可用时页签行为仍正常', async() => {
    const original = window.sessionStorage.setItem
    window.sessionStorage.setItem = vi.fn(() => { throw new Error('blocked') })
    const store = createTestStore()

    await expect(store.dispatch('workspaceTabs/open', tab('/rule'))).resolves.toBeUndefined()
    expect(store.getters['workspaceTabs/activePath']).toBe('/rule')
    window.sessionStorage.setItem = original
  })
})
