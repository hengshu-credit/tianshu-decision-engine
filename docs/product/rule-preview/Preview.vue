<template>
  <main class="preview-page">
    <div class="review-picker">
      <span>预览类型</span>
      <el-select v-model="type" aria-label="预览类型" style="width:156px">
        <el-option v-for="(item,key) in samples" :key="key" :label="item.label" :value="key" />
      </el-select>
      <strong>{{ asyncMode && type === 'EXTERNAL_API' ? sample.asyncConfig.apiName : sample.name }}</strong>
      <span class="demo">正式组件 · 示例数据</span>
      <el-switch v-model="dark" active-text="深色" @change="theme" />
    </div>
    <el-tabs v-model="mode">
      <el-tab-pane v-for="(title,key) in scenes" :key="key" :label="key === 'replay' && experiment ? '历史分流日志' : title" :name="key" />
    </el-tabs>
    <external-scene v-if="external" :key="type" v-model:async-mode="asyncMode" :type="type" :sample="sample" :mode="mode" />
    <template v-else>
    <div class="scene-tools">
      <span>{{ compare ? panes[0].label + ' → ' + rightLabel : (trace ? '执行版本' : '所选版本') + ' v2 · 修订 1' }}</span>
      <el-radio-group v-if="trace && experiment" v-model="test">
        <el-radio-button :value="false">生产组</el-radio-button>
        <el-radio-button :value="true">空跑测试组</el-radio-button>
      </el-radio-group>
    </div>
    <el-alert v-if="mode === 'replay'" :closable="false" type="info" show-icon
      :title="experiment ? '历史分流日志，按原记录展示分组与实际规则执行。' : '离线回溯 · 历史制品 v2 · 修订 1，使用历史输入。'" />
    <div :key="type + mode + test" class="preview-region">
      <trace-tree v-if="trace" :trace-info="JSON.stringify(run.trace)" :rule-version="2" :model-type="type"
        :model-data="sample.after" :definition-model="sample.after" :var-map="labels"
        :input-params="JSON.stringify(run.input)" :output-result="JSON.stringify(run.output)" :rule-set-events="run.events || []" />
      <rule-preview v-else :row="row" :left="left.designer" :right="right.designer" :panes="panes" :comparing="compare" />
    </div>
    </template>
  </main>
</template>
<script setup>
import { ref, computed, watch } from 'vue'
import { applyTheme } from '@/theme/themeRuntime'
import { DEFAULT_THEME_CONFIG } from '@/theme/themeConfig'
import { buildResourcePreview } from '@/utils/resourceVersionPreview'
import RulePreview from '@/components/rule/preview/RulePreview.vue'
import TraceTree from '@/components/common/TraceTree.vue'
import fixtures from '../../../rule-engine-web/tests/e2e/support/rulePreviewFixtures.cjs'
import externalFixtures from '../../../rule-engine-web/tests/e2e/support/externalPreviewFixtures.cjs'
import ExternalScene from './ExternalScene.vue'

const { labels, snapshot } = fixtures
const samples = { ...fixtures.samples, ...externalFixtures.samples }
const common = { preview: '版本预览', diff: '版本对比', approval: '审批预览' }
const ruleScenes = { ...common, trace: '表达式追踪树', replay: '历史回溯' }
const apiScenes = { ...common, request: '请求预览', response: '响应预览', trace: '调用追踪', replay: '历史回溯' }
const authScenes = { ...common, trace: '鉴权测试结果', replay: '历史回溯' }
const sections = { TABLE: 'rules', TREE: 'nodes', FLOW: 'nodes', RULE_SET: 'rules', SCORE: 'scoreItems',
  SCORE_ADV: 'dimensionGroups', CROSS: 'cells', CROSS_ADV: 'cells', SCRIPT: 'script' }
const [initial, scene, stage] = location.hash.slice(1).split('/')
const stepDemo = location.pathname.endsWith('rule-preview-v10.html')
const previewApi = stepDemo || location.pathname.endsWith('rule-preview-v9.html')
const externalDemo = previewApi || location.pathname.endsWith('rule-preview-v8.html')
const type = ref(Object.hasOwn(samples, initial) ? initial : externalDemo ? 'EXTERNAL_API' : 'SCORE_ADV')
const external = computed(() => Object.hasOwn(externalFixtures.samples, type.value))
const scenes = computed(() => !external.value ? ruleScenes : type.value === 'EXTERNAL_API' ? apiScenes : authScenes)
const mode = ref(Object.hasOwn(scenes.value, scene) ? scene : previewApi ? 'preview' : externalDemo ? 'diff' : 'trace')
const asyncMode = ref(type.value === 'EXTERNAL_API' && (stage === 'async' || (!initial && stepDemo)))
watch(type, () => {
  asyncMode.value = false
  if (!Object.hasOwn(scenes.value, mode.value)) mode.value = 'preview'
})
watch(mode, value => { if (['trace','replay'].includes(value)) asyncMode.value = false })
const test = ref(stage === 'test')
const dark = ref(false)
const sample = computed(() => samples[type.value])
const experiment = computed(() => type.value === 'EXPERIMENT')
const trace = computed(() => ['trace','replay'].includes(mode.value))
const compare = computed(() => ['diff','approval'].includes(mode.value))
const rightLabel = computed(() => mode.value === 'approval' ? '待审稿' : '对比版本 v2 · 修订 1')
const run = computed(() => test.value && experiment.value ? sample.value.test : sample.value.run)
const panes = computed(() => [{ side: 'left', label: '基准版本 v1 · 修订 3' }, { side: 'right', label: rightLabel.value }].slice(compare.value ? 0 : 1))
const preview = side => buildResourcePreview(snapshot(type.value, sample.value[side]), experiment.value ? 'EXPERIMENT' : 'RULE')
const left = computed(() => preview('before'))
const right = computed(() => preview('after'))
const row = computed(() => {
  const key = experiment.value ? 'groups' : 'rule:' + sections[type.value]
  return { key, left: left.value.sections.find(s => s.key === key), right: right.value.sections.find(s => s.key === key) }
})
function theme(value) { applyTheme({ ...DEFAULT_THEME_CONFIG, colorScheme: value ? 'DARK' : 'LIGHT' }) }
watch([type,mode,test,asyncMode], () => {
  history.replaceState(null, '', '#' + type.value + '/' + mode.value + (experiment.value && test.value ? '/test' : asyncMode.value ? '/async' : ''))
  document.title = sample.value.label + ' · ' + scenes.value[mode.value] + ' · 天枢'
}, { immediate: true })
</script>
