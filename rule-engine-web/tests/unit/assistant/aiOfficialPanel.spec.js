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
})
