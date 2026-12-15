<template>
  <el-button size="small" :disabled="disabled" @click="open">配置预览</el-button>
  <resource-workspace-drawer v-if="snapshot" v-model="visible" :title="title" destroy-on-close @closed="snapshot = null">
    <resource-version-preview :resource-type="resourceType" :snapshot="snapshot" editing modified-label="当前编辑内容" />
  </resource-workspace-drawer>
</template>

<script setup>
import { computed, onDeactivated, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import ResourceWorkspaceDrawer from '@/components/common/ResourceWorkspaceDrawer.vue'
import ResourceVersionPreview from '@/components/common/ResourceVersionPreview.vue'
import { externalFormSnapshot } from '@/utils/externalPreview'

const props = defineProps({
  resourceType: { type: String, required: true },
  capture: { type: Function, required: true },
  disabled: Boolean,
})
const title = computed(() => props.resourceType === 'EXTERNAL_API' ? '接口配置预览' : '数据源配置预览')
const visible = ref(false)
const snapshot = shallowRef(null)
function open() {
  if (props.disabled) return
  try {
    snapshot.value = externalFormSnapshot(props.capture())
    visible.value = true
  } catch (error) {
    ElMessage.error(error.message || '无法预览当前配置')
  }
}
function close() {
  visible.value = false
  snapshot.value = null
}
watch(() => props.disabled, disabled => { if (disabled) close() })
onDeactivated(close)
</script>
