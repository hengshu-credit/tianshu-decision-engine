<template>
  <div class="uiue-list-page system-settings-page" :aria-busy="loading || tabLoading">
    <dismissible-guidance guide-id="system.intro" label="系统设置说明">
      此处为全局配置，统一管理系统品牌、通知邮箱、账户访问与对外结果码。
    </dismissible-guidance>
    <el-alert v-if="tabError" :title="tabError" type="error" :closable="false" show-icon><el-button @click="refreshTab()">重新加载</el-button></el-alert>
    <el-tabs v-model="tab" :before-leave="beforeTabLeave" @tab-change="refreshTab" class="system-settings-tabs">
      <el-tab-pane label="基本信息" name="brand">
        <div v-if="form.brand" class="brand-columns">
          <el-form label-position="top" :disabled="!canEdit || saving || configurationUnavailable">
            <el-form-item label="系统名称" required><el-input v-model="form.brand.systemName" maxlength="40" show-word-limit /></el-form-item>
            <el-form-item label="系统副标题"><el-input v-model="form.brand.subtitle" maxlength="100" /><small>留空时隐藏副标题。</small></el-form-item>
            <el-form-item v-for="field in brandImageFields" :key="field.id" :label="field.label">
              <div class="brand-image-editor">
                <div class="brand-image-input">
                  <el-input :model-value="form.brand[field.url]" :aria-label="field.label + '图片地址'" clearable placeholder="输入图片地址，或上传图片" @update:model-value="value => setAssetUrl(field, value)" />
                  <el-upload :auto-upload="false" :show-file-list="false" :accept="imageAccept" :on-change="file => selectAsset(file, field.id)" :disabled="!canEdit || saving || configurationUnavailable"><el-button :disabled="!canEdit || saving || configurationUnavailable">上传图片</el-button></el-upload>
                </div>
                <div class="brand-upload"><img :src="field.id === 'logoId' ? logoPreview : faviconPreview" :alt="field.label" /><span v-if="form.brand[field.id]">已上传图片</span><el-button link :disabled="!canEdit || saving || configurationUnavailable" @click="restoreAsset(field.id)">{{ field.id === 'logoId' ? '恢复默认' : '使用系统 Logo' }}</el-button></div>
                <small>{{ field.id === 'faviconId' ? '未单独设置时自动使用系统 Logo。' : '支持 JPG、PNG、SVG、GIF、WebP、BMP、ICO；上传最大 1 MB，宽高不超过 2048 像素。' }}</small>
              </div>
            </el-form-item>
          </el-form>
          <div class="brand-preview">
            <small>导航标题与副标题 · 保存后生效</small>
            <div class="brand-nav-preview"><navigation-brand :brand="previewBrand" /></div>
            <div class="brand-browser-preview"><img :src="faviconPreview" alt="浏览器图标预览" /><span>系统配置 · {{ form.brand.systemName }}</span></div>
            <small>登录页 · 使用实际页面样式</small>
            <login-page preview :preview-brand="previewBrand" />
          </div>
        </div>
        <font-settings v-if="form.brand" v-model="form.brand.font" :active="tab === 'brand' && dirty" :disabled="!canEdit || saving || configurationUnavailable" @busy="fontBusy = $event" @valid="fontValid = $event" />
        <watermark-settings v-if="form.brand" v-model="form.brand" :disabled="!canEdit || saving || configurationUnavailable" />
      </el-tab-pane>
      <el-tab-pane lazy label="通知邮箱" name="mail">
        <el-alert v-if="managed.mail" title="通知邮箱由部署环境覆盖，请先移除环境覆盖再通过页面维护。" type="info" :closable="false" />
        <div v-if="form.mail" class="mail-columns">
          <el-form label-position="top" :disabled="!writable">
            <el-form-item label="通知邮箱" required><el-input v-model="form.mail.email" type="email" /><small>所有通知统一由此邮箱发送，同时作为 SMTP 登录账号。</small></el-form-item>
            <el-form-item label="SMTP 服务器" required><el-input v-model="form.mail.host" /></el-form-item>
            <div class="settings-pair"><el-form-item label="端口" required><el-input-number v-model="form.mail.port" :min="1" :max="65535" controls-position="right" /></el-form-item><el-form-item label="连接加密"><el-select v-model="form.mail.encryption"><el-option label="STARTTLS" value="STARTTLS" /><el-option label="SSL / TLS" value="TLS" /></el-select></el-form-item></div>
            <el-form-item label="邮箱授权码 / SMTP 密码"><el-input v-model="mailPassword" type="password" show-password autocomplete="new-password" :placeholder="mailPasswordConfigured ? '已设置，留空保留' : '请输入邮箱授权码'" /><small>填写替换，留空保留；授权码不在浏览器持久保存。</small></el-form-item>
            <el-button :disabled="!canTestMail" @click="openMailTest">发送测试邮件</el-button><small v-if="mailResult" role="status">{{ mailResult }}</small>
          </el-form>
          <div class="mail-preview">
            <div class="mail-preview-heading">
              <small>邮件效果预览</small>
              <el-select v-model="mailTemplate" size="small" aria-label="邮件预览类型">
                <el-option label="密码重置" value="reset" />
                <el-option label="注册验证" value="verify" />
                <el-option label="系统通知" value="notice" />
                <el-option label="数据账单" value="billing" />
              </el-select>
            </div>
            <article class="mail-letter">
              <header><strong>{{ mailPreview.title }}</strong><div class="mail-brand"><img :src="brand.logoUrl" :alt="brand.systemName" /><div><b>{{ brand.systemName }}</b><small>{{ brand.subtitle }}</small></div></div></header>
              <p>尊敬的{{ mailPreview.recipient || '用户' }}：</p>
              <p>{{ mailPreview.text }}</p>
              <template v-if="mailTemplate === 'billing'">
                <h3 class="bill-heading">CNY 账单</h3>
                <div class="bill-scroll" role="region" aria-label="账单明细" tabindex="0">
                  <table>
                    <thead><tr><th v-for="label in ['月份', '产品', '请求次数', '调用次数', '计费次数', '计费单价', '账单费用']" :key="label" scope="col">{{ label }}</th></tr></thead>
                    <tbody>
                      <tr class="bill-total"><th scope="row">本期合计</th><td>—</td><td>1500</td><td>1520</td><td>1450</td><td>—</td><td>364.50</td></tr>
                      <tr class="bill-month"><th scope="row">2026-10</th><td>月度合计</td><td>1500</td><td>1520</td><td>1450</td><td>—</td><td>364.50</td></tr>
                      <tr><th scope="row">2026-10</th><td>身份核验</td><td>1000</td><td>1010</td><td>960</td><td>0.15</td><td>144.00</td></tr>
                      <tr><th scope="row">2026-10</th><td>企业查询</td><td>500</td><td>510</td><td>490</td><td>0.45</td><td>220.50</td></tr>
                    </tbody>
                  </table>
                </div>
                <p class="mail-note">请求次数按各产品的日汇总累加。</p>
              </template>
              <div v-if="mailPreview.highlight" class="mail-highlight">{{ mailPreview.highlight }}</div>
              <span v-if="mailPreview.action" class="preview-button">{{ mailPreview.action }}</span>
              <p v-if="mailPreview.action" class="mail-note">若非您本人操作，请忽略此邮件。请勿转发验证或重置链接。</p>
              <footer>
                <p>如有任何问题，欢迎随时沟通。</p>
                <div class="mail-signature">
                  <p>顺颂商祺！</p>
                  <a href="mailto:hscredit@hengshucredit.com">hscredit@hengshucredit.com</a><br>
                  <span>上海衡枢真信科技有限公司</span>
                </div>
                <div class="mail-brand-line">
                  <span>HENGSHU CREDIT · 鉴真伪，斟信用，衡风险，枢定策</span>
                  <a href="https://www.hengshucredit.com" target="_blank" rel="noopener noreferrer">www.hengshucredit.com</a>
                </div>
              </footer>
            </article>
          </div>
        </div>
      </el-tab-pane>
      <el-tab-pane lazy label="登录与安全" name="access">
        <el-alert v-if="managed.access" title="注册和密码找回配置由部署环境管理。单点登录仍可在此配置。" type="info" :closable="false" />
        <el-form v-if="form.access" label-position="top" class="access-form" :disabled="!writable">
          <el-form-item label="单点登录">
            <el-switch v-model="form.access.singleSessionEnabled" aria-label="单点登录" />
            <small>开启后，每个账号仅保留最近一次登录。其他浏览器或设备需重新登录。</small>
          </el-form-item>
          <el-form-item label="允许新用户注册"><el-switch v-model="form.access.registrationEnabled" :disabled="managed.access" /><small>验证邮箱后激活，由管理员分配业务权限。</small></el-form-item>
          <el-form-item label="允许通过邮箱找回密码"><el-switch v-model="form.access.passwordRecoveryEnabled" :disabled="managed.access" /></el-form-item>
          <el-form-item label="控制台访问地址"><el-input v-model="form.access.baseUrl" :disabled="managed.access" placeholder="https://engine.example.com" /><small>用于注册验证和密码重置邮件中的链接。</small></el-form-item>
          <div class="settings-pair"><el-form-item label="注册验证有效期（分钟）"><el-input-number v-model="form.access.verificationTtlMinutes" :disabled="managed.access" :min="5" :max="1440" /></el-form-item><el-form-item label="密码重置有效期（分钟）"><el-input-number v-model="form.access.passwordResetTtlMinutes" :disabled="managed.access" :min="5" :max="1440" /></el-form-item></div>
          <dismissible-guidance guide-id="system.recovery" label="恢复码说明">
            超级管理员的服务器一次性恢复码不受邮箱设置影响。
          </dismissible-guidance>
        </el-form>
      </el-tab-pane>
      <el-tab-pane lazy label="对外结果码" name="codes">
        <template v-if="form.codes">
          <dismissible-guidance guide-id="system.result-codes" label="对外结果码说明">
            一个对外 code 可对应多个系统码。只转换对外 code 和描述，内部成功/失败、HTTP 状态与重试语义保持不变。
          </dismissible-guidance>
          <div class="uiue-search-container uiue-filter-toolbar code-toolbar"><div class="code-filters"><el-input v-model="codeSearch" clearable placeholder="搜索系统码、对外 code 或描述" @input="codePage = 1" /><el-select popper-class="filter-select-options" v-model="codeGroup" clearable placeholder="全部分类" @change="codePage = 1"><el-option v-for="item in codeGroups" :key="item.value" :label="item.label" :title="item.label" :value="item.value" /></el-select></div><div class="code-actions"><span>启用对外映射</span><el-switch v-model="form.codes.enabled" :disabled="!writable" /></div></div>
          <el-table :data="visibleCodes" border size="small"><el-table-column prop="code" label="系统 code" width="110" /><el-table-column prop="message" label="系统描述" min-width="160" /><el-table-column label="对外 code" min-width="150"><template #default="{ row }"><el-input :model-value="mappingValue(row.code, 'code')" :placeholder="row.code" maxlength="64" :disabled="!writable" @update:model-value="value => changeMapping(row.code, 'code', value)" /></template></el-table-column><el-table-column label="对外描述" min-width="200"><template #default="{ row }"><el-input :model-value="mappingValue(row.code, 'message')" :placeholder="row.message" maxlength="120" :disabled="!writable" @update:model-value="value => changeMapping(row.code, 'message', value)" /></template></el-table-column><el-table-column label="操作" width="74"><template #default="{ row }"><el-button link :disabled="!writable || !form.codes.mappings[row.code]" @click="restoreMapping(row.code)">恢复</el-button></template></el-table-column></el-table>
          <el-pagination v-model:current-page="codePage" :page-size="tablePageSize" :total="filteredCodes.length" layout="total, prev, pager, next" />
          <small>留空沿用系统值；code 按字符串保存，保留前导零，允许多项系统码映射为同一个对外 code。</small>
          <div class="mapping-preview"><div><strong>返回效果预览</strong><el-select v-model="previewCode"><el-option v-for="row in catalog" :key="row.code" :label="`${row.code} · ${row.message}`" :value="row.code" /></el-select></div><div class="settings-pair"><section><small>系统默认</small><pre>{{ mappingPreview.original }}</pre></section><section><small>对外返回 · HTTP {{ mappingPreview.httpStatus }}</small><pre>{{ mappingPreview.external }}</pre></section></div></div>
        </template>
      </el-tab-pane>
      <el-tab-pane lazy v-if="canAudit" label="变更记录" name="history">
        <setting-history v-if="tab === 'history'" :records="history" @locate="locateSetting" />
        <el-pagination v-model:current-page="historyPage" :page-size="tablePageSize" :total="historyTotal"
                       layout="total, prev, pager, next" @current-change="loadHistory" />
      </el-tab-pane>
    </el-tabs>
    <div v-if="tab !== 'history'" class="settings-footer"><small>{{ draft ? draft.status === 'EDITING' ? '草稿已保存，尚未提交审批' : '审批处理中，已生效配置保持不变' : dirty ? '有未保存的修改' : '当前为已生效配置' }}</small><div><el-button :disabled="!dirty || saving || fontBusy || configurationUnavailable" @click="cancelChanges">取消修改</el-button><el-button v-if="tab !== 'brand'" :disabled="!writable || !dirty" :loading="saving" @click="saveDraft">保存草稿</el-button><el-button v-if="tab === 'brand'" type="primary" :disabled="!writable || !dirty || fontBusy || !fontValid" :loading="saving" @click="saveBrand">保存配置</el-button><el-button v-else type="primary" :disabled="!canSubmit || (!dirty && !draft) || (draft && draft.status !== 'EDITING')" :loading="saving" @click="submit">提交审批</el-button><el-button v-if="draft && hasApprovalView" @click="$router.push('/approval/' + draft.id)">查看审批</el-button></div></div>
    <el-dialog v-model="testDialog" title="发送测试邮件" width="460px" :close-on-click-modal="false"><el-form label-position="top"><el-form-item label="测试收件人" required><el-input v-model="testRecipient" type="email" placeholder="仅用于本次测试" /></el-form-item></el-form><p>将使用当前表单配置发送真实测试邮件。</p><template #footer><el-button :disabled="testing" @click="testDialog = false">取消</el-button><el-button type="primary" :loading="testing" @click="sendTest">发送测试邮件</el-button></template></el-dialog>
  </div>
