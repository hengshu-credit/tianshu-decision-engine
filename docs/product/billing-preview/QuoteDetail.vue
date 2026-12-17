<template>
  <div class="quote" v-if="order">
    <div class="quote-summary" :class="{ denied: order.blocked }" aria-live="polite">
      <div>
        <strong
          >{{ history ? order.status : order.blocked ? '无法下单' : order.fee ? '预计扣费' : '预计不收费' }} ·
          {{ order.reason }}</strong
        >
        <div class="muted">
          {{ fullName(order) }}&emsp;{{ projectName(order.projectId) }} / {{ apiName(order.apiId) }}
        </div>
      </div>
      <div class="fee">
        {{ money(order.fee) }}<small>{{ history ? '订单费用' : '预计费用' }}</small>
      </div>
    </div>
    <div class="facts">
      <div v-if="history"><span>业务日期</span>{{ order.date }}</div>
      <div v-if="history">
        <span>执行结果</span
        >{{ order.blocked ? '未执行' : !order.success ? '请求失败' : order.hit ? '查得' : '未查得' }}
      </div>
      <div v-if="history"><span>查询人</span>{{ order.person }}</div>
      <div v-if="order.plan?.standard === 'api'">
        <span>接口计费条件</span>{{ byId(apis, order.apiId).condition }}
      </div>
      <div>
        <span>命中方案</span>{{ order.plan ? fullName(order.plan) + ' · V' + order.plan.version : '未匹配' }}
      </div>
      <div><span>计费项</span>{{ fullName(byId(items, order.billingId)) }}</div>
      <div><span>调用策略</span>{{ order.policy }}</div>
      <div><span>定价来源</span>{{ order.source || '—' }}</div>
      <div><span>合同单价</span>{{ order.plan ? money(order.base) : '—' }}</div>
      <div><span>本单前调用 / 计费</span>{{ order.used.calls }} / {{ order.used.paid }} 次</div>
      <div><span>本单前查询人数</span>{{ order.used.people }} 人</div>
      <div><span>折后单价</span>{{ money(order.unit) }}</div>
      <div><span>结算方式</span>{{ order.prepaid ? '预充值' : '后付费' }} · {{ order.paymentSource }}</div>
      <div v-if="order.prepaid && (!history || !order.blocked)">
        <span>准入需冻结</span>{{ money(order.reserve) }}
      </div>
      <div v-if="order.prepaid && order.dedicated"><span>可用方案专款</span>{{ money(order.dedicated) }}</div>
      <div v-if="order.prepaid && order.dedicated"><span>本笔使用专款</span>{{ money(order.dedicatedCost) }}</div>
      <div v-if="order.prepaid"><span>调用前余额</span>{{ money(order.before) }}</div>
      <div v-if="order.prepaid"><span>处理后余额</span>{{ money(order.after) }}</div>
      <div><span>计费标准</span>{{ standards[order.plan?.standard] || '—' }}</div>
      <div v-if="order.plan?.standard === 'api'">
        <span>接口计费标记</span>{{ order.blocked ? '未执行' : order.apiCharged ? '命中' : '未命中' }}
      </div>
    </div>
    <div v-if="!order.prepaid && !order.blocked" class="muted">后付费金额计入账单，钱包余额不变。</div>
    <div v-if="order.warnings.length" class="warn">{{ order.warnings.join(' · ') }}</div>
    <div v-if="order.plan" class="price-tiers">
      <div class="line between">
        <b>{{ pricingTypes[order.method] }} · {{ order.pricing }}</b>
        <small>{{ discountLabel(order.plan) }}</small>
      </div>
      <span v-if="order.progress" class="muted">{{ order.progress }}</span>
      <div class="line between" v-for="(tier, i) in order.rates" :key="i" :class="{ hit: order.tier === i }">
        <span>{{ order.method === 'fixed' ? '每笔' : rangeLabel(order.plan, i) }}</span>
        <span v-if="i === order.tier && order.method === 'tiered'"
          >{{ tierBases[order.plan.basis] }} · {{ order.fee ? '命中' : '参考' }}第 {{ order.index }} 笔</span
        >
        <span v-if="i === order.tier && order.method === 'period'">当期价格</span>
        <b>{{ money(tier.unit) }} / 笔</b>
      </div>
    </div>
    <div>
      <b>{{ history ? '下单时的策略快照' : '生效策略' }} · 按优先级排列</b>
      <div class="match-line" v-for="r in order.checks" :key="r.scope">
        <span>{{ fullName(r) }}</span
        ><span :class="{ hit: r.chosen }">{{ r.planName || '继承价格' }} {{ r.chosen ? '✓' : '' }}</span>
        <span class="muted">{{
          Object.keys(metrics)
            .filter((k) => r[k] != null)
            .map(
              (k) =>
                (k === 'people' ? metrics[k] + '（' + identityTypes[r.personKey] + '）' : metrics[k]) +
                ' ' +
                r.totals[k] +
                '/' +
                r[k]
            )
            .join('，') || '不限量'
        }}</span>
      </div>
    </div>
  </div>
</template>
<script setup>
import {
  apis,
  apiName,
  projectName,
  money,
  pricingTypes,
  standards,
  metrics,
  rangeLabel,
  discountLabel,
  tierBases,
  fullName,
  items,
  byId,
  identityTypes,
} from './model.mjs'
defineProps({ order: Object, history: Boolean })
</script>
