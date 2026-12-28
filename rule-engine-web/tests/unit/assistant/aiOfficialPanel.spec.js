import { flushPromises, mount } from '@vue/test-utils'
import { ElMessage, ElMessageBox } from 'element-plus'
import AiOfficialPanel from '@/assistant/AiOfficialPanel.vue'

const api = vi.hoisted(() => ({
  aiNativePluginMarket: vi.fn(),
  restartAiNativePluginMarket: vi.fn(),
  stopAiNativePluginMarket: vi.fn(),
  receiveNativeActions: vi.fn(),
  mcpRequest: vi.fn(),
  engineService: Object.freeze({ name: '天枢 MCP' }),
  identity: { key: 'user-7-1' },
}))

vi.mock('@/api/assistant', () => api)
vi.mock('@/assistant/nativeActions', () => ({ receiveNativeActions: api.receiveNativeActions }))
vi.mock('@/assistant/mcp', () => ({ mcpRequest: api.mcpRequest, engineService: api.engineService }))
vi.mock('@/assistant/session', () => ({ assistant: () => api.identity }))

describe('AiOfficialPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.aiNativePluginMarket.mockResolvedValue({ data: { url: 'https://harness.example.test/?token=fixture' } })
  })

  test('关闭面板不会停止可复用的 Harness 进程', async () => {
    const wrapper = mount(AiOfficialPanel)
    await flushPromises()

    expect(wrapper.find('iframe[title="DeepSeek Harness Web"]').exists()).toBe(true)
    const [signal] = api.aiNativePluginMarket.mock.calls[0]
    expect(signal.aborted).toBe(false)
    wrapper.unmount()

    expect(signal.aborted).toBe(true)
    expect(api.stopAiNativePluginMarket).not.toHaveBeenCalled()
    expect(api.restartAiNativePluginMarket).not.toHaveBeenCalled()
  })

  async function openRestartMenu() {
    api.aiNativePluginMarket.mockResolvedValueOnce({ data: { url: 'https://harness.example.test/', channel: 'original' } })
    const wrapper = mount(AiOfficialPanel)
    await vi.waitFor(() => expect(wrapper.find('iframe').exists()).toBe(true))
    const frame = wrapper.get('iframe').element
    const sender = { postMessage: vi.fn() }
    Object.defineProperty(frame, 'contentWindow', { configurable: true, value: sender })
    const request = (source = sender, origin = 'https://harness.example.test') =>
      window.dispatchEvent(new MessageEvent('message', {
        source, origin, data: { channel: 'tianshu-dsh-context', type: 'restart-harness', userId: 99, token: 'ignored' },
      }))
    return { wrapper, frame, request }
  }

  test('只接受当前 iframe 的重启请求，取消后保留原会话和操作通道', async () => {
    const { wrapper, frame, request } = await openRestartMenu()
    try {
      request(window)
      request(undefined, 'https://other.example.test')
      expect(ElMessageBox.confirm).not.toHaveBeenCalled()
      ElMessageBox.confirm.mockRejectedValueOnce('cancel')
      request()
      await flushPromises()
      expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringMatching(/当前账户.*运行中.*自动继续.*已暂停的任务保持暂停/), expect.stringContaining('DeepSeek Harness'),
        expect.objectContaining({ confirmButtonText: '确认重启', cancelButtonText: '取消' }))
      expect(api.restartAiNativePluginMarket).not.toHaveBeenCalled()
      expect(api.stopAiNativePluginMarket).not.toHaveBeenCalled()
      expect(wrapper.get('iframe').element).toBe(frame)
      expect(api.receiveNativeActions.mock.calls[0][1].aborted).toBe(false)
    } finally {
      wrapper.unmount()
    }
  })

  test('重复点击只确认并重启一次，以服务端返回的新地址和通道重新连接', async () => {
    const { wrapper, frame, request } = await openRestartMenu()
    const dialog = Promise.withResolvers()
    const restarted = Promise.withResolvers()
    ElMessageBox.confirm.mockReturnValueOnce(dialog.promise)
    api.restartAiNativePluginMarket.mockReturnValueOnce(restarted.promise)
    try {
      request()
      request()
      expect(ElMessageBox.confirm).toHaveBeenCalledTimes(1)
      expect(api.restartAiNativePluginMarket).not.toHaveBeenCalled()
      dialog.resolve('confirm')
      await flushPromises()
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledTimes(1)
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledWith('original', expect.any(AbortSignal))
      expect(api.receiveNativeActions.mock.calls[0][1].aborted).toBe(true)
      expect(wrapper.find('iframe').exists()).toBe(false)
      expect(wrapper.get('[role=status]').text()).toContain('正在重启')
      restarted.resolve({ data: { url: 'https://harness.example.test/?token=new', channel: 'new', resumed: 2, failed: 0 } })
      await vi.waitFor(() => expect(api.receiveNativeActions).toHaveBeenLastCalledWith('new', expect.any(AbortSignal)))
      expect(wrapper.get('iframe').element).not.toBe(frame)
      expect(wrapper.get('iframe').attributes('src')).toBe('https://harness.example.test/?token=new')
      expect(ElMessage.success).toHaveBeenCalledWith('已重启，2 个任务已自动继续。')
      expect(api.aiNativePluginMarket).toHaveBeenCalledTimes(1)
    } finally {
      wrapper.unmount()
    }
  })

  test('部分任务未确认恢复时仍连接新实例并提示核对，不自动重试', async () => {
    const { wrapper, request } = await openRestartMenu()
    api.restartAiNativePluginMarket.mockResolvedValueOnce({
      data: { url: 'https://harness.example.test/restarted', channel: 'new', resumed: 1, failed: 1 },
    })
    try {
      request()
      await vi.waitFor(() => expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('1 个任务未能确认恢复状态')))
      expect(ElMessage.success).not.toHaveBeenCalled()
      expect(wrapper.get('iframe').attributes('src')).toBe('https://harness.example.test/restarted')
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledTimes(1)
    } finally {
      wrapper.unmount()
    }
  })

  test.each(['切换账户', '关闭面板'])('确认之前%s不会重启', async reason => {
    const { wrapper, request } = await openRestartMenu()
    const dialog = Promise.withResolvers()
    ElMessageBox.confirm.mockReturnValueOnce(dialog.promise)
    try {
      request()
      if (reason === '切换账户') api.identity.key = 'user-8-1'
      else wrapper.unmount()
      dialog.resolve('confirm')
      await flushPromises()
      expect(api.restartAiNativePluginMarket).not.toHaveBeenCalled()
      expect(api.stopAiNativePluginMarket).not.toHaveBeenCalled()
    } finally {
      api.identity.key = 'user-7-1'
      if (reason === '切换账户') wrapper.unmount()
    }
  })

  test('重启失败展示原因，重试只重新获取实例，不再中断进程', async () => {
    const { wrapper, request } = await openRestartMenu()
    api.restartAiNativePluginMarket.mockRejectedValueOnce(Error('实例已变化'))
    try {
      request()
      await flushPromises()
      expect(wrapper.get('[role=alert]').text()).toContain('实例已变化')
      await wrapper.get('.ts-official-ai-actions button').trigger('click')
      await flushPromises()
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledTimes(1)
      expect(api.aiNativePluginMarket).toHaveBeenCalledTimes(2)
      expect(wrapper.get('iframe').attributes('src')).toBe('https://harness.example.test/?token=fixture')
    } finally {
      wrapper.unmount()
    }
  })

  test('慢重启超出原三分钟仍等待一次回执，连接超时后由用户重新连接', async () => {
    const { wrapper, request } = await openRestartMenu()
    const pending = Promise.withResolvers()
    api.restartAiNativePluginMarket.mockReturnValueOnce(pending.promise)
    vi.useFakeTimers()
    try {
      request()
      await flushPromises()
      await vi.advanceTimersByTimeAsync(181000)
      expect(wrapper.get('[role=status]').text()).toContain('正在重启')
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledOnce()
      pending.reject(Object.assign(Error('timeout'), { code: 'ECONNABORTED' }))
      await flushPromises()
      expect(wrapper.get('[role=alert]').text()).toContain('重试不会再次发起重启')
      await wrapper.get('.ts-official-ai-actions button').trigger('click')
      await flushPromises()
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledOnce()
      expect(api.aiNativePluginMarket).toHaveBeenCalledTimes(2)
      expect(wrapper.find('iframe').exists()).toBe(true)
    } finally {
      vi.useRealTimers()
      wrapper.unmount()
    }
  })

  test('侧栏只跟随同一进程的重启，收到完成通知后重新获取地址', async () => {
    const { wrapper, request } = await openRestartMenu()
    api.aiNativePluginMarket.mockResolvedValueOnce({ data: { url: 'https://harness.example.test/', channel: 'original' } })
    const side = mount(AiOfficialPanel)
    await vi.waitFor(() => expect(side.find('iframe').exists()).toBe(true))
    api.aiNativePluginMarket.mockResolvedValueOnce({ data: { url: 'https://other.example.test/', channel: 'other' } })
    const other = mount(AiOfficialPanel)
    const restarted = Promise.withResolvers()
    api.restartAiNativePluginMarket.mockReturnValueOnce(restarted.promise)
    try {
      await vi.waitFor(() => expect(other.find('iframe').exists()).toBe(true))
      const untouched = other.get('iframe').element
      request()
      await vi.waitFor(() => expect(side.get('[role=status]').text()).toContain('正在重启'))
      expect(side.find('iframe').exists()).toBe(false)
      expect(api.aiNativePluginMarket).toHaveBeenCalledTimes(3)
      api.aiNativePluginMarket.mockResolvedValueOnce({ data: { url: 'https://harness.example.test/new', channel: 'new' } })
      restarted.resolve({ data: { url: 'https://harness.example.test/new', channel: 'new' } })
      await vi.waitFor(() => expect(side.get('iframe').attributes('src')).toBe('https://harness.example.test/new'))
      expect(api.aiNativePluginMarket).toHaveBeenCalledTimes(4)
      expect(api.restartAiNativePluginMarket).toHaveBeenCalledTimes(1)
      expect(other.get('iframe').element).toBe(untouched)
    } finally {
      wrapper.unmount()
      side.unmount()
      other.unmount()
    }
  })

  test('内置连接器只读当前账户的工具元数据，拒绝外来窗口、地址注入及切换账户后的迟到响应', async () => {
    const wrapper = mount(AiOfficialPanel)
    await flushPromises()
    const frame = wrapper.get('iframe').element
    const sender = { postMessage: vi.fn() }
    Object.defineProperty(frame, 'contentWindow', { configurable: true, value: sender })
    const origin = 'https://harness.example.test'
    const request = (source, from) => window.dispatchEvent(new MessageEvent('message', {
      source, origin: from, data: { channel: 'tianshu-dsh-context', type: 'engine-catalog',
        requestId: 'req', url: 'https://untrusted.example', tool: 'prepare_delete' },
    }))
    try {
      request(window, origin)
      request(sender, 'https://untrusted.example')
      await flushPromises()
      expect(api.mcpRequest).not.toHaveBeenCalled()
      api.mcpRequest.mockResolvedValueOnce([{ name: 'rule_revision', description: '读取修订',
        _meta: { 'tianshu/mode': 'read', 'tianshu/permission': 'rule:view', extra: 'excluded' },
        inputSchema: { properties: { ruleId: { type: 'string', description: '规则主键' } },
          required: ['ruleId'], examples: [{ private: 'excluded' }] },
      }])
      request(sender, origin)
      await vi.waitFor(() => expect(sender.postMessage).toHaveBeenCalledTimes(1))
      expect(api.mcpRequest).toHaveBeenCalledWith(api.engineService, '', expect.any(AbortSignal))
      expect(sender.postMessage).toHaveBeenCalledWith({
        channel: 'tianshu-dsh-context', requestId: 'req', ok: true, tools: [{
          name: 'rule_revision', description: '读取修订', mode: 'read', permission: 'rule:view',
          parameters: [{ key: 'ruleId', type: 'string', description: '规则主键', required: true }],
        }],
      }, origin)
      const pending = Promise.withResolvers()
      api.mcpRequest.mockReturnValueOnce(pending.promise)
      request(sender, origin)
      await vi.waitFor(() => expect(api.mcpRequest).toHaveBeenCalledTimes(2))
      api.identity.key = 'user-8-1'
      pending.resolve([])
      await flushPromises()
      expect(sender.postMessage).toHaveBeenCalledTimes(1)
    } finally {
      api.identity.key = 'user-7-1'
      wrapper.unmount()
    }
  })

  test('新窗口由天枢工作台重新获取当前账户的 Harness 地址，不传递原生令牌', async () => {
    const open = vi.spyOn(window, 'open').mockReturnValue(null)
    const wrapper = mount(AiOfficialPanel)
    try {
      await flushPromises()
      await wrapper.get('.ts-official-ai-toolbar button').trigger('click')
      expect(open).toHaveBeenCalledWith('/#/ai?standalone=1', '_blank', 'noopener,noreferrer')
      expect(wrapper.get('iframe').attributes('src')).toBe('https://harness.example.test/?token=fixture')
    } finally {
      wrapper.unmount()
      open.mockRestore()
    }
  })

  test('主题变化会同步到官方 Harness iframe', async () => {
    const wrapper = mount(AiOfficialPanel)
    await flushPromises()
    const frame = wrapper.find('iframe').element
    const postMessage = vi.fn()
    Object.defineProperty(frame, 'contentWindow', { configurable: true, value: { postMessage } })

    window.dispatchEvent(new CustomEvent('tianshu-theme-change'))

    expect(postMessage).toHaveBeenCalledWith(
      expect.objectContaining({ channel: 'tianshu-dsh-context', type: 'theme-sync' }),
      'https://harness.example.test',
    )
    postMessage.mockRestore()
    wrapper.unmount()
  })

  test('正常的插件加载不会超时露出启动屏，加载失败时可看到原生错误', async () => {
    const wrapper = mount(AiOfficialPanel)
    await flushPromises()
    const frame = wrapper.get('iframe')
    const doc = document.implementation.createHTMLDocument()
    doc.body.innerHTML = '<div id="root"><div data-dsh-boot><span data-dsh-boot-spinner></span></div></div>'
    Object.defineProperty(frame.element, 'contentDocument', { configurable: true, value: doc })
    vi.useFakeTimers()
    try {
      await frame.trigger('load')
      await vi.advanceTimersByTimeAsync(15000)
      expect(frame.classes()).toContain('is-starting')
      doc.querySelector('[data-dsh-boot]').textContent = 'Failed to load plugins'
      await vi.advanceTimersByTimeAsync(4000)
      expect(frame.classes()).not.toContain('is-starting')
      expect(wrapper.find('[role=status]').exists()).toBe(false)
    } finally {
      wrapper.unmount()
      vi.useRealTimers()
    }
  })

  test('跨域窗口只接受当前 iframe 对应来源的输入区就绪消息', async () => {
    const wrapper = mount(AiOfficialPanel)
    await flushPromises()
    const frame = wrapper.get('iframe')
    const source = { postMessage: vi.fn() }
    Object.defineProperty(frame.element, 'contentWindow', { configurable: true, value: source })
    Object.defineProperty(frame.element, 'contentDocument', { configurable: true, value: null })
    const ready = async (origin, sender, sessionId) => {
      window.dispatchEvent(new MessageEvent('message', {
        source: sender, origin, data: { channel: 'tianshu-dsh-context', type: 'ready', sessionId },
      }))
      await wrapper.vm.$nextTick()
    }
    const origin = 'https://harness.example.test'
    try {
      await frame.trigger('load')
      await ready(origin, source)
      await ready('https://other.example.test', source, 'session')
      await ready(origin, window, 'session')
      expect(frame.classes()).toContain('is-starting')
      await ready(origin, source, 'session')
      expect(frame.classes()).not.toContain('is-starting')
    } finally {
      wrapper.unmount()
    }
  })
})
