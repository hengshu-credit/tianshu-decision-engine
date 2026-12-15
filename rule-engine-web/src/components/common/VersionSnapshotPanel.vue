<template>
  <div class="version-snapshot-panel">
    <slot>
      <resource-version-preview :resource-type="resourceType" :snapshot="businessRight"
        :comparing="comparing" :original="businessLeft" :original-label="originalLabel" :modified-label="modifiedLabel"
        :original-catalog="originalCatalog" :modified-catalog="modifiedCatalog"
        :original-version="comparing && historical ? original : originalVersion" :modified-version="historical ? snapshot : modifiedVersion" />
    </slot>
    <el-collapse v-model="rawPanels" class="version-raw-collapse">
      <el-collapse-item v-if="$slots.detail" title="逐项变更明细" name="detail">
        <version-preview-region label="逐项变更明细"><slot v-if="rawPanels.includes('detail')" name="detail" :original-catalog="originalCatalog" :modified-catalog="modifiedCatalog" /></version-preview-region>
      </el-collapse-item>
      <el-collapse-item title="查看原始 JSON（完整配置）" name="raw">
        <version-preview-region label="原始 JSON">
          <template v-if="rawPanels.includes('raw')">
            <json-version-diff v-if="comparing" :original="rawLeft" :modified="rawRight" height="auto"
              :original-label="originalLabel" :modified-label="modifiedLabel" />
            <preview-code-editor v-else-if="isExternalResource(resourceType)" :value="formatSnapshotJson(rawRight)"
              label="原始 JSON" fit-content />
            <pre v-else class="version-preview">{{ formatSnapshotJson(rawRight) }}</pre>
            <slot name="technical" :original-catalog="originalCatalog" :modified-catalog="modifiedCatalog" />
          </template>
        </version-preview-region>
      </el-collapse-item>
    </el-collapse>
  </div>
</template>
<script setup>
import { computed, ref, shallowRef, watch } from 'vue'
import ResourceVersionPreview from './ResourceVersionPreview.vue'
import VersionPreviewRegion from './VersionPreviewRegion.vue'
import JsonVersionDiff from './JsonVersionDiff.vue'
import PreviewCodeEditor from './PreviewCodeEditor.vue'
import { isExternalResource } from '@/utils/externalPreview'
import { historicalSnapshot, formatSnapshotJson } from '@/utils/versionSnapshot'
import { loadHistoricalScriptCatalog } from '@/utils/historicalScriptCatalog'

const props = defineProps({
  resourceType: { type: String, required: true },
  snapshot: { type: [String, Object], required: true },
  original: { type: [String, Object], default: '' },
  originalLabel: { type: String, default: '基准版本' }, modifiedLabel: { type: String, default: '当前版本' },
  comparing: Boolean, historical: Boolean, modelType: { type: String, default: '' },
  originalVersion: { type: Object, default: null }, modifiedVersion: { type: Object, default: null },
})
const business = value => props.historical ? historicalSnapshot(props.resourceType, value, props.modelType) : value
const businessRight = computed(() => business(props.snapshot))
const businessLeft = computed(() => props.comparing ? business(props.original) : '')
const rawRight = computed(() => props.historical && props.resourceType === 'FUNCTION' ? props.snapshot.functionJson : props.snapshot)
const rawLeft = computed(() => props.historical && props.resourceType === 'FUNCTION' ? props.original?.functionJson : props.original)
const rawPanels = ref([])
watch(() => [props.resourceType, props.snapshot, props.original, props.comparing, props.modifiedLabel, props.originalLabel], () => { rawPanels.value = [] })

function useScriptCatalog(selectedVersion) {
  const catalog = shallowRef(null)
  watch(() => props.historical && props.resourceType === 'RULE' && selectedVersion(), async (version, previous, onCleanup) => {
    catalog.value = null
    if (!version?.id || !version.definitionId) return
    let active = true
    onCleanup(() => { active = false })
    try {
      const result = await loadHistoricalScriptCatalog(version)
      if (active) catalog.value = result
    } catch { /* 缺少冻结目录时保留该版本的源码，不能借用当前项目目录。 */ }
  }, { immediate: true })
  return catalog
}
const originalCatalog = useScriptCatalog(() => props.comparing && props.original)
const modifiedCatalog = useScriptCatalog(() => props.snapshot)
</script>
<style scoped>
.version-snapshot-panel { container: version-snapshot / inline-size; min-width: 0; }
.version-raw-collapse { margin: 16px 0; }
.version-preview { margin: 0; padding: 12px; white-space: pre-wrap; overflow-wrap: anywhere; color: var(--tianshu-text-primary); background: var(--tianshu-bg-soft); }
</style>
