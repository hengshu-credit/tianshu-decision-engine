<template>
  <div class="ts-preview">
    <LayoutSidebar
      :width="width"
      :compact="width < 168"
      :menus="menus"
      :active-menu="active"
      @navigate="navigate"
      @resize="width = $event"
      @toggle-collapse="width = width < 168 ? 220 : 64"
    />
    <div class="workspace">
      <header class="work-head">
        <nav aria-label="工作区页签">
          <button
            v-for="m in menus"
            :key="m.index"
            :aria-label="m.label"
            :class="{ current: active === m.index }"
            @click="navigate(m.index)"
          >
            {{ m.label }}<sup v-if="m.index === '/approval' && pending">{{ pending }}</sup>
          </button>
        </nav>
        <div class="line head-actions">
          <el-tag class="desktop" effect="plain">离线演示 · 12 月 16 日</el-tag>
          <el-button link @click="dark = !dark" :aria-label="dark ? '浅色模式' : '深色模式'"
            ><AppIcon :name="dark ? 'Sunny' : 'Moon'"
          /></el-button>
          <el-button link @click="dialog = 'reset'" aria-label="还原示例"
            ><AppIcon name="RefreshLeft" /><span class="desktop">还原</span></el-button
          >
        </div>
      </header>
      <main class="layout-main">
        <ApprovalList v-if="page === 'reviews'" ref="approvalList" />
        <StrategyWorkspace
          v-else-if="dialog === 'rule'"
          v-model="form"
          v-model:pick="pick"
          v-model:comment="comment"
          :title="strategyTitle"
          :state="state"
          :impact="impact"
          @select="selectTarget"
          @close="dialog = ''"
          @save="save"
        />
        <div v-else class="uiue-list-page billing-page management-list-page">
          <DismissibleGuidance
            v-if="!dismissed[page]"
            :key="page"
            :label="labels[page] + '提示'"
            @close="dismissed[page] = true"
            >{{ intro[page] }}</DismissibleGuidance
          >
          <nav v-if="active === '/billing'" class="subnav" aria-label="账单管理">
            <button v-for="k in billing" :key="k" :class="{ current: page === k }" @click="go(k)">
              {{ labels[k] }}
            </button>
          </nav>
          <DataGrid
            :key="gridKey"
            v-model:query="keyword"
            :expand-filters="page === 'orders' && !!occurRange?.length"
            :section="page"
            :rows="rows"
            :columns="columns[page]"
            :expandable="business"
            :search-label="['orders', 'funds', 'reviews', 'summary'].includes(page) ? '编号' : '搜索'"
            :row-key="page === 'pricing' ? 'key' : 'id'"
            :hint="hints[page]"
            @reset="clearFilters"
          >
            <template #filters>
              <FrequencyPicker v-if="page === 'summary'" v-model="frequency" />
              <el-form-item v-if="page === 'plans'" label="作用范围"
                ><el-select v-model="planScope" clearable placeholder="全部"
                  ><el-option label="全局" value="全局" /><el-option label="项目级" value="项目级" /></el-select
              ></el-form-item>
              <el-form-item v-if="page === 'rules'" label="作用范围">
                <el-select v-model="filter" clearable placeholder="全部">
                  <el-option v-for="t in scopes" :key="t" :value="t" :label="t" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business" label="项目">
                <el-select
                  v-model="projectId"
                  clearable
                  filterable
                  :value-on-clear="0"
                  :empty-values="[0, undefined, null, '']"
                  placeholder="全部"
                  @change="resetHierarchy('project')"
                >
                  <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="fullName(p)" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business" label="规则">
                <el-select
                  v-model="apiId"
                  clearable
                  filterable
                  :value-on-clear="0"
                  :empty-values="[0, undefined, null, '']"
                  placeholder="全部规则"
                  @change="resetHierarchy('api')"
                >
                  <el-option v-for="a in apiOptions" :key="a.id" :value="a.id" :label="a.name + '·' + a.code" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business" label="计费项">
                <el-select
                  v-model="itemId"
                  clearable
                  filterable
                  :value-on-clear="0"
                  :empty-values="[0, undefined, null, '']"
                  placeholder="全部"
                  @change="resetHierarchy('item')"
                >
                  <el-option v-for="b in itemOptions" :key="b.id" :value="b.id" :label="fullName(b)" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business || page === 'funds'" label="鉴权账户">
                <el-select
                  v-model="authId"
                  @change="resetHierarchy('auth')"
                  clearable
                  filterable
                  :value-on-clear="0"
                  :empty-values="[0, undefined, null, '']"
                  placeholder="全部账户"
                >
                  <el-option v-for="a in state.accounts" :key="a.id" :value="a.id" :label="fullName(a)" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business || page === 'funds'" class="additional" label="计价方案">
                <el-select
                  v-model="planId"
                  clearable
                  filterable
                  :value-on-clear="0"
                  :empty-values="[0, undefined, null, '']"
                  placeholder="全部方案"
                >
                  <el-option v-for="p in planOptions" :key="p.id" :value="p.id" :label="fullName(p)" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business && page !== 'plans'" class="additional" label="调用策略">
                <el-select v-model="policyKey" clearable filterable placeholder="全部策略">
                  <el-option
                    v-for="r in policyOptions"
                    :key="ruleKey(r)"
                    :value="ruleKey(r)"
                    :label="fullName(r)"
                  />
                </el-select>
              </el-form-item>
              <el-form-item v-if="business" class="additional" label="计费标准">
                <el-select v-model="standard" clearable placeholder="全部">
                  <el-option v-for="(label, k) in standards" :key="k" :value="k" :label="label" />
                </el-select>
              </el-form-item>
              <el-form-item
                v-if="['pricing', 'orders', 'summary'].includes(page)"
                class="additional"
                label="结算方式"
              >
                <el-select v-model="settleFilter" @change="clearBillNumber" clearable placeholder="全部">
                  <el-option label="预充值" value="prepaid" /><el-option label="后付费" value="postpaid" />
                </el-select>
              </el-form-item>
              <el-form-item
                v-if="filterOptions[page]"
                :class="{ additional: business }"
                :label="page === 'plans' ? '计价方式' : '状态'"
              >
                <el-select v-model="filter" clearable placeholder="全部" @change="clearBillNumber">
                  <el-option v-for="t in filterOptions[page]" :key="t" :value="t" :label="t" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="page === 'orders'" label="发生时间" class="order-time">
                <el-date-picker
                  v-model="occurRange"
                  type="datetimerange"
                  format="YYYY-MM-DD HH:mm"
                  value-format="YYYY-MM-DD HH:mm"
                  time-format="HH:mm"
                  start-placeholder="开始时间"
                  end-placeholder="结束时间（不含）"
                  range-separator="至"
                  unlink-panels
                  @change="clearBillNumber"
                />
              </el-form-item>
            </template>

            <template #toolbar>
              <el-button v-if="page === 'pricing'" @click="selectScope(0)">配置定价</el-button>
              <el-button v-if="page === 'orders' && apiId" @click="compare(apiId)">同接口比价</el-button>
              <el-button
                v-if="['pricing', 'orders'].includes(page)"
                type="primary"
                @click="tryOrder(authId || 101)"
                ><AppIcon name="Plus" />模拟下单</el-button
              >
              <el-button v-if="page === 'plans'" type="primary" @click="editPlan()">新建计价方案</el-button>
              <el-button v-if="page === 'rules'" type="primary" @click="selectScope(3)">配置调用策略</el-button>
              <el-button v-if="page === 'funds'" type="primary" @click="fund(authId || 101)">登记充值</el-button>
            </template>
            <template #summary="{ rows: shown }">
              <div class="total-line" v-if="page === 'pricing'">
                <span
                  >账户 <b>{{ new Set(shown.map((r) => r.id)).size }}</b></span
                >
                <span
                  >可调用 <b>{{ shown.filter((r) => !r.q.blocked).length }} / {{ shown.length }}</b></span
                >
                <span
                  >付费单价 <b>{{ priceRange(shown) }}</b></span
                >
                <span
                  >余额预警
                  <b class="warn">{{
                    new Set(shown.filter((r) => r.q.prepaid && r.q.before <= r.warn).map((r) => r.id)).size
                  }}</b></span
                >
              </div>
              <div v-if="page === 'orders' || page === 'summary'" class="total-line">
                <span>当前筛选</span><b>调用 {{ total(shown).calls }} 次</b><b>计费 {{ total(shown).paid }} 次</b>
                <b>费用 {{ money(total(shown).total) }}</b>
              </div>
              <div v-if="page === 'funds'" class="total-line">
                <span>当前筛选</span><b>净变动 {{ money(shown.reduce((sum, e) => sum + e.delta, 0)) }}</b>
              </div>
            </template>

            <template #next="{ row }"
              ><b :class="{ hit: !row.q.blocked }">{{ row.q.blocked ? '—' : money(row.q.fee) }}</b></template
            >
            <template #balance="{ row }"
              ><span v-if="row.q && !row.q.prepaid">—</span
              ><span v-else :class="{ warn: row.balance <= row.warn }">{{ money(row.balance) }}</span></template
            >
            <template #status="{ row }"
              ><el-tag effect="plain" :type="tag(row.status)">{{ row.status }}</el-tag></template
            >
            <template #approvalStatus="{ row }">
              <el-button v-if="row.approvalId" link type="primary" @click="showApproval(row.approvalId)">{{
                row.approvalStatus
              }}</el-button>
              <span v-else>已生效</span>
            </template>
            <template #prices="{ row }"
              ><div class="pair">
                <span v-for="(t, i) in row.rates" :key="i">{{ rangeLabel(row, i) }} · {{ money(t.unit) }}</span>
              </div></template
            >
            <template #id="{ row }">
              <el-button v-if="page === 'orders'" link type="primary" @click="orderDetail(row)">{{
                row.id
              }}</el-button>
              <span v-else>{{ row.id }}</span>
            </template>
            <template #rate="{ row }">{{ row.blocked ? '—' : money(row.base) }}</template>
            <template #actions="{ row }">
              <div class="operations">
                <template v-if="page === 'pricing'">
                  <el-button type="primary" link @click="editRule(0, row.id, row.apiId)">定价</el-button>
                  <el-button type="primary" link @click="accountSettings(row)">授权</el-button>
                  <el-button type="primary" link :disabled="!row.q.prepaid" @click="fund(row.id)">充值</el-button>
                  <el-button type="primary" link @click="tryOrder(row.id, row.apiId)">试算</el-button>
                  <el-button type="primary" link @click="showOrders(row.id, row.apiId)">明细</el-button>
                </template>
                <template v-if="page === 'plans'">
                  <el-button link type="primary" @click="editPlan(row)">编辑</el-button>
                  <el-button link type="primary" @click="editPlan(row, true)">复制</el-button>
                  <el-button link type="primary" @click="selectScope(0, row.id)">绑定</el-button>
                </template>
                <template v-if="page === 'orders'">
                  <el-button link type="primary" @click="orderDetail(row)">详情</el-button>
                  <el-button link type="primary" @click="retry(row)">重查</el-button>
                </template>
                <el-button v-if="page === 'rules'" link type="primary" @click="openRule(row)">编辑</el-button>
                <template v-if="row.historyKind">
                  <el-button type="primary" link @click="historyPanel.open(row.historyKind, row)">版本</el-button>
                  <el-button type="primary" link @click="historyPanel.open(row.historyKind, row, 'events')"
                    >变更</el-button
                  >
                </template>
                <el-button v-if="row.approvalId" link type="primary" @click="showApproval(row.approvalId)"
                  >审批</el-button
                >
                <template v-if="page === 'summary'">
                  <el-button link type="primary" @click="showSummaryOrders(row)">明细</el-button>
                  <el-button link type="primary" @click="emailDialog.open(row)">预览</el-button>
                  <el-button link type="primary" @click="emailDialog.open(row, true)">发送</el-button>
                </template>
                <el-button
                  v-if="page === 'funds' && row.type === '订单扣费'"
                  link
                  type="primary"
                  @click="orderDetail(byId(state.orders, row.ref))"
                  >明细</el-button
                >
                <el-button
                  v-if="page === 'funds' && row.type === '充值入账'"
                  link
                  type="primary"
                  @click="fund(row.authId)"
                  >充值</el-button
                >
              </div>
            </template>
          </DataGrid>
        </div>
      </main>
    </div>
    <BillingHistory ref="historyPanel" :state="state" @restore="restoreVersion" @approval="showApproval" />
    <BillEmail ref="emailDialog" :state="state" />
    <el-dialog
      v-model="visible"
      :title="dialog === 'plan' ? (form.id ? '编辑计价方案' : '新建计价方案') : titles[dialog]"
      :width="['reset', 'fund'].includes(dialog) ? '520px' : dialog === 'review' ? '920px' : '800px'"
      class="billing-demo-dialog"
      align-center
      draggable
      :close-on-click-modal="false"
      destroy-on-close
      :key="dialog"
    >
      <template v-if="dialog === 'plan'">
        <PlanEditor v-model="form" />
        <div class="note">
          审批通过后生效。{{
            form.id
              ? '已有 ' +
                state.rules.filter((r) => r.planId === form.id).length +
                ' 条策略绑定，调整仅影响后续订单。'
              : '新方案可在计价方案中绑定到账户或接口。'
          }}
        </div>
      </template>
      <el-form v-if="dialog === 'account'" label-position="top" class="grid-form">
        <el-form-item label="账单收件人" class="full">
          <RecipientField ref="accountRecipients" v-model="form.recipients" />
        </el-form-item>
        <el-form-item label="账户编码" required><el-input v-model="form.code" maxlength="32" /></el-form-item>
        <el-form-item label="账户名称" required><el-input v-model="form.name" maxlength="32" /></el-form-item>
        <div v-for="p in projects" :key="p.id" class="price-tiers">
          <b>{{ p.name }}</b>
          <el-checkbox-group v-model="form.apiIds">
            <el-checkbox v-for="a in apis.filter((x) => x.projectId === p.id)" :key="a.id" :value="a.id">{{
              a.name
            }}</el-checkbox>
          </el-checkbox-group>
        </div>
        <el-form-item label="余额预警线（元）">
          <el-input-number
            v-model="form.warning"
            :min="0"
            :max="99999999"
            :precision="2"
            controls-position="right"
          />
        </el-form-item>
        <el-form-item label="余额不足时">
          <el-radio-group v-model="form.stop">
            <el-radio-button :value="true">暂停付费调用</el-radio-button>
            <el-radio-button :value="false">仅预警</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <div class="note full">
          仅可访问勾选的接口。余额预警和余额不足处理仅作用于预充值接口，后付费接口按账单结算。
        </div>
      </el-form>
      <el-form v-if="dialog === 'fund'" label-position="top">
        <el-form-item label="鉴权账户"
          ><el-select v-model="form.authId" @change="form.planId = null">
            <el-option v-for="a in state.accounts" :key="a.id" :value="a.id" :label="fullName(a)" /> </el-select
        ></el-form-item>
        <el-form-item label="资金归属">
          <el-radio-group v-model="form.specific" @change="form.planId = null"
            ><el-radio-button :value="false">账户通用</el-radio-button
            ><el-radio-button :value="true">方案专款</el-radio-button></el-radio-group
          ></el-form-item
        >
        <el-form-item v-if="form.specific" label="专用计价方案" required
          ><el-select v-model="form.planId" placeholder="选择该账户的预充值方案"
            ><el-option
              v-for="p in fundPlans(state, form.authId)"
              :key="p.id"
              :value="p.id"
              :label="fullName(p)" /></el-select
        ></el-form-item>
        <small class="muted">资金归当前账户。先扣本方案专款，再扣通用余额。后付费订单不扣钱包。</small>
        <el-form-item label="充值金额（元）" required>
          <el-input-number v-model="form.sum" :min="0.01" :max="99999999" :precision="2" :controls="false" />
        </el-form-item>
        <el-form-item label="收款凭证号" required
          ><el-input v-model.trim="form.ref" maxlength="40"
        /></el-form-item>
        <div class="note">
          当前所选余额 {{ money(targetBalance) }}&emsp;复核后
          {{ money(targetBalance + amount(form.sum || 0)) }}。充值不重置次数或人数限额。
        </div>
      </el-form>
      <template v-if="dialog === 'try'">
        <el-form label-position="top" class="grid-form try-form">
          <el-form-item label="鉴权账户"
            ><el-select v-model="req.authId">
              <el-option v-for="a in state.accounts" :key="a.id" :value="a.id" :label="fullName(a)" /> </el-select
          ></el-form-item>
          <el-form-item label="接口"
            ><el-select v-model="req.apiId">
              <el-option v-for="a in apis" :key="a.id" :value="a.id" :label="fullName(a)" /> </el-select
          ></el-form-item>
          <el-form-item label="模拟查询人"
            ><el-select v-model="req.person">
              <el-option v-for="p in people" :key="p.name" :label="p.name" :value="p.name" />
            </el-select>
          </el-form-item>
          <el-form-item label="查询结果">
            <el-radio-group v-model="result">
              <el-radio-button value="hit">查得</el-radio-button>
              <el-radio-button value="miss">未查得</el-radio-button>
              <el-radio-button value="failed">请求失败</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="试算日期"
            ><el-date-picker v-model="req.date" type="date" value-format="YYYY-MM-DD" :clearable="false"
          /></el-form-item>
          <el-form-item v-if="trial.plan?.standard === 'api'" label="接口计费标记">
            <el-radio-group v-model="req.apiCharged" :disabled="!req.success">
              <el-radio-button :value="true">命中</el-radio-button>
              <el-radio-button :value="false">未命中</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <small class="full muted"
            >客户编号 {{ subject.customer }} · 证件标识 {{ subject.document }} · 手机号标识 {{ subject.phone
            }}<template v-if="req.date !== today">。其他日期仅供试算，回到 {{ today }} 可下单。</template></small
          >
        </el-form>
        <QuoteDetail :order="trial" />
      </template>
      <template v-if="dialog === 'retry'">
        <div class="note">
          原请求 {{ selected.requestNo }} · {{ selected.person }} ·
          {{ apiName(selected.apiId) }}。再次调用会发起新查询，按当前策略和本次结果计费。
        </div>
        <el-form label-position="top" class="grid-form retry-fields">
          <el-form-item label="本次查询结果">
            <el-radio-group v-model="result">
              <el-radio-button value="hit">查得</el-radio-button>
              <el-radio-button value="miss">未查得</el-radio-button>
              <el-radio-button value="failed">请求失败</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="trial.plan?.standard === 'api'" label="本次接口计费标记">
            <el-radio-group v-model="req.apiCharged" :disabled="!req.success">
              <el-radio-button :value="true">命中</el-radio-button>
              <el-radio-button :value="false">未命中</el-radio-button>
            </el-radio-group>
          </el-form-item>
        </el-form>
        <QuoteDetail :order="trial" />
      </template>
      <template v-if="dialog === 'order'">
        <div class="line between">
          <b>{{ selected.id }}</b
          ><el-tag effect="plain" :type="tag(selected.status)">{{ selected.status }}</el-tag>
        </div>
        <div class="order-response">
          <div class="line between">
            <b>请求编号 {{ selected.requestNo }}</b
            ><span v-if="selected.origin">来源单号 {{ selected.origin }}</span>
          </div>
          <template v-if="selected.blocked">
            <span>本次未发起查询，不计成本、不占用额度。解除拦截后可再次调用。</span>
          </template>
          <div v-else-if="canReadResult(state, selected)" class="line">
            <b>模拟查询结果</b><span v-for="(val, k) in selected.response" :key="k">{{ k }} {{ val }}</span>
          </div>
          <span v-else>当前账户无权读取查询结果。</span>
        </div>
        <QuoteDetail :order="selected" history />
      </template>
      <template v-if="dialog === 'review'">
        <div class="line between">
          <b>{{ selected.id }} · {{ selected.kind }}</b
          ><el-tag effect="plain" :type="tag(selected.status)">{{ selected.status }}</el-tag>
        </div>
        <h3>{{ selected.label }}</h3>
        <div class="line">
          <span>申请人 · 演示申请人</span><span>{{ selected.submitted }}</span>
          <b v-if="selected.kind !== '充值'"
            >{{
              selected.created
                ? '新增版本'
                : selected.restore
                  ? '恢复 V' + selected.restore
                  : '基于 V' + selected.base
            }}
            → V{{ selected.payload.version }}</b
          >
        </div>
        <p>变更说明 · {{ selected.summary }}</p>
        <ChangeTable
          :before="selected.created ? undefined : selected.before"
          :after="selected.fields"
          :left="'生效版本 V' + selected.base"
          :right="selected.status === '已通过' ? '已发布配置' : '申请内容'"
        />
        <p v-if="selected.comment" class="note">处理意见 · {{ selected.comment }}</p>
      </template>
      <el-form v-if="['plan', 'account', 'fund'].includes(dialog)" label-position="top" class="change-form">
        <el-form-item label="变更说明"
          ><el-input v-model="comment" maxlength="300" placeholder="可选，说明本次调整的原因"
        /></el-form-item>
      </el-form>
      <div class="note" v-if="restoreFrom && ['account', 'plan'].includes(dialog)">
        将以 V{{ restoreFrom }} 为基础生成新版本，审批通过前不改变当前配置。
      </div>
      <div v-if="dialog === 'reset'">还原示例会清除本次演示新建的订单、方案和审批记录。</div>
      <template #footer>
        <div class="line footer-buttons">
          <el-button @click="dialog = ''">{{ ['order', 'review'].includes(dialog) ? '关闭' : '取消' }}</el-button>
          <template v-if="['account', 'plan', 'fund'].includes(dialog)">
            <el-button v-if="dialog !== 'fund'" @click="save(true)">保存草稿</el-button>
            <el-button type="primary" @click="save(false)">提交审批</el-button>
          </template>
          <el-button
            v-if="dialog === 'review' && selected.status === '草稿'"
            type="primary"
            @click="editDraft(selected)"
            >编辑草稿</el-button
          >
          <template v-if="dialog === 'try'">
            <el-button @click="editRule(0, req.authId, req.apiId)">调整定价</el-button>
            <el-button type="primary" :disabled="req.date !== today" @click="orderDetail(place(state, req))">{{
              trial.blocked ? '模拟拦截' : '确认下单'
            }}</el-button>
          </template>
          <template v-if="dialog === 'order' || dialog === 'retry'">
            <template v-if="recheck.blocked">
              <el-button v-if="recheck.reason.includes('余额不足')" @click="resumeAfterApproval('fund')"
                >充值</el-button
              >
              <el-button v-if="exhausted" @click="resumeAfterApproval('quota')">提额</el-button>
            </template>
            <template v-if="dialog === 'order'">
              <el-button @click="compare(selected.apiId)">同接口比价</el-button>
              <el-button @click="showOrders(selected.authId, selected.apiId)">明细</el-button>
              <el-button v-if="selected.origin || hasOtherCalls" @click="showRequests(selected)">同单</el-button>
              <el-button type="primary" @click="retry(selected)">重查</el-button>
            </template>
            <el-button v-else type="primary" :disabled="trial.blocked" @click="invokeAgain()">确认</el-button>
          </template>
          <el-button v-if="dialog === 'reset'" type="primary" @click="restore">确认</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>
