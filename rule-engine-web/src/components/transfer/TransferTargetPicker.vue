<template>
  <remote-filter-select
    :value="selected?.id || ''"
    :selected-option="selected"
    :fetch-options="fetchResources"
    :is-option-disabled="outsideDestination"
    option-value-key="id"
    :aria-label="row.resourceCode + ' 目标资源'"
    placeholder="自动匹配或搜索目标"
    @change="select"
  />
</template>

<script>
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import { listTransferResources } from '@/api/transfer'

export default {
  name: 'TransferTargetPicker',
  components: { RemoteFilterSelect },
  props: { row: { type: Object, required: true }, target: { type: Object, required: true } },
  emits: ['change'],
  data: () => ({ candidates: new Map() }),
  computed: {
    selected() {
      const { id, code, name } = this.target
      return id ? { id, label: [name, code].filter(Boolean).join(' · ') || String(id) } : null
    },
  },
  methods: {
    outsideDestination(option) {
      const project = this.row.destinationProjectId
      return project != null && String(project) !== String(option.projectId)
    },
    async fetchResources({ query, pageNum, pageSize }) {
      const type = this.row.resourceType
      const nodeType = ({ EXTERNAL_API: 'API', DATABASE: 'DB', EXTERNAL_DATASOURCE: 'DATASOURCE', LIST_LIBRARY: 'LIST' })[type] || type
      const { data } = await listTransferResources({
        nodeType, keyword: query, projectId: this.row.destinationProjectId, pageNum, pageSize,
      })
      const records = (data.records || []).map(item => {
        const global = item.scope === 'GLOBAL'
        const scope = global ? '全局' : item.projectName || '项目 ' + item.projectId
        const option = {
          id: String(item.id), code: item.code, name: item.label || item.name || item.code,
          projectId: global ? '0' : item.projectId,
          label: (item.displayName || item.label || item.code) + ' · ' + scope + ' · #' + item.id,
        }
        this.candidates.set(option.id, option)
        return option
      })
      return { ...data, records }
    },
    select(id) {
      if (!id) this.$emit('change', null)
      else {
        const option = this.candidates.get(String(id))
        if (option && !this.outsideDestination(option)) this.$emit('change', option)
      }
    },
  },
}
</script>
