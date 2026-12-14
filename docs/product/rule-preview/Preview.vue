<template>
  <main class="preview-page">
    <div class="review-picker">
      <span>预览类型</span>
      <el-select v-model="type" aria-label="预览类型" style="width:156px">
        <el-option v-for="(item,key) in samples" :key="key" :label="item.label" :value="key" />
      </el-select>
      <strong>{{ sample.name }}</strong>
      <span class="demo">正式组件 · 示例数据</span>
      <el-switch v-model="dark" active-text="深色" @change="theme" />
    </div>
    <el-tabs v-model="mode">
      <el-tab-pane v-for="(title,key) in scenes" :key="key" :label="key === 'replay' && experiment ? '历史分流日志' : title" :name="key" />
    </el-tabs>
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

const { samples, labels, snapshot } = fixtures
const scenes = { preview: '版本预览', diff: '版本对比', approval: '审批预览', trace: '表达式追踪树', replay: '历史回溯' }
const sections = { TABLE: 'rules', TREE: 'nodes', FLOW: 'nodes', RULE_SET: 'rules', SCORE: 'scoreItems',
  SCORE_ADV: 'dimensionGroups', CROSS: 'cells', CROSS_ADV: 'cells', SCRIPT: 'script' }
const [initial, scene, stage] = location.hash.slice(1).split('/')
const type = ref(Object.hasOwn(samples, initial) ? initial : 'SCORE_ADV')
const mode = ref(Object.hasOwn(scenes, scene) ? scene : 'trace')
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
watch([type,mode,test], () => {
  history.replaceState(null, '', '#' + type.value + '/' + mode.value + (experiment.value && test.value ? '/test' : ''))
  document.title = sample.value.label + ' · ' + scenes[mode.value] + ' · 天枢'
}, { immediate: true })
</script>
