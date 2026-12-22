<template>
  <div v-show="session?.form.kind !== 'POLICY'" class="management-table-region billing-control">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form inline size="small" @submit.prevent="search">
        <slot name="source" />
        <FrequencyPicker v-if="section === 'summary'" v-model="frequency" />
        <el-form-item label="项目">
          <el-select v-model="q.projectId" clearable filterable placeholder="全部项目" @change="q.product = ''">
            <el-option v-for="p in catalog.projects" :key="p.id" :value="p.id" :label="fullName(p)" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="section !== 'plans'" label="鉴权账户">
          <el-select v-model="q.authId" clearable filterable placeholder="全部账户" @change="checkProduct">
            <el-option v-for="a in accountOptions" :key="a.id" :label="fullName(a)" :value="a.id" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="business" label="规则或实验">
          <el-select v-model="q.product" clearable filterable placeholder="全部产品">
            <el-option v-for="p in products" :key="productKey(p)" :value="productKey(p)" :label="productName(p) + ' · ' + fullName(byId(catalog.projects,p.projectId))" />
          </el-select>
        </el-form-item>
        <template v-if="expanded || !expandable">
          <el-form-item v-if="section === 'plans'" label="计价方式">
            <el-select v-model="q.method" clearable placeholder="全部方式">
              <el-option v-for="(label,key) in pricingTypes" :key="key" :value="key" :label="label" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="['pricing','plans','policies'].includes(section)" label="作用范围">
            <el-select v-model="q.scopeName" clearable placeholder="全部范围">
              <el-option v-for="scope in section === 'plans' ? ['全局','项目级'] : scopes" :key="scope" :value="scope" :label="scope" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="section !== 'accounts'" label="计价方案">
            <el-select v-model="q.planId" filterable clearable placeholder="全部方案">
              <el-option v-if="['wallets','entries'].includes(section)" :value="0" label="账户通用资金" />
              <el-option v-for="p in catalog.plans" :key="p.id" :value="p.id" :label="fullName(p)" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="business" label="调用策略">
            <el-select v-model="q.policyId" filterable clearable placeholder="全部策略">
              <el-option v-for="p in catalog.policies" :key="p.id" :value="p.id" :label="fullName(p)" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="business || section === 'plans'" label="计费标准">
            <el-select v-model="q.standard" clearable placeholder="全部">
              <el-option v-for="(label,key) in standards" :key="key" :value="key" :label="label" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="business" label="结算方式">
            <el-select v-model="q.settlement" clearable placeholder="全部">
              <el-option label="预充值" value="prepaid" /><el-option label="后付费" value="postpaid" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="section === 'orders'" label="账单编号"><el-input v-model="q.billNo" clearable /></el-form-item>
          <el-form-item v-if="section === 'orders'" label="业务请求编号"><el-input v-model="q.requestNo" clearable /></el-form-item>
          <el-form-item v-if="remote && section !== 'wallets'" label="发生时间">
            <el-date-picker v-model="q.range" type="datetimerange" value-format="YYYY-MM-DD HH:mm:ss"
              :time-format="section === 'summary' ? 'HH' : 'HH:mm:ss'" start-placeholder="开始时间" end-placeholder="结束时间（不含）"
              style="width: 345px; max-width: 100%" />
          </el-form-item>
        </template>
        <el-form-item v-if="section === 'orders'" label="结算状态">
          <el-select v-model="q.status" clearable placeholder="全部受理记录">
            <el-option v-for="(label,key) in orderStatus" :key="key" :value="key" :label="label" />
          </el-select>
        </el-form-item>
        <el-form-item label="关键词"><el-input v-model.trim="q.keyword" :placeholder="remote ? '输入编号或关键字' : '输入编码或名称'" clearable /></el-form-item>
        <el-form-item>
          <el-button type="primary" native-type="submit">查询</el-button><el-button @click="reset">重置</el-button>
          <el-button v-if="expandable" link type="primary" @click="expanded = !expanded">{{ expanded ? '收起' : '更多筛选' }}</el-button>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar"><div class="btn-right">
        <TableColumnSettings v-model="keys" :columns="columns" :storage-key="'tianshu:table-columns:billing-control:' + section" />
        <GovernanceWorkspaceToolbar v-if="!remote || ['entries','wallets'].includes(section)" resource-type="BILLING_POLICY" @edit-billing="editDraft" />
        <el-button size="small" :loading="loading" @click="reload">刷新</el-button>
        <el-button v-if="section === 'orders' && applied.product" size="small" @click="emit('navigate','pricing',{projectId: applied.projectId,product: applied.product})">同接口比价</el-button>
        <el-button v-if="section === 'plans'" v-permission="'billing:create'" type="primary" size="small" @click="editPlan()">新建方案</el-button>
        <el-button v-if="['pricing','policies'].includes(section) && hasPermission(['billing:create','billing:edit'])" type="primary" size="small" @click="configure()">{{ section === 'pricing' ? '配置定价' : '配置调用策略' }}</el-button>
        <el-button v-if="walletView && (applied.authId ? canFund(applied) : catalog.accounts.some(a => canFund({authId:a.id})))" type="primary" size="small" @click="fund(applied.authId)">充值</el-button>
      </div></div>
    </div>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />
    <el-alert v-if="report.pending" title="部分订单待结算或汇总，请稍后刷新核对。" type="warning" :closable="false" />
    <el-table class="management-table" :data="rows" border size="small" scrollbar-always-on :aria-busy="loading" :empty-text="loading ? '正在读取…' : '暂无匹配记录'">
      <el-table-column v-for="c in visible" :key="c.key" :label="c.label" :min-width="c.width" :align="c.align" :fixed="wideTable ? (['amount','total'].includes(c.key) ? 'right' : c.fixed) : false"
        :show-overflow-tooltip="c.key !== 'prices'" :class-name="c.key === 'prices' ? 'price-lines' : 'single-cell'">
        <template #default="{row}">
          <template v-if="c.key === 'prices'"><div v-for="t in row.prices" :key="t.range">{{ t.range }} · {{ t.price }}</div></template>
          <GovernanceResourceStatus v-else-if="c.key === 'approval' && approvalId(row)" resource-type="BILLING_POLICY" :resource-id="approvalId(row)" :status="1" />
          <el-tag v-else-if="c.key === 'scopeName'" size="small" effect="plain">{{ row.scopeName }}</el-tag>
          <template v-else>{{ cell(row,c.key) }}</template>
        </template>
      </el-table-column>
      <el-table-column label="操作" :fixed="wideTable ? 'right' : false" class-name="table-operation-column" :width="actionWidth">
        <template #default="{row}">
          <template v-if="section === 'pricing'">
            <el-button v-if="mayTrial(row)" link type="primary" @click="trial.open(row)">试算</el-button>
            <el-button v-permission="{ anyOf: ['billing:create','billing:edit'], projectId: row.projectId }" link type="primary" @click="configure(row)">定价</el-button>
            <el-button v-if="canAuthorize(byId(catalog.accounts,row.authId))" link @click="authorize(row)">授权</el-button>
            <el-button v-if="canFund(row)" link :disabled="row.settlement === 'postpaid'" @click="fund(row.authId)">充值</el-button>
            <el-button v-if="canReport" link @click="emit('navigate','orders',{ authId:row.authId, projectId:row.projectId, product:productKey(row) })">明细</el-button>
            <el-dropdown v-if="row.policyId && row.planId && hasPermission('billing:view')" trigger="click" @command="openPricingVersions">
              <el-button link type="primary" data-action="version" size="small">版本</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item :command="row.policyId">调用策略 · {{ row.name }}</el-dropdown-item>
                  <el-dropdown-item :command="row.planId">计价方案 · {{ row.planName }}</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
            <ResourceVersionManager v-else-if="row.policyId || row.planId" resource-type="BILLING_POLICY" :resource-id="row.policyId || row.planId" />
          </template>
          <template v-else-if="section === 'accounts'">
            <el-button v-if="canAuthorize(row)" link type="primary" @click="authorize(row)">授权</el-button>
            <el-button link type="primary" @click="navigate('pricing',row)">定价</el-button>
            <el-button v-if="canReadWallet(row)" link @click="navigate('wallets',row)">余额</el-button>
            <el-button v-if="canReport" link @click="navigate('orders',row)">明细</el-button>
            <ResourceVersionManager v-if="row.configId" resource-type="BILLING_POLICY" :resource-id="row.configId" />
          </template>
          <template v-else-if="section === 'plans' || section === 'policies'">
            <el-button v-permission="{ code: 'billing:edit', projectId: row.projectId }" link type="primary"
              @click="section === 'plans' ? editPlan(row) : editPolicy(row)">编辑</el-button>
            <el-button v-if="section === 'plans'" v-permission="{code:'billing:create',projectId:row.projectId}" link @click="copyPlan(row)">复制</el-button>
            <el-button v-if="section === 'plans' && hasPermission(['billing:create','billing:edit'])" link type="primary" @click="configure(null, row)">绑定</el-button>
            <ResourceVersionManager v-if="row.id" resource-type="BILLING_POLICY" :resource-id="row.id" />
          </template>
          <template v-else-if="section === 'summary'">
            <el-button link type="primary" @click="emit('navigate','orders',orderFilters(row,applied))">明细</el-button>
            <el-button v-if="canPreviewStatement(byId(catalog.accounts,row.authId),row.projectId)" link type="primary" @click="mail.open(row,applied)">预览</el-button>
          </template>
          <template v-else-if="section === 'orders'">
            <el-button link type="primary" @click="detail = row">详情</el-button>
            <el-button link :disabled="!row.requestNo" @click="sameOrder(row)">同单</el-button>
            <el-button v-if="mayTrial(row)" link type="primary" @click="trial.open(row,true)">重查</el-button>
          </template>
          <template v-else>
            <el-button v-if="section === 'wallets'" link type="primary" @click="emit('navigate','entries',{authId:row.authId, planId:row.planId})">流水</el-button>
            <el-button v-else-if="row.traceId" link type="primary" @click="navigate('orders',row,row.traceId)">明细</el-button>
            <el-button v-else-if="section === 'entries' && canFund(row)" link type="primary" @click="fund(row.authId,row.planId)">充值</el-button>
            <el-button v-if="section === 'wallets' && canFund(row)" link type="primary" @click="fund(row.authId,row.planId)">充值</el-button>
          </template>
        </template>
      </el-table-column>
    </el-table>
    <footer class="control-footer">
      <el-pagination size="small" v-model:current-page="page" v-model:page-size="size" :total="total" :pager-count="5"
        :page-sizes="[10,20,50,100,200]" layout="total,sizes,prev,pager,next" @current-change="loadRows" @size-change="resize" />
      <span v-if="report.amount != null">筛选合计 · 调用 {{ report.calls }} 次 · 计费 {{ report.paid }} 次 · {{ report.amount }} 元</span>
      <span v-if="report.netAmount != null">筛选净额 · {{ report.netAmount }} 元</span>
    </footer>
    <el-dialog v-if="detail" title="计费明细" :model-value="true" append-to-body width="min(700px, 96vw)" @close="detail = null">
      <dl class="order-facts"><template v-for="c in columns" :key="c.key"><dt>{{ c.label }}</dt><dd>{{ cell(detail,c.key) }}</dd></template></dl>
      <template #footer>
        <el-button v-if="canReadWallet(byId(catalog.accounts,detail.authId)) && detail.traceId && detail.status !== 'BLOCKED'" @click="navigate('entries',detail,detail.traceId)">资金流水</el-button>
        <el-button v-if="detail.requestNo" @click="sameOrder(detail); detail = null">同单</el-button>
        <el-button @click="detail = null">关闭</el-button>
      </template>
    </el-dialog>
    <ResourceVersionManager v-if="pricingVersionId" ref="pricingVersions" :key="pricingVersionId"
      resource-type="BILLING_POLICY" :resource-id="pricingVersionId" :show-trigger="false" />
    <BillEmail ref="mail" />
    <ChargeTrial ref="trial" :can-fund="canFund" @fund="fund" @configure="configure" />
  </div>
  <BillingEditor v-if="session" :session="session" @edit-state="emit('edit-state',$event)" :catalog="catalog" @close="session = null" @saved="session = null; reload()" />
