<template>
  <div v-if="node.kind === 'rule'" class="outcomes experiment-overview">
    <span>生产入组 <b>{{ fmt(production?.calls) }}</b> 笔</span>
    <span>无生产组记录 <b>{{ fmt(Math.max(0,node.calls - (production?.calls || 0))) }}</b> 笔</span>
    <span v-if="offline && !testing">离线回溯仅计算选中组，未执行空跑测试组。</span>
    <template v-else>
      <span>测试入组 <b>{{ fmt(testing?.calls) }}</b> 笔</span>
      <span>测试组调用 <b>{{ fmt(testing ? groupCalls(testing) : null) }}</b> 次</span>
    </template>
  </div>
  <section v-for="stage in stages" :key="stage.pathId" class="experiment-stage">
    <div class="report-title">
      <button type="button" @click="emit('choose',stage)"><strong>{{ label(stage) }}</strong><ArrowRight /></button>
      <small v-if="isRouteStage(stage)">成功 {{ fmt(stage.success) }} 笔 · 失败 {{ fmt(stage.failed) }} 笔</small>
      <small v-else>{{ stage.site === 'TEST' ? '已观察入组' : '涉及根执行' }} {{ fmt(stage.calls) }} 笔 · 调用 {{ fmt(groupCalls(stage)) }} 次</small>
    </div>
    <template v-if="isRouteStage(stage)">
      <div class="route-list">
        <button v-for="row in stage.children" :key="row.pathId" type="button" @click="emit('choose',row)">
          <span>{{ label(row) }} <small>{{ typeName(row) }}</small></span>
          <template v-if="row.kind === 'condition'">
            <span>判定 {{ fmt(row.evaluated) }} 次 · 命中 {{ row.evaluated ? fmt(row.hit) : '—' }} 次</span>
            <trace-rate :value="row.hit" :total="row.evaluated" />
          </template>
          <span v-else>调用 {{ fmt(row.calls) }} 次 · 失败 {{ fmt(row.failed) }} 次</span>
        </button>
      </div>
    </template>
    <template v-else>
      <div v-if="stage.site === 'PRODUCTION' && stage.calls && stage.children.length" class="allocation">
        <div v-if="completePlan(stage)" class="allocation-row"><span>配置比例</span>
          <div class="segments"><i v-for="(row,i) in stage.children" :key="row.pathId" :class="'variant-' + i%5" :style="{flex: row.ratio}" :title="label(row) + ' ' + fmt(row.ratio) + '%'" /></div>
        </div>
        <div class="allocation-row"><span>实际入组</span>
          <div class="segments">
            <button v-for="(row,i) in stage.children" :key="row.pathId" type="button" :class="'variant-' + i%5"
              :style="{flex: row.calls}" :title="label(row) + ' ' + fmt(row.calls) + ' 次'" @click="emit('choose',row)" />
          </div>
        </div>
      </div>
      <div v-if="stage.children?.length" class="table-scroll">
        <table class="trace-table experiment-table">
          <thead>
            <tr><th rowspan="2">分组</th><th rowspan="2" class="left">执行规则</th>
              <th colspan="2" scope="colgroup">组内执行</th>
              <th v-if="stage.site === 'PRODUCTION'" colspan="3" scope="colgroup">生产分流</th>
              <th v-else rowspan="2">涉及笔数</th>
            </tr>
            <tr><th>入组次数</th><th>组内失败</th>
              <template v-if="stage.site === 'PRODUCTION'"><th>配置比例</th><th>实际入组率</th><th>偏差</th></template>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row,i) in stage.children" :key="row.pathId">
              <td><button type="button" @click="emit('choose',row)"><i class="group-key" :class="'variant-' + i%5" />{{ label(row) }}</button></td>
              <td class="left">
                <button v-for="child in row.children" :key="child.pathId" type="button" class="variant-rule" @click="emit('choose',child)">
                  {{ label(child) }} <small>{{ typeName(child) }} {{ revision(child) }}</small>
                </button>
                <span v-if="!row.children?.length">—</span>
              </td>
              <td>{{ fmt(row.calls) }}</td>
              <td :class="{failed: row.failed}">{{ row.unknown && !row.failed ? '—' : fmt(row.failed) }}<small v-if="row.unknown">未记录 {{ fmt(row.unknown) }}</small></td>
              <template v-if="stage.site === 'PRODUCTION'">
                <td>{{ hasPlan(row) ? fmt(row.ratio) + '%' : '—' }}</td>
                <td><trace-rate :value="row.site != null ? row.calls : null" :total="stage.calls" /></td>
                <td>{{ deviation(stage,row) }}</td>
              </template>
              <td v-else>{{ fmt(row.rootCount) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="stage.site === 'PRODUCTION'" class="trace-note">实际入组率以有生产组记录的笔数为分母。偏差为实际入组率减配置比例，单位为百分点。</p>
      <p v-else-if="stage.site === 'TEST'" class="trace-note">同一笔可进入多个测试组。仅记录实际入组，未记录全部参与判断的请求，无法计算测试组入组率。</p>
    </template>
  </section>
</template>
<script setup>
import { computed } from 'vue'
import { ArrowRight } from '@element-plus/icons-vue'
import { fmt, label, isRouteStage, typeName, revision } from './format'
import TraceRate from './TraceRate.vue'
const props = defineProps({ node: { type: Object, required: true }, stages: { type: Array, required: true }, offline: Boolean })
const emit = defineEmits(['choose'])
const production = computed(() => props.stages.find(row => row.site === 'PRODUCTION'))
const testing = computed(() => props.stages.find(row => row.site === 'TEST'))
const groupCalls = stage => (stage.children || []).reduce((sum,row) => sum + row.calls,0)
const hasPlan = row => row.site != null && row.ratio > 0 && row.ratio <= 100
const completePlan = stage => stage.children.every(hasPlan) && Math.abs(stage.children.reduce((sum,n) => sum + Number(n.ratio),0)-100) < 1e-6
function deviation(stage, row) {
  if (!stage.calls || !hasPlan(row)) return '—'
  const diff = 100 * row.calls / stage.calls - row.ratio
  return (diff > 0 ? '+' : '') + fmt(diff)
}
</script>
