<template>
  <AiOfficialPanel v-if="official" :full="full" @close="emit('close')" @unavailable="official = false" />
  <AiLegacyPanel v-else :full="full" @close="emit('close')">
    <template v-for="(_, name) in $slots" #[name]="slotProps">
      <slot :name="name" v-bind="slotProps || {}" />
    </template>
  </AiLegacyPanel>
</template>

<script setup>
import { ref } from 'vue'
import AiLegacyPanel from './AiLegacyPanel.vue'
import AiOfficialPanel from './AiOfficialPanel.vue'

defineProps({ full: Boolean })
const emit = defineEmits(['close'])
const official = ref(true)
</script>
