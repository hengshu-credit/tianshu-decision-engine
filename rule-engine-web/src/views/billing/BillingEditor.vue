<template>
  <StrategyWorkspace v-if="form.kind === 'POLICY'" v-model="form" v-model:comment="comment"
    class="billing-form" :locked="!!request || !!session.locked" :bound="session.bound" :catalog="catalog"
    :busy="busy" :can-save="canSave" :can-submit="canSubmit" :title="session.title" @close="close" @save="save" />
  <el-dialog v-else :model-value="true" :title="session.title" append-to-body :close-on-click-modal="false"
    :before-close="close" width="min(850px, calc(100vw - 24px))" class="billing-control-dialog billing-form">
    <div :inert="busy">
    <PlanEditor v-if="form.kind === 'PLAN'" v-model="form" :projects="catalog.projects.filter(p => !isGlobal(p.id))" :products="catalog.products" />
    <el-form v-else-if="form.kind === 'ACCOUNT'" class="grid-form" label-position="top">
      <el-form-item label="鉴权账户">{{ fullName(account) }}</el-form-item>
      <el-form-item label="允许调用范围">
        <el-radio-group v-model="form.restricted">
          <el-radio-button :value="false">沿用原范围</el-radio-button>
          <el-radio-button :value="true">仅允许清单</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <div v-if="form.restricted" class="full">
        <p>仅收窄原凭据权限。清单为空会拒绝全部调用，新接口需另行开通。只有已发布开放契约的规则可选择 OpenAPI。</p>
        <el-table border size="small" :data="products" max-height="300">
          <el-table-column label="执行项目" min-width="144" show-overflow-tooltip>
            <template #default="{ row }">{{ fullName(byId(catalog.projects,row.projectId)) }}</template>
          </el-table-column>
          <el-table-column label="规则或实验" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">{{ productName(row) }}</template>
          </el-table-column>
          <el-table-column label="执行入口" min-width="225">
            <template #default="{ row }">
              <el-checkbox-group :model-value="grant(row)?.channels || []" @change="updateGrant(row, $event)">
                <el-checkbox v-for="c in entryOptions(row)" :key="c" :value="c">{{ channels[c] }}{{ productChannels(row).includes(c) ? '' : '（已失效，请撤销）' }}</el-checkbox>
              </el-checkbox-group>
            </template>
          </el-table-column>
        </el-table>
        <el-alert v-for="g in unknownGrants" :key="productKey(g)" type="warning" :closable="false">
          已授权产品 {{ productKey(g) }} 不在当前目录。
          <el-button link type="danger" @click="updateGrant(g, [])">撤销授权</el-button>
        </el-alert>
      </div>
      <el-alert v-if="!canSave" class="full" type="warning" :closable="false" title="保存前须具备受影响项目的账单操作权限，变更机构清单还需对应项目的鉴权授权权限。" />
      <el-form-item label="余额不足">
        <el-radio-group v-model="form.stop">
          <el-radio-button :value="true">停止调用</el-radio-button><el-radio-button :value="false">仅预警</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="预警余额（元）" required><el-input inputmode="decimal" v-model="form.warn" /></el-form-item>
      <el-form-item class="full" label="账单邮件">
        <RecipientField ref="recipientField" v-model="form.recipients" v-model:cc="form.cc" @edit="dirty = true" />
        <small>无需邮件时可全部留空。审批通过后，可在两栏之间移动地址。添加抄送后，所有收件人和抄送人均可看到彼此的邮箱。</small>
      </el-form-item>
    </el-form>
    <el-form v-else class="grid-form" label-position="top">
      <el-form-item label="鉴权账户" required>
        <el-select v-model="form.authId" filterable @change="form.planId = null">
          <el-option v-for="a in catalog.accounts.filter(a => billingAuthority('FUND', a.projectId))" :key="a.id" :value="a.id" :label="fullName(a)" />
        </el-select>
      </el-form-item>
      <el-form-item label="资金归属">
        <el-select v-model="form.planId" clearable :value-on-clear="null" placeholder="账户通用资金">
          <el-option v-for="p in fundPlans(catalog,form.authId)" :key="p.id" :value="p.id" :label="'方案专款 · ' + fullName(p)" />
        </el-select>
      </el-form-item>
      <el-form-item label="充值金额（元）" required><el-input inputmode="decimal" v-model="form.sum" /></el-form-item>
      <el-form-item label="收款凭证" required><el-input v-model="form.ref" maxlength="128" /></el-form-item>
      <small class="full">须由另一位有充值权限的管理员复核，审批通过后入账。预充值优先扣方案专款，再扣账户通用资金。</small>
    </el-form>
    <el-form label-position="top" class="change-note">
      <el-form-item label="变更说明"><el-input v-model="comment" maxlength="300" /></el-form-item>
    </el-form>
    </div>
    <template #footer>
      <el-button :disabled="busy" @click="close">取消</el-button>
      <el-button :disabled="busy || !canSave" @click="save(true)">保存草稿</el-button>
      <el-button v-if="canSubmit" :loading="busy" :disabled="!canSave" type="primary" @click="save(false)">提交审批</el-button>
    </template>
  </el-dialog>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getWorkspaceDraft, createResourceDraft, saveGovernanceDraft, preflightGovernanceRequest, submitGovernanceRequest } from '@/api/governance'
