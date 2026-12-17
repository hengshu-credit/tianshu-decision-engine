<template>
  <section class="strategy-page" aria-label="调用策略编辑">
    <div class="strategy-header">
      <div class="line">
        <el-button class="uiue-detail-back" :disabled="busy" aria-label="返回列表" @click="$emit('close')"
          ><AppIcon name="ArrowLeft"
        /></el-button>
        <strong>{{ title }}</strong>
        <el-tag effect="plain">{{ current ? '当前 V' + current.version : '新建策略' }}</el-tag>
      </div>
      <div class="line strategy-actions">
        <el-button :disabled="busy" @click="$emit('close')">取消</el-button>
        <el-button :disabled="busy || !canSave" @click="$emit('save', true)">保存草稿</el-button>
        <el-button v-if="canSubmit" :loading="busy" :disabled="!canSave" type="primary" @click="$emit('save', false)">提交审批</el-button>
      </div>
    </div>
    <div class="strategy-columns">
      <aside class="strategy-target">
        <h3>适用范围</h3>
        <el-form label-position="top">
          <el-form-item label="作用范围">
            <el-select
              v-model="pick.scope"
              aria-label="作用范围"
              :disabled="targetLocked"
              @change="selectTarget"
            >
              <el-option
                v-for="(name, i) in scopes"
                :key="i"
                :label="name"
                :value="i"
                :disabled="projectBound && i === 2 && !catalog.accounts.some(a => same(a.projectId,bound.projectId))"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="pick.scope !== 2" label="所属项目">
            <el-select
              v-model="pick.projectId" filterable
              aria-label="所属项目"
              :disabled="targetLocked || projectBound"
              @change="selectTarget"
            >
              <el-option
                v-for="project in projects"
                :key="project.id"
                :label="fullName(project)"
                :value="project.id"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="pick.scope < 3" label="鉴权账户">
            <el-select
              v-model="pick.authId"
              aria-label="选择鉴权账户" placeholder="请明确选择账户"
              filterable
              :disabled="targetLocked"
              @change="selectTarget"
            >
              <el-option
                v-for="account in accounts"
                :key="account.id"
                :label="fullName(account)"
                :value="account.id"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="[0, 3].includes(pick.scope)" label="规则或实验">
            <el-select
              v-model="pick.product" filterable
              aria-label="规则或实验"
              :disabled="targetLocked"
              @change="selectTarget"
            >
              <el-option v-for="api in endpoints" :key="productKey(api)" :label="productName(api)" :value="productKey(api)" />
            </el-select>
          </el-form-item>
        </el-form>
        <div class="impact">
          <b>{{ current ? '已载入现有策略' : '当前范围尚未配置策略' }}</b>
          <span v-if="current">{{ fullName(current) }}</span>
          <span>{{ pick.scope >= 3 ? '本范围内所有账户共享限额。' : '仅对所选鉴权账户生效。' }}{{ impact }}</span>
          <small v-if="!targetLocked">切换范围可分别填写，送审时只提交当前范围。</small>
        </div>
      </aside>
      <div class="strategy-body" v-if="rule" :inert="busy">
        <div class="line between">
          <h3>计价与限额</h3>
          <el-switch v-model="rule.enabled" active-text="允许调用" inactive-text="停用" />
        </div>
        <RuleEditor v-model="rule" :catalog="catalog" :binding="!!bound" />
        <el-form label-position="top" class="change-form">
          <el-form-item label="变更说明"
            ><el-input v-model="comment" maxlength="300" placeholder="可选，说明本次调整的原因"
          /></el-form-item>
        </el-form>
      </div>
    </div>
  </section>
