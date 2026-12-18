<template>
  <el-icon>
    <TianshuAiLogo v-if="name === 'TianshuAi'" mono />
    <component v-else :is="iconComponent" />
  </el-icon>
</template>

<script>
import * as ElementPlusIcons from '@element-plus/icons-vue'
import AppLoadingIcon from './AppLoadingIcon.vue'
import TianshuAiLogo from './TianshuAiLogo.vue'

export default {
  name: 'AppIcon',
  components: { TianshuAiLogo },
  props: {
    name: {
      type: [String, Object, Function],
      default: '',
    },
  },
  computed: {
    iconComponent() {
      if (this.name === 'Loading' || this.name === ElementPlusIcons.Loading) return AppLoadingIcon
      if (typeof this.name !== 'string') return this.name
      return ElementPlusIcons[this.name] || ElementPlusIcons.QuestionFilled
    },
  },
}
</script>
