<template>
  <section class="experiment-result" aria-label="分流执行结果">
  <div class="execution-trace">
    <span v-if="testResult.experimentTraceId">追踪 ID：{{ testResult.experimentTraceId }}</span>
    <span v-if="testResult.requestKey">请求唯一键：{{ testResult.requestKey }}</span>
    <span v-if="testResult.executeTimeMs">耗时：{{ testResult.executeTimeMs }} ms</span>
    <span v-if="testResult.tags && testResult.tags.length">实验标签：{{ testResult.tags.join('、') }}</span>
  </div>
  <div v-if="testResult.productionGroup" class="execution-production-card">
    <div>
      <span>生产组</span>
      <strong>{{ testResult.productionGroup.groupName || testResult.productionGroup.groupCode }}</strong>
    </div>
    <el-tag
      size="small"
      :type="testResult.productionGroup.success === false ? 'danger' : testResult.productionGroup.skipped ? 'info' : 'success'"
    >{{ testResult.productionGroup.success === false ? '执行失败' : testResult.productionGroup.skipped ? '未执行' : '执行成功' }}</el-tag>
    <p class="execution-group-reason">{{ testResult.productionGroup.routeReason || '未返回分组原因，请查看执行日志' }}</p>
    <p>执行规则：{{ testResult.productionGroup.ruleCode || '未执行' }}<span v-if="testResult.productionGroup.ruleVersion != null"> · v{{ testResult.productionGroup.ruleVersion }}</span></p>
    <pre v-if="!testResult.productionGroup.skipped && Object.hasOwn(testResult.productionGroup, 'result')" class="execution-group-output">{{ groupResultPreview(testResult.productionGroup.result, testResult.productionGroup.resultJson) }}</pre>
    <p v-if="testResult.productionGroup.errorMessage">{{ testResult.productionGroup.errorMessage }}</p>
  </div>
  <div v-if="testResult.testGroups && testResult.testGroups.length" class="execution-test-groups">
    <div class="execution-group-title">测试组空跑结果</div>
    <div
      v-for="group in buildExecutionResultSummary(testResult).groups.filter((item) => item.stage === 'TEST')"
      :key="group.groupCode"
      class="execution-test-group"
    >
      <strong>{{ group.groupCode }}</strong>
      <el-tag size="small" :type="group.status === 'FAILED' ? 'danger' : group.status === 'SKIPPED' || group.status === 'NOT_MATCHED' ? 'info' : 'success'">{{ group.status === 'MATCHED' ? '命中并执行' : group.status === 'NOT_MATCHED' ? '未命中' : group.status === 'SKIPPED' ? '未执行' : group.status === 'FAILED' ? '执行失败' : '执行成功' }}</el-tag>
      <p class="execution-group-reason">{{ group.routeReason || '未返回分组原因，请查看执行日志' }}</p>
      <p>执行规则：{{ group.ruleCode || '未执行' }}<span v-if="group.ruleVersion != null"> · v{{ group.ruleVersion }}</span></p>
      <pre v-if="group.status !== 'SKIPPED' && Object.hasOwn(group, 'result')" class="execution-group-output">{{ groupResultPreview(group.result, group.resultJson) }}</pre>
      <span v-if="group.errorMessage">{{ group.errorMessage }}</span>
    </div>
  </div>
  <el-collapse class="execution-raw-result">
    <el-collapse-item title="原始执行结果" name="raw-result">
      <pre>{{ formatJson(testResult) }}</pre>
    </el-collapse-item>
  </el-collapse>
  </section>
</template>
<script>
import { formatExperimentJson } from '@/utils/experimentResponse'

export default {
  props: { testResult: { type: Object, required: true } },
  methods: {
    formatJson: formatExperimentJson,
    buildExecutionResultSummary(result) {
      const groupSummary = []
      const appendGroup = (group, stage) => {
        if (!group) return
        let status = 'SUCCESS'
        if (group.skipped) status = 'SKIPPED'
        else if (group.success === false) status = 'FAILED'
        else if (stage === 'TEST' && group.matched) status = 'MATCHED'
        else if (stage === 'TEST') status = 'NOT_MATCHED'
        const item = { groupCode: group.groupCode, stage, status }
        for (const key of ['ruleCode', 'ruleVersion', 'revisionId', 'traceId', 'routeReason', 'result', 'resultJson']) {
          if (Object.hasOwn(group, key)) item[key] = group[key]
        }
        if (group.errorMessage) item.errorMessage = group.errorMessage
        groupSummary.push(item)
      }
      appendGroup(result && result.productionGroup, 'PRODUCTION')
      ;((result && result.testGroups) || []).forEach((group) =>
        appendGroup(group, 'TEST')
      )
      const overall = {
        status: result && result.success === false ? 'FAILED' : 'SUCCESS',
      }
      if (overall.status === 'FAILED' && result && result.errorMessage)
        overall.errorMessage = result.errorMessage
      return { overall, groups: groupSummary }
    },
    groupResultPreview(result, resultJson) {
      const text = resultJson ?? JSON.stringify(result, null, 2) ?? '未返回结果'
      return text.length <= 2048 ? text : text.slice(0, 2048) + '\n…完整内容请展开原始执行结果'
    },
  },
}
</script>
<style scoped>
.experiment-result { max-width: 100%; margin-bottom: 12px; overflow: auto; overflow-wrap: anywhere; font-size: 13px; }
.execution-trace { display: flex; gap: 8px 12px; flex-wrap: wrap; color: var(--tianshu-text-secondary); }
.execution-production-card, .execution-test-group { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; padding: 12px; margin: 8px 0; border-radius: 6px; background: var(--tianshu-bg-soft); }
.execution-production-card { background: var(--tianshu-info-bg); }
.execution-production-card strong { margin-left: 8px; }
.execution-group-title { margin-top: 12px; font-weight: 600; }
p { margin: 0; font-size: 12px; color: var(--tianshu-text-secondary); }
pre { flex-basis: 100%; max-width: 100%; max-height: 200px; overflow: auto; white-space: pre-wrap; margin: 0; }
</style>