</template>

<script>
import SettingHistory from './SettingHistory.vue'
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import { getSystemSettings, saveSystemBrand, uploadSystemAsset, testSystemMail, getSystemSettingsHistory } from '@/api/systemSettings'
import { createResourceDraft, saveGovernanceDraft, submitGovernanceRequest, getWorkspaceDraft } from '@/api/governance'
import { hasPermission } from '@/security/permissionState'
import NavigationBrand from '@/components/common/NavigationBrand.vue'
import LoginPage from '@/views/Login.vue'
import FontSettings from '@/views/system/FontSettings.vue'
import WatermarkSettings from '@/views/system/WatermarkSettings.vue'
import { BRAND_IMAGE_ACCEPT, prepareBrandImage } from '@/system/brandImageUpload'
import { systemBrand, resolveBrandImages, applySystemBrand, loadSystemBrand } from '@/system/systemBrand'
import { setWatermarkPreview } from '@/system/watermarkPreview'
import { parseMetadataResponse } from '@/utils/metadataResponse'

const clone = value => JSON.parse(JSON.stringify(value))
const groups = { brand: 1, mail: 2, access: 3, codes: 4 }

export default {
  mixins: [pageTabState('tab', vm => ['brand','mail','access','codes', ...(vm.canAudit ? ['history'] : [])])],
  name: 'SystemSettings',
  components: { SettingHistory, DismissibleGuidance, NavigationBrand, LoginPage, WatermarkSettings, FontSettings },
  data: () => ({ tablePageSize: DEFAULT_TABLE_PAGE_SIZE, fontBusy: false, fontValid: true, tabLoading: false, tabError: '', tabRequestId: 0, imageAccept: BRAND_IMAGE_ACCEPT, brandImageFields: [{ id: 'logoId', url: 'logoUrl', label: '系统 Logo' }, { id: 'faviconId', url: 'faviconUrl', label: '浏览器图标' }], tab: 'brand', form: {}, saved: {}, drafts: {}, effectiveAccess: {}, catalog: [], managed: {}, history: [], historyPage: 1, historyTotal: 0, brand: systemBrand, loading: false, saving: false, mailPassword: '', assetPreviews: {}, codeSearch: '', codeGroup: '', codePage: 1, previewCode: '000000', testDialog: false, testRecipient: '', testing: false, mailEvidence: null, mailGeneration: 0, mailTemplate: 'reset', codeGroups: [{ value: '0', label: '成功' }, { value: '1', label: '请求参数' }, { value: '2', label: '规则与模型' }, { value: '3', label: '身份与权限' }, { value: '4', label: '执行与限流' }, { value: '5', label: '资源与额度' }, { value: '6', label: '外部调用' }, { value: '7', label: '治理与发布' }, { value: '9', label: '系统异常' }] }),
  computed: {
    canEdit() { return hasPermission('system:edit') },
    canAudit() { return hasPermission('system:audit') },
    canTestMail() { return this.writable && hasPermission('system:mail-test') && !this.managed.mail },
    canSubmit() { return this.writable && hasPermission('system:submit') && hasPermission('approval:submit') },
    hasApprovalView() { return hasPermission('approval:view') },
    draft() { return this.drafts[this.tab] },
    configurationUnavailable() { return this.loading || this.tabLoading || Boolean(this.tabError) },
    writable() { return !this.configurationUnavailable && this.canEdit && (this.tab === 'access' || !this.managed[this.tab]) && (!this.draft || this.draft.status === 'EDITING') },
    dirty() { return this.tab !== 'history' && (JSON.stringify(this.form[this.tab]) !== JSON.stringify(this.saved[this.tab]) || (this.tab === 'mail' && Boolean(this.mailPassword))) },
    watermarkPreviewConfig() { return this.tab === 'brand' && this.canEdit && this.dirty ? this.form.brand : null },
    logoPreview() { return this.assetPreviews.logoId || resolveBrandImages(this.form.brand).logoUrl },
    faviconPreview() { return this.assetPreviews.faviconId || (this.form.brand?.faviconId || this.form.brand?.faviconUrl ? resolveBrandImages(this.form.brand).faviconUrl : this.logoPreview) },
    previewBrand() { return { ...this.form.brand, logoUrl: this.logoPreview, faviconUrl: this.faviconPreview } },
    mailResult() {
      const evidence = this.mailEvidence
      if (!evidence) return ''
      const result = evidence.generation === this.mailGeneration ? evidence.message : '邮件配置已变更，请重新测试。'
      return [evidence.time, evidence.recipient, result].join(' · ')
    },
    mailPasswordConfigured() { return Boolean(this.form.mail?._secretConfigured?.['/password']) },
    mailTestSettingsKey() {
      const config = this.form.mail || {}
      return JSON.stringify([config.email, config.host, config.port, config.encryption, config.configVersion,
        this.mailPasswordConfigured, this.drafts.mail?.snapshotDigest])
    },
    filteredCodes() { const q = this.codeSearch.trim().toLowerCase(); return this.catalog.filter(row => (!this.codeGroup || row.code.startsWith(this.codeGroup)) && (!q || [row.code, row.message, this.mappingValue(row.code, 'code'), this.mappingValue(row.code, 'message')].some(value => String(value).toLowerCase().includes(q)))) },
    visibleCodes() { return this.filteredCodes.slice((this.codePage - 1) * this.tablePageSize, this.codePage * this.tablePageSize) },
    mappingPreview() { const row = this.catalog.find(item => item.code === this.previewCode) || { code: '000000', message: '成功', httpStatus: 200 }; const original = { success: row.code === '000000', code: row.code, message: row.message }; const external = this.form.codes?.enabled ? { ...original, code: this.mappingValue(row.code, 'code') || row.code, message: this.mappingValue(row.code, 'message') || row.message } : original; return { original: JSON.stringify(original, null, 2), external: JSON.stringify(external, null, 2), httpStatus: row.httpStatus } },
    mailPreview() {
      return {
        reset: { title: '密码重置通知', text: '我们收到了您的密码重置请求，请点击下方按钮设置新密码。', highlight: `链接有效期：${this.effectiveAccess.passwordResetTtlMinutes || 30} 分钟`, action: '设置新密码' },
        verify: { title: '账户邮箱验证', text: '请验证您的邮箱以完成账户激活，之后由管理员为您分配业务权限。', highlight: `链接有效期：${this.effectiveAccess.verificationTtlMinutes || 30} 分钟`, action: '验证邮箱并激活' },
        notice: { title: '系统配置变更通知', recipient: '管理员', text: '系统配置已更新并生效，请登录控制台查看变更记录。' },
        billing: { title: '2026-10 数据服务账单', recipient: '示例项目团队', text: '您好！随信附上示例项目从 2026-10-01 到 2026-10-31 已汇总的数据服务账单，共 2 项产品，结算币种为 CNY。请核对下列费用，逐日明细见附件。' },
      }[this.mailTemplate]
    },
  },
  watch: {
    mailTestSettingsKey: { flush: 'sync', handler() { this.mailGeneration++ } },
    mailPassword: { flush: 'sync', handler() { this.mailGeneration++ } },
    watermarkPreviewConfig: { deep: true, immediate: true, handler(value) { setWatermarkPreview(value) } },
  },
  created() { this.load() },
  beforeUnmount() { this.tabRequestId++; setWatermarkPreview(null); this.mailPassword = ''; Object.values(this.assetPreviews).forEach(URL.revokeObjectURL) },
  async beforeRouteLeave() { return this.confirmLeave() },
  methods: {
    async load() {
      const requestId = ++this.tabRequestId
      this.loading = true; this.tabError = ''
      try {
        const { data } = await getSystemSettings()
        if (requestId !== this.tabRequestId) return
        this.effectiveAccess = clone(data.access)
        for (const group of Object.keys(groups)) this.form[group] = data[group]
        this.saved = clone(this.form); this.catalog = data.codeCatalog; this.managed = data.deploymentManaged || {}
      } catch (error) {
        if (requestId === this.tabRequestId) { this.tabError = error.message || '系统配置加载失败'; this.showError(error) }
        return
      } finally { if (requestId === this.tabRequestId) this.loading = false }
      if (requestId === this.tabRequestId) await this.refreshTab(this.tab)
    },
    refreshTab(tab = this.tab) {
      if (this.loading) return
      if (!this.form.brand) return this.load()
      return this.loadDraft(tab).catch(error => this.showError(error))
    },
    async loadDraft(tab) {
      const requestId = ++this.tabRequestId
      this.tabLoading = tab !== 'brand'; this.tabError = ''
      try {
        if (tab === 'brand') return
        if (tab === 'history') {
          if (!this.canAudit) return
          const response = await getSystemSettingsHistory({ pageNum: this.historyPage, pageSize: this.tablePageSize })
          if (requestId !== this.tabRequestId) return
          this.history = response.data?.records || []; this.historyTotal = response.data?.total || 0
          return
        }
        const [settings, workspace] = await Promise.all([
          getSystemSettings(),
          this.canEdit ? getWorkspaceDraft('SYSTEM_SETTING', groups[tab]) : null,
        ])
        const effective = settings.data
        const draft = workspace?.data
        if (requestId !== this.tabRequestId) return
        const state = (effective.states || []).find(item => Number(item.resourceId) === groups[tab])
        const snapshot = draft?.draftSnapshotJson ? parseMetadataResponse(draft.draftSnapshotJson) : effective[tab]
        this.effectiveAccess = clone(effective.access)
        this.managed = effective.deploymentManaged || {}
        if (tab === 'access' && snapshot.singleSessionEnabled === undefined) {
          snapshot.singleSessionEnabled = effective.access.singleSessionEnabled ?? false
        }
        this.form[tab] = snapshot; this.saved[tab] = clone(snapshot)
        this.drafts[tab] = draft?.draftSnapshotJson ? draft : state && ['EDITING', 'PENDING'].includes(state.requestStatus)
          ? { id: state.requestId, status: state.requestStatus === 'EDITING' && !state.owned ? 'LOCKED' : state.requestStatus } : null
      } catch (error) {
        if (requestId !== this.tabRequestId) return
        this.tabError = error.message || '系统配置加载失败'
        throw error
      } finally { if (requestId === this.tabRequestId) this.tabLoading = false }
    },
    async confirmLeave() { if (this.saving || this.testing || this.fontBusy) return false; if (!this.dirty) return true; try { await this.$confirm('当前配置尚未保存，是否放弃修改？', '未保存的修改'); this.cancelChanges(); return true } catch { return false } },
    beforeTabLeave() { return this.confirmLeave() },
    cancelChanges() { this.form[this.tab] = clone(this.saved[this.tab]); this.mailPassword = ''; if (this.tab === 'brand') { Object.values(this.assetPreviews).forEach(URL.revokeObjectURL); this.assetPreviews = {} } },
    loadHistory() { return this.refreshTab('history') },
    async locateSetting(tab, field = '') {
      if (this.tab !== 'history' || !this.canAudit || !Object.hasOwn(groups, tab)) return
      this.tab = tab
      await this.refreshTab(tab)
      if (this.tab !== tab || this.tabError) return
      const code = tab === 'codes' && field.match(/^(\d{6}) \/ /)?.[1]
      if (code) {
        this.codeGroup = ''
        this.codeSearch = code
        this.codePage = 1
      }
      await this.$nextTick()
      const pane = this.$el.querySelector('#pane-' + tab)
      if (!pane || this.tab !== tab) return
      // 只在当前页签内找可见表单。旧版字段更名或当前设置隐藏子项时，退回所属区域。
      const section = field.startsWith('页面水印 / ') ? pane.querySelector('.watermark-settings')
        : field.startsWith('引擎字体 / ') ? pane.querySelector('.font-settings') : null
      const label = field.split('（')[0].replace(/^(页面水印|引擎字体) \/ /, '')
      let target = Array.from((section || pane).querySelectorAll('.el-form-item__label'))
        .find(el => el.textContent.trim().split('（')[0] === label)?.closest('.el-form-item')
      if (code) {
        const row = Array.from(pane.querySelectorAll('.el-table__row')).find(el => el.cells[0]?.textContent.trim() === code)
        target = row?.cells[field.endsWith('对外描述') ? 3 : 2]
      } else if (tab === 'codes') target = pane.querySelector('.code-actions')
      if (section && !target) target = section.querySelector('header, h3')
      const location = target || pane
      location.scrollIntoView({ block: target ? 'center' : 'start', inline: 'nearest' })
      if (target) {
        target.animate([{ outline: '2px solid var(--el-color-primary)', outlineOffset: '4px' }, { outline: '2px solid transparent', outlineOffset: '4px' }], 2400)
      }
    },
    async selectAsset(file, field) {
      if (!this.canEdit || this.saving) return
      this.saving = true
      try {
        const image = await prepareBrandImage(file.raw)
        const response = await uploadSystemAsset(image)
        this.restoreAsset(field)
        this.assetPreviews[field] = URL.createObjectURL(image)
        this.form.brand[field] = response.data.id
      } catch (error) { this.showError(error) } finally { this.saving = false }
    },
    restoreAsset(field) { if (this.assetPreviews[field]) URL.revokeObjectURL(this.assetPreviews[field]); delete this.assetPreviews[field]; this.form.brand[field] = ''; this.form.brand[field.replace('Id', 'Url')] = '' },
    setAssetUrl(field, value) { this.restoreAsset(field.id); this.form.brand[field.url] = value },
    async saveBrand() { if (this.fontBusy || !this.fontValid) return; this.saving = true; try { const response = await saveSystemBrand(this.form.brand); applySystemBrand(response.data); Object.values(this.assetPreviews).forEach(URL.revokeObjectURL); this.assetPreviews = {}; await this.load(); this.$message.success('基本信息已保存并生效') } catch (error) { this.showError(error) } finally { this.saving = false } },
    draftPayload() { const value = clone(this.form[this.tab]); if (this.tab === 'mail' && this.mailPassword) value.password = this.mailPassword; return value },
    async persistDraft() { const value = this.draftPayload(); const response = this.draft?.status === 'EDITING' ? await saveGovernanceDraft(this.draft.id, { snapshotJson: JSON.stringify(value), expectedSnapshotDigest: this.draft.snapshotDigest, changeSummary: '修改系统配置' }) : await createResourceDraft('SYSTEM_SETTING', value, 'UPDATE', { changeSummary: '修改系统配置' }); this.drafts[this.tab] = response.data; this.mailPassword = ''; await this.loadDraft(this.tab); return this.drafts[this.tab] },
    async saveDraft() { this.saving = true; try { await this.persistDraft(); this.$message.success('草稿已保存，已生效配置保持不变') } catch (error) { this.showError(error) } finally { this.saving = false } },
    async submit() { this.saving = true; try { const draft = this.dirty || !this.draft ? await this.persistDraft() : this.draft; const response = await submitGovernanceRequest(draft.id, '提交系统配置审批', draft.snapshotDigest); this.drafts[this.tab] = response.data; this.$message.success('已提交审批，通过后生效'); loadSystemBrand(true) } catch (error) { this.showError(error) } finally { this.saving = false } },
    mappingValue(code, key) { return this.form.codes?.mappings?.[code]?.[key] || '' },
    changeMapping(code, key, value) { const mapping = { code: '', message: '', ...this.form.codes.mappings[code], [key]: value }; if (mapping.code || mapping.message) this.form.codes.mappings[code] = mapping; else delete this.form.codes.mappings[code]; this.previewCode = code },
    restoreMapping(code) { delete this.form.codes.mappings[code]; this.previewCode = code },
    openMailTest() { this.testRecipient = ''; this.testDialog = true },
    async sendTest() {
      if (this.testing) return
      if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(this.testRecipient)) { this.$message.warning('请输入有效的测试收件邮箱'); return }
      const evidence = { generation: this.mailGeneration, recipient: this.testRecipient, time: new Date().toLocaleString() }
      this.testing = true
      this.mailEvidence = { ...evidence, message: '正在发送测试邮件…' }
      try {
        const config = clone(this.form.mail)
        if (this.mailPassword) config.password = this.mailPassword
        await testSystemMail({ recipient: evidence.recipient, config, draftId: this.drafts.mail?.id, snapshotDigest: this.drafts.mail?.snapshotDigest })
        this.mailEvidence = { ...evidence, message: 'SMTP 服务已接受测试邮件，实际送达请查收邮箱。' }
        this.testDialog = false
        if (evidence.generation === this.mailGeneration) this.$message.success(this.mailResult)
      } catch (error) {
        this.mailEvidence = { ...evidence, message: '测试失败：' + (error.message || '未取得发送结果') }
        this.showError(error)
      } finally {
        this.testing = false
      }
    },
    showError(error) { if (!error?.requestErrorNotified) this.$message.error(error?.message || '系统配置操作失败') },
  },
}
</script>