<script setup>
import { computed, ref, nextTick, watchEffect } from 'vue'
import { ElMessage } from 'element-plus'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import RecipientField from './RecipientField.vue'
import { recipientError } from './recipients.mjs'
import BillEmail from './BillEmail.vue'
import FrequencyPicker from './FrequencyPicker.vue'
import { parseFreq, rollup, billFrequency, orderBillNo, inOrderRange } from './periods.mjs'
import ApprovalList from '@/views/approval/ApprovalList.vue'
import { connectWorkspace } from './governance.js'
import LayoutSidebar from '@/layout/components/LayoutSidebar.vue'
import { DEFAULT_THEME_CONFIG } from '@/theme/themeConfig'
import { applyTheme } from '@/theme/themeRuntime'
import DataGrid from './DataGrid.vue'
import PlanEditor from './PlanEditor.vue'
import StrategyWorkspace from './StrategyWorkspace.vue'
import BillingHistory from './BillingHistory.vue'
import ChangeTable from './ChangeTable.vue'
import QuoteDetail from './QuoteDetail.vue'
import {
  demo,
  canReadResult,
  requestOf,
  apis,
  projects,
  scopes,
  byId,
  amount,
  money,
  pricingTypes,
  standards,
  settlements,
  identityTypes,
  items,
  fullName,
  pricedTiers,
  rangeLabel,
  discountLabel,
  period,
  today,
  people,
  usage,
  metrics,
  apiName,
  copy,
  quote,
  place,
  submit,
  allowedPlan,
  fundPlans,
  freshPlan,
  validatePlan,
  freshRule,
  cancelRequest,
  resourceKey,
  ruleKey,
  ruleName,
  match,
  pricingLabel,
  priceError,
} from './model.mjs'

