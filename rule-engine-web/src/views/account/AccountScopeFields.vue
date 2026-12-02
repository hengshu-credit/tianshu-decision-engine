<template>
  <el-form-item label="项目范围">
    <el-radio-group :model-value="projectAccessMode" @update:model-value="$emit('update:projectAccessMode', $event)">
      <el-radio-button value="ALL">全部项目</el-radio-button>
      <el-radio-button value="SELECTED">指定项目</el-radio-button>
    </el-radio-group>
  </el-form-item>
  <el-form-item v-if="projectAccessMode === 'SELECTED'" label="可访问项目">
    <el-select :model-value="projectIds" multiple filterable clearable placeholder="留空表示无项目权限" @update:model-value="$emit('update:projectIds', $event)">
      <el-option v-for="project in projects" :key="project.id" :label="project.projectName + ' (' + project.projectCode + ')'" :value="project.id" />
    </el-select>
  </el-form-item>
  <el-form-item label="全局内容">
    <el-radio-group :model-value="globalAccess" @update:model-value="setGlobalAccess">
      <el-radio-button value="NONE">不可访问</el-radio-button>
      <el-radio-button value="READ">只读</el-radio-button>
      <el-radio-button value="EDIT">可编辑</el-radio-button>
    </el-radio-group>
  </el-form-item>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  projectAccessMode: { type: String, required: true },
  projectIds: { type: Array, required: true },
  projects: { type: Array, required: true },
  globalAccessible: Boolean,
  globalEditable: Boolean
})
const emit = defineEmits(['update:projectAccessMode', 'update:projectIds', 'update:globalAccessible', 'update:globalEditable'])
const globalAccess = computed(() => props.globalAccessible ? (props.globalEditable ? 'EDIT' : 'READ') : 'NONE')
function setGlobalAccess(access) {
  emit('update:globalAccessible', access !== 'NONE')
  emit('update:globalEditable', access === 'EDIT')
}
</script>
