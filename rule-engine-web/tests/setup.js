// tests/setup.js
import RouteButton from '@/components/common/RouteButton.vue'
// 在模块加载前注入依赖 mock（setupFiles 在测试文件之前执行）
// 注意：vi.mock() 在 Jest 中会被提升（hoisting）且按模块路径去重，
//       setup.js 的 mock 会覆盖测试文件中的同名 vi.mock()。
//       因此 setup.js 只提供基础 mock（vi.fn()），测试文件通过
//       .mockResolvedValueOnce() / .mockResolvedValue() 配置返回值。

// Node.js 26 在未设置 --localstorage-file 时会向测试全局暴露一个
// 不可用的 localStorage。确保 jsdom 测试继续使用隔离的内存存储。
if (typeof window !== 'undefined' && !window.localStorage) {
  let values = new Map()
  Object.defineProperty(window, 'localStorage', {
    configurable: true,
    value: {
      clear() { values.clear() },
      getItem(key) {
        const normalized = String(key)
        return values.has(normalized) ? values.get(normalized) : null
      },
      key(index) { return Array.from(values.keys())[index] || null },
      get length() { return values.size },
      removeItem(key) { values.delete(String(key)) },
      setItem(key, value) { values.set(String(key), String(value)) }
    }
  })
}

// 1. mock Vue Router
vi.mock('@/router', () => ({
  default: {
    push: vi.fn(),
    replace: vi.fn(),
    go: vi.fn(),
    back: vi.fn(),
    currentRoute: { path: '/', fullPath: '/' }
  }
}))

// 2. mock Element Plus 的全局服务；组件在测试中使用 VTU stub。
vi.mock('element-plus', () => ({
  formContextKey: Symbol('elForm'),
  ...Object.fromEntries(['ElAlert', 'ElButton', 'ElForm', 'ElFormItem', 'ElIcon', 'ElInput', 'ElResult'].map(name => [name, { name }])),
  ElMessage: Object.assign(vi.fn(), {
    success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn()
  }),
  ElNotification: Object.assign(vi.fn(), {
    success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn()
  }),
  ElMessageBox: {
    confirm: vi.fn().mockResolvedValue('confirm'),
    alert: vi.fn().mockResolvedValue('alert')
  },
  ElLoading: {
    service: vi.fn(() => ({ close: vi.fn() }))
  },
  ElColorPicker: { name: 'ElColorPicker', template: '<button type="button" class="color-picker-stub" />' },
  default: { install: vi.fn() }
}))

// 3. mock axios（支持 axios.create() 实例）
vi.mock('axios', () => {
  const mockRequest = vi.fn(() => {
    return Promise.resolve({ data: { code: 200, data: [] } })
  })
  const mockInstance = {
    get: mockRequest,
    post: mockRequest,
    put: mockRequest,
    delete: mockRequest,
    request: mockRequest
  }
  const mockAxios = {
    create: vi.fn(() => mockInstance),
    get: mockRequest,
    post: mockRequest,
    put: mockRequest,
    delete: mockRequest,
    interceptors: {
      request: { use: vi.fn(), handlers: [] },
      response: { use: vi.fn(), handlers: [] }
    },
    __mockInstance: mockInstance,
    __mockRequest: mockRequest
  }
  return { ...mockAxios, default: mockAxios }
})

// 4. mock @/api/request
// request.js 实际导出的是一个 axios 实例（可调用函数 + get/post/put/delete 方法）。
// mock 需要模拟两种用法：request(config) 和 request.get(url, config) 等。
const mockRequestFn = vi.fn(() => {
  return Promise.resolve({ data: { code: 200, data: [] } })
})
mockRequestFn.get = mockRequestFn
mockRequestFn.post = mockRequestFn
mockRequestFn.put = mockRequestFn
mockRequestFn.delete = mockRequestFn
mockRequestFn.interceptors = {
  request: { use: vi.fn(), handlers: [] },
  response: { use: vi.fn(), handlers: [] }
}
vi.mock('@/api/request', () => ({
  default: mockRequestFn,
  isRequestErrorNotified: error => Boolean(
    error && error.requestErrorNotified
  )
}))