const state = ref(demo())
const frequency = ref(parseFreq('MS')),
  emailDialog = ref(null),
  accountRecipients = ref(null),
  occurRange = ref(null)
const width = ref(window.innerWidth < 1200 ? 64 : 220)
const dark = ref(false)
watchEffect(() => applyTheme({ ...DEFAULT_THEME_CONFIG, colorScheme: dark.value ? 'DARK' : 'LIGHT' }))
const menus = [
  { index: '/billing', label: '账单管理', icon: 'Wallet' },
  { index: '/approval', label: '审批管理', icon: 'Stamp' },
]
const page = ref('pricing')
const billing = ['pricing', 'plans', 'rules', 'funds', 'orders', 'summary']
const active = computed(() => (page.value === 'reviews' ? '/approval' : '/billing'))
const labels = {
  pricing: '账户定价',
  plans: '计价方案',
  rules: '调用策略',
  funds: '资金流水',
  summary: '计费汇总',
  orders: '计费明细',
  reviews: '审批管理',
}
const dismissed = ref({})
const intro = {
  pricing: '选择项目与规则，比较各账户下一笔查得且满足接口计费条件时的费用。后付费接口无需充值。',
  plans: '一个方案可绑定多个账户。改价后，历史订单保留下单时的价格。',
  rules: '按优先级选用一个价格，同时校验各级调用限制。',
  funds: '查看预充值与订单扣费，按账户核对余额。',
  summary: '选择账单周期即可汇总。点击“明细”查看该账期的查询记录，发送前可预览账单。',
  orders: '发生时间包含开始时刻，不含结束时刻。拦截不计成本，重查按本次查询结果计费。',
}
const hints = {
  pricing: '账户或方案编号',
  plans: '方案编码或名称',
  rules: '策略编码或名称',
  funds: '流水号、订单号或凭证号',
  orders: '订单号、请求号、拦截号或账单号',
  summary: '账单号或订单号',
  reviews: '审批单号或编码',
}
const filterOptions = {
  pricing: ['正常', '余额预警', '额度预警', '已拦截'],
  plans: Object.values(pricingTypes),
  orders: ['已扣费', '待结算', '免费', '未计费', '已拦截'],
  reviews: ['待审批', '已通过', '已驳回'],
}
// 沿用正式计费明细、汇总和规则列表的默认字段顺序。保留独立的列键供字段面板排序。
const accountCols = [
  ['accountCode', '鉴权编码', 102],
  ['accountName', '鉴权名称', 109],
]
const apiCols = [
  ['apiCode', '规则编码', 82],
  ['apiName', '规则名称', 92],
]
const billCols = [
  ['itemCode', '计费编码', 84],
  ['itemName', '计费名称', 107],
]
const payCol = ['payment', '结算方式', 81]
const projectCols = [
  ['projectCode', '项目编码', 80],
  ['projectName', '项目名称', 90],
]
const planCols = [
  ['planCode', '方案编码', 80],
  ['planName', '方案名称', 99],
  ['version', '方案版本', 80, 'center'],
]
const standardCol = ['condition', '计费标准', 125]
const policyCols = [
  ['policyCode', '策略编码', 84],
  ['policyName', '策略名称', 115],
]
const counts = [
  ['calls', '查询次数', 80, 'right'],
  ['paid', '计费次数', 80, 'right'],
  ['people', '查询人数', 80, 'right'],
]
const statusCol = ['status', '状态', 90, 'center']
const scopeCol = ['scopeName', '作用范围', 99, 'center']
const reviewCol = ['approvalStatus', '审批状态', 102, 'center']
const columns = {
  pricing: [
    scopeCol,
    ...projectCols,
    ...accountCols,
    ...billCols,
    ...apiCols,
    ...planCols,
    ...policyCols,
    standardCol,
    ['reason', '定价依据', 133],
    payCol,
    ...counts,
    ['balance', '账户余额', 103, 'right'],
    ['next', '下一笔费用', 97, 'right'],
    ['status', '服务状态', 88, 'center'],
    ['resourceVersion', '授权版本', 97],
    reviewCol,
    ['actions', '操作', 321],
  ],
  plans: [
    scopeCol,
    ...projectCols,
    ...planCols,
    ['kind', '计价方式', 110],
    standardCol,
    ['prices', '价格（元 / 笔）', 255],
    ['discount', '折扣设置', 230],
    ['count', '绑定策略', 90, 'center'],
    reviewCol,
    ['actions', '操作', 259],
  ],
  rules: [
    scopeCol,
    ...projectCols,
    ...policyCols,
    ...accountCols,
    ...apiCols,
    ...planCols,
    ['priceRule', '账户定价', 137],
    payCol,
    ['calls', '月查询上限', 99, 'right'],
    ['paid', '月计费上限', 99, 'right'],
    ['people', '月人数上限', 99, 'right'],
    ['window', '可调用日期', 200],
    statusCol,
    ['resourceVersion', '策略版本', 97],
    reviewCol,
    ['actions', '操作', 180],
  ],
  orders: [
    ['time', '发生时间', 156],
    ...projectCols,
    ...accountCols,
    ...billCols,
    ...apiCols,
    ...planCols,
    ...policyCols,
    standardCol,
    ['source', '定价来源', 105],
    ['ruleVersion', '执行版本', 90],
    ['trace', '关联 ID', 147],
    ['authType', '鉴权方式', 104],
    ['outcome', '执行情况', 93],
    ['reason', '计费依据', 148],
    ['requestNo', '请求编号', 102],
    ['id', '订单号 / 拦截号', 142],
    ['billNo', '账单编号', 169],
    payCol,
    ['rate', '合同单价', 96, 'right'],
    ['charge', '金额', 95, 'right'],
    statusCol,
    ['actions', '操作', 136],
  ],
  funds: [
    ['date', '入账日期', 115],
    ...projectCols,
    ...accountCols,
    ['wallet', '资金归属', 103],
    ...planCols,
    ...apiCols,
    ['id', '流水号', 104],
    ['type', '业务类型', 109],
    ['voucher', '收款凭证号', 151],
    ['orderId', '订单号', 146],
    ['change', '变动金额', 117, 'right'],
    ['balance', '余额', 110, 'right'],
    ['actions', '操作', 123],
  ],
  summary: [
    ['start', '账期开始', 157],
    ['until', '账期结束（不含）', 160],
    ['freq', '频率', 82],
    ...projectCols,
    ...accountCols,
    ...billCols,
    ...apiCols,
    ['billNo', '账单编号', 169],
    payCol,
    ...counts,
    ['hits', '查得次数', 90, 'right'],
    ['charge', '账单费用', 105, 'right'],
    ['delivery', '发送状态', 105],
    ['actions', '操作', 151],
  ],
}
const planScope = ref('')
const projectId = ref(0),
  apiId = ref(41),
  itemId = ref(0),
  authId = ref(0),
  planId = ref(0),
  policyKey = ref(''),
  standard = ref(''),
  settleFilter = ref(''),
  filter = ref(''),
  gridKey = ref(1)
