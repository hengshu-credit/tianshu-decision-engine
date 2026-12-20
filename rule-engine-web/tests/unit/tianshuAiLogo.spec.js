import { mount } from '@test-utils'
import AppIcon from '@/components/common/AppIcon.vue'
import TianshuAiLogo from '@/components/common/TianshuAiLogo.vue'
import { SIDEBAR_MENUS } from '@/layout/layoutState'

describe('天枢 AI 助手标识', () => {
  test('同一页面的入口和回复使用附件提供的星枢罗盘资源', () => {
    const wrapper = mount({
      components: { TianshuAiLogo },
      template: '<div><TianshuAiLogo /><TianshuAiLogo :animated="false" /></div>',
    })
    const logos = wrapper.findAll('img.tianshu-ai-logo')
    expect(logos).toHaveLength(2)
    expect(logos[0].attributes('src')).toBe('/tianshu-ai-compass.svg')
    expect(logos[1].attributes('src')).toBe('/tianshu-ai-compass-static.svg')
    logos.forEach(logo => {
      expect(logo.attributes('aria-hidden')).toBe('true')
      expect(logo.attributes('alt')).toBe('')
      expect(logo.attributes('draggable')).toBe('false')
    })
    expect(logos[0].classes()).toContain('is-animated')
    expect(logos[1].classes()).not.toContain('is-animated')
    wrapper.unmount()
  })

  test('工作台导航使用静态星枢罗盘，其他魔法棒图标保留原义', async () => {
    const menu = SIDEBAR_MENUS.find(item => item.index === '/ai')
    const wrapper = mount(AppIcon, { props: { name: menu.icon } })
    const icon = wrapper.getComponent(TianshuAiLogo)
    expect(icon.element.tagName).toBe('SPAN')
    expect(icon.attributes('style')).toContain('--tianshu-ai-logo-mask: url(/tianshu-ai-compass-static.svg)')
    expect(icon.classes()).toContain('is-mono')
    await wrapper.setProps({ name: 'MagicStick' })
    expect(wrapper.findComponent(TianshuAiLogo).exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'MagicStick' }).exists()).toBe(true)
    wrapper.unmount()
  })
})
