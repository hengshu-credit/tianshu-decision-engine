import { flushPromises, mount } from '@vue/test-utils'
import AiOfficialPanel from '@/assistant/AiOfficialPanel.vue'

const api = vi.hoisted(() => ({
  aiNativePluginMarket: vi.fn(),
  stopAiNativePluginMarket: vi.fn(),
}))

vi.mock('@/api/assistant', () => api)

describe('AiOfficialPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.aiNativePluginMarket.mockResolvedValue({ data: { url: 'https://harness.example.test/?token=fixture' } })
  })

  test('关闭面板不会停止可复用的 Harness 进程', async () => {
    const wrapper = mount(AiOfficialPanel)
    await flushPromises()

    expect(wrapper.find('iframe[title="DeepSeek Harness Web"]').exists()).toBe(true)
    wrapper.unmount()

    expect(api.stopAiNativePluginMarket).not.toHaveBeenCalled()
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