const keyword = ref('')
const billFreq = computed(() => (page.value === 'orders' ? billFrequency(keyword.value) : null))
function clearBillNumber() {
  if (billFreq.value) keyword.value = ''
}
const business = computed(() => !['reviews', 'funds'].includes(page.value))
const apiOptions = computed(() => apis.filter((a) => !projectId.value || a.projectId === projectId.value))
const itemOptions = computed(() =>
  items.filter((b) => apiOptions.value.some((a) => (!apiId.value || apiId.value === a.id) && b.id === a.billingId))
)
const currentApi = computed(
  () =>
    byId(apis, apiId.value) || apiOptions.value.find((a) => a.billingId === itemId.value) || apiOptions.value[0]
)
const selectedApis = computed(() =>
  apiOptions.value.filter(
    (a) => (!apiId.value || apiId.value === a.id) && (!itemId.value || a.billingId === itemId.value)
  )
)
const scoped = (r) =>
  (!authId.value || r.authId === null || r.authId === authId.value) &&
  selectedApis.value.some((api) => match(r, { id: r.authId }, api))
const policyOptions = computed(() => state.value.rules.filter(scoped))
const planOptions = computed(() => {
  const s = state.value
  if (!(projectId.value || apiId.value || itemId.value || authId.value)) return s.plans
  if (page.value === 'plans' && !authId.value && !apiId.value && !itemId.value)
    return s.plans.filter((p) => allowedPlan(p, projectId.value))
  const ids = new Set(policyOptions.value.map((r) => r.planId))
  if (['orders', 'summary'].includes(page.value)) {
    for (const o of page.value === 'summary' ? s.hourly.values() : s.orders) if (single(o)) ids.add(o.plan?.id)
  }
  return s.plans.filter((p) => ids.has(p.id))
})
function resetHierarchy(parent) {
  clearBillNumber()
  if (parent === 'project') apiId.value = 0
  if (parent === 'project' || parent === 'api') itemId.value = 0
  if (!planOptions.value.some((p) => p.id === planId.value)) planId.value = 0
  if (!policyOptions.value.some((r) => ruleKey(r) === policyKey.value)) policyKey.value = ''
}
const pending = computed(() => state.value.reviews.filter((r) => r.status === '待审批').length)
const single = (o) =>
  (!authId.value || o.authId === authId.value) && selectedApis.value.some((a) => a.id === o.apiId)
