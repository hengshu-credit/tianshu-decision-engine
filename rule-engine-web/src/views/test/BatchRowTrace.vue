<template>
  <div class="row-trace">
    <p v-if="loading" role="status">正在读取本笔追踪…</p>
    <el-alert v-else-if="error" type="error" :title="error" :closable="false" />
    <template v-else-if="frames.length">
      <section v-for="(item, index) in frames" :key="index">
        <h4 v-if="item.title">{{ item.title }}</h4>
        <trace-tree :trace-info="item.frame" :var-map="varMap" :function-name-map="functionNameMap"
          :model-type="item.frame.modelType || identity?.modelType" :rule-name="item.frame.ruleName || record.targetName"
          :rule-version="item.frame.ruleVersion ?? identity?.versionNo" :rule-revision-no="identity?.revisionNo"
          :input-params="stringifyExactJson(row.input)" :output-result="stringifyExactJson(row.result?.result)"
          :execute-time-ms="item.frame.durationMs ?? row.duration" />
      </section>
    </template>
    <el-empty v-else description="本笔未保存表达式追踪，仍可查看输入输出。" />
  </div>
</template>

<script setup>
import { ref, shallowRef, watch } from 'vue'
import TraceTree from '@/components/common/TraceTree.vue'
import { getTestRunTrace } from '@/api/testRuns'
import { readTraceData } from '@/utils/traceSnapshot'
import { stringifyExactJson } from '@/utils/exactJson'

const props = defineProps({ record: { type: Object, required: true }, row: { type: Object, required: true },
  identity: Object, varMap: Object, functionNameMap: Object })
const frames = shallowRef([]), error = ref(''), loading = ref(false)
watch([() => props.record.id, () => props.row.rowNo], async ([id, rowNo], previous, cleanup) => {
  let current = true
  cleanup(() => { current = false })
  loading.value = true
  error.value = ''
  frames.value = []
  try {
    const { data } = await getTestRunTrace(id, rowNo)
    if (!current || !data.traceInfo) return
    const traces = readTraceData(data.traceInfo)
    frames.value = traces.flatMap(frame => {
      if (frame.traceKind !== 'EXPERIMENT') return [{ frame }]
      const title = frame.groupName || (frame.stage === 'ROUTE' ? '分流条件' : '分流分组')
      return (frame.children || []).map(child => ({ title, frame: child }))
    })
  } catch (e) {
    if (current) error.value = e.message || '读取执行追踪失败'
  } finally {
    if (current) loading.value = false
  }
}, { immediate: true })
</script>
