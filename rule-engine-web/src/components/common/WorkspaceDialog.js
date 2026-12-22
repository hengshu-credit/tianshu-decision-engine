import { defineComponent, h, mergeProps } from 'vue'
import { ElDialog } from 'element-plus'
import DialogResizeHandle from './DialogResizeHandle.vue'

// 保留 Element Plus 的焦点管理、关闭守卫、Teleport 和自定义插槽。
export default defineComponent({
  name: 'WorkspaceDialog',
  inheritAttrs: false,
  // 仅已放置专用手柄的表单接管拖拽。外观类不代表已有手柄。
  props: { customResizeHandle: Boolean, fullscreen: Boolean },
  setup(props, { attrs, slots }) {
    return () => h(ElDialog, mergeProps(attrs, { class: 'workspace-dialog', fullscreen: props.fullscreen }), {
      ...slots,
      default: () => [
        slots.default?.(),
        !props.customResizeHandle && !props.fullscreen
          // 未声明的属性在 attrs 中保留模板里的拼写，兼容 v-model 和 :model-value。
          ? h(DialogResizeHandle, { visible: Boolean(attrs.modelValue ?? attrs['model-value']), minWidth: 280, minHeight: 240 })
          : null,
      ],
    })
  },
})
