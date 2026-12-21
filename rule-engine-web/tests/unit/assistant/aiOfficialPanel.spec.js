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
})
