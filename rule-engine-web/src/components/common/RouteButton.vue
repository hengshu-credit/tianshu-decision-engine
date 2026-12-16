<template>
  <component v-if="bare" :is="href ? 'a' : 'button'" v-bind="linkAttrs"
    :type="href ? undefined : 'button'" :disabled="disabled || loading"
    @click="activate" @keydown.space="activateWithSpace">
    <slot />
  </component>
  <el-button v-else v-bind="linkAttrs" :tag="href ? 'a' : 'button'"
    :disabled="disabled" :loading="loading" @click="activate" @keydown.space="activateWithSpace">
    <template v-if="$slots.default" #default><slot /></template>
  </el-button>
</template>

<script>
export default {
  name: 'RouteButton',
  props: {
    to: { type: [String, Object], default: null },
    navigate: { type: Function, default: null },
    bare: Boolean,
    disabled: Boolean,
    loading: Boolean,
  },
  computed: {
    href() {
      if (!this.to || this.disabled || this.loading) return undefined
      return this.$router?.resolve?.(this.to)?.href
    },
    linkAttrs() {
      return this.href ? { href: this.href, role: 'button', class: 'route-button' } : {}
    },
  },
  methods: {
    activate(event) {
      // 只接管当前页的普通点击，浏览器自行处理组合键、中键和链接菜单。
      if (event.defaultPrevented || event.button > 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
      event.preventDefault()
      if (this.disabled || this.loading) return
      if (this.navigate) return this.navigate()
      if (this.to) return this.$router.push(this.to)
    },
    activateWithSpace(event) {
      // 保持原按钮的空格键操作，Enter 由链接原生处理。
      if (!this.href) return
      event.preventDefault()
      if (!event.repeat) event.currentTarget.click()
    },
  },
}
</script>

<style scoped>
a.route-button { text-decoration: none; }
</style>