import { canChooseLatest, publicationConfirmation, submissionArgs } from '@/utils/versionPublication'
import { accountScopeAllowed, billingAuthority } from '@/security/billingPermissions'
import { hasPermission } from '@/security/permissionState'
import { fullName, productName, byId, channels, productKey, canUseProduct, productChannels, fundPlans, isGlobal, prepareSnapshot, copy } from './billingControl'
import PlanEditor from './PlanEditor.vue'
import StrategyWorkspace from './StrategyWorkspace.vue'
import RecipientField from './RecipientField.vue'

const props = defineProps({ session: Object, catalog: Object })
const emit = defineEmits(['close', 'saved', 'edit-state'])
const busy = ref(false)
const form = ref(copy(props.session.form))
const request = ref(props.session.request)
const comment = ref(request.value?.changeSummary || '')
const fingerprint = computed(() => JSON.stringify([form.value,comment.value]))
const initial = fingerprint.value
const dirty = ref(false)
// 切换范围后，被缓存的输入也需纳入离开提醒，直到保存或明确放弃编辑。
watch(fingerprint,value => { dirty.value = dirty.value || value !== initial }, { flush: 'sync' })
watch([busy,dirty], ([saving,changed]) => emit('edit-state',{ busy:saving, dirty:changed }), { flush: 'sync' })
const account = computed(() => byId(props.catalog.accounts,form.value.authId))
const products = computed(() => props.catalog.products.filter(p => canUseProduct(account.value,p)))
const unknownGrants = computed(() => form.value.grants.filter(g => !products.value.some(p => productKey(p) === productKey(g))))
const recipientField = ref()
const owner = computed(() => ({ projectId: form.value.kind === 'FUND' ? account.value?.projectId : form.value.projectId }))
const canSave = computed(() => {
  const f = form.value
  if (!billingAuthority(f.kind,owner.value.projectId)) return false
  const action = f.id && request.value?.action !== 'CREATE' ? 'edit' : 'create'
  return hasPermission('billing:' + action,owner.value)
    && (f.kind !== 'ACCOUNT' || accountScopeAllowed(account.value, action, f))
})
const canSubmit = computed(() => hasPermission({ allOf: ['billing:submit','approval:submit'], ...owner.value })
  && (form.value.kind !== 'ACCOUNT' || accountScopeAllowed(account.value,'submit',form.value)))