const matchesOrder = (o) =>
  single(o) &&
  (!planId.value || planId.value === o.plan?.id) &&
  (!standard.value || o.plan?.standard === standard.value) &&
  (!policyKey.value || o.checks.some((r) => ruleKey(r) === policyKey.value)) &&
  (!settleFilter.value || o.prepaid === (settleFilter.value === 'prepaid'))
const ruleLimits = (r) =>
  Object.keys(metrics)
    .filter((k) => r[k] != null)
    .map((k) => metrics[k] + ' ' + r[k] + (k === 'people' ? '（' + identityTypes[r.personKey] + '）' : ''))
    .join('，') || '不限'
function identityCols(prefix, item) {
  return { [prefix + 'Name']: item?.name, [prefix + 'Code']: item?.code }
}
function planFields(plan) {
  return { ...identityCols('plan', plan), version: plan ? 'V' + plan.version : null }
}
function resourceCols(o) {
  return {
    ...identityCols('project', byId(projects, o.projectId)),
    ...identityCols('api', byId(apis, o.apiId)),
    ...identityCols('item', byId(items, o.billingId)),
  }
}
function dims(o) {
  return {
    ...resourceCols(o),
    ...identityCols('account', o),
    ...identityCols(
      'policy',
      o.checks?.find((c) => c.chosen)
    ),
    ...planFields(o.plan),
    source: o.source,
    payment: o.prepaid ? '预充值' : '后付费',
    condition: standards[o.plan?.standard],
  }
}
function historyInfo(kind, value) {
  const key = resourceKey(kind, value)
  const latest = state.value.reviews.find((r) => r.key === key)
  return {
    historyKind: kind,
    resourceVersion: 'V' + (value.version || 1),
    approvalId: latest?.id,
    approvalStatus: latest?.status,
  }
}
const rows = computed(() => {
  const s = state.value
  const data = []
  if (page.value === 'pricing') {
    for (const api of selectedApis.value)
      for (const a of s.accounts) {
        if (authId.value && authId.value !== a.id) continue
        const q = quote(s, { authId: a.id, apiId: api.id })
        if (!matchesOrder(q)) continue
        const u = q.used
        const status = q.blocked
          ? '已拦截'
          : q.prepaid && q.before <= a.warn
            ? '余额预警'
            : q.warnings.some((w) => w.includes('超限'))
              ? '额度预警'
              : '正常'
        data.push({
          ...a,
          ...dims(q),
          ...historyInfo('账户授权', a),
          scopeName: q.source,
          balance: q.before,
          ...u,
          apiId: api.id,
          key: a.id + '/' + api.id,
          q,
          reason: costLabel(q),
          status,
          search: [
            fullName(a),
            fullName(api),
            fullName(q.plan),
            q.policy,
            fullName(byId(items, api.billingId)),
          ].join(' '),
        })
      }
  } else if (page.value === 'plans') {
    for (const p of planOptions.value) {
      if (
        (planScope.value && planScope.value !== (p.projectId ? '项目级' : '全局')) ||
        (planId.value && p.id !== planId.value) ||
        (standard.value && p.standard !== standard.value)
      )
        continue
      data.push({
        ...p,
        ...planFields(p),
        ...resourceCols(p),
        scopeName: p.projectId ? '项目级' : '全局',
        ...historyInfo('计价方案', p),
        kind: pricingTypes[p.method],
        condition: standards[p.standard],
        rates: pricedTiers(p),
        discount: discountLabel(p),
        count: s.rules.filter((r) => r.planId === p.id).length,
        search: fullName(p),
      })
    }
  } else if (page.value === 'rules') {
    for (const r of [...policyOptions.value].sort((a, b) => a.scope - b.scope)) {
      const p = byId(s.plans, r.planId)
      if (
        (policyKey.value && ruleKey(r) !== policyKey.value) ||
        (planId.value && planId.value !== r.planId) ||
        (standard.value && p?.standard !== standard.value)
      )
        continue
      const target = ruleName(s, r)
      data.push({
        ...r,
        id: ruleKey(r),
        ...historyInfo('调用策略', r),
        ...identityCols('policy', r),
        ...identityCols('account', byId(s.accounts, r.authId)),
        ...resourceCols(r),
        ...planFields(p),
        scopeName: scopes[r.scope],
        priceRule: r.planId ? pricingLabel(r) : '—',
        payment: settlements[r.settlement],
        limits: ruleLimits(r),
        window: period(r.period),
        status: r.enabled ? (r.hard ? '启用' : '仅预警') : '停用',
        search: [target, fullName(p), fullName(r)].join(' '),
      })
    }
  } else if (page.value === 'funds') {
    for (const e of s.entries.filter(
      (e) => (!authId.value || e.authId === authId.value) && (!planId.value || e.plan?.id === planId.value)
    ))
      data.push({
        ...e,
        ...identityCols('account', e),
        approvalId: e.requestId,
        ...resourceCols(e),
        ...planFields(e.plan),
        wallet: e.specific ? '方案专款' : '账户通用',
        voucher: e.type === '充值入账' ? e.ref : null,
        orderId: e.type === '订单扣费' ? e.ref : null,
        change: (e.delta > 0 ? '+' : '') + money(e.delta),
        search: [e.id, e.ref, fullName(e), fullName(e.plan)].join(' '),
      })
  } else if (page.value === 'orders') {
    for (const o of s.orders) {
      if (!matchesOrder(o) || !inOrderRange(o, occurRange.value)) continue
      const billNo = orderBillNo(o, billFreq.value)
      data.push({
        ...o,
        ...dims(o),
        billNo,
        outcome: o.blocked ? '未发起' : !o.success ? '失败' : o.hit ? '查得' : '未查得',
        charge: money(o.fee),
        search: [o.id, o.trace, o.requestNo, billNo, fullName(o), fullName(o.plan), o.policy].join(' '),
      })
    }
  } else if (page.value === 'summary') {
    const fullCount =
      planId.value || standard.value || policyKey.value
        ? new Map(rollup(s.hourly, frequency.value, single).map((b) => [b.id, b.calls]))
        : null
    for (const b of rollup(s.hourly, frequency.value, matchesOrder)) {
      b.partial = Boolean(fullCount && fullCount.get(b.id) !== b.calls)
      const count = s.mail.filter((m) => m.id === b.billNo).length
      data.push({
        ...b,
        ...dims(b),
        delivery: count ? '已模拟 ' + count + ' 次' : '未发送',
        charge: money(b.total),
        search: [b.billNo, b.code, b.name, ...b.orderIds].join(' '),
      })
    }
  }
  return data.filter(
    (row) =>
      !filter.value ||
      (page.value === 'plans' ? row.kind : page.value === 'rules' ? row.scopeName : row.status) === filter.value
  )
})
function costLabel(q) {
  if (q.blocked) return q.reason.replace('账户默认', '账户').replace('调用次数超限', '调用超限')
  if (!q.fee) return q.reason
  if (q.priceMode !== 'list') return q.priceMode === 'custom' ? '专属单价' : q.pricing
  return q.reason
}
function priceRange(shown) {
  const values = shown.map((r) => r.q.fee).filter(Boolean)
  if (!values.length) return '暂无付费单'
  const low = Math.min(...values),
    high = Math.max(...values)
  return low === high ? money(low) : money(low) + ' – ' + money(high)
}
function total(shown) {
  if (page.value === 'orders') return usage(shown.filter((o) => !o.blocked))
  return shown.reduce(
    (acc, r) => ({ calls: acc.calls + r.calls, paid: acc.paid + r.paid, total: acc.total + r.total }),
    { calls: 0, paid: 0, total: 0 }
  )
}
function tag(status) {
  if (['已拦截', '已驳回', '停用'].includes(status)) return 'danger'
  if (['待结算', '余额预警', '额度预警', '待审批', '仅预警'].includes(status)) return 'warning'
  if (['正常', '已扣费', '启用', '已通过'].includes(status)) return 'success'
  return 'primary'
}
function clearFilters() {
  occurRange.value = null
  if (page.value === 'summary') frequency.value = parseFreq('MS')
  planScope.value = ''
  keyword.value = ''
  projectId.value = 0
  itemId.value = 0
  planId.value = 0
  standard.value = ''
  settleFilter.value = ''
  policyKey.value = ''
  apiId.value = page.value === 'pricing' ? 41 : 0
  authId.value = 0
  filter.value = ''
}
// 从明细切回汇总时恢复上次查询，避免重新选择周期和筛选条件。
let summaryFilters = null
function go(key) {
  if (key === page.value && !dialog.value) return
  dialog.value = ''
  page.value = key
  clearFilters()
  if (key === 'summary' && summaryFilters) {
    const saved = summaryFilters
    projectId.value = saved.projectId
    apiId.value = saved.apiId
    itemId.value = saved.itemId
    authId.value = saved.authId
    planId.value = saved.planId
    policyKey.value = saved.policyKey
    standard.value = saved.standard
    settleFilter.value = saved.settleFilter
    frequency.value = saved.frequency
    keyword.value = saved.keyword
  }
  summaryFilters = null
  gridKey.value++
}
let previousPage = 'pricing'
function navigate(path) {
  if (dialog.value === 'rule') dialog.value = ''
  if (path === '/approval') {
    if (page.value !== 'reviews') previousPage = page.value
    page.value = 'reviews'
    dialog.value = ''
  } else go('pricing')
}
function showOrders(id, api) {
  go('orders')
  authId.value = id
  apiId.value = api
}
function showSummaryOrders(row) {
  summaryFilters = {
    projectId: projectId.value,
    apiId: apiId.value,
    itemId: itemId.value,
    authId: authId.value,
    planId: planId.value,
    policyKey: policyKey.value,
    standard: standard.value,
    settleFilter: settleFilter.value,
    frequency: frequency.value,
    keyword: keyword.value,
  }
  // 保留筛选中的方案、策略和计费标准。其余条件直接取所选账单的真实维度。
  projectId.value = row.projectId
  authId.value = row.authId
  apiId.value = row.apiId
  itemId.value = row.billingId
  settleFilter.value = row.prepaid ? 'prepaid' : 'postpaid'
  occurRange.value = [row.start, row.until]
  keyword.value = row.billNo
  filter.value = ''
  page.value = 'orders'
  gridKey.value++
}
function compare(api) {
  go('pricing')
  apiId.value = api
}
function restore() {
  summaryFilters = null
  frequency.value = parseFreq('MS')
  state.value = demo()
  go('pricing')
}
const titles = {
  try: '模拟下单与试算',
  retry: '原请求再次调用',
  order: '订单详情',
  rule: '定价与调用限制',
  account: '账户授权与预警',
  fund: '登记预充值',
  review: '审批详情',
  plan: '计价方案',
  reset: '还原初始数据',
}
const dialog = ref(''),
  selected = ref(null),
  form = ref({}),
  req = ref({}),
  pick = ref({})