// 5. mock 各 API 模块
vi.mock('@/api/definition', () => ({
  getDefinition: vi.fn(),
  getRuleReferenceCatalog: vi.fn((definitionId, source) => Promise.resolve({ data: {
    status: 'AVAILABLE', referenceNamespace: source?.sourceType === 'WORKSPACE' ? 'LOCAL' : 'ARTIFACT_SOURCE', imported: false, localEditingAllowed: true,
    executionIdentity: { definitionId, sourceType: source?.sourceType, sourceId: source?.sourceId },
    variables: [], objectTree: [], models: [], functions: [], rules: [], apis: [], lists: [], diagnostics: []
  } })),
  getContent: vi.fn(),
  listDefinitions: vi.fn(),
  listProjectDefinitions: vi.fn(),
  createDefinition: vi.fn(),
  updateDefinition: vi.fn(),
  deleteDefinition: vi.fn(),
  createProjectBinding: vi.fn(),
  deleteProjectBinding: vi.fn(),
  saveContent: vi.fn(),
  refreshFields: vi.fn(),
  getDetail: vi.fn(),
  inputFields: vi.fn(),
  outputFields: vi.fn(),
  publish: vi.fn(),
  unpublish: vi.fn(),
  copyRule: vi.fn(),
  compileRule: vi.fn(),
  validateCallCycle: vi.fn(),
  publishRule: vi.fn(),
  unpublishRule: vi.fn(),
  listVersions: vi.fn(),
  getVersion: vi.fn(),
  compareVersions: vi.fn(),
  rollbackVersion: vi.fn(),
  executeRule: vi.fn(),
  getRuleTestSchema: vi.fn(),
  saveScript: vi.fn(),
  updateScriptMode: vi.fn(),
  validateScript: vi.fn(),
  getDefinitionDetail: vi.fn(),
  getRuleRevisionFieldView: vi.fn(),
  listInputFields: vi.fn(),
  listOutputFields: vi.fn(),
  updateInputField: vi.fn(),
  updateOutputField: vi.fn(),
  listApiScenarios: vi.fn(),
  createApiScenario: vi.fn(),
  updateApiScenario: vi.fn(),
  deleteApiScenario: vi.fn(),
  copyApiScenario: vi.fn(),
  sortApiScenarios: vi.fn(),
  executeApiScenario: vi.fn(),
  executeApiScenarioValidated: vi.fn(),
  listRuleRegressionReports: vi.fn().mockResolvedValue({ data: { records: [], total: 0 } }),
  getRuleRegressionReport: vi.fn(),
  checkRuleRegressionReports: vi.fn(),
  DEFAULT_RULE_REQUEST_TIMEOUT_MS: 180000,
  migrateFields: vi.fn(),
  ensureDraftRevision: vi.fn(),
  createDraftRevision: vi.fn(),
  createDraftFromSource: vi.fn(),
  saveTemporaryDraft: vi.fn(),
  compileDesignerModel: vi.fn(),
  getDesignerCompileTask: vi.fn(),
  waitForDesignerCompileTask: vi.fn().mockResolvedValue({ data: true }),
  saveDesignerDraft: vi.fn(),
  deleteDesignerDraft: vi.fn(),
  listPublishedVersions: vi.fn(),
  publishDesignerDraft: vi.fn(),
  getRuleRevisionRepairPreview: vi.fn(),
  repairRuleRevision: vi.fn(),
  listRuleRevisions: vi.fn(),
  getRuleRevision: vi.fn(),
  getVersionById: vi.fn(),
  getCurrentDraftRevision: vi.fn(),
  preflightRuleRevision: vi.fn(),
  submitRuleRevision: vi.fn(),
  rejectRuleRevision: vi.fn(),
  approveRuleRevision: vi.fn(),
  publishRuleRevision: vi.fn(),
  offlineRuleRevision: vi.fn(),
  getRuleLifecycleTimeline: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/expression', () => ({
  compileExpression: vi.fn(),
  getExpressionTestSchema: vi.fn(),
  executeExpression: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/variable', () => ({
  listVariablesByProject: vi.fn(),
  getVariableOptions: vi.fn(),
  listVariables: vi.fn(),
  createVariable: vi.fn(),
  updateVariable: vi.fn(),
  deleteVariable: vi.fn(),
  testVariable: vi.fn(),
  batchValidateVariables: vi.fn(),
  importJavaConstants: vi.fn(),
  importJsonConstants: vi.fn(),
  listFieldValidations: vi.fn(),
  listAvailableFieldValidations: vi.fn(),
  createFieldValidationDraft: vi.fn(),
  updateFieldValidationDraft: vi.fn(),
  changeFieldValidationStatusDraft: vi.fn(),
  deleteFieldValidationDraft: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/dataObject', () => ({
  validateDataObjectFieldReference: vi.fn(),
  listDataObjects: vi.fn(),
  getVariableTree: vi.fn(),
  getDataObjectFieldOptions: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/function', () => ({
  inspectFunctionMethods: vi.fn(),
  inspectFunctionImpact: vi.fn(),
  listAllFunctionsByProject: vi.fn(),
  listFunctionsByProject: vi.fn(),
  listFunctions: vi.fn(),
  getFunctionById: vi.fn(),
  createFunction: vi.fn(),
  updateFunction: vi.fn(),
  deleteFunction: vi.fn(),
  testFunction: vi.fn(),
  testFunctionScript: vi.fn(),
  listVersions: vi.fn(),
  getVersion: vi.fn(),
  compareVersions: vi.fn(),
  rollbackVersion: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/model', () => ({
  listAllModelsByProject: vi.fn(),
  listModelInputs: vi.fn(),
  listModelOutputs: vi.fn(),
  listModels: vi.fn(),
  getModel: vi.fn(),
  createModel: vi.fn(),
  updateModel: vi.fn(),
  deleteModel: vi.fn(),
  getTestParams: vi.fn(),
  saveTestParams: vi.fn(),
  executeModel: vi.fn(),
  updateModelInputField: vi.fn(),
  updateModelOutputField: vi.fn(),
  analyzeModelImpact: vi.fn(),
  replaceModel: vi.fn(),
  unpublishModel: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/artifact', () => ({
  downloadArtifact: vi.fn(),
  importArtifact: vi.fn(),
  deployArtifact: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/project', () => {
  const listProjects = vi.fn()
  const getProject = vi.fn()
  return {
    listProjects, listProjectOptions: listProjects,
    getProject, getProjectOption: getProject,
    getProjectWorkbench: vi.fn(),
    createProject: vi.fn(),
    updateProject: vi.fn(),
    deleteProject: vi.fn(),
    getMaskedToken: vi.fn(),
    getFullToken: vi.fn(),
    regenerateToken: vi.fn(),
    exportApiDoc: vi.fn(),
    listProjectAuths: vi.fn(),
    createProjectAuth: vi.fn(),
    updateProjectAuth: vi.fn(),
    updateProjectAuthStatus: vi.fn(),
    getProjectAuthFull: vi.fn(),
    regenerateProjectAuthSecret: vi.fn(),
    listProjectAuthTokens: vi.fn(),
    issueProjectAuthToken: vi.fn(),
    getProjectAuthTokenFull: vi.fn(),
    revokeProjectAuthToken: vi.fn(),
    listProjectAuthAccessLogs: vi.fn(),
    __esModule: true
  }
})
vi.mock('@/api/dashboard', () => ({
  getDashboardApplications: vi.fn(),
  getDashboardOperations: vi.fn(),
  getDashboardGovernance: vi.fn(),
  getDashboardSettings: vi.fn(),
  getDashboardDefaults: vi.fn(),
  saveDashboardDefaults: vi.fn(),
  saveDashboardSettings: vi.fn(),
  deleteDashboardSetting: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/datasource', () => ({
  listDatasources: vi.fn(),
  getDatasource: vi.fn(),
  createDatasource: vi.fn(),
  updateDatasource: vi.fn(),
  deleteDatasource: vi.fn(),
  listApiConfigs: vi.fn(),
  listAvailableApiConfigs: vi.fn().mockResolvedValue([]),
  createApiConfig: vi.fn(),
  updateApiConfig: vi.fn(),
  deleteApiConfig: vi.fn(),
  invokeApiConfig: vi.fn(),
  invokeApiConfigPreview: vi.fn(),
  previewApiConfigRequest: vi.fn(),
  testDatasourceAuth: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/runtimeLog', () => ({
  listRuntimeLogs: vi.fn(),
  getExternalApiStats: vi.fn(),
  getExecutionMetrics: vi.fn(),
  retryRuleWarmup: vi.fn(),
  retryModelWarmup: vi.fn(),
  getRuntimeCallPayload: vi.fn(),
  getRuntimeCallPayloadByCallId: vi.fn(),
  getRuntimeCallPayloadsByRootTraceId: vi.fn(),
  getRuleSetStats: vi.fn(),
  getExecutionLogDetail: vi.fn(),
  replayExecutionLog: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/lineage', () => ({
  listLineageOptions: vi.fn(),
  getLineageGraph: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/database', () => ({
  listDbDatasources: vi.fn(),
  getDbDatasource: vi.fn(),
  createDbDatasource: vi.fn(),
  updateDbDatasource: vi.fn(),
  deleteDbDatasource: vi.fn(),
  testDbDatasource: vi.fn(),
  testDbDatasourceDraft: vi.fn(),
  queryDbDatasource: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/billing', () => ({
  listBillingConfigs: vi.fn(),
  getApiBillingPolicy: vi.fn(),
  createBillingConfigDraft: vi.fn(),
  updateBillingConfigDraft: vi.fn(),
  changeBillingConfigStatusDraft: vi.fn(),
  deleteBillingConfigDraft: vi.fn(),
  listBillingRecords: vi.fn(),
  listBillingSummaries: vi.fn(),
  refreshBillingSummary: vi.fn(),
  sendBillingStatement: vi.fn(),
    getBillingSummaryRefreshTask: vi.fn(),
    getLatestBillingSummaryRefresh: vi.fn().mockResolvedValue({ data: null }),
  __esModule: true
}))
vi.mock('@/api/experiment', () => ({
  listExperiments: vi.fn(),
  getExperiment: vi.fn(),
  compileExperiment: vi.fn(),
  listExperimentLogs: vi.fn(),
  saveExperiment: vi.fn(),
  deleteExperiment: vi.fn(),
  executeExperiment: vi.fn(),
  listVersions: vi.fn(),
  getVersion: vi.fn(),
  compareVersions: vi.fn(),
  rollbackVersion: vi.fn(),
  __esModule: true
}))
vi.mock('@/api/ruleList', () => ({
  listLibraries: vi.fn(),
  getLibrary: vi.fn(),
  createLibraryDraft: vi.fn(),
  updateLibraryDraft: vi.fn(),
  changeLibraryStatusDraft: vi.fn(),
  deleteLibraryDraft: vi.fn(),
  listRecords: vi.fn(),
  stageRecordChange: vi.fn(),
  listRecordLogs: vi.fn(),
  importRecords: vi.fn(),
  listTemplateUrl: '/api/rule/list/template',
  listExportUrl: vi.fn(id => `/api/rule/list/${id}/export`),
  __esModule: true
}))

// 6. mock @/layout/index.vue
vi.mock('@/layout/index.vue', () => ({
  default: { name: 'Layout', template: '<div><slot /></div>' }
}))

// 7. mock SCSS 导入
vi.mock('@/styles/variables.scss', () => ({}))
vi.mock('@/styles/element-override.scss', () => ({}))

// 8. mock trace-tree 等组件
vi.mock('@/components/common/TraceTree.vue', () => ({
  default: { name: 'TraceTree', template: '<div />' }
}))
vi.mock('@/components/flow/ActionBlockEditor.vue', () => ({
  default: { name: 'ActionBlockEditor', template: '<div />' }
}))
vi.mock('@/components/common/VarPicker.vue', () => ({
  default: { name: 'VarPicker', template: '<div />', props: ['vars', 'value'] }
}))
vi.mock('@/components/common/ScriptPanel.vue', () => ({
  default: { name: 'ScriptPanel', template: '<div />' }
}))

// 注册 Vue Test Utils 2 的全局指令与实例属性。
const { config } = require('@vue/test-utils')
const loadingDirectiveStub = {
  beforeMount: vi.fn(),
  mounted: vi.fn(),
  updated: vi.fn(),
  beforeUnmount: vi.fn(),
  unmounted: vi.fn()
}
config.global.directives.loading = loadingDirectiveStub
config.global.directives.permission = loadingDirectiveStub
config.global.components.AppIcon = {
  name: 'AppIcon',
  props: ['name'],
  template: '<i class="app-icon-stub" />'
}
config.global.renderStubDefaultSlot = true
const globalStubNames = [
  'el-alert', 'el-autocomplete', 'el-badge', 'el-button', 'el-button-group', 'el-card',
  'el-checkbox', 'el-checkbox-group', 'el-col', 'el-collapse',
  'el-collapse-item', 'el-date-picker', 'el-descriptions',
  'el-descriptions-item', 'el-dialog', 'el-divider', 'el-drawer',
  'el-dropdown', 'el-dropdown-item', 'el-dropdown-menu', 'el-empty',
  'el-form', 'el-form-item', 'el-icon', 'el-input', 'el-input-number',
  'el-link', 'el-option', 'el-option-group', 'el-pagination', 'el-popover',
  'el-progress', 'el-radio', 'el-radio-button', 'el-radio-group', 'el-row',
  'el-select', 'el-slider', 'el-switch', 'el-table', 'el-table-column',
  'el-tab-pane', 'el-tabs', 'el-tag', 'el-tooltip', 'el-upload'
]
config.global.stubs = globalStubNames.reduce((stubs, name) => {
  stubs[name] = true
  return stubs
}, {})
// 内容展示是纯展示组件；浅挂载也保留真实分段，以校验各入口元信息而非空 stub。
config.global.stubs.ContentReference = false
config.global.stubs.ContentExpression = false
config.global.stubs.RouteButton = RouteButton
config.global.stubs['el-autocomplete'] = {
  name: 'ElAutocomplete',
  props: ['modelValue', 'size'],
  methods: { close() {} },
  template: '<input :value="modelValue" />',
}
config.global.stubs['el-table-column'] = {
  name: 'ElTableColumn',
  props: ['prop', 'label'],
  template: '<div><slot name="header" :column="{}" /><slot :row="{}" :$index="0" /></div>'
}
config.global.mocks = {
  $router: {
    resolve: to => ({ href: '#' + (typeof to === 'string' ? to : to.path) }),
    push: vi.fn(),
  },
  $message: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  $confirm: vi.fn().mockResolvedValue(true),
  $notify: vi.fn(),
  $loading: vi.fn(() => ({ close: vi.fn() })),
  $t: key => key
}

// 抑制日常 log，error/warn 保留以便调试
global.console = {
  ...console,
  log: vi.fn(),
  info: vi.fn(),
  debug: vi.fn(),
  warn: vi.fn()
}

// 全局 Vue mock 工厂（供测试文件使用）
function createVueMock(mixins = []) {
  return {
    data() { return {} },
    computed: {},
    watch: {},
    methods: {},
    created() {},
    mounted: {},
    $watch: vi.fn(),
    $set: vi.fn((obj, key, val) => { obj[key] = val }),
    $delete: vi.fn(),
    $refs: {},
    $options: { name: 'TestComponent' },
    $route: { path: '/', params: { id: 1 }, query: {}, name: 'test' },
    $router: { push: vi.fn(), replace: vi.fn(), go: vi.fn(), back: vi.fn() },
    $message: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
    $confirm: vi.fn().mockResolvedValue(true),
    $notify: vi.fn(),
    $loading: vi.fn(() => ({ close: vi.fn() })),
    $axios: vi.fn(),
    $t: (key) => key,
    mixins
  }
}

global.createVueMock = createVueMock
