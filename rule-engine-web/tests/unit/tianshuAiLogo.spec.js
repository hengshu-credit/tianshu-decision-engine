import { mount } from '@test-utils'
import AppIcon from '@/components/common/AppIcon.vue'
import TianshuAiLogo from '@/components/common/TianshuAiLogo.vue'
import { SIDEBAR_MENUS } from '@/layout/layoutState'

describe('天枢 AI 助手标识', () => {
  test('同一页面的入口和回复各自引用自己的主星与星轨渐变', () => {
    const wrapper = mount({
      components: { TianshuAiLogo },
      template: '<div><TianshuAiLogo /><TianshuAiLogo :animated="false" /></div>',
    })
    const logos = wrapper.findAll('svg')
    expect(logos).toHaveLength(2)
    const ids = logos.flatMap(logo => {
      expect(logo.attributes('aria-hidden')).toBe('true')
      const gradients = logo.findAll('defs > *')
      expect(gradients.map(node => node.element.localName)).toEqual(['linearGradient', 'linearGradient'])
      const flow = logo.get('defs .flow').attributes('id')
      const orbit = logo.get('defs .orbit').attributes('id')
      expect(logo.get('.core > path').attributes('fill')).toBe(`url(#${flow})`)
      expect(logo.findAll(`.track[stroke="url(#${orbit})"]`)).toHaveLength(4)
      return [flow, orbit]
    })
    expect(new Set(ids).size).toBe(4)
    expect(logos[0].classes()).toContain('is-animated')
    expect(logos[1].classes()).not.toContain('is-animated')
    wrapper.unmount()
  })

  test('工作台导航使用单色罗盘，其他魔法棒图标保留原义', async () => {
    const menu = SIDEBAR_MENUS.find(item => item.index === '/ai')
    const wrapper = mount(AppIcon, { props: { name: menu.icon } })
    const icon = wrapper.getComponent(TianshuAiLogo)
    expect(icon.get('.core > path').attributes('fill')).toBe('currentColor')
    expect(icon.find('defs').exists()).toBe(false)
    expect(icon.classes()).not.toContain('is-animated')
    await wrapper.setProps({ name: 'MagicStick' })
    expect(wrapper.findComponent(TianshuAiLogo).exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'MagicStick' }).exists()).toBe(true)
    wrapper.unmount()
  })
})