const visible = computed({
  get: () => !!dialog.value && dialog.value !== 'rule',
  set: (v) => {
    if (!v) dialog.value = ''
  },
})
const account = computed(() => byId(state.value.accounts, form.value.authId))
const targetBalance = computed(() =>
  form.value.specific ? account.value.pockets[form.value.planId] || 0 : account.value.balance
)
const trial = computed(() => quote(state.value, req.value))
const subject = computed(() => people.find((p) => p.name === req.value.person))
const result = computed({
  get: () => (!req.value.success ? 'failed' : req.value.hit ? 'hit' : 'miss'),
  set: (value) => {
    req.value.success = value !== 'failed'
    req.value.hit = value === 'hit'
    req.value.apiCharged = req.value.success
  },
})
function tryOrder(
  id,
  api = currentApi.value.id,
  person = people[0].name,
  success = true,
  hit = true,
  apiCharged = true
) {
  req.value = { authId: id, apiId: api, person, success, hit, apiCharged, date: today }
  dialog.value = 'try'
}
const hasOtherCalls = computed(() =>
  state.value.orders.some(
    (o) =>
      o.authId === selected.value.authId && o.requestNo === selected.value.requestNo && o.id !== selected.value.id
  )
)
function showRequests(o) {
  showOrders(o.authId, o.apiId)
  keyword.value = o.requestNo
}
const recheck = computed(() => quote(state.value, requestOf(selected.value)))
const exhausted = computed(() => recheck.value.checks.find((r) => r.exhausted))
const liveRule = (r) => state.value.rules.find((x) => ruleKey(x) === ruleKey(r))
const resumeId = ref(null)
function resumeAfterApproval(kind) {
  const o = selected.value
  if (kind === 'fund') fund(o.authId)
  else openRule(liveRule(exhausted.value))
  resumeId.value = o.id
}
function invokeAgain() {
  if (dialog.value !== 'retry') return
  try {
    orderDetail(place(state.value, req.value))
  } catch (error) {
    ElMessage.warning(error.message)
  }
}
function retry(o) {
  selected.value = byId(state.value.orders, o.id)
  req.value = requestOf(selected.value)
  dialog.value = 'retry'
}
function orderDetail(o) {
  selected.value = byId(state.value.orders, o.id)
  dialog.value = 'order'
}
function fund(id) {
  startChange()
  form.value = { authId: id, specific: false, planId: null, sum: 500, ref: 'RC' + (state.value.seq + 1) }
  dialog.value = 'fund'
}
function accountSettings(a) {
  startChange()
  form.value = {
    authId: a.id,
    code: a.code,
    name: a.name,
    recipients: [...a.recipients],
    apiIds: [...a.apiIds],
    stop: a.stop,
    warning: a.warn / 1e6,
  }
  dialog.value = 'account'
}
const comment = ref(''),
  restoreFrom = ref(null),
  editingDraft = ref(null)