</template>
<script setup>
import { computed, ref } from 'vue'
import { scopes, fullName, byId, policyKey, productKey, productName, policyTarget, canAccess, canUseProduct, copy, same, isGlobal } from './billingControl'
import RuleEditor from './RuleEditor.vue'
const props = defineProps({ catalog: Object, title: String, busy: Boolean, canSave: Boolean, canSubmit: Boolean, locked: Boolean, bound: Object })
const rule = defineModel({ type: Object, required: true })
const comment = defineModel('comment', { type: String, default: '' })
defineEmits(['close', 'save'])
const projectBound = computed(() => props.bound && !isGlobal(props.bound.projectId))
const projects = computed(() => props.catalog.projects)
const targetLocked = computed(() => props.locked || props.busy)
const pick = ref({ ...rule.value, product: rule.value.apiId ? productKey(rule.value) : '' })
const endpoints = computed(() => {
  const account = pick.value.scope < 3 && byId(props.catalog.accounts,pick.value.authId)
  return props.catalog.products.filter(p => same(p.projectId,pick.value.projectId) && (!account || canUseProduct(account,p)))
})
const accounts = computed(() => props.catalog.accounts.filter(a => pick.value.scope === 2 ? !projectBound.value || same(a.projectId,props.bound.projectId) : canAccess(a,pick.value.projectId)))
const current = computed(() => props.catalog.policies.find(p => policyKey(p) === policyKey(rule.value)))
const impact = computed(() => {
  const count = rule.value.scope < 3 ? Number(!!rule.value.authId) : accounts.value.length
  const products = rule.value.scope === 2 ? props.catalog.products.filter(p => canUseProduct(byId(accounts.value,rule.value.authId),p)) : endpoints.value
  return '当前可见范围覆盖 ' + count + ' 个账户、' + (rule.value.apiId ? 1 : products.length) + ' 个产品。'
})
const edits = new Map()
function selectTarget() {
  if (targetLocked.value) return
  edits.set(policyKey(rule.value), { rule: rule.value, comment: comment.value })
  const p = pick.value
  if (projectBound.value) p.projectId = props.bound.projectId
  if (!projects.value.some(item => same(item.id,p.projectId))) p.projectId = projects.value[0]?.id
  if (!endpoints.value.some(item => productKey(item) === p.product)) p.product = endpoints.value.length ? productKey(endpoints.value[0]) : ''
  if (p.scope < 3 && !byId(accounts.value,p.authId)) p.authId = null
  const target = policyTarget(p.scope,byId(accounts.value,p.authId),p.projectId,p.product)
  const key = policyKey(target)
  const existing = props.catalog.policies.find(item => policyKey(item) === key)
  const previous = edits.get(key)
  const next = previous?.rule || { kind: 'POLICY', ...target, code: '', name: '', enabled: true, hard: true,
    settlement: p.scope === 4 ? 'prepaid' : 'inherit', percent: 100, priceMode: 'list', planId: null, ...copy(existing || {}) }
  if (props.bound) next.planId = props.bound.id
  rule.value = next
  comment.value = previous?.comment || ''
}
</script>
<style scoped>
.strategy-page {
  flex: 1;
  min-height: 0;
  overflow: auto;
  scroll-padding-top: 90px;
  container: strategy-page / inline-size;
  padding-top: 0;
}
.strategy-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 16px 0;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-bg-surface);
  position: sticky;
  top: 0;
  z-index: 4;
}
.strategy-header strong {
  font-size: 17px;
}
.strategy-actions {
  margin-left: auto;
  gap: 8px;
}
.strategy-actions .el-button {
  margin: 0;
}
.strategy-columns {
  display: grid;
  grid-template-columns: minmax(248px, 26%) minmax(0, 1fr);
  gap: 32px;
  align-items: start;
  max-width: 1350px;
  margin: 0 auto;
  padding: 24px 0;
}
.strategy-target {
  min-width: 0;
  padding: 18px;
  background: var(--tianshu-bg-soft);
  border-radius: 6px;
  position: static;
}
.strategy-body {
  container: strategy-body / inline-size;
  min-width: 0;
}
.strategy-body > .line {
  margin-bottom: 16px;
}
h3 {
  font-size: 15px;
  margin: 0;
}
.strategy-target h3 {
  margin-bottom: 16px;
}
.impact {
  display: grid;
  gap: 6px;
  overflow-wrap: anywhere;
  line-height: 1.7;
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  border-top: 1px solid var(--tianshu-border-subtle);
  padding-top: 14px;
}
.impact b {
  color: var(--tianshu-primary-text);
}
.change-form {
  margin-top: 18px;
}
.strategy-page :deep(.el-input-number),
.strategy-page :deep(.el-date-editor) {
  width: 100%;
  min-width: 0;
  max-width: 100%;
}
.strategy-page :deep(.el-form-item),
.strategy-page :deep(.el-form-item__content) {
  min-width: 0;
}
@container strategy-body (max-width:600px) {
  .strategy-body :deep(.grid-form) {
    grid-template-columns: minmax(0, 1fr);
  }
}
@container strategy-page (max-width:810px) {
  .strategy-columns {
    grid-template-columns: minmax(0, 1fr);
    gap: 20px;
    padding-top: 14px;
  }
  .strategy-target {
    position: static;
    padding: 14px;
  }
  .strategy-target .el-form {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(220px, 100%), 1fr));
    gap: 0 14px;
  }
  .strategy-header {
    padding: 12px 0;
  }
}
@container strategy-page (max-width:440px) {
  .strategy-actions {
    gap: 5px;
  }
  .strategy-actions .el-button {
    padding-inline: 7px;
  }
}
</style>
