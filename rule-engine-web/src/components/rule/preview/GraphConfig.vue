<template>
  <div class="graph-config">
    <div v-if="selected.kind === 'edge'">
      <version-business-node v-if="condition" :node="{ group: condition }" />
    </div>
    <template v-else>
      <div v-if="script" class="part">
        <strong>规则表达式</strong>
        <ql-script-preview :value="script" :references="catalog?.references" :functions="catalog?.functions"
          :version-references="catalog?.versionReferences" :bindings="config.scriptVarRefs || []" />
      </div>
      <div v-if="actions.length" class="part">
        <strong>配置动作</strong>
        <version-business-node v-for="(action, i) in actions" :key="i" :node="action" />
      </div>
      <div v-for="group in links" :key="group.title" class="part">
        <strong>{{ group.title }}</strong>
        <div v-for="edge in group.items" :key="edge.id">
          <el-button link type="primary" @click="$emit('select', edge.id)">
            {{ group.out ? edge.trace.title + ' → ' + edge.trace.targetName : edge.trace.sourceName + ' → ' + edge.trace.title }}
          </el-button>
          <template v-if="group.out">
            <rule-set-condition-trace-node v-if="evidence?.conditions.get(edge.id)" :node="evidence.conditions.get(edge.id)" />
            <version-business-node v-else-if="conditionOf(edge.trace)" :node="{ group: conditionOf(edge.trace) }" />
            <pre v-else-if="edge.trace.condition">{{ edge.trace.condition }}</pre>
          </template>
        </div>
      </div>
    </template>
    <rule-set-condition-trace-node v-if="selected.kind === 'edge' && evidence?.conditions.get(selected.snapshot.id)"
      :node="evidence.conditions.get(selected.snapshot.id)" />
  </div>
</template>
<script setup>
import { computed, inject } from 'vue'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { buildRulePreviewSections } from '@/utils/ruleVersionDiff'
import { ruleNode } from '@/utils/resourceVersionPreview'
import QlScriptPreview from '@/components/common/QlScriptPreview.vue'
import VersionBusinessNode from '@/components/common/VersionBusinessNode.vue'
import RuleSetConditionTraceNode from '@/components/common/RuleSetConditionTraceNode.vue'

const props = defineProps({ selected: Object, graph: Object, model: Object, evidence: Object })
defineEmits(['select'])
const catalog = inject('versionScriptCatalog', null)
const config = computed(() => ({ ...props.selected.snapshot.properties, ...props.selected.snapshot }))
const script = computed(() => config.value.script || config.value.qlExpressScript || config.value.scriptContent)
const actions = computed(() => {
  if (!Array.isArray(config.value.actionData)) return []
  try {
    const section = buildRulePreviewSections('FLOW', { nodes: [config.value] }).find(s => s.key === 'nodes')
    return section.nodes[0].children.map(ruleNode)
  } catch { return [] }
})
function conditionOf(edge) {
  try {
    const root = parseMetadataResponse(edge.conditionConfig)
    return root?.type === 'group' && Array.isArray(root.children) ? root : null
  } catch { return null }
}
const condition = computed(() => !props.evidence?.conditions.get(props.selected.snapshot.id) && conditionOf(props.selected))
const links = computed(() => {
  const id = config.value.id
  return [
    { title: '后续分支', out: true, items: props.graph.edges.filter(e => e.sourceNodeId === id) },
    { title: '来源分支', items: props.graph.edges.filter(e => e.targetNodeId === id) },
  ].filter(group => group.items.length)
})
</script>
<style scoped>
.graph-config { font-size: 12px; overflow-wrap: anywhere; }
.part { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--tianshu-border-subtle); }
.part > strong { display: block; margin-bottom: 8px; }
.part .el-button { height: auto; white-space: normal; text-align: left; margin: 6px 0; }
.part pre { white-space: pre-wrap; }
</style>
