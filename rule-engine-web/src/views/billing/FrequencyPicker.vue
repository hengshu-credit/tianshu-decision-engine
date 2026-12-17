<template>
  <el-form-item label="账单周期" class="period-filter">
    <el-select :model-value="model.code" aria-label="账单周期" @change="choose">
      <el-option v-for="option in presets" :key="option.code" :label="option.label" :value="option.code" />
      <el-option v-if="custom" :label="periodName(model)" :value="model.code" />
      <el-option value="custom" :label="custom ? '修改自定义周期…' : '自定义周期…'" />
    </el-select>
    <el-dialog
      v-model="visible"
      title="自定义账单周期"
      width="490px"
      class="billing-control-dialog period-dialog"
      append-to-body
      align-center
      draggable
      destroy-on-close
      :close-on-click-modal="false"
      @keydown.enter.stop.prevent="apply"
    >
      <div class="period-settings">
        <el-radio-group v-model="mode" aria-label="设置方式" @change="switchMode">
          <el-radio-button value="interval">按间隔</el-radio-button>
          <el-radio-button value="code">按表达式</el-radio-button>
        </el-radio-group>
        <template v-if="mode === 'interval'">
          <div class="period-interval">
            <label
              >每隔
              <el-input-number
                aria-label="周期倍数"
                v-model="n"
                :min="1"
                :max="999"
                :precision="0"
                controls-position="right"
              />
            </label>
            <label
              >周期单位
              <el-select v-model="unit" aria-label="周期单位">
                <el-option v-for="(label, key) in units" :key="key" :value="key" :label="label" />
              </el-select>
            </label>
          </div>
          <label v-if="unit === 'W'"
            >每周结束日
            <el-select v-model="end" aria-label="每周结束日">
              <el-option
                v-for="(day, i) in weekEnds"
                :key="day"
                :value="day"
                :label="'周' + '日一二三四五六'[i]"
              />
            </el-select>
          </label>
        </template>
        <template v-else>
          <label
            >频率表达式
            <el-input v-model.trim="raw" aria-label="频率表达式" placeholder="例如 2W-SUN" maxlength="16" />
          </label>
          <small class="muted"
            >6h 每 6 小时，2D 每 2 天，2W-SUN 每 2 周（周日结束），3MS 每 3 个月，QS 每季度，YS 每年。</small
          >
        </template>
        <div v-if="preview.error" role="alert" class="warn">{{ preview.error }}</div>
        <div v-else class="period-preview" aria-live="polite">
          <div class="line between">
            <b>{{ periodName(preview.freq) }}</b
            ><span>{{ preview.freq.code }}</span>
          </div>
          <div>示例账期（北京时间）</div>
          <div class="period-boundaries">
            <span>{{ preview.start }}</span> 至 <span>{{ preview.until }}（不含）</span>
          </div>
        </div>
      </div>
      <template #footer>
        <el-button @click="visible = false">取消</el-button>
        <el-button type="primary" :disabled="!!preview.error" @click="apply">确定</el-button>
      </template>
    </el-dialog>
  </el-form-item>
</template>
<script setup>
import { computed, ref } from 'vue'
import { units, weekEnds, parseFreq, bucket } from './periods.js'


const model = defineModel({ type: Object, required: true })
const visible = ref(false)
const mode = ref('interval')
const raw = ref('')
const n = ref(1)
const unit = ref('MS')
const end = ref('SUN')
const presets = [
  { code: 'h', label: '每小时' },
  { code: 'D', label: '每日' },
  { code: 'W-SUN', label: '每周' },
  { code: '2W-SUN', label: '每两周' },
  { code: 'MS', label: '每月' },
  { code: 'QS', label: '每季度' },
  { code: 'YS', label: '每年' },
]
const custom = computed(() => !presets.some((p) => p.code === model.value.code))
function periodName(freq) {
  const preset = presets.find((p) => p.code === freq.code)
  const label = preset?.label || '每 ' + freq.n + ' ' + units[freq.unit]
  return freq.unit === 'W' ? label + '（周' + '日一二三四五六'[weekEnds.indexOf(freq.end)] + '止）' : label
}
function setIntervalFields(freq) {
  n.value = freq.n
  unit.value = freq.unit
  end.value = freq.end
}
function choose(code) {
  if (code !== 'custom') {
    model.value = parseFreq(code)
    return
  }
  mode.value = 'interval'
  setIntervalFields(model.value)
  visible.value = true
}
const intervalCode = () => String(n.value) + unit.value + (unit.value === 'W' ? '-' + end.value : '')
function switchMode(value) {
  if (value === 'code') raw.value = n.value ? parseFreq(intervalCode()).code : ''
  else {
    try {
      setIntervalFields(parseFreq(raw.value))
    } catch {
      setIntervalFields(model.value)
    }
  }
}
const preview = computed(() => {
  try {
    const freq = parseFreq(mode.value === 'interval' ? intervalCode() : raw.value)
    return { freq, ...bucket(new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 16), freq) }
  } catch (e) {
    return { error: e.message }
  }
})
function apply() {
  if (preview.value.error) return
  model.value = preview.value.freq
  visible.value = false
}
</script>

<style scoped>
.period-settings, .period-preview, .period-settings label { display: grid; min-width: 0; gap: 12px; line-height: 1.6; }
.period-interval { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(150px,100%), 1fr)); gap: 12px; }
.period-preview { gap: 4px; padding: 14px 16px; border-radius: 6px; background: var(--tianshu-bg-soft); font-variant-numeric: tabular-nums; }
.period-preview b { color: var(--tianshu-primary-text); }
.period-boundaries span { white-space: nowrap; }
</style>