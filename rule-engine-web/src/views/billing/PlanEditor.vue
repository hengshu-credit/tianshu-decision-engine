<template>
  <el-form label-position="top" class="grid-form plan-editor">
    <el-form-item label="方案范围" required>
      <el-radio-group
        :disabled="!!plan.id"
        :model-value="isGlobal(plan.projectId) ? 'global' : 'project'"
        @change="changeScope"
      >
        <el-radio-button value="global">全局</el-radio-button
        ><el-radio-button :disabled="!projects.length" value="project">项目级</el-radio-button>
      </el-radio-group>
    </el-form-item>
    <el-form-item v-if="!isGlobal(plan.projectId)" label="所属项目" required
      ><el-select v-model="plan.projectId" :disabled="!!plan.id" filterable @change="resetFields">
        <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="fullName(p)" /> </el-select
    ></el-form-item>
    <small v-else class="muted">全局方案可供所有项目绑定，项目级方案仅对所属项目可用。</small>
    <el-form-item label="方案编码" required
      ><el-input v-model="plan.code" maxlength="128" placeholder="请输入唯一方案编码"
    /></el-form-item>
    <el-form-item label="方案名称" required
      ><el-input v-model="plan.name" maxlength="128" placeholder="请输入方案名称"
    /></el-form-item>
    <el-form-item label="计价方式" class="full">
      <el-radio-group v-model="plan.method" @change="switchMethod">
        <el-radio-button v-for="(label, key) in pricingTypes" :value="key" :key="key">{{ label }}</el-radio-button>
      </el-radio-group>
    </el-form-item>
    <el-form-item label="计费标准" class="full">
      <el-radio-group v-model="plan.standard">
        <el-radio-button v-for="(label, key) in standards" :value="key" :key="key">{{ label }}</el-radio-button>
      </el-radio-group>
      <div class="muted explanation">{{ standardHelp[plan.standard] }}</div>
    </el-form-item>
    <el-form-item v-if="plan.standard !== 'query'" :label="plan.standard === 'hit' ? '查得标记（出参）' : '计费标记（出参）'" :required="plan.standard === 'api'">
      <el-select v-model="plan[plan.standard === 'hit' ? 'hitKey' : 'apiKey']" clearable filterable placeholder="请选择已发布的返回字段">
        <el-option v-for="field in outputs" :key="field.value" :value="field.value" :label="field.label" />
      </el-select>
    </el-form-item>
    <div v-if="plan.method === 'tiered'" class="full price-tiers">
      <div class="line between">
        <span>阶梯依据</span>
        <el-radio-group v-model="plan.basis">
          <el-radio-button v-for="(label, key) in tierBases" :key="key" :value="key">{{ label }}</el-radio-button>
        </el-radio-group>
        <el-button type="primary" link @click="add">＋ 添加阶梯</el-button>
      </div>
      <div v-for="(tier, i) in plan.tiers" :key="i" class="tier-line">
        <span>{{ i ? Number(plan.tiers[i - 1].end) + 1 : 1 }} 至</span>
        <el-input-number
          v-if="i < plan.tiers.length - 1"
          v-model="tier.end"
          :min="1"
          :max="99999999"
          :precision="0"
          :controls="false"
          :aria-label="'第' + (i + 1) + '档上限'"
        />
        <span v-else>不限</span>
        <span>单价</span>
        <el-input inputmode="decimal" placeholder="元，最多六位小数" v-model="tier.price"
          :aria-label="'第' + (i + 1) + '档单价'"
        />
        <el-button v-if="i < plan.tiers.length - 1" link type="danger" @click="plan.tiers.splice(i, 1)"
          >移除</el-button
        >
      </div>
      <div class="muted">
        {{
          plan.basis === 'paid'
            ? '按本月实际产生费用的笔数分档，零元和未计费订单不推进阶梯。'
            : '按本月已发出查询的笔数分档，包括未查得、失败和免费查询。'
        }}
      </div>
    </div>
    <el-form-item
      v-else
      :label="plan.method === 'period' ? '阶段外单价（元 / 笔）' : '固定单价（元 / 笔）'"
      required
    >
      <el-input inputmode="decimal" placeholder="元，最多六位小数" v-model="plan.tiers[0].price"
      />
    </el-form-item>
    <div v-if="plan.method === 'period'" class="full price-tiers">
      <div class="line between">
        <b>阶段价格（元 / 笔）</b> <el-button link type="primary" @click="addStage">＋ 添加阶段</el-button>
      </div>
      <div v-for="(stage, i) in plan.stages" :key="i" class="stage-line">
        <el-date-picker
          v-model="stage.dates"
          type="daterange"
          value-format="YYYY-MM-DD"
          start-placeholder="阶段开始"
          end-placeholder="阶段结束"
          unlink-panels
        />
        <el-input inputmode="decimal" placeholder="元，最多六位小数" v-model="stage.price"
          :aria-label="'第' + (i + 1) + '阶段单价'"
        />
        <el-button link type="danger" :disabled="plan.stages.length === 1" @click="plan.stages.splice(i, 1)"
          >移除</el-button
        >
      </div>
      <small>起止日期均包含在内。各阶段不能重叠，其他日期使用阶段外单价。</small>
    </div>
    <div class="full price-tiers">
      <div class="line between">
        <b>限时折扣</b>
        <el-switch v-model="plan.timed" aria-label="启用限时折扣" />
      </div>
      <div class="grid-form" v-if="plan.timed">
        <el-form-item label="折扣日期（含首尾两日）" required>
          <el-date-picker
            v-model="plan.discountDates"
            type="daterange"
            value-format="YYYY-MM-DD"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            unlink-panels
          />
        </el-form-item>
        <el-form-item label="限时折扣价（元 / 笔）" required
          ><el-input inputmode="decimal" placeholder="元，最多六位小数" v-model="plan.timedPrice"
            aria-label="限时折扣价"
        /></el-form-item>
      </div>
      <div class="line between">
        <b>每月前 N 笔 / 人折扣</b>
        <el-radio-group v-model="plan.first">
          <el-radio-button v-for="(label, key) in firstTypes" :key="key" :value="key">{{ label }}</el-radio-button>
        </el-radio-group>
      </div>
      <div v-if="plan.first !== 'none'" class="grid-form">
        <el-form-item :label="plan.first === 'people' ? '优惠人数' : '优惠笔数'" required>
          <el-input-number
            v-model="plan.limit"
            :min="1"
            :max="99999999"
            :precision="0"
            controls-position="right"
            aria-label="优惠名额"
          />
        </el-form-item>
        <el-form-item label="前 N 折扣价（元 / 笔）" required>
          <el-input inputmode="decimal" placeholder="元，最多六位小数" v-model="plan.firstPrice"
            aria-label="前 N 折扣价"
          />
        </el-form-item>
        <el-form-item v-if="plan.first === 'people'" label="人员识别字段" required>
          <el-select v-model="plan.identity" placeholder="请选择去重字段">
            <el-option v-for="field in inputs" :key="field.value" :value="field.value" :label="field.label" />
          </el-select>
        </el-form-item>
        <small class="full">{{
          plan.first === 'people'
            ? '同一账户、同一接口按所选字段去重。每月最先查询的 N 人当月重复查询也享受折扣。'
            : plan.first === 'hits'
              ? '只统计查得结果的笔数，未查得不占名额。'
              : '请求每发出一次占一个名额，包括未查得和发出后失败。'
        }}</small>
      </div>
      <small>折扣价填 0 元即全免。先判断是否计费，再取合同价和所有适用折扣价中的最低价。</small>
    </div>
  </el-form>
</template>
<script setup>
import { computed } from 'vue'
import { isGlobal, fullName, pricingTypes, standards, standardHelp, tierBases, firstTypes, productFields } from './billingControl'
const plan = defineModel({ type: Object, required: true })
const props = defineProps({ projects: Array, products: Array })
const available = computed(() => props.products.filter(p => isGlobal(plan.value.projectId) || String(p.projectId) === String(plan.value.projectId)))
const inputs = computed(() => productFields(available.value))
const outputs = computed(() => productFields(available.value, 'outputs'))
function resetFields() {
  Object.assign(plan.value, { identity: '', apiKey: '', hitKey: '' })
}
function changeScope(value) {
  plan.value.projectId = value === 'global' ? 0 : props.projects[0]?.id ?? null
  resetFields()
}
function add() {
  const rows = plan.value.tiers
  const prev = rows.at(-1)
  prev.end = Number(rows.at(-2)?.end || 0) + 100
  rows.push({ end: null, price: prev.price })
}
function addStage() {
  plan.value.stages.push({ dates: [], price: plan.value.tiers[0].price })
}
function switchMethod(method) {
  if (method === 'tiered' && plan.value.tiers.length === 1) add()
  if (method === 'period' && !plan.value.stages.length) addStage()
}
</script>
