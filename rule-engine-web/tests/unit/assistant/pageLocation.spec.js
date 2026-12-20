import {
  LAST_SOURCE_PREFIX,
  readLastSource,
  writeLastSource,
} from '@/assistant/pageLocation'

describe('AI 助手来源页面恢复', () => {
  beforeEach(() => window.sessionStorage.clear())

  test('按会话身份保存来源路径并在 AI 工作台刷新后恢复', () => {
    const state = { key: '[7,3]' }
    const source = { fullPath: '/rule/12?projectId=4' }
    const router = {
      resolve: vi.fn(() => ({
        name: 'RuleDetail',
        path: '/rule/12',
        fullPath: '/rule/12?projectId=4',
        matched: [{}, {}],
        meta: { title: '规则详情' },
      })),
    }

    writeLastSource(state, source)

    expect(window.sessionStorage.getItem(LAST_SOURCE_PREFIX + state.key)).toBe(
      JSON.stringify(source),
    )
    expect(readLastSource(state, router)).toMatchObject({
      name: 'RuleDetail',
      fullPath: '/rule/12?projectId=4',
      title: '规则详情',
      context: null,
    })
  })

  test('不会恢复 AI 工作台或无权限路由作为返回目标', () => {
    const state = { key: '[7,3]' }
    writeLastSource(state, { fullPath: '/ai' })
    expect(readLastSource(state, { resolve: () => ({ name: 'AiWorkbench', matched: [{}, {}] }) })).toBeNull()

    writeLastSource(state, { fullPath: '/account' })
    expect(readLastSource(state, {
      resolve: () => ({
        name: 'Account',
        matched: [{}, {}],
        meta: { permission: 'system:view' },
      }),
    })).toBeNull()
  })
})