<style scoped lang="scss">
.system-settings-page { gap: 16px; }
.system-settings-tabs { padding: 16px 24px; background: var(--tianshu-bg-surface); border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; }
.system-settings-page small { display: block; color: var(--tianshu-text-tertiary); font-size: 12px; line-height: 1.6; margin-top: 6px; }
.brand-columns, .mail-columns { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 32px; padding: 12px 0; }
.brand-upload { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; width: 100%; }
.brand-upload img { width: 56px; height: 56px; object-fit: contain; }
.preview-button { display: block; padding: 10px 16px; border-radius: 0; background: var(--tianshu-brand-background); color: var(--tianshu-brand-foreground); text-align: center; margin-top: 14px; }
.brand-columns { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); align-items: start; }
.brand-image-editor { width: 100%; }
.brand-image-input { display: flex; gap: 12px; width: 100%; margin-bottom: 12px; }
.brand-image-input .el-input { flex: 1; min-width: 0; }
.brand-preview { display: flex; flex-direction: column; gap: 12px; min-width: 0; }
.brand-nav-preview { background: var(--tianshu-sidebar-bg); color: var(--tianshu-sidebar-text); border-radius: 8px; overflow: hidden; }
.brand-browser-preview { display: flex; align-items: center; gap: 8px; padding: 10px 16px; background: var(--tianshu-bg-soft); border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; font-size: 12px; }
.brand-browser-preview img { width: 16px; height: 16px; object-fit: contain; }
.brand-browser-preview span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mail-brand img { width: 32px; height: 32px; object-fit: contain; }
.access-form { max-width: 720px; padding-top: 12px; }
.settings-pair { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; }
.settings-pair > * { min-width: 0; }
.mail-preview-heading { display: flex; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 12px; }
.mail-preview-heading .el-select { width: 140px; }
.mail-preview { min-width: 0; }
.bill-heading { margin: 16px 0 6px; font-size: inherit; }
.bill-scroll { overflow-x: auto; }
.bill-scroll table { min-width: 100%; border-collapse: collapse; white-space: nowrap; line-height: 1.5; }
.bill-scroll th, .bill-scroll td { padding: 5px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.bill-scroll thead { background: var(--el-color-primary); color: var(--tianshu-brand-foreground); }
.bill-scroll tbody th, .bill-scroll tbody td:first-of-type { text-align: left; }
.bill-scroll tbody th { font-weight: inherit; }
.bill-scroll td { text-align: right; font-variant-numeric: tabular-nums; }
.bill-total, .bill-month { font-weight: bold; }
.bill-total { background: var(--tianshu-primary-soft-bg); }
.bill-month { background: var(--tianshu-bg-soft); }
.mail-letter { border: 1px solid var(--tianshu-border-subtle); border-radius: 0; padding: 20px; font-size: 12px; line-height: 1.7; }
.mail-letter header { display: flex; justify-content: space-between; gap: 18px; align-items: center; border-bottom: 2px solid var(--el-color-primary); padding-bottom: 6px; }
.mail-letter header > strong { font-size: 15px; }
.mail-brand { display: flex; gap: 8px; align-items: center; font-size: 12px; }
.mail-brand small { font-size: 12px; margin: 0; }
.mail-highlight { padding: 10px; border-left: 3px solid var(--el-color-primary); background: var(--tianshu-primary-soft-bg); }
.mail-note { color: var(--tianshu-text-tertiary); font-size: 12px; }
.mail-signature { border-top: 2px solid var(--el-color-primary); padding: 0 0 18px; font-size: 12px; line-height: 1.7; }
.mail-brand-line { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 8px; border-top: 1px solid var(--tianshu-border-subtle); padding-top: 12px; font-size: 12px; color: var(--tianshu-text-tertiary); }
.mail-letter a { color: var(--el-color-primary); }
.code-toolbar { margin-top: 14px; gap: 16px; }
.code-filters, .code-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.code-actions { margin-left: auto; }
.code-filters .el-input { width: 290px; }.code-filters .el-select { width: 150px; }
.system-settings-page .el-pagination { margin: 16px 0; }
.mapping-preview { border-top: 1px solid var(--tianshu-border-subtle); margin-top: 20px; padding-top: 18px; }
.mapping-preview > div:first-child { display: flex; justify-content: space-between; gap: 16px; align-items: center; flex-wrap: wrap; }
.mapping-preview .el-select { width: 260px; }.mapping-preview pre { padding: 14px; background: var(--tianshu-bg-soft); border-radius: 6px; white-space: pre-wrap; overflow-wrap: anywhere; }
.settings-footer { display: flex; justify-content: space-between; gap: 16px; align-items: center; flex-wrap: wrap; padding: 12px 0; }
.settings-footer > div { display: flex; gap: 8px; flex-wrap: wrap; }.settings-footer .el-button + .el-button { margin-left: 0; }
@media (max-width: 820px) { .brand-columns, .mail-columns, .settings-pair { grid-template-columns: 1fr; }.system-settings-tabs { padding: 12px; }.mail-letter header { flex-wrap: wrap; }.code-filters, .code-filters .el-input, .code-filters .el-select { width: 100%; }.settings-footer > div { margin-left: auto; } }
</style>
