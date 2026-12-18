<template>
  <el-tabs :model-value="active" class="sftp-tabs" :before-leave="navigate">
    <el-tab-pane v-for="tab in tabs" :key="tab.name" :name="tab.name" :label="tab.label">
      <template #label>
        <span v-if="active === tab.name">{{ tab.label }}</span>
        <route-tab-label v-else :to="location(tab.name)">{{ tab.label }}</route-tab-label>
      </template>
    </el-tab-pane>
  </el-tabs>
</template>

<script setup>
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RouteTabLabel from '@/components/common/RouteTabLabel.vue'
import { hasPermission } from '@/security/permissionState'
import { canBrowseFiles, sftpLocation } from './sftpNavigation'

const props = defineProps({ active: { type: String, required: true } })
const route = useRoute()
const router = useRouter()
const tabs = computed(() => [
  { name: 'datasource', label: '数据源配置' },
  ...(hasPermission(['sftp:logs', 'builtin-sftp:logs']) ? [{ name: 'logs', label: '查询日志' }] : []),
  ...(canBrowseFiles() ? [{ name: 'files', label: '文件管理' }] : []),
])
function location(name) {
  return sftpLocation(name, route.query.projectId)
}
function navigate(name) {
  // 由路由确认后更新选中项，避免缓存页在切走时选中空面板。
  if (name === props.active) return true
  router.push(location(name))
  return false
}
</script>

<style scoped>
.sftp-tabs { margin-bottom: 12px; }
</style>
