<template>
  <img
    class="tianshu-ai-logo"
    :class="{ 'is-animated': animated && !mono, 'is-mono': mono }"
    :src="logoSource"
    alt=""
    aria-hidden="true"
    draggable="false"
  />
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  animated: { type: Boolean, default: true },
  mono: Boolean,
})
const logoSource = computed(() =>
  props.animated && !props.mono ? '/tianshu-ai-compass.svg' : '/tianshu-ai-compass-static.svg',
)
</script>

<style scoped>
.tianshu-ai-logo {
  display: block;
  flex: none;
  width: 1em;
  height: 1em;
  object-fit: contain;
}
.tianshu-ai-logo.is-mono {
  width: 1.25em;
  height: 1.25em;
}
</style>
