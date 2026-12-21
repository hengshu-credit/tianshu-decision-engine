<template>
  <AiOfficialPanel v-if="official" :full="full" @close="emit('close')" @unavailable="official = false" />
  <AiLegacyPanel v-else :full="full" @close="emit('close')">
    <template v-for="(_, name) in $slots" #[name]="slotProps">
      <slot :name="name" v-bind="slotProps || {}" />
    </template>
  </AiLegacyPanel>
</template>

<script setup>
import { defineAsyncComponent, ref } from 'vue'
import AiOfficialPanel from './AiOfficialPanel.vue'

// 一级菜单直接加载原生面板。只有用户明确进入临时旧版时才加载旧聊天栈。
const AiLegacyPanel = defineAsyncComponent(() => import('./AiLegacyPanel.vue'))

defineProps({ full: Boolean })
const emit = defineEmits(['close'])
const official = ref(true)
</script>