function grant(p) { return form.value.grants.find(g => productKey(g) === productKey(p)) }
function entryOptions(row) {
  return [...new Set([...productChannels(row), ...(grant(row)?.channels || [])])]
}
function updateGrant(p, selected) {
  const grants = form.value.grants.filter(g => productKey(g) !== productKey(p))
  if (selected.length) grants.push({ projectId: p.projectId, productType: p.productType, apiId: p.id, channels: selected })
  form.value.grants = grants
}
async function close() {
  if (busy.value) return
  if (dirty.value) {
    try { await ElMessageBox.confirm('放弃本次未保存的修改？','返回列表') } catch { return }
  }
  emit('close')
}
async function save(draftOnly) {
  if (busy.value || !canSave.value || (!draftOnly && !canSubmit.value)) return
  busy.value = true
  try {
    if (recipientField.value) Object.assign(form.value,recipientField.value.commit())
    const data = prepareSnapshot(form.value,props.catalog)
    // 从绑定页切换到已有范围时，不能用生产配置覆盖另一个页签的进行中草稿。
    if (!request.value && data.id && data.kind === 'POLICY') {
      const workspace = await getWorkspaceDraft('BILLING_POLICY',data.id)
      if (workspace.data?.id) throw new Error('当前范围已有草稿，请从草稿与审批继续编辑')
    }
    const changeSummary = comment.value.trim() || props.session.title + ' · ' + data.name
    const saved = request.value
      ? await saveGovernanceDraft(request.value.id,{ snapshotJson: JSON.stringify(data), expectedSnapshotDigest: request.value.snapshotDigest, changeSummary })
      : await createResourceDraft('BILLING_POLICY',data,data.id ? 'UPDATE' : 'CREATE',{ changeSummary })
    if (!saved.data?.id) throw new Error('未取得申请编号，请在草稿与审批中核对')
    request.value = saved.data
    if (!draftOnly) {
      const report = await preflightGovernanceRequest(saved.data.id)
      if (report.data?.valid !== true) throw new Error(report.data?.errors?.map(e => e.message).join('，') || '草稿已保存，审批预检未通过')
      const choice = publicationConfirmation('确认提交计价配置的新增版本？', [saved.data])
      if (canChooseLatest(saved.data)) {
        try { await ElMessageBox.confirm(choice.message, '提交发布审批') }
        catch { ElMessage.info('已保留草稿，尚未提交审批'); return }
      }
      await submitGovernanceRequest(...submissionArgs(saved.data, changeSummary, choice.options(saved.data)))
    }
    ElMessage.success(draftOnly ? '草稿已保存，可在草稿与审批中继续编辑' : '已提交审批，通过后发布')
    emit('saved')
  } catch (e) {
    if (!e.requestErrorNotified) ElMessage.error(e.message || '保存失败')
  } finally { busy.value = false }
}
</script>
<style lang="scss">
.billing-form, .billing-control-dialog {
  .grid-form { display: grid; grid-template-columns: repeat(2, minmax(0,1fr)); gap: 16px; }
  .grid-form .el-form-item { margin: 0; min-width: 0; }
  .full { grid-column: 1 / -1; }
  .change-note { margin-top: 20px; }
  .line { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
  .between { justify-content: space-between; }
  small, .muted { font-size: 13px; color: var(--tianshu-text-secondary); line-height: 1.65; }
  .warn { color: var(--tianshu-warning-text); }
  .explanation { flex: 1 0 100%; margin-top: 6px; }
  .price-tiers { display: grid; gap: 14px; padding: 16px; background: var(--tianshu-bg-soft); border-radius: 6px; }
  .stage-line, .tier-line { display: grid; align-items: center; gap: 8px; grid-template-columns: minmax(0,1fr) 145px 52px; }
  .tier-line { grid-template-columns: 82px minmax(0,1fr) 36px minmax(0,1fr) 48px; }
  :is(.el-select, .el-input-number,.el-date-editor) { width: 100%; min-width: 0; max-width: 100%; }
  .el-radio-group { display: grid; grid-auto-flow: column; grid-auto-columns: minmax(0,1fr); max-width: 100%; }
  .el-radio-button__inner { display: flex; align-items: center; justify-content: center; width: 100%; height: 100%; white-space: normal; }
  @container workspace-dialog (max-width: 600px) {
    .grid-form { grid-template-columns: minmax(0,1fr); }
    .tier-line { grid-template-columns: 75px minmax(0,1fr); }
    .stage-line { grid-template-columns: minmax(0,1fr) 52px; }
    .stage-line .el-date-editor { grid-column: 1 / -1; }
    .el-radio-group:has(.el-radio-button:nth-child(4)) { grid-auto-flow: row; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 4px; }
  }
}
</style>