const approvalList = ref(null),
  historyPanel = ref(null)
const strategyTitle = ref('')
const edits = new Map()
function startChange() {
  comment.value = ''
  restoreFrom.value = null
  editingDraft.value = null
  resumeId.value = null
  edits.clear()
}
function ruleValue(r) {
  return copy(Object.fromEntries(Object.keys(freshRule(0, 0, apis[0])).map((k) => [k, r[k]])))
}
function selectTarget() {
  const p = pick.value
  const target = freshRule(p.scope, p.authId, byId(apis, p.apiId))
  if (dialog.value === 'rule') edits.set(ruleKey(form.value), { model: form.value, comment: comment.value })
  const cached = edits.get(ruleKey(target))
  const current = liveRule(target)
  form.value = cached?.model || ruleValue(current || target)
  comment.value = cached?.comment || ''
  if (p.planId && !cached) {
    if (form.value.planId !== p.planId) {
      form.value.priceMode = 'list'
      form.value.contractPrice = null
      form.value.percent = 90
    }
    form.value.planId = p.planId
  }
}
function selectScope(scope, planId, account = authId.value || 101, api = currentApi.value.id) {
  startChange()
  const project = byId(state.value.plans, planId)?.projectId || byId(apis, api).projectId
  const endpoint = byId(apis, api).projectId === project ? api : apis.find((a) => a.projectId === project).id
  pick.value = { scope, authId: account, apiId: endpoint, projectId: project, planId, locked: false }
  strategyTitle.value = planId
    ? '绑定计价方案 · ' + fullName(byId(state.value.plans, planId))
    : scope === 0
      ? '配置账户定价'
      : '配置调用策略'
  selectTarget()
  dialog.value = 'rule'
}
function editRule(scope, id, api = apiId.value) {
  selectScope(scope, null, id, api)
}
function openRule(r) {
  startChange()
  strategyTitle.value = '编辑调用策略'
  pick.value = { scope: r.scope, authId: r.authId, apiId: r.apiId, projectId: r.projectId, locked: true }
  form.value = ruleValue(r)
  dialog.value = 'rule'
}
async function showApproval(id) {
  const request = byId(state.value.reviews, id)
  if (!request) return
  navigate('/approval')
  await nextTick()
  const list = approvalList.value
  list.activeScope = 'ALL'
  list.filters.keyword = id
  list.search()
}
function loadSnapshot(kind, data) {
  startChange()
  const d = copy(data)
  if (kind === '计价方案') {
    d.version = (byId(state.value.plans, d.id)?.version || 0) + 1
    form.value = d
    dialog.value = 'plan'
  } else if (kind === '调用策略') {
    openRule(d)
  } else if (kind === '账户授权') {
    form.value = { ...d, warning: d.warn / 1e6 }
    dialog.value = 'account'
  }
}
function restoreVersion(kind, v) {
  loadSnapshot(kind, v.snapshot)
  restoreFrom.value = v.number
  comment.value = '恢复 V' + v.number
  if (dialog.value === 'rule') strategyTitle.value = '恢复调用策略 · V' + v.number
}
function editDraft(item) {
  page.value = previousPage
  loadSnapshot(item.kind, item.payload)
  editingDraft.value = item.id
  restoreFrom.value = item.restore
  comment.value = item.summary
  resumeId.value = item.resumeId || null
}