</template>
<script setup>
import { computed, nextTick, ref, onBeforeUnmount, onMounted, watch } from 'vue'
import { ElMessage } from 'element-plus'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import ResourceVersionManager from '@/components/common/ResourceVersionManager.vue'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import { accountScopeAllowed, billingAuthority, canReadWallet, canPreviewStatement } from '@/security/billingPermissions'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import { hasPermission } from '@/security/permissionState'
import { getGovernanceRequest, getWorkspaceDraft } from '@/api/governance'
import { loadBillingCatalog, loadBillingReport } from '@/api/billingControl'
import { parseBillingControl } from '@/utils/metadataResponse'
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { operationColumnWidth } from '@/utils/operationColumnWidth'
import { fullName, productName, productKey, byId, same, copy, isGlobal, accountSnapshot, canUseProduct,
  resolveIds, catalogRows, orderFilters, newPlan, initialPolicyTarget, policyKey, standards, orderStatus, scopes, pricingTypes } from './billingControl'
import { controlColumns, cell } from './controlColumns'
import { parseFreq } from './periods'
import FrequencyPicker from './FrequencyPicker.vue'
import BillingEditor from './BillingEditor.vue'
import ChargeTrial from './ChargeTrial.vue'
import BillEmail from './BillEmail.vue'

