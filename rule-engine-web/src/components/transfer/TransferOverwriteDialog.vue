<template>
  <el-dialog v-model="visible" :title="title" width="920px" @close="$emit('cancel')">
    <p class="confirmation-hint">{{ message }}</p>
    <p class="selection-hint"><template v-if="projectSet">默认保留现网配置。勾选后，该项按包内配置更新。</template><template v-else>勾选允许覆盖的资源。</template>普通配置取消勾选后保留现场内容，同时跳过依赖这项变更的内容。固定版本取消勾选后使用独立版本，包内固定引用绑定到该版本。</p>
    <div class="selection-bar">
      <label>
        <input type="checkbox" :checked="selected.size === rows.length" :indeterminate="selected.size > 0 && selected.size < rows.length"
          @change="selectAll($event.target.checked)"> 全选覆盖项
      </label>
      <el-button link :disabled="!selected.size" @click="selectAll(false)">取消全选</el-button>
      <span aria-live="polite">已选 {{ selected.size }} / {{ rows.length }} 项</span>
    </div>
    <div class="overwrite-table">
      <table aria-label="可覆盖的配置">
        <thead><tr>
          <th scope="col">覆盖</th><th v-if="projectSet" scope="col">合集成员</th><th scope="col">资源类型</th>
          <th scope="col">编码</th><th scope="col">所属项目</th><th scope="col">目标 ID</th><th scope="col">变更字段</th>
        </tr></thead>
        <tbody>
          <tr v-for="(row, index) in rows" :key="index">
            <td><input v-model="selected" type="checkbox" :value="index" :aria-label="'覆盖 ' + [row.member, row.typeLabel, row.resourceCode].filter(Boolean).join(' · ')"></td>
            <td v-if="projectSet">{{ row.member }}</td>
            <td>{{ row.typeLabel }}</td><td>{{ row.resourceCode }}</td><td>{{ row.projectLabel }}</td>
            <td>{{ row.targetId }}</td><td>{{ row.changedFields.map(resourceFieldLabel).join('、') }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <transfer-skipped-resources title="预计因依赖跳过" :rows="affectedRows" />
    <template #footer>
      <el-button @click="$emit('cancel')">取消</el-button>
      <el-button type="primary" @click="$emit('confirm', rows.filter((_, index) => selected.has(index)))">确认导入</el-button>
    </template>
  </el-dialog>
</template>

<script>
import { resourceFieldLabel } from '@/utils/resourceVersionPreview'
import TransferSkippedResources from './TransferSkippedResources.vue'

export default {
  name: 'TransferOverwriteDialog',
  components: { TransferSkippedResources },
  props: {
    title: { type: String, required: true },
    message: { type: String, required: true },
    rows: { type: Array, required: true },
    projects: { type: Array, required: true },
    projectSet: Boolean,
  },
  emits: ['cancel', 'confirm'],
  data() { return { visible: true, selected: new Set(this.projectSet ? [] : this.rows.keys()) } },
  computed: {
    dependencyGraphs() {
      return this.projects.map(project => {
        const resources = project.lineage?.resources || project.resources || []
        const consumers = new Map()
        for (const resource of Array.isArray(resources) ? resources : []) {
          const dependencies = resource.dependencyKeys || (resource.references || [])
            .filter(ref => !ref.external && ref.targetKey && !ref.targetKey.startsWith('PROJECT:')).map(ref => ref.targetKey)
          for (const key of new Set(dependencies)) {
            if (!consumers.has(key)) consumers.set(key, [])
            consumers.get(key).push(resource)
          }
        }
        return { member: project.code, consumers }
      })
    },
    affectedRows() {
      const selections = new Map(this.projects.map(project => [project.code, new Map()]))
      this.rows.forEach((row, index) => selections.get(row.member).set(row.sourceKey, this.selected.has(index)))
      const affected = []
      for (const { member, consumers } of this.dependencyGraphs) {
        const selection = selections.get(member)
        const pending = [...selection.keys()].filter(key => !selection.get(key))
        const skipped = new Set(pending)
        for (let index = 0; index < pending.length; index++) {
          const upstream = pending[index]
          for (const resource of consumers.get(upstream) || []) {
            if (skipped.has(resource.key)) continue
            skipped.add(resource.key)
            pending.push(resource.key)
            affected.push({ member, sourceKey: resource.key, resourceCode: resource.resourceCode,
              reason: '依赖已跳过：' + upstream, selected: selection.get(resource.key) })
          }
        }
      }
      return affected
    },
  },
  methods: {
    resourceFieldLabel,
    selectAll(checked) { this.selected = checked ? new Set(this.rows.keys()) : new Set() },
  },
}
</script>

<style scoped>
.confirmation-hint, .selection-hint { margin: 0 0 12px; line-height: 1.6; overflow-wrap: anywhere; }
.selection-hint { color: var(--el-text-color-secondary); }
.selection-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; padding-bottom: 12px; }
.selection-bar label { display: inline-flex; align-items: center; gap: 6px; cursor: pointer; }
.selection-bar span { margin-inline-start: auto; }
input[type="checkbox"] { width: 16px; height: 16px; margin: 0; accent-color: var(--el-color-primary); cursor: pointer; }
.overwrite-table { max-height: 45vh; overflow: auto; border: 1px solid var(--el-border-color-lighter); }
table { width: 100%; min-width: 660px; border-spacing: 0; text-align: left; font-size: 13px; }
th, td { padding: 8px 12px; border-bottom: 1px solid var(--el-border-color-lighter); overflow-wrap: anywhere; }
th { position: sticky; top: 0; background: var(--el-fill-color-light); white-space: nowrap; }
td:first-child { text-align: center; }
</style>
