import { mount } from '@vue/test-utils'
import AiExtensionCenter from '@/assistant/AiExtensionCenter.vue'

vi.mock('@/assistant/session', () => ({
  assistant: () => ({
    entries: [],
    builtins: [
      { id: 'boundary', name: '边界测试', guide: '请核对阈值两侧的结果。' },
      { id: 'review', name: '审批核对' },
    ],
  }),
}))

test('仅提供用法的技能显示帮助入口，筛选不改变技能开关', async () => {
  const draft = { disabledSkills: ['builtin/review'] }
  const wrapper = mount(AiExtensionCenter, { props: { tab: 'Skills', draft } })
  try {
    const cards = wrapper.findAll('.ext-card')
    expect(cards[0].get('button[aria-haspopup="dialog"]').text()).toBe('执行边界与用法')
    expect(cards[0].get('[role="dialog"]').text()).toBe('请核对阈值两侧的结果。')
    expect(cards[1].find('[aria-haspopup="dialog"]').exists()).toBe(false)
    await wrapper.get('input[type="search"]').setValue('审批')
    expect(wrapper.find('.help-popover').exists()).toBe(false)
    expect(wrapper.get('[aria-label="审批核对"]').element.checked).toBe(false)
    expect(draft.disabledSkills).toEqual(['builtin/review'])
  } finally { wrapper.unmount() }
})