const props = defineProps({ section: String, revision: Number, filters: Object, draftId: [String,Number] })
const emit = defineEmits(['navigate','search','draft-opened','editing','edit-state'])
const section = props.section
const canReport = computed(() => hasPermission('account:cross-record-view'))
const walletView = ['wallets','entries'].includes(section)
const remote = ['orders','summary','entries','wallets','alerts'].includes(section)
const business = ['orders','summary','pricing','policies'].includes(section)
const expandable = business || ['entries','alerts'].includes(section)
const expanded = ref(!!props.filters?.range || !!props.filters?.requestNo || props.filters?.planId != null)
const columns = controlColumns(section)
const desktop = window.matchMedia?.('(min-width: 960px)')
const wideTable = ref(desktop?.matches ?? true)
function updateTableWidth(event) { wideTable.value = event.matches }
const actionWidth = operationColumnWidth(({ pricing: ['试算','定价','授权','充值','明细','版本'], accounts: ['授权','定价','余额','明细','版本'],
  plans: ['编辑','复制','绑定','版本'], policies: ['编辑','版本'], orders: ['详情','同单','重查'] })[section] || ['明细','预览'])
const keys = ref(null)
const visible = computed(() => keys.value?.map(k => columns.find(c => c.key === k)).filter(Boolean) || columns)
const catalog = ref({ accounts: [], projects: [], plans: [], products: [], policies: [] })
const accountOptions = computed(() => walletView || section === 'alerts'
  ? catalog.value.accounts.filter(canReadWallet) : catalog.value.accounts)
