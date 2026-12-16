<template>
  <a class="route-tab-label" :href="$router.resolve(to).href" tabindex="-1" @click="handleClick"><slot /></a>
</template>

<script>
export default {
  name: 'RouteTabLabel',
  props: { to: { type: [String, Object], required: true } },
  methods: {
    handleClick(event) {
      // 普通点击交给 el-tabs 处理选中状态和离开确认，修饰键点击只打开链接。
      if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button > 0) event.stopPropagation()
      else event.preventDefault()
    },
  },
}
</script>

<style scoped>
.route-tab-label {
  display: inline-flex;
  align-items: center;
  height: 100%;
  color: inherit;
  text-decoration: none;
}
</style>
