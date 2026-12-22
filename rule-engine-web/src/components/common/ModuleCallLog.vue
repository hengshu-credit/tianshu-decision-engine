<template>
  <section class="module-call-log management-table-region" :aria-label="title || profile.title">
    <div class="log-header">
      <div>{{ profile.subtitle }}</div>
      <div>仅展示本人及明确授权的调用记录。</div>
    </div>

    <div class="log-filter uiue-search-container uiue-filter-toolbar">
      <el-form :inline="true" size="small" @keyup.enter="handleQuery">
        <el-form-item v-if="moduleType === 'MODEL'" label="模型格式">
          <el-select v-model="query.modelFormat" clearable placeholder="全部格式" style="width: 140px" @change="handleQuery">
            <el-option label="PMML" value="PMML" /><el-option label="ONNX" value="ONNX" />
            <el-option label="Python 模型包" value="PYTHON_PACKAGE" />
          </el-select>
        </el-form-item>
        <el-form-item label="动作">
          <el-select
            popper-class="filter-select-options"
            v-model="query.actionType"
            clearable
            placeholder="全部"
            style="width: 160px"
          >
            <el-option
              v-for="item in actionOptions"
              :key="item.value"
              :label="item.label"
              :title="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="项目">
          <project-filter-select
            v-model:value="query.projectCode"
            field="projectCode"
            placeholder="全部项目"
            style="width: 170px"
          />
        </el-form-item>
        <el-form-item :label="profile.targetLabel">
          <remote-filter-select
            v-model:value="query.targetCode"
            :fetch-options="fetchTargetCodeOptions"
            option-label-key="targetCode"
            option-value-key="targetCode"
            allow-free-input
            placeholder="前缀筛选"
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="Trace ID">
          <el-input
            v-model="query.traceId"
            clearable
            placeholder="模块或规则 trace_id"
            style="width: 250px"
          />
        </el-form-item>
        <el-form-item label="结果">
          <el-select
            v-model="query.success"
            clearable
            placeholder="全部"
            style="width: 100px"
          >
            <el-option label="成功" :value="1" />
            <el-option label="失败" :value="0" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="handleQuery">查询</el-button>
          <el-button @click="resetQuery">重置</el-button>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <table-column-settings v-model="tableColumnOrders.moduleColumns" :columns="moduleColumns" :storage-key="`tianshu:table-columns:module-log-${moduleType.toLowerCase()}`" />
          <el-button size="small" :icon="ElIconRefresh" @click="load">刷新</el-button>
        </div>
      </div>
    </div>

    <el-table class="management-table" show-overflow-tooltip
      :data="rows"
      border
      size="small"
      :aria-busy="loading"
      style="width: 100%"
    >
      <template v-for="columnKey in (tableColumnOrders.moduleColumns || moduleColumns.map(column => column.key))" :key="columnKey">
      <el-table-column v-if="columnKey === 'actionType'" prop="actionType" label="动作" width="140">
        <template v-slot="{ row }">{{ actionLabel(row.actionType) }}</template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'targetCode'"
        prop="targetCode"
        :label="profile.targetLabel"
        min-width="150"
        show-overflow-tooltip
      />
      <el-table-column v-if="columnKey === 'targetName'"
        prop="targetName"
        label="名称"
        min-width="150"
        show-overflow-tooltip
      />
      <el-table-column v-if="columnKey === 'traceId'"
        prop="traceId"
        label="模块 trace"
        min-width="190"
        show-overflow-tooltip
      />
      <el-table-column
        v-if="columnKey === 'requestMethod' && (profile.showMethod)"
        prop="requestMethod"
        :label="profile.methodLabel"
        width="90"
        align="center"
      />
      <el-table-column
        v-if="columnKey === 'requestUrl' && (profile.showResource)"
        prop="requestUrl"
        :label="profile.resourceLabel"
        min-width="220"
        show-overflow-tooltip
      >
        <template v-slot="{ row }">{{
          row.requestUrl || profile.emptyResource
        }}</template>
      </el-table-column>
      <el-table-column
        v-if="columnKey === 'projectCode' && (profile.showProject)"
        prop="projectCode"
        label="项目编码"
        min-width="120"
        show-overflow-tooltip
      />
      <el-table-column v-if="columnKey === 'summary'"
        :label="profile.summaryLabel"
        min-width="180"
        show-overflow-tooltip
      >
        <template v-slot="{ row }">{{ rowSummary(row) }}</template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'success'" label="结果" width="70" align="center">
        <template v-slot="{ row }">
          <el-tag
            :type="row.success === 1 ? 'success' : 'danger'"
            size="small"
            >{{ row.success === 1 ? '成功' : '失败' }}</el-tag
          >
        </template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'costTimeMs'"
        prop="costTimeMs"
        label="耗时(ms)"
        width="90"
        align="center"
      />
      <el-table-column v-if="columnKey === 'createTime'" prop="createTime" label="时间" width="160" fixed="right">
        <template v-slot="{ row }">{{ formatTime(row.createTime) }}</template>
      </el-table-column>
      </template>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情'])" align="center" fixed="right">
        <template v-slot="{ row }">
          <el-button
            link
            size="small"
            type="primary"
            @click="openDetail(row)"
            >详情</el-button
          >
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      class="log-pager"
      :current-page="query.pageNum"
      :page-size="query.pageSize"
      :total="total"
      layout="total,sizes,prev,pager,next"
      :page-sizes="[10, 20, 30, 50, 100]"
      @current-change="
        (p) => {
          query.pageNum = p
          load()
        }
      "
      @size-change="
        (s) => {
          query.pageSize = s
          query.pageNum = 1
          load()
        }
      "
    />

    <el-drawer
      :title="profile.detailTitle"
      v-model="detailVisible"
      size="70%"
      resizable
    >
      <div v-if="detail" class="log-detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="模块">{{
            profile.title
          }}</el-descriptions-item>
          <el-descriptions-item label="动作">{{
            actionLabel(detail.actionType)
          }}</el-descriptions-item>
          <el-descriptions-item :label="isAuthTest ? '数据源编码' : profile.targetLabel" :span="2"><content-reference :value="detailContent" mode="trace" wrap /></el-descriptions-item>
          <el-descriptions-item v-if="profile.showProject" label="项目编码">{{
            detail.projectCode || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="结果">{{
            detail.success === 1 ? '成功' : '失败'
          }}</el-descriptions-item>
          <el-descriptions-item label="模块 trace_id" :span="2">{{
            detail.traceId || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="规则 trace_id" :span="2">{{
            detail.ruleTraceId || '-'
          }}</el-descriptions-item>
          <template v-if="moduleType === 'MODEL'">
            <el-descriptions-item label="执行模型格式">{{ modelFormatLabel(detail.modelFormat) || '未记录' }}</el-descriptions-item>
            <el-descriptions-item label="模型版本">{{ detail.modelVersion || '-' }}</el-descriptions-item>
            <el-descriptions-item label="配置摘要">{{ detail.configurationDigest || '-' }}</el-descriptions-item>
            <el-descriptions-item label="文件摘要" :span="2">{{ detail.modelDigest || '-' }}</el-descriptions-item>
            <el-descriptions-item label="运行设备">{{ detail.configuredProvider || '-' }} → {{ detail.effectiveProvider || '-' }}</el-descriptions-item>
            <el-descriptions-item label="执行状态">{{ detail.executionStatus || (detail.success === 1 ? 'SUCCESS' : 'ERROR') }}</el-descriptions-item>
          </template>
          <el-descriptions-item
            v-if="detail.requestUrl"
            :label="profile.resourceLabel"
            :span="2"
            >{{ detail.requestUrl }}</el-descriptions-item
          >
          <el-descriptions-item label="错误信息" :span="2">{{
            detail.errorMessage || '-'
          }}</el-descriptions-item>
        </el-descriptions>

        <template v-if="moduleType === 'DATASOURCE'">
          <el-alert
            v-if="detailLoadError"
            class="payload-alert"
            type="warning"
            :closable="false"
            show-icon
            :title="detailLoadError"
          />
          <external-exchange mode="history" :data="detail" />
          <div class="detail-grid payload-meta">
            <div class="detail-kv">
              <span>调用 ID</span>
              <strong class="detail-kv-value">
                <span>{{ apiPayload.callId || detail.callId || '-' }}</span>
                <el-button
                  v-if="apiPayload.callId || detail.callId"
                  link
                  size="small"
                  type="primary"
                  @click="copyText(apiPayload.callId || detail.callId)"
                  >复制</el-button
                >
              </strong>
            </div>
            <div class="detail-kv">
              <span>根 Trace ID</span>
              <strong class="detail-kv-value">
                <span>{{ apiPayload.rootTraceId || detail.rootTraceId || '-' }}</span>
                <el-button
                  v-if="apiPayload.rootTraceId || detail.rootTraceId"
                  link
                  size="small"
                  type="primary"
                  @click="copyText(apiPayload.rootTraceId || detail.rootTraceId)"
                  >复制</el-button
                >
              </strong>
            </div>
            <div class="detail-kv">
              <span>分析请求副本</span>
              <strong>{{ apiPayloadLoaded ? (apiPayload.rawRequestAvailable ? '可用' : '不可用（GET 或历史记录）') : '加载中…' }}</strong>
            </div>
            <div class="detail-kv">
              <span>分析响应副本</span>
              <strong>{{ apiPayloadLoaded ? (apiPayload.rawResponseAvailable ? '可用' : '不可用（历史记录或脱敏回退）') : '加载中…' }}</strong>
            </div>
          </div>
          <external-call-trace
            v-if="apiPayloadLoaded && (!isAuthTest || apiPayload.traceSteps?.length)"
            :steps="apiPayload.traceSteps"
            :title="isAuthTest ? '鉴权调用链' : '外数调用链'"
            subtitle="从规则入参、鉴权到外部响应和引擎赋值的可关联过程"
            empty-text="历史记录未保存外数阶段链，仅保留调用摘要和受控报文。"
          />
        </template>

        <template v-if="moduleType === 'DATABASE'">
          <div class="detail-grid">
            <div class="detail-kv">
              <span>连接方式</span
              ><strong>{{ dbRequest.connectionMode || '-' }}</strong>
            </div>
            <div class="detail-kv">
              <span>查询状态</span
              ><strong>{{ dbResponse.queryStatus || '-' }}</strong>
            </div>
            <div class="detail-kv">
              <span>开始时间</span
              ><strong>{{
                dbResponse.startTime || dbRequest.startTime || '-'
              }}</strong>
            </div>
            <div class="detail-kv">
              <span>结束时间</span
              ><strong>{{ dbResponse.endTime || '-' }}</strong>
            </div>
          </div>
          <detail-block title="SQL" language="sql" :content="dbRequest.sql || '-'" />
          <detail-block
            title="SQL 参数"
            :content="pretty(dbRequest.paramFields || dbRequest.params)"
          />
          <detail-block title="返回结果行" :content="pretty(dbResponse.rows)" />
          <detail-block
            title="结果提取"
            :content="
              pretty({
                resultPath: dbResponse.resultPath,
                extractedValue: dbResponse.extractedValue,
              })
            "
          />
        </template>

        <template v-else-if="moduleType === 'LIST'">
          <list-match-trace
            :key="detail.id"
            :request-body="detail.requestBody"
            :response-body="detail.responseBody"
            :success="detail.success"
            :error-message="detail.errorMessage"
          />
          <details class="list-raw-payload">
            <summary>原始报文（技术排查）</summary>
            <detail-block title="名单匹配请求" :content="pretty(detail.requestBody)" />
            <detail-block title="名单匹配结果" :content="pretty(detail.responseBody)" />
          </details>
        </template>

        <template v-else-if="moduleType === 'MODEL'">
          <external-call-trace v-if="modelTraceSteps.length" :steps="modelTraceSteps" title="模型调用过程" />
          <detail-block title="模型输入参数" :content="pretty(modelRequest)" />
          <detail-block title="模型输出结果" :content="pretty(modelResponse)" />
          <detail-block v-if="detail.modelFormat === 'PYTHON_PACKAGE' && (detail.pythonDiagnostics || detail.runtimeDiagnostics)"
            title="Python 执行诊断" :content="pretty(detail.pythonDiagnostics || detail.runtimeDiagnostics)" />
        </template>

        <template v-else>
          <div class="detail-grid">
            <div class="detail-kv">
              <span>请求方法</span
              ><strong>{{ detail.requestMethod || '-' }}</strong>
            </div>
            <div class="detail-kv">
              <span>响应状态</span
              ><strong>{{ detail.responseStatus || '-' }}</strong>
            </div>
            <div class="detail-kv">
              <span>请求成功</span
              ><strong>{{ binaryLabel(detail.requestSuccess) }}</strong>
            </div>
            <div class="detail-kv">
              <span>是否查得</span
              ><strong>{{ binaryLabel(detail.found) }}</strong>
            </div>
            <div class="detail-kv">
              <span>供应商请求</span
              ><strong>{{ binaryLabel(detail.providerRequest) }}</strong>
            </div>
            <div class="detail-kv">
              <span>缓存状态</span
              ><strong>{{ detail.cacheStatus || '-' }}</strong>
            </div>
            <div class="detail-kv">
              <span>缓存键摘要</span
              ><strong>{{ detail.cacheKey || '-' }}</strong>
            </div>
          </div>
          <detail-block
            title="请求头"
            :content="pretty(detail.requestHeaders)"
          />
          <detail-block
            title="请求参数"
            :content="pretty(detail.requestParams)"
          />
          <detail-block
            v-if="apiPayload.rawRequestMetadata?.storageMode !== 'ORIGINAL_ONLY'"
            :title="apiPayload.rawRequestAvailable ? '分析请求报文（按配置留存）' : '请求报文（未生成分析副本）'"
            :content="pretty(apiPayload.requestBody || detail.requestBody)"
          />
          <detail-block
            v-if="apiPayload.originalRequestAvailable"
            title="供应商原始请求（永久留存）"
            :content="pretty(apiPayload.originalRequestBody)"
          />
          <detail-block
            v-if="apiPayload.rawResponseMetadata?.storageMode !== 'ORIGINAL_ONLY'"
            :title="apiPayload.rawResponseAvailable ? '分析响应报文（按配置留存）' : '响应内容（未生成分析副本）'"
            :content="pretty(apiPayload.responseBody || detail.responseBody)"
          />
          <detail-block
            v-if="apiPayload.originalResponseAvailable"
            title="供应商原始响应（永久留存）"
            :content="pretty(apiPayload.originalResponseBody)"
          />
          <detail-block
            v-if="apiPayload.rawRequestMetadata && Object.keys(apiPayload.rawRequestMetadata).length"
            title="请求留存处理"
            :content="pretty(apiPayload.rawRequestMetadata)"
          />
          <detail-block
            v-if="apiPayload.rawResponseMetadata && Object.keys(apiPayload.rawResponseMetadata).length"
            title="响应留存处理"
            :content="pretty(apiPayload.rawResponseMetadata)"
          />
          <detail-block v-if="detail.historyFields" title="历史统计字段结果（字段 ID）" :content="pretty(detail.historyFields)" />
        </template>
      </div>
    </el-drawer>
  </section>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { modelFormatLabel } from '@/utils/pythonModel'
import ContentReference from './ContentReference.vue'
import { markRaw } from 'vue'
import { Refresh as ElIconRefresh } from '@element-plus/icons-vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { ElMessage } from 'element-plus'
import { plantRenderPara } from '../../utils/gogocodeTransfer'
import * as Vue from 'vue'
import { getRuntimeCallPayload, listRuntimeLogs } from '@/api/runtimeLog'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import ExternalCallTrace from './ExternalCallTrace.vue'
import PreviewCodeEditor from './PreviewCodeEditor.vue'
import ExternalExchange from '@/components/external/ExternalExchange.vue'
import ListMatchTrace from './ListMatchTrace.vue'
import { listMatchOutcome, listMatchPayload } from '@/utils/listMatchTrace'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

const PROFILES = {
  DATASOURCE: {
    title: 'API外数调用日志',
    subtitle:
      '展示三方 API 鉴权、请求头、请求参数、请求体、响应状态和响应内容。',
    targetLabel: '接口编码',
    methodLabel: 'HTTP',
    resourceLabel: '请求地址',
    summaryLabel: '响应摘要',
    detailTitle: 'API外数调用详情',
    showMethod: true,
    showResource: true,
    showProject: false,
    emptyResource: '-',
  },
  DATABASE: {
    title: '数据源查询日志',
    subtitle:
      '展示数据库连接测试、只读 SQL、占位参数、返回结果行和变量提取结果。',
    targetLabel: '数据源/变量',
    methodLabel: '类型',
    resourceLabel: '数据库资源',
    summaryLabel: 'SQL摘要',
    detailTitle: '数据源查询详情',
    showMethod: true,
    showResource: false,
    showProject: false,
    emptyResource: '-',
  },
  LIST: {
    title: '名单匹配日志',
    subtitle: '展示名单变量匹配值、内容类型、匹配模式和命中结果。',
    targetLabel: '名单变量',
    methodLabel: '类型',
    resourceLabel: '名单库',
    summaryLabel: '匹配摘要',
    detailTitle: '名单匹配详情',
    showMethod: true,
    showResource: false,
    showProject: false,
    emptyResource: '-',
  },
  MODEL: {
    title: '模型执行日志',
    subtitle: '展示模型测试和执行时的输入参数、输出结果、错误信息和耗时。',
    targetLabel: '模型编码',
    methodLabel: '类型',
    resourceLabel: '模型资源',
    summaryLabel: '输出摘要',
    detailTitle: '模型执行详情',
    showMethod: false,
    showResource: false,
    showProject: true,
    emptyResource: '-',
  },
}

export default {
  data() {
    return {
      tableColumnOrders: { moduleColumns: null },
      loading: false,
      rows: [],
      total: 0,
      query: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        actionType: '',
        modelFormat: '',
        projectCode: '',
        targetCode: '',
        traceId: '',
        success: '',
      },
      detailVisible: false,
      detail: null,
      apiPayload: {},
      apiPayloadLoaded: false,
      detailLoadError: '',
      detailRequestSeq: 0,
      actionMap: {
        API_INVOKE: 'API调用',
        API_WORKFLOW_STEP: '外数链路步骤',
        API_DRAFT_INVOKE: '草稿试运行',
        API_DRAFT_ATTEMPT: '试运行请求',
        AUTH_TEST: '鉴权测试',
        QUERY: '只读查询',
        TEST_CONNECTION: '连接测试',
        TEST_CONNECTION_DRAFT: '草稿连接测试',
        DB_VARIABLE_QUERY: 'DB变量查询',
        LIST_VARIABLE_MATCH: '名单变量匹配',
        EXECUTE: '执行测试',
        MODEL_EXECUTE: '规则内模型执行',
        API_ASSIGNMENT: '引擎变量赋值',
      },
      ElIconRefresh: markRaw(ElIconRefresh),
    }
  },
  name: 'ModuleCallLog',
  components: { ContentReference,
    TableColumnSettings,
    RemoteFilterSelect,
    ProjectFilterSelect,
    ExternalCallTrace,
    ExternalExchange,
    ListMatchTrace,
    DetailBlock: function render(_props, _context) {
      const ctx = {
        ..._context,
        props: _props,
        data: _context.attr,
        children: _context.slots,
      }
      return Vue.h('div', plantRenderPara({ class: 'detail-block' }), [
        Vue.h(
          'div',
          plantRenderPara({ class: 'detail-title' }),
          ctx.props.title
        ),
        ctx.props.content && ctx.props.content !== '-'
          ? Vue.h(PreviewCodeEditor, {
              label: ctx.props.title,
              value: ctx.props.content,
              language: ctx.props.language || (/^\s*[[{]/.test(ctx.props.content) ? 'json' : 'plaintext'),
            })
          : Vue.h('span', '-'),
      ])
    },
  },
  props: {
    moduleType: { type: String, required: true },
    title: { type: String, default: '' },
  },
  computed: {
    isAuthTest() { return this.moduleType === 'DATASOURCE' && this.detail?.actionType === 'AUTH_TEST' },
    detailContent() {
      const variable = ['DB_VARIABLE_QUERY', 'LIST_VARIABLE_MATCH', 'SFTP_VARIABLE_READ'].includes(this.detail?.actionType)
      const type = this.moduleType === 'DATASOURCE' ? (this.isAuthTest ? 'EXTERNAL_DATASOURCE' : 'EXTERNAL_API') : this.moduleType
      return { refType: variable ? 'VARIABLE' : type, refId: variable ? this.detail?.variableId : this.detail?.targetRefId,
        code: this.detail?.targetCode, label: this.detail?.targetName, valueType: this.detail?.valueType, version: this.detail?.modelVersion ?? this.detail?.targetVersion }
    },
    moduleColumns() {
      const columns = [
        { key: 'actionType', label: '动作' },
        { key: 'targetCode', label: this.profile.targetLabel },
        { key: 'targetName', label: '名称' },
        { key: 'traceId', label: '模块 trace' },
      ]
      if (this.profile.showMethod) columns.push({ key: 'requestMethod', label: this.profile.methodLabel })
      if (this.profile.showResource) columns.push({ key: 'requestUrl', label: this.profile.resourceLabel })
      if (this.profile.showProject) columns.push({ key: 'projectCode', label: '项目编码' })
      columns.push(
        { key: 'summary', label: this.profile.summaryLabel },
        { key: 'success', label: '结果' },
        { key: 'costTimeMs', label: '耗时(ms)' },
        { key: 'createTime', label: '时间', fixed: 'right' },
      )
      return columns
    },
    profile() {
      return PROFILES[this.moduleType] || PROFILES.DATASOURCE
    },
    dbRequest() {
      return this.parseJsonValue(this.detail && this.detail.requestBody)
    },
    dbResponse() {
      return this.parseJsonValue(this.detail && this.detail.responseBody)
    },
    modelRequest() {
      return this.parseJsonValue(this.detail && this.detail.requestBody)
    },
    modelTraceSteps() {
      const steps = this.parseJsonValue(this.detail?.traceSteps)
      return Array.isArray(steps) ? steps : []
    },
    modelResponse() {
      return this.parseJsonValue(this.detail && this.detail.responseBody)
    },
    actionOptions() {
      const datasource = [
        { label: 'API调用', value: 'API_INVOKE' },
        { label: '外数链路步骤', value: 'API_WORKFLOW_STEP' },
        { label: '草稿试运行', value: 'API_DRAFT_INVOKE' },
        { label: '试运行请求', value: 'API_DRAFT_ATTEMPT' },
        { label: '鉴权测试', value: 'AUTH_TEST' },
      ]
      const database = [
        { label: '只读查询', value: 'QUERY' },
        { label: '连接测试', value: 'TEST_CONNECTION' },
        { label: '草稿连接测试', value: 'TEST_CONNECTION_DRAFT' },
        { label: 'DB变量查询', value: 'DB_VARIABLE_QUERY' },
      ]
      const list = [{ label: '名单变量匹配', value: 'LIST_VARIABLE_MATCH' }]
      const model = [
        { label: '执行测试', value: 'EXECUTE' },
        { label: '规则内模型执行', value: 'MODEL_EXECUTE' },
      ]
      if (this.moduleType === 'DATASOURCE') return datasource
      if (this.moduleType === 'DATABASE') return database
      if (this.moduleType === 'LIST') return list
      if (this.moduleType === 'MODEL') return model
      return datasource.concat(database, list, model)
    },
  },
  created() {
    this.load()
  },
  methods: {
    modelFormatLabel,
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    fetchTargetCodeOptions({ query, pageNum, pageSize }) {
      return listRuntimeLogs(this.cleanParams({
        ...this.query,
        moduleType: this.moduleType,
        targetCode: query,
        pageNum,
        pageSize,
      }))
    },
    async load() {
      this.loading = true
      try {
        const params = this.cleanParams({
          ...this.query,
          moduleType: this.moduleType,
        })
        const res = await listRuntimeLogs(params)
        const data = res && res.data ? res.data : {}
        this.rows = data.records || []
        this.total = data.total || 0
      } finally {
        this.loading = false
      }
    },
    handleQuery() {
      this.query.pageNum = 1
      this.load()
    },
    resetQuery() {
      this.query = {
        pageNum: 1,
        pageSize: this.query.pageSize,
        actionType: '',
        modelFormat: '',
        projectCode: '',
        targetCode: '',
        traceId: '',
        success: '',
      }
      this.load()
    },
    async openDetail(row) {
      this.detail = row
      this.apiPayload = {}
      this.apiPayloadLoaded = false
      this.detailLoadError = ''
      this.detailVisible = true
      const requestSeq = ++this.detailRequestSeq
      if (this.moduleType !== 'DATASOURCE' || !row || !row.id) {
        this.apiPayloadLoaded = true
        return
      }
      try {
        const res = row.projectId == null
          ? await getRuntimeCallPayload(row.id)
          : await getRuntimeCallPayload(row.id, row.projectId)
        if (requestSeq !== this.detailRequestSeq) return
        this.apiPayload = (res && res.data) || {}
      } catch (error) {
        if (requestSeq !== this.detailRequestSeq) return
        this.detailLoadError = '受控报文加载失败，可稍后重试。'
      } finally {
        if (requestSeq === this.detailRequestSeq) {
          this.apiPayloadLoaded = true
        }
      }
    },
    async copyText(value) {
      if (!value) return
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          await navigator.clipboard.writeText(String(value))
        } else {
          const input = document.createElement('textarea')
          input.value = String(value)
          input.setAttribute('readonly', '')
          input.style.position = 'fixed'
          input.style.opacity = '0'
          document.body.appendChild(input)
          input.select()
          document.execCommand('copy')
          document.body.removeChild(input)
        }
        ElMessage.success('已复制关联 ID')
      } catch (error) {
        ElMessage.warning('复制失败，请手动选择文本')
      }
    },
    actionLabel(value) {
      return this.actionMap[value] || value || '-'
    },
    binaryLabel(value) {
      if (value === 1) return '是'
      if (value === 0) return '否'
      return '-'
    },
    rowSummary(row) {
      if (this.moduleType === 'DATABASE') {
        const request = this.parseJsonValue(row.requestBody)
        return (
          request.sql ||
          this.prettyInline(request.params || request.paramFields)
        )
      }
      if (this.moduleType === 'LIST') {
        const request = listMatchPayload(row.requestBody)
        const response = listMatchPayload(row.responseBody)
        return (
            '值=' +
            this.listQueryValueFor(request) +
          '，' +
          listMatchOutcome(request, response, row.success, row.errorMessage).label
        )
      }
      if (this.moduleType === 'MODEL') {
        return this.prettyInline(this.parseJsonValue(row.responseBody))
      }
      return row.responseStatus
        ? 'HTTP ' + row.responseStatus
        : this.prettyInline(this.parseJsonValue(row.responseBody))
    },
    listQueryValueFor(request) {
      if (!request) return '-'
      const values = request.queryValues ?? request.queryValue
      if (values == null || values === '') return '-'
      return Array.isArray(values) ? values.join('、') : String(values)
    },
    pretty(value) {
      if (value == null || value === '') return '-'
      if (typeof value === 'object') {
        return JSON.stringify(value, null, 2)
      }
      try {
        return JSON.stringify(JSON.parse(value), null, 2)
      } catch (e) {
        return String(value)
      }
    },
    prettyInline(value) {
      const text = this.pretty(value)
      return text.replace(/\s+/g, ' ').slice(0, 140)
    },
    traceStepKey(step) {
      return `${step && step.sequence ? step.sequence : ''}-${step && step.type ? step.type : 'step'}`
    },
    traceStepStatusLabel(status) {
      return { SUCCESS: '成功', FAILED: '失败', READY: '已准备', SENT: '已发送', SKIPPED: '已跳过' }[status] || status || '处理中'
    },
    traceStepTagType(status) {
      if (status === 'FAILED') return 'danger'
      if (status === 'SKIPPED') return 'info'
      return 'success'
    },
    parseJsonValue(value) {
      if (!value) return {}
      if (typeof value === 'object') return value
      try {
        return JSON.parse(value)
      } catch (e) {
        return {}
      }
    },
    formatTime(time) {
      if (!time) return '-'
      const d = new Date(time)
      if (Number.isNaN(d.getTime())) return time
      const pad = (n) => String(n).padStart(2, '0')
      return (
        d.getFullYear() +
        '-' +
        pad(d.getMonth() + 1) +
        '-' +
        pad(d.getDate()) +
        ' ' +
        pad(d.getHours()) +
        ':' +
        pad(d.getMinutes()) +
        ':' +
        pad(d.getSeconds())
      )
    },
    cleanParams(params) {
      Object.keys(params).forEach((key) => {
        if (
          params[key] === '' ||
          params[key] === null ||
          params[key] === undefined
        )
          delete params[key]
      })
      return params
    },
  },
}
</script>

<style scoped>
.module-call-log {
  margin-top: 16px;
}
.log-header {
  display: grid;
  gap: 3px;
  margin-bottom: 10px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.log-filter {
  margin-bottom: 10px;
}
.log-pager {
  margin-top: 12px;
  text-align: right;
}
.log-detail {
  padding: 16px;
}
.detail-block {
  margin-top: 12px;
}
.list-raw-payload {
  margin-top: 16px;
  padding: 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
}
.list-raw-payload summary {
  color: var(--tianshu-text-secondary);
  cursor: pointer;
  font-weight: 600;
}
.detail-title {
  color: #334155;
  font-weight: 700;
  margin-bottom: 6px;
}
.detail-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 12px;
}
.payload-alert {
  margin-top: 12px;
}
.payload-meta {
  margin-top: 12px;
}
.detail-kv {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  background: var(--tianshu-bg-soft);
  padding: 8px 10px;
  display: flex;
  justify-content: space-between;
  gap: 8px;
}
.detail-kv span {
  color: var(--tianshu-text-tertiary);
}
.detail-kv strong {
  color: #1f2937;
  font-weight: 600;
  min-width: 0;
  overflow-wrap: anywhere;
}
.detail-kv-value {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
  text-align: right;
}
.external-trace-chain {
  display: grid;
  gap: 8px;
  margin-top: 16px;
  padding: 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-muted);
}
.external-trace-step {
  display: grid;
  grid-template-columns: 26px minmax(0, 1fr);
  gap: 8px;
  align-items: start;
}
.external-trace-step-index {
  display: inline-flex;
  width: 24px;
  height: 24px;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-size: 11px;
  font-weight: 700;
}
.external-trace-step-main {
  min-width: 0;
  padding: 8px 10px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 5px;
  background: var(--tianshu-bg-surface);
}
.external-trace-step-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  color: var(--tianshu-text-primary);
  font-size: 12px;
}
.external-trace-step-values {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.external-trace-step-values .detail-block {
  min-width: 0;
  margin-top: 8px;
}
@media (max-width: 760px) {
  .external-trace-step-values { grid-template-columns: 1fr; }
}
</style>