const impact = computed(() => {
  const r = form.value,
    s = state.value
  if (priceError(byId(s.plans, r.planId), r)) return ''
  const affected = s.accounts.filter((a) => apis.some((api) => match(r, a, api) && a.apiIds.includes(api.id)))
  if (r.scope !== 0) return '影响范围内有 ' + affected.length + ' 个已授权账户。'
  const next = quote({ ...s, rules: [...s.rules.filter((x) => ruleKey(x) !== ruleKey(r)), r] }, r)
  return '变更后下一笔查得' + (next.blocked ? '将被拦截，' + next.reason : '预计 ' + money(next.fee)) + '。'
})
function editPlan(row, duplicate = false) {
  startChange()
  const p = row ? copy(byId(state.value.plans, row.id)) : freshPlan()
  if (!row && projectId.value) p.projectId = projectId.value
  if (duplicate) {
    p.id = 0
    p.code = ''
    p.name += '（副本）'
    p.version = 1
  } else if (p.id) p.version++
  form.value = p
  dialog.value = 'plan'
}
function inspect(r) {
  selected.value = byId(state.value.reviews, r.id)
  dialog.value = 'review'
}
function save(asDraft = false) {
  const s = state.value,
    d = copy(form.value)
  let kind, label
  const collection = { plan: s.plans, rule: s.rules, account: s.accounts }[dialog.value]
  if (collection) {
    if (!d.code?.trim() || !d.name?.trim()) return ElMessage.warning('请填写编码和名称')
    const duplicate = collection.some(
      (x) =>
        x.code === d.code && (dialog.value === 'rule' ? ruleKey(x) !== ruleKey(d) : x.id !== (d.authId ?? d.id))
    )
    if (duplicate) return ElMessage.warning('编码已存在，请填写唯一编码')
  }
  if (dialog.value === 'plan') {
    if (d.method !== 'tiered') d.tiers = [{ end: null, price: d.tiers[0].price }]
    if (d.method !== 'period') d.stages = []
    const error = validatePlan(d)
    if (error) return ElMessage.warning(error)
    if (d.id && s.rules.some((r) => r.planId === d.id && !allowedPlan(d, r.projectId)))
      return ElMessage.warning('请先解除超出新项目范围的策略绑定')
    if (d.id && s.rules.some((r) => r.planId === d.id && priceError(d, r)))
      return ElMessage.warning('此价格将导致部分账户的折后单价小于 0.000001 元')
    if (s.plans.some((p) => p.name === d.name && p.id !== d.id && p.projectId === d.projectId))
      return ElMessage.warning('方案名称已存在')
    kind = '计价方案'
    label = fullName(d) + ' · V' + d.version
  } else if (dialog.value === 'rule') {
    kind = '调用策略'
    label = fullName(d) + ' · ' + scopes[d.scope] + ' · ' + ruleName(s, d)
    if (d.planId && !allowedPlan(byId(s.plans, d.planId), d.projectId))
      return ElMessage.warning('方案与项目不匹配')
    if (d.scope === 4 && !d.planId) return ElMessage.warning('项目标准须指定兜底方案')
    if (!d.planId) d.priceMode = 'list'
    const error = priceError(byId(s.plans, d.planId), d)
    if (error) return ElMessage.warning(error)
    for (const k of Object.keys(metrics)) d[k] ??= null
  } else if (dialog.value === 'account') {
    d.recipients = accountRecipients.value.commit()
    const invalid = recipientError(d.recipients, false)
    if (invalid) return ElMessage.warning(invalid)
    if (d.warning == null) return ElMessage.warning('请填写余额预警线')
    d.warn = amount(d.warning)
    kind = '账户授权'
    label = fullName(d) + ' · 授权 ' + d.apiIds.length + ' 个接口'
  } else {
    if (d.specific && !d.planId) return ElMessage.warning('请选择专用计价方案')
    d.projectId = byId(s.plans, d.planId)?.projectId || 0
    if (!(d.sum > 0) || !d.ref) return ElMessage.warning('请填写有效金额及收款凭证号')
    if (
      s.entries.some((e) => e.ref === d.ref) ||
      s.reviews.some((r) => r.kind === '充值' && r.status === '待审批' && r.payload.ref === d.ref)
    )
      return ElMessage.warning('收款凭证号已使用')
    kind = '充值'
    label = fullName(account.value) + ' · ' + money(amount(d.sum))
  }
  const key = resourceKey(kind, d)
  if (kind !== '充值' && s.reviews.some((r) => r.key === key && r.status === '待审批'))
    return ElMessage.warning('该配置已有待审批申请，请先在审批管理中处理')
  const item = submit(s, kind, d, label, { draft: asDraft, comment: comment.value, restore: restoreFrom.value })
  if (editingDraft.value) {
    const old = byId(s.reviews, editingDraft.value)
    if (old?.status === '草稿') cancelRequest(s, old, '由 ' + item.id + ' 接续编辑')
  }
  if (resumeId.value && ['fund', 'rule'].includes(dialog.value)) item.resumeId = resumeId.value
  resumeId.value = null
  dialog.value = ''
  ElMessage.success((asDraft ? '草稿已保存，可到审批管理继续处理 · ' : '已提交至审批管理 · ') + item.id)
}
connectWorkspace({
  state: () => state.value,
  open: (id) => inspect({ id }),
  done: (item) => {
    if (page.value !== 'reviews') return
    page.value = previousPage
    if (item.status === '已通过' && item.resumeId) retry(byId(state.value.orders, item.resumeId))
  },
})
</script>