const report = ref({})
const rows = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(Math.min(DEFAULT_TABLE_PAGE_SIZE,200))
const q = ref(copy(props.filters || {}))
const applied = ref(copy(q.value))
const frequency = ref(parseFreq(q.value.freq || 'MS'))
const products = computed(() => {
  const account = byId(catalog.value.accounts,q.value.authId)
  return catalog.value.products.filter(p => (q.value.projectId == null || q.value.projectId === '' || same(p.projectId,q.value.projectId))
    && (section !== 'pricing' || !q.value.authId || canUseProduct(account,p)))
})
const loading = ref(false)
const error = ref('')
const session = ref(null)
const pricingVersions = ref(null)
const pricingVersionId = ref(null)
async function openPricingVersions(id) {
  pricingVersionId.value = id
  await nextTick()
  if (pricingVersionId.value === id) await pricingVersions.value?.open()
}
const detail = ref(null)
const mail = ref()
const trial = ref()
let sequence = 0
let editSequence = 0
watch(() => [q.value.projectId,q.value.authId,q.value.product,q.value.settlement,q.value.range,q.value.status,q.value.planId,q.value.policyId,q.value.standard], (next,old) => {
  if (old.some((v,i) => !same(v,next[i]))) q.value.billNo = ''
}, { flush: 'sync' })
watch(session,value => emit('editing',!!value), { flush: 'sync' })
watch(frequency,search)
watch(() => props.revision, () => { if (!session.value) reload() })
onMounted(() => {
  desktop?.addEventListener?.('change', updateTableWidth)
  reload()
})
onBeforeUnmount(() => {
  desktop?.removeEventListener?.('change', updateTableWidth)
  sequence++
  editSequence++
  if (session.value) emit('editing',false)
})
function reset() {
  q.value = {}
  if (frequency.value.code !== 'MS') frequency.value = parseFreq('MS')
  else search()
}
function search() {
  page.value = 1
  applied.value = copy(q.value)
  if (section === 'summary') applied.value.freq = frequency.value.code
  emit('search',applied.value)
  loadRows()
}
function resize() { page.value = 1; loadRows() }
function checkProduct() {
  if (section === 'pricing' && q.value.product && !products.value.some(p => productKey(p) === q.value.product)) {
    q.value.product = ''
  }
}
function reload() { return loadRows(true) }
async function loadRows(refresh = false) {
  const token = ++sequence
  loading.value = true
  error.value = ''
  rows.value = []
  report.value = {}
  try {
    if (refresh === true) {
      const {data} = await loadBillingCatalog()
      if (token !== sequence) return
      if (!byId(data.projects,0) && hasPermission('billing:view',{ projectId: 0 })) {
        data.projects = [{id: 0, code:'GLOBAL', name:'全局'}, ...data.projects]
      }
      catalog.value = data
      q.value = resolveIds(q.value,data)
      applied.value = resolveIds(applied.value,data)
      if (props.draftId) {
        const draft = await getGovernanceRequest(props.draftId)
        if (token !== sequence) return
        editDraft(draft.data.request)
        emit('draft-opened')
      }
    }
    if (remote) {
      if (!canReport.value) throw new Error('查看客户计费记录需要跨账户记录查看权限')
      const { range,product,...params } = applied.value
      delete params.productType
      delete params.apiId
      if ((walletView || section === 'alerts') && params.authId && !canReadWallet(byId(catalog.value.accounts,params.authId))) {
        throw new Error('无权查看该账户的钱包，请重新选择鉴权账户')
      }
      if (range?.length) [params.beginTime,params.endTime] = range
      if (product) [params.projectId,params.productType,params.apiId] = product.split(':')
      for (const k of Object.keys(params)) if (params[k] === '' || params[k] == null) delete params[k]
      const {data} = await loadBillingReport(section,{...params,pageNum: page.value,pageSize: size.value})
      if (token !== sequence) return
      report.value = data
      rows.value = data.records
      total.value = Number(data.total)
    } else {
      const pagination = { start: (page.value - 1) * size.value, size: size.value, total: 0 }
      rows.value = catalogRows(section,catalog.value,applied.value,pagination)
      total.value = pagination.total
    }
  } catch (e) {
    if (token === sequence) { error.value = e.message || '读取失败，请刷新重试'; total.value = 0 }
  } finally { if (token === sequence) loading.value = false }
}
function navigate(target,row,keyword) { emit('navigate',target,{ authId: row.authId,keyword }) }
function approvalId(row) {
  if (section === 'accounts') return row.configId
  return section === 'pricing' ? row.policyId : row.id
}
function mayTrial(row) {
  return canReadWallet(byId(catalog.value.accounts,row.authId))
    && hasPermission(row.productType === 'EXPERIMENT' ? 'experiment:view' : 'rule:view',row)
}
function canFund(row) {
  const a = byId(catalog.value.accounts,row.authId)
  return canReadWallet(a) && billingAuthority('FUND',a.projectId) && hasPermission('billing:create',a)
}
function copyPlan(row) {
  const form = copy(byId(catalog.value.plans,row.id))
  delete form.id
  delete form.version
  edit({ ...newPlan(), ...form, code:'', name:'' },'复制计价方案')
}
function sameOrder(row) {
  q.value = resolveIds({ authId: row.authId, projectId: row.projectId, requestNo: row.requestNo },catalog.value)
  expanded.value = true
  search()
}
function canAuthorize(row) {
  const action = row?.configId ? 'edit' : 'create'
  return row && billingAuthority('ACCOUNT',row.projectId) && hasPermission('billing:' + action,row)
    && accountScopeAllowed(row,action)
}
function editDraft(request) {
  if (request?.resourceType !== 'BILLING_POLICY' || request.status !== 'EDITING' || !request.draftSnapshotJson) {
    ElMessage.warning('当前申请不可编辑，请刷新审批状态')
    return
  }
  const data = resolveIds(parseBillingControl(request.draftSnapshotJson),catalog.value)
  if (data.kind === 'PLAN') Object.assign(data,{ ...newPlan(), ...data })
  if (request.resourceId && request.action !== 'CREATE') data.id = request.resourceId
  session.value = { title: '编辑账单草稿', request, form: data }
}
async function edit(form,title,options = {}) {
  const token = ++editSequence
  try {
    if (form.id && !options.bound) {
      const {data} = await getWorkspaceDraft('BILLING_POLICY',form.id)
      if (token !== editSequence) return
      if (data?.id) return editDraft(data)
    }
    session.value = { form: resolveIds(form,catalog.value),title,...options }
  } catch (e) { if (!e.requestErrorNotified) ElMessage.error(e.message || '草稿加载失败') }
}
function editPlan(row) { edit({ ...newPlan(),...byId(catalog.value.plans,row?.id) },row ? '编辑计价方案' : '新建计价方案') }
function editPolicy(row) { edit({ kind: 'POLICY',...byId(catalog.value.policies,row.id) },'编辑调用策略',{ locked: true }) }
function authorize(row) { edit(accountSnapshot(byId(catalog.value.accounts,row.authId)),'账户授权') }
function fund(authId,planId) {
  if (authId && !canFund({ authId })) return ElMessage.warning('无权为该账户充值')
  edit({ kind: 'FUND',authId,planId: isGlobal(planId) ? null : planId ?? null, sum: '',ref: '' },'充值')
}
function configure(row,bound) {
  const c = catalog.value
  const filters = row ? { projectId:row.projectId, authId:row.authId, product:productKey(row) } : q.value
  let target
  try {
    target = initialPolicyTarget(c, filters, bound, section === 'policies')
  } catch (error) {
    ElMessage.warning(error.message)
    return
  }
  const existing = c.policies.find(p => policyKey(p) === policyKey(target))
  const form = { kind: 'POLICY', ...target, code: '', name: '', enabled: true, hard: true, settlement: 'inherit', priceMode: 'list', percent: 100,...existing }
  if (bound) form.planId = bound.id
  edit(form,bound ? '绑定计价方案' : '配置调用策略',{ bound })
}
</script>
<style scoped>
.billing-control { min-width: 0; min-height: 0; }
.billing-control .el-form :deep(.el-select), .billing-control .el-form :deep(.el-input) { width: 155px; max-width: 100%; }
.billing-control :deep(.single-cell .cell), .billing-control :deep(.price-lines .cell > div) { white-space: nowrap; }
.control-footer { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px; padding: 12px 0 2px; font-size: 13px; }
.control-footer .el-pagination { max-width: 100%; flex-wrap: wrap; }
.order-facts { display: grid; gap: 10px; grid-template-columns: 110px minmax(0,1fr); }
.order-facts dt { color: var(--tianshu-text-secondary); }
.order-facts dd { margin: 0; overflow-wrap: anywhere; }
</style>
