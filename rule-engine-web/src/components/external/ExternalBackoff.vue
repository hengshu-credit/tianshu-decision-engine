<template>
  <div class="backoff-preview" :class="{ editor: config }">
    <div class="backoff-info">
      <strong>{{ model.poll ? '轮询退避' : '重试退避' }}</strong>
      <span v-if="model.multiplier != null">{{ model.multiplier > 1 ? '指数退避' : '固定间隔' }} × {{ model.multiplier }}</span>
      <span v-if="model.count != null">{{ model.poll ? model.count === 0 ? '不限次数' : '最多查询 ' + model.count + ' 次' : '最多重试 ' + model.count + ' 次' }}</span>
      <span v-if="model.interval != null">初始 {{ model.interval }} ms</span>
      <span v-if="model.limit != null">上限 {{ model.limit }} ms</span>
    </div>
    <div v-if="model.reason" class="backoff-note">{{ model.reason }}</div>
    <div v-else class="backoff-waits">
      <span>预计等待</span>
      <template v-for="(wait,i) in model.waits" :key="i">
        <span v-if="i" aria-hidden="true">→</span>
        <code>{{ wait.min }}{{ wait.max !== wait.min ? '–' + wait.max : '' }} ms</code>
      </template>
      <span v-if="model.more">…</span>
    </div>
    <div class="backoff-note">
      <span v-if="model.origin.inherited.length">{{ model.origin.inherited.join('、') }}沿用接口</span>
      <span v-if="model.origin.fallback.length">{{ model.origin.fallback.join('、') }}采用引擎默认值</span>
      <span v-if="!model.reason">{{ model.poll ? '首次查询前不等待' : '随机增量最多为间隔的 20%，且不超过 100 ms' }}，实际等待受剩余时间限制。</span>
    </div>
  </div>
</template>
<script setup>
import { computed } from 'vue'
import { backoffPlan } from '@/utils/externalBackoff'

const props = defineProps({ plan: Object, config: Object, scope: String, api: Object })
const model = computed(() => props.plan || backoffPlan(props.config, props.scope, props.api))
</script>
<style scoped>
.backoff-preview { min-width: 0; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; color: var(--tianshu-text-primary); }
.editor { padding: 10px 12px; background: var(--tianshu-bg-soft); border-radius: 4px; margin: 6px 0 12px; }
.backoff-info, .backoff-waits, .backoff-note { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 12px; }
.backoff-info strong { color: var(--tianshu-primary-text); }
.backoff-waits { margin-top: 5px; gap: 4px 8px; }
.backoff-waits code { background: var(--tianshu-primary-soft-bg); color: var(--tianshu-primary-text); padding: 1px 6px; border-radius: 4px; }
.backoff-note { margin-top: 4px; color: var(--tianshu-text-secondary); font-size: 12px; }
.backoff-note:empty { display: none; }
</style>
