<template>
  <el-form label-position="top" class="grid-form">
    <el-form-item label="策略编码" required
      ><el-input v-model="rule.code" maxlength="128" placeholder="请输入唯一策略编码"
    /></el-form-item>
    <el-form-item label="策略名称" required
      ><el-input v-model="rule.name" maxlength="128" placeholder="请输入策略名称"
    /></el-form-item>
    <el-form-item label="绑定计价方案">
      <el-select
        v-model="rule.planId"
        :disabled="binding"
        clearable
        placeholder="沿用下一级价格"
        :value-on-clear="null"
      >
        <el-option
          v-for="p in catalog.plans.filter((p) => allowedPlan(p, rule.projectId))"
          :key="p.id"
          :label="fullName(p) + ' · V' + p.version"
          :value="p.id"
        />
      </el-select>
    </el-form-item>
    <el-form-item label="可调用日期（含首尾两日）">
      <el-date-picker
        v-model="rule.period"
        type="daterange"
        value-format="YYYY-MM-DD"
        start-placeholder="不限"
        end-placeholder="不限"
        unlink-panels
      />
    </el-form-item>
    <el-form-item label="结算方式" class="full">
      <el-radio-group v-model="rule.settlement">
        <el-radio-button
          v-for="k in rule.scope === 4 ? ['prepaid', 'postpaid'] : ['inherit', 'prepaid', 'postpaid']"
          :key="k"
          :value="k"
          >{{ settlements[k] }}</el-radio-button
        >
      </el-radio-group>
      <small class="explanation">{{
        rule.settlement === 'postpaid'
          ? '后付费按订单记录应收，无需预充值，不检查或扣减钱包余额。'
          : rule.settlement === 'prepaid'
            ? '从账户余额扣款，余额不足时按账户设置暂停调用或仅预警。'
            : '单独继承适用的结算方式，可为个别接口指定后付费。'
      }}</small>
    </el-form-item>
    <div v-if="rule.scope < 3 && !chosen && inherited" class="full line">
      <span>当前沿用「{{ inherited.name }}」</span>
      <el-button link type="primary" @click="rule.planId = inherited.id">绑定</el-button>
    </div>
    <template v-if="chosen && rule.scope < 3">
      <el-form-item label="本账户价格">
        <el-radio-group v-model="rule.priceMode">
          <el-radio-button value="list">方案原价</el-radio-button>
          <el-radio-button value="custom">专属单价</el-radio-button>
          <el-radio-button value="percent">按比例折扣</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item v-if="rule.priceMode === 'custom'" label="专属单价（元 / 笔）">
        <el-input inputmode="decimal" v-model="rule.contractPrice" placeholder="保留折扣，替代基础单价" />
        </el-form-item>
      <el-form-item v-else-if="rule.priceMode === 'percent'" label="折后支付比例（%）">
        <el-input-number v-model="rule.percent" :min="1" :max="100" :precision="0" controls-position="right" />
      </el-form-item>
    </template>
    <div v-if="chosen" class="full price-tiers">
      <div class="line">
        <b>{{ rule.priceMode === 'custom' ? '专属单价' : pricingTypes[chosen.method] }}</b>
        <span>计费标准 · {{ standards[chosen.standard] }}</span
        ><span v-if="discountLabel(chosen)">{{ discountLabel(chosen) }}</span>
      </div>
      <div v-for="(tier, i) in rates" :key="i" class="line between">
        <span>{{ tier.range }}</span>
        <span v-if="rule.priceMode === 'percent'" class="muted">原价 {{ tier.original + " 元" }}</span>
        <b>{{ (tier.price ?? "—") + " 元" }} / 笔</b>
      </div>
      <small v-if="rule.priceMode === 'custom'">专属价替代原方案的全部价格档位，保留计费标准和折扣。</small>
    </div>
    <div class="full"><b>自然月限额</b>&emsp;<span class="muted">留空不限制，填 0 表示无可用名额</span></div>
    <el-form-item v-for="(label, key) in metrics" :key="key" :label="label">
      <el-input-number
        v-model="rule[key]"
        :min="0"
        :max="999999999"
        :precision="0"
        placeholder="不限"
        :controls="false"
      />
    </el-form-item>
    <el-form-item v-if="rule.people != null" label="限额人数识别字段" required>
      <el-select v-model="rule.personKey" no-data-text="适用产品没有共同的识别字段，请缩小范围"
        ><el-option v-for="f in fields" :key="f.value" :label="f.label" :value="f.value"
      /></el-select>
    </el-form-item>
    <el-form-item label="超限处理">
      <el-radio-group v-model="rule.hard">
        <el-radio-button :value="true">停止调用</el-radio-button>
        <el-radio-button :value="false">仅预警</el-radio-button>
      </el-radio-group>
    </el-form-item>
  </el-form>
</template>
<script setup>
import { computed } from 'vue'
import { allowedPlan, byId, fullName, settlements, discountLabel, standards, metrics, pricingTypes, rates as priceRows, matchedPolicies, policyKey, commonFields, coveredProducts } from './billingControl'
const rule = defineModel({ type: Object, required: true })
const props = defineProps({ catalog: Object, binding: Boolean })
const chosen = computed(() => byId(props.catalog.plans, rule.value.planId))
const rates = computed(() => priceRows(chosen.value, rule.value))
const inherited = computed(() => {
  const r = rule.value
  if (r.scope !== 0) return null
  const fallback = matchedPolicies(props.catalog.policies,r.authId,r).find(p => p.planId && policyKey(p) !== policyKey(r))
  return byId(props.catalog.plans,fallback?.planId)
})
const fields = computed(() => commonFields(coveredProducts(rule.value,props.catalog)))
</script>
