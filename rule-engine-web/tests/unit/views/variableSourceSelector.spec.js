import { mount } from '@test-utils'
import VariableSourceSelector from '@/views/variable/components/VariableSourceSelector.vue'

describe('VariableSourceSelector', () => {
  test('以业务语言展示八种取值方式和当前范围可用数量', () => {
    const wrapper = mount(VariableSourceSelector, {
      props: {
        modelValue: 'INPUT',
        counts: { API: 2, DB: 1, SFTP: 1, LIST: 3 },
      },
    })

    expect(wrapper.attributes('role')).toBe('radiogroup')
    expect(wrapper.findAll('button')).toHaveLength(8)
    expect(wrapper.text()).toContain('衍生变量')
    expect(wrapper.text()).toContain('请求输入')
    expect(wrapper.text()).toContain('外数接口')
    expect(wrapper.text()).toContain('2 个可用')
    expect(wrapper.text()).toContain('数据库查询')
    expect(wrapper.text()).toContain('SFTP 文件')
    expect(wrapper.text()).toContain('名单匹配')
  })

  test('点击卡片同时更新双向值并通知来源变化', async () => {
    const wrapper = mount(VariableSourceSelector, {
      props: { modelValue: 'INPUT' },
    })

    await wrapper.findAll('button')[1].trigger('click')

    expect(wrapper.emitted('update:modelValue')[0]).toEqual(['API'])
    expect(wrapper.emitted('change')[0]).toEqual(['API'])
  })

  test('当前来源的选中样式和按下状态随表单同步，其他七项均未选中', async () => {
    const wrapper = mount(VariableSourceSelector, { props: { modelValue: 'INPUT' } })
    const selected = () => wrapper.findAll('button.is-active[aria-pressed="true"]').map(item => item.text())
    expect(selected()).toEqual([expect.stringContaining('请求输入')])
    await wrapper.setProps({ modelValue: 'API' })
    expect(selected()).toEqual([expect.stringContaining('外数接口')])
    expect(wrapper.findAll('button:not(.is-active)[aria-pressed="false"]')).toHaveLength(7)
  })

  test('常量创建锁定后不能切换到其他取值方式', async () => {
    const wrapper = mount(VariableSourceSelector, {
      props: { modelValue: 'CONSTANT', disabled: true },
    })

    await wrapper.findAll('button')[0].trigger('click')

    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })
})
