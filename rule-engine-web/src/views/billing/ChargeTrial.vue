<template>
  <el-dialog v-model="visible" append-to-body class="billing-control-dialog" :title="retry ? '重查前核对' : '试算下一笔'" width="min(820px, 96vw)" destroy-on-close @close="clear">
    <p>{{ row.authName }} · {{ row.projectName }} · {{ row.apiName || row.productName }} · {{ row.productType }} #{{ row.apiId }}</p>
    <el-alert v-if="retry" type="warning" :closable="false" title="正式重查时请使用原凭据，在 X-Billing-Request-No 中填写原业务请求编号，并为新调用设置新的 Idempotency-Key。每次重查按实际结果计费。">
      业务请求编号 {{ row.requestNo || '未记录' }} · 原关联 ID {{ row.traceId }}
    </el-alert>
    <p>使用当前生效的授权、价格、额度和余额。试算不会调用供应商、占用额度或扣款。</p>
    <el-form label-position="top" class="grid-form" @submit.prevent="preview">
      <el-form-item label="试算日期（北京时间）"><el-date-picker v-model="date" value-format="YYYY-MM-DD" placeholder="默认今天" /></el-form-item>
      <el-form-item label="执行入口">
        <el-radio-group v-model="channel">
          <el-radio-button v-for="c in row.productType === 'EXPERIMENT' ? ['EXPERIMENT'] : row.openEnabled === false ? ['SYNC'] : ['SYNC','OPEN']" :key="c" :value="c">{{ channels[c] }}</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="查询主体"><el-input autocomplete="off" v-model="person" placeholder="按人数判断时填写测试标识" /></el-form-item>
      <el-form-item label="预计执行结果">
        <el-radio-group v-model="result">
          <el-radio-button value="hit">查得</el-radio-button><el-radio-button value="miss">未查得</el-radio-button><el-radio-button value="fail">失败</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="满足接口计费条件"><el-switch v-model="apiCharged" :disabled="result === 'fail'" /></el-form-item>
    </el-form>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <template v-if="quote">
      <el-alert v-if="quote.status === 'LEGACY'" type="info" :closable="false" :title="quote.reason || '沿用原有计费项'" />
      <el-alert v-else :type="quote.blocked ? 'warning' : 'success'" :closable="false" :title="trialStatus(quote.status) + ' · ' + quote.reason + ' · ' + quote.fee + ' 元'" />
      <p v-if="quote.warnings?.length">{{ quote.warnings.join('，') }}</p>
      <template v-if="quote.plan">
        <p>{{ quote.source }} · {{ quote.policy }} · {{ fullName(quote.plan) }} V{{ quote.plan.version }} · {{ quote.prepaid ? '预充值' : '后付费' }}</p>
        <p>{{ quote.pricing }} · 第 {{ quote.index }} 笔 · 第 {{ quote.tier + 1 }} 档 · 基础价 {{ quote.base }} 元 · 本笔单价 {{ quote.unit }} 元 {{ quote.progress }} {{ quote.deal }}</p>
        <p v-if="quote.prepaid">可用 {{ quote.before }} 元 · 预计冻结 {{ quote.reserve }} 元 · 专款抵扣 {{ quote.dedicatedCost }} 元 · 预计剩余 {{ quote.after }} 元</p>
        <el-table :data="quote.checks" border size="small">
          <el-table-column label="命中策略" prop="name" min-width="140" />
          <el-table-column v-for="(label,k) in metrics" :key="k" :label="label + '（已用 / 上限）'" min-width="155">
            <template #default="{row:item}">{{ item.totals?.[k] ?? '—' }} / {{ item[k] ?? '不限' }}</template>
          </el-table-column>
        </el-table>
      </template>
    </template>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button v-if="canFund(row) && (!quote?.plan || quote.prepaid)" @click="visible = false; emit('fund',row.authId)">充值</el-button>
      <el-button v-permission="{ anyOf: ['billing:create','billing:edit'], projectId:row.projectId }" @click="visible = false; emit('configure',row)">调整策略</el-button>
      <el-button type="primary" :loading="loading" @click="preview">试算</el-button>
    </template>
  </el-dialog>
</template>
<script setup>
import { ref,watch,onBeforeUnmount } from 'vue'
import { channels, orderStatus, metrics, fullName } from './billingControl'
import { previewCharge } from '@/api/billingControl'
defineProps({ canFund: { type: Function, required: true } })
const emit = defineEmits(['fund','configure'])
const row = ref({})
const visible = ref(false)
const loading = ref(false)
const error = ref('')
const retry = ref(false)
const result = ref('hit')
const apiCharged = ref(true)
const person = ref('')
const channel = ref('')
const date = ref(null)
const quote = ref(null)
const trialStatus = status => ({ CHARGED: '预计扣款', DUE: '预计应收', BLOCKED: '预计拦截', FREE: '预计免费', UNBILLED: '预计不计费' })[status] || orderStatus[status]
let sequence = 0
function clear() { sequence++; loading.value = false; error.value = ''; quote.value = null }
watch([result,apiCharged,person,channel,date],clear,{ flush: 'sync' })
onBeforeUnmount(clear)
function open(target,recheck = false) {
  row.value = target
  retry.value = recheck
  date.value = null
  person.value = ''
  result.value = 'hit'
  apiCharged.value = true
  channel.value = target.channel || (target.productType === 'EXPERIMENT' ? 'EXPERIMENT' : 'SYNC')
  visible.value = true
  preview()
}
async function preview() {
  clear()
  const token = sequence
  loading.value = true
  try {
    const { authId,projectId,productType,apiId } = row.value
    const {data} = await previewCharge({ authId,projectId,productType,apiId,channel:channel.value, person: person.value,date:date.value,
      success:result.value !== 'fail', hit:result.value === 'hit', apiCharged: apiCharged.value && result.value !== 'fail' })
    if (token === sequence) quote.value = data
  } catch (e) { if (token === sequence) error.value = e.message || '试算失败，请重试' }
  finally { if (token === sequence) loading.value = false }
}
defineExpose({open})
</script>
