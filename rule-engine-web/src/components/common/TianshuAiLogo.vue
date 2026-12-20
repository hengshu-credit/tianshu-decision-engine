<template>
  <span
    v-if="mono"
    class="tianshu-ai-logo is-mono"
    :style="{ '--tianshu-ai-logo-mask': `url(${logoSource})` }"
    aria-hidden="true"
  />
  <img
    v-else
    class="tianshu-ai-logo"
    :class="{ 'is-animated': animated }"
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
  display: block;
  width: 1.25em;
  height: 1.25em;
  background-color: currentColor;
  -webkit-mask-image: var(--tianshu-ai-logo-mask);
  -webkit-mask-position: center;
  -webkit-mask-repeat: no-repeat;
  -webkit-mask-size: contain;
  mask-image: var(--tianshu-ai-logo-mask);
  mask-position: center;
  mask-repeat: no-repeat;
  mask-size: contain;
}
</style>
