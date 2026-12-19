import { mount } from '@test-utils'
import EditorHeightHandle from '@/components/common/EditorHeightHandle.vue'

function pointerEvent(type, values = {}) {
  const event = new Event(type, { bubbles: true, cancelable: true })
  Object.assign(event, { pointerId: 1, isPrimary: true, ...values })
  return event
}

describe('EditorHeightHandle', () => {
  test('指针离开分隔条后仍能连续拖动，并在向下拖动时增加高度', async () => {
    const wrapper = mount(EditorHeightHandle, {
      props: { modelValue: 260, initial: 260, min: 160, max: 1000, label: '调整代码面板高度' },
    })
    const handle = wrapper.get('[role="separator"]').element
    handle.setPointerCapture = vi.fn()
    handle.hasPointerCapture = vi.fn(() => false)

    handle.dispatchEvent(pointerEvent('pointerdown', { button: 0, clientY: 100 }))
    window.dispatchEvent(pointerEvent('pointermove', { clientY: 240 }))
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue').at(-1)).toEqual([400])

    window.dispatchEvent(pointerEvent('pointerup', { clientY: 240 }))
    window.dispatchEvent(pointerEvent('pointermove', { clientY: 320 }))
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue')).toHaveLength(1)
    expect(handle.setPointerCapture).toHaveBeenCalledWith(1)
    wrapper.unmount()
  })

  test('向上和向下均遵守边界，取消指针后释放拖动状态', async () => {
    const wrapper = mount(EditorHeightHandle, {
      props: { modelValue: 260, initial: 260, min: 160, max: 320, label: '调整代码面板高度' },
    })
    const handle = wrapper.get('[role="separator"]').element
    handle.setPointerCapture = vi.fn()
    handle.hasPointerCapture = vi.fn(() => false)

    handle.dispatchEvent(pointerEvent('pointerdown', { button: 0, clientY: 100 }))
    window.dispatchEvent(pointerEvent('pointermove', { clientY: 20 }))
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue').at(-1)).toEqual([180])
    window.dispatchEvent(pointerEvent('pointercancel', { clientY: 20 }))
    window.dispatchEvent(pointerEvent('pointermove', { clientY: 200 }))
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue')).toHaveLength(1)

    await wrapper.setProps({ modelValue: 300 })
    handle.dispatchEvent(pointerEvent('pointerdown', { button: 0, clientY: 100 }))
    window.dispatchEvent(pointerEvent('pointermove', { clientY: 200 }))
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue').at(-1)).toEqual([320])
    wrapper.unmount()
  })

  test('页面底部指针贴近边缘时自动延续向下拖动，不要求页面还有可滚动空间', async () => {
    let frame
    const raf = vi.spyOn(window, 'requestAnimationFrame').mockImplementation(callback => {
      frame = callback
      return 1
    })
    const cancel = vi.spyOn(window, 'cancelAnimationFrame').mockImplementation(() => {})
    const scrollBy = vi.spyOn(window, 'scrollBy').mockImplementation(() => {})
    const previousHeight = window.innerHeight
    Object.defineProperty(window, 'innerHeight', { configurable: true, value: 600 })
    const wrapper = mount(EditorHeightHandle, {
      props: { modelValue: 260, initial: 260, min: 160, max: 1000, label: '调整代码面板高度' },
    })
    const handle = wrapper.get('[role="separator"]').element
    handle.setPointerCapture = vi.fn()
    handle.hasPointerCapture = vi.fn(() => false)

    try {
      handle.dispatchEvent(pointerEvent('pointerdown', { button: 0, clientY: 100 }))
      window.dispatchEvent(pointerEvent('pointermove', { clientY: 590 }))
      await wrapper.vm.$nextTick()
      expect(wrapper.emitted('update:modelValue').at(-1)).toEqual([750])
      frame(0)
      frame(100)
      await wrapper.vm.$nextTick()
      expect(wrapper.emitted('update:modelValue').at(-1)[0]).toBeGreaterThan(750)
      expect(scrollBy).toHaveBeenCalled()
      window.dispatchEvent(pointerEvent('pointerup', { clientY: 590 }))
      expect(cancel).toHaveBeenCalledWith(1)
    } finally {
      wrapper.unmount()
      Object.defineProperty(window, 'innerHeight', { configurable: true, value: previousHeight })
      raf.mockRestore()
      cancel.mockRestore()
      scrollBy.mockRestore()
    }
  })
})
