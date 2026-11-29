<template>
  <remote-filter-select
    v-bind="$attrs"
    :value="modelValue"
    :multiple="multiple"
    :fetch-options="fetchProjects"
    :selected-option="selectedProject"
    :selected-options="multiple ? selectedProjects : []"
    :is-option-disabled="requiredPermission ? projectDisabled : null"
    option-label-key="displayName"
    option-value-key="id"
    :placeholder="$attrs.placeholder || '搜索项目名称或编码'"
    @update:value="$emit('update:modelValue', $event)"
    @change="selectProject"
    @load-error="loadError = '项目读取失败，请重新打开或搜索'"
  />
  <span v-if="loadError" role="alert" class="project-select-error">{{ loadError }}</span>
</template>

<script>
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import { listProjectOptions as listProjects, getProjectOption as getProject } from '@/api/project'
import { hasPermission } from '@/security/permissionState'

function labeled(project) {
  return { ...project, displayName: [project.projectName, project.projectCode].filter(Boolean).join(' · ') || String(project.id) }
}

export default {
  name: 'ProjectResourceSelect',
  components: { RemoteFilterSelect },
  inheritAttrs: false,
  props: {
    modelValue: { type: [String, Number, Array], default: null },
    multiple: { type: Boolean, default: false },
    requiredPermission: { type: String, default: '' },
    projects: { type: Array, default: () => [] },
    status: { type: Number, default: 1 },
  },
  emits: ['update:modelValue', 'change', 'select'],
  data() { return { selectedProjects: [], knownProjects: {}, labelRequestId: 0, loadError: '' } },
  computed: { selectedProject() { return this.multiple ? null : this.selectedProjects[0] } },
  watch: {
    modelValue: { immediate: true, handler() { this.resolveSelectedProject() } },
    projects() { this.resolveSelectedProject() },
  },
  beforeUnmount() { this.labelRequestId++ },
  methods: {
    projectDisabled(project) {
      return !hasPermission(this.requiredPermission, { scope: 'PROJECT', projectId: project.id })
    },
    selectProject(id) {
      this.$emit('change', id)
      if (this.multiple) return
      this.$emit('select', this.knownProjects[String(id)] || this.projects.find(item => String(item.id) === String(id)) || null)
    },
    async fetchProjects({ query, pageNum, pageSize }) {
      this.loadError = ''
      const response = await listProjects({ keyword: query, pageNum, pageSize, status: this.status })
      const data = response.data || {}
      const records = (Array.isArray(data) ? data : data.records || []).map(labeled)
      for (const project of records) this.knownProjects[String(project.id)] = project
      return { data: { records, total: Array.isArray(data) ? data.length : data.total } }
    },
    async resolveSelectedProject() {
      const requestId = ++this.labelRequestId
      const ids = (Array.isArray(this.modelValue) ? this.modelValue : [this.modelValue])
        .filter(id => id != null && id !== '' && String(id) !== '0')
      this.selectedProjects = []
      this.loadError = ''
      const projects = await Promise.all(ids.map(async id => {
        const known = this.knownProjects[String(id)] || this.projects.find(item => String(item.id) === String(id))
        if (known) return labeled(known)
        try {
          const response = await getProject(id)
          if (response.data?.id != null) return labeled(response.data)
        } catch {
          if (requestId === this.labelRequestId) this.loadError = '已选项目读取失败，请重新选择'
        }
        return labeled({ id })
      }))
      if (requestId !== this.labelRequestId) return
      this.selectedProjects = projects
      for (const project of projects) this.knownProjects[String(project.id)] = project
    },
  },
}
</script>

<style scoped>
.project-select-error { color: var(--el-color-danger); font-size: 12px; }
</style>
