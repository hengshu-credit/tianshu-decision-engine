/**
 * varPickerMixin
 * 在设计器页面中混入此 mixin，自动加载当前规则所属项目的变量/常量/对象字段。
 *
 * 提供分层联动选择：
 *   - 普通变量：如 taxAmount（rule_variable 且非 CONSTANT）
 *   - 常量：如 scriptName（var_source=CONSTANT，不再使用 组.常量）
 *   - 对象字段：如 对象 TaxRequest 中的 amount
 *
 * 提供：
 *   - projectRefs: { refCode, refLabel, varType, varObj, category }[] — 可选的引用列表
 *   - projectVars: RuleVariable[]  — 兼容旧逻辑，为 projectRefs 的扁平变量
 *   - loadingVars: boolean
 *   - getVarByIdentity(id, type)   — 按 ID + ref_type 精确查找
 *   - getVarOptions(refCode)       — ENUM 选项
 */

import { getDefinition, getRuleReferenceCatalog } from '@/api/definition'
import { syncWorkspaceTabTitle } from '@/mixins/workspaceTabTitleMixin'
import { listVariablesByProject, getVariableOptions } from '@/api/variable'
import { getVariableTree, getDataObjectFieldOptions } from '@/api/dataObject'
import { listAllFunctionsByProject } from '@/api/function'
import { listAllModelsByProject } from '@/api/model'
import { listLibraries } from '@/api/ruleList'
import { listAvailableApiConfigs } from '@/api/datasource'
import { appendExternalApiRefs } from '@/utils/apiContext'
import { varTypeTagColor, varTypeLabel as _varTypeLabel } from '@/constants/varTypes'
import { makeRefLabel } from '@/utils/varDisplay'
import { applyFrozenReferenceLabels, buildPickerOptions, buildReferenceCatalog } from '@/utils/referenceCatalog'
import { collectOperandReferences, syncOperandReference } from '@/utils/operand'
import { requireExecutionIdentity } from '@/utils/ruleTestExecutionSource'
import { getCurrentUser, hasPermission } from '@/security/permissionState'

function catalogOwner() {
  const user = getCurrentUser()
  return user?.userId == null ? null : `${user.userId}:${user.permissionVersion ?? 0}`
}

/** 区分版本快照、修订和旧工作区。目录请求以来源主键定位，加上刷新序号用于判断能否复用。 */
function designerCatalogRequest(view, definitionId, refreshToken) {
  const source = view?.state === 'VERSION'
    ? { sourceType: 'VERSION', sourceId: String(view.sourceId || view.id) }
    : view?.state === 'LEGACY' || view?.sourceType === 'LEGACY_CONTENT'
      ? { sourceType: 'WORKSPACE', sourceId: String(definitionId) }
      : { sourceType: 'REVISION', sourceId: String(view?.id || '') }
  return { source, key: `${definitionId}:${source.sourceType}:${source.sourceId}:${refreshToken}` }
}

// 变量选择 Mixin

export default {
  data() {
    return {
      projectVars: [],
      projectRefs: [],
      projectFunctions: [],
      projectLists: [],
      projectApis: [],
      loadingVars: false,
      /** 变量加载是否失败 */
      varsLoadError: false,
      varOptionsByCode: {},
      projectIdForRefs: null,
      referenceCatalogMode: 'LIVE',
      frozenReferenceCatalog: null,
      referenceCatalogPromise: null,
      referenceCatalogKey: '',
      liveCatalogOwner: null,
      referenceCatalogRequestId: 0,
      referenceCatalogError: '',
    }
  },

  computed: {
    scriptVersionReferences() { return this.frozenReferenceCatalog?.versionReferences || [] },
    /** VarPicker 使用的选项列表（分层：普通变量 / 常量 / 对象字段） */
    varPickerOptions() {
      return buildPickerOptions({ refs: this.projectRefs }).map(item => ({ ...item, catalogMode: this.referenceCatalogMode }))
    },
    selectedVarPickerOptions() {
      if (typeof this.collectSelectedVarItems !== 'function') return []
      const result = []
      const seen = {}
      ;(this.collectSelectedVarItems() || []).forEach(item => {
        const option = this.findVarPickerOptionByModelItem(item)
        if (!option || !option.varCode) return
        const key = this.varPickerOptionKey(option)
        if (seen[key]) return
        seen[key] = true
        result.push(option)
      })
      return result
    },
    inputVars() {
      return this.projectVars.filter(v => v.varSource === 'INPUT' || !v.varSource)
    },
    computedVars() {
      return this.projectVars.filter(v => v.varSource === 'COMPUTED')
    },
    enumVars() {
      return this.projectVars.filter(v => v.varType === 'ENUM')
    }
  },

  created() {
    if (this.usesDesignerReferenceCatalog) {
      this.referenceCatalogMode = 'UNAVAILABLE'
    } else if (this.$route && this.$route.params && this.$route.params.id) {
      this.loadProjectVars(this.$route.params.id)
    }
    // 监听 contentLoaded 变化，确保竞态条件下也能触发同步
    this.$watch('contentLoaded', (val) => {
      if (val) this._trySyncModelVarRefs()
    })
  },

  activated() {
    // 工作区页签会缓存设计器组件；字段或数据对象在审批中心生效后，
    // 回到旧页签必须重新拉取引用，避免仍显示审批前的字段库。
    if (this.usesDesignerReferenceCatalog) {
      if (this.draftGuardLoaded && this.viewRevision) return this.refreshProjectRefs()
    } else if (this.projectIdForRefs != null) {
      return this.refreshProjectRefs()
    }
  },
  beforeUnmount() { this.referenceCatalogRequestId++ },

  methods: {
    /** 切换来源前清空上一份目录、下拉选项和规则调用缓存。递增请求序号使在途响应失效。 */
    clearReferenceCatalog() {
      this.referenceCatalogRequestId++
      this.projectVars = []; this.projectRefs = []; this.projectFunctions = []
      this.projectLists = []; this.projectApis = []; this.varOptionsByCode = {}
      this.projectIdForRefs = null
      this.referenceCatalogMode = 'UNAVAILABLE'; this.frozenReferenceCatalog = null
      this.referenceCatalogError = ''; this.referenceCatalogKey = ''; this.liveCatalogOwner = null
      if (typeof this.invalidateRuleCallOptions === 'function') this.invalidateRuleCallOptions()
    },
    referenceRequestCurrent(requestId) {
      return requestId === this.referenceCatalogRequestId && (!this.usesDesignerReferenceCatalog || this.draftGuardActive)
    },
    loadDesignerDefinitionMetadata(definitionId, requestId) {
      const route = this.$route
      const pending = Promise.resolve().then(() => getDefinition(definitionId))
      pending.then(response => {
        if (!this.referenceRequestCurrent(requestId)) return
        const definition = response?.data || response
        if (/^\/designer\/(?!expression\/)/.test(route?.path || '') &&
            String(route.params.id) === String(definitionId) &&
            String(definition?.id) === String(definitionId) && definition.ruleName) {
          syncWorkspaceTabTitle(this.$store, route, definition.ruleName)
        }
      }).catch(() => { /* 标题读取失败不影响已验证的冻结引用；LIVE加载仍等待同一请求并处理失败。 */ })
      return pending
    },
    async refreshLiveReferences() {
      if (this.loadingVars || this.designerBusy || this.referenceCatalogMode !== 'LIVE') return
      await this.loadDesignerReferenceCatalog(this.viewRevision, { livePreview: true })
    },
    /**
     * 先核对目录的执行身份和资源命名空间，再选择冻结目录或当前项目。不可用时保留错误，
     * 不要拿同 ID 的本地资源替换历史配置。保存后也要核对账号、权限版本和项目才能复用。
     *
     * @param {object} view 正在查看的草稿、修订、快照或旧工作区
     * @param {object} [options] 目录切换选项
     * @param {boolean} [options.livePreview=false] 对允许本地编辑的来源切换到当前依赖
     * @param {boolean} [options.afterSave=false] 保存后尝试复用已验证的实时目录
     * @returns {Promise<object|null>} 校验后的目录，失败或请求过期时返回 null
     */
    loadDesignerReferenceCatalog(view, { livePreview = false, afterSave = false } = {}) {
      const definitionId = String(this.definitionId || this.$route?.params?.id || '')
      const { source, key } = designerCatalogRequest(view, definitionId, this.viewRefreshToken)
      const previous = this.frozenReferenceCatalog
      const previousKey = this.referenceCatalogKey
      // 保存只修改当前规则。重新确认来源、账号和项目后可继续使用当前页已经加载的业务目录。
      const owner = this.liveCatalogOwner
      const priorProject = this.projectIdForRefs
      const liveFields = afterSave && owner && owner === catalogOwner() && !this.loadingVars && !this.varsLoadError
        && view?.state === 'DRAFT' && this.referenceCatalogMode === 'LIVE' && previous?.localEditingAllowed
        && String(previous.executionIdentity?.definitionId) === definitionId ? {
          projectVars: this.projectVars, projectRefs: this.projectRefs, projectFunctions: this.projectFunctions,
          projectApis: this.projectApis, projectLists: this.projectLists, varOptionsByCode: this.varOptionsByCode,
        } : null
      this.clearReferenceCatalog()
      const requestId = this.referenceCatalogRequestId
      this.referenceCatalogKey = key
      this.loadingVars = true; this.varsLoadError = false
      const definitionPromise = this.loadDesignerDefinitionMetadata(definitionId, requestId)
      const load = async () => {
        try {
          const response = livePreview && previousKey === key && previous?.localEditingAllowed === true
            ? { data: previous } : await getRuleReferenceCatalog(definitionId, source)
          if (!this.referenceRequestCurrent(requestId)) return null
          const catalog = response?.data
          requireExecutionIdentity(catalog?.executionIdentity, definitionId, source)
          if (!catalog || !['LOCAL', 'ARTIFACT_SOURCE'].includes(catalog.referenceNamespace)
              || !['variables', 'objectTree', 'models', 'functions', 'rules', 'apis', 'lists'].every(field => Array.isArray(catalog[field]))) {
            throw new Error('所选版本引用目录不完整，不能使用当前环境目录替代')
          }
          this.frozenReferenceCatalog = catalog
          if (catalog.status !== 'AVAILABLE') throw new Error((catalog.diagnostics || []).join('；') || '所选版本没有可验证的引用目录')
          const localDraft = ['DRAFT', 'LEGACY'].includes(view?.state) || view?.sourceType === 'LEGACY_CONTENT'
          const live = livePreview || catalog.referenceNamespace === 'LOCAL' || localDraft
          if (live && catalog.localEditingAllowed !== true) throw new Error('该来源尚未建立可验证的本地引用，请先通过离线迁移处理')
          if (live) {
            this.referenceCatalogMode = 'LIVE'
            const res = liveFields ? await definitionPromise : null
            if (!this.referenceRequestCurrent(requestId)) return null
            const definition = res?.data || res
            const project = definition?.scope === 'GLOBAL' ? 0 : definition?.projectId
            if (liveFields && catalogOwner() === owner && String(definition?.id) === definitionId
                && project != null && String(project) === String(priorProject)) {
              Object.assign(this, liveFields)
              this.projectIdForRefs = project
              this.liveCatalogOwner = owner
              this._trySyncModelVarRefs()
            } else {
              const loadingOwner = catalogOwner()
              await this.loadProjectVars(definitionId, { requestId, managed: true, definitionPromise })
              if (this.referenceRequestCurrent(requestId) && !this.varsLoadError && loadingOwner === catalogOwner()) this.liveCatalogOwner = loadingOwner
            }
            if (this.referenceRequestCurrent(requestId) && typeof this.loadRuleCallOptions === 'function') {
              await this.loadRuleCallOptions(definitionId, { catalogReady: true })
            }
          } else {
            this.referenceCatalogMode = 'FROZEN'
            this.applyReferenceCatalog(catalog.variables, catalog.objectTree, catalog.models, catalog.functions, catalog.apis, catalog.lists)
            this.projectFunctions = this.projectFunctions.map(fn => ({ ...fn, catalogMode: 'FROZEN' }))
            applyFrozenReferenceLabels(this.projectRefs, catalog.displayLabels)
            if (typeof this.applyFrozenRuleCallOptions === 'function') this.applyFrozenRuleCallOptions(catalog.rules, definitionId)
            for (const ref of this.projectRefs.filter(item => item.varType === 'ENUM')) {
              const raw = ref.varObj?.validValues || ref.varObj?.valueRange || []
              let options = []
              try { options = typeof raw === 'string' ? JSON.parse(raw) : raw } catch { /* 缺少冻结枚举时保留空目录，不查询当前ID。 */ }
              this.varOptionsByCode[ref.refCode] = Array.isArray(options) ? options.map(value => typeof value === 'object' && value !== null
                ? { optionValue: value.optionValue ?? value.value, optionLabel: value.optionLabel ?? value.label }
                : { optionValue: value, optionLabel: String(value) }) : []
            }
          }
          if (!this.referenceRequestCurrent(requestId)) return null
          return catalog
        } catch (error) {
          if (!this.referenceRequestCurrent(requestId)) return null
          this.projectVars = []; this.projectRefs = []; this.projectFunctions = []; this.projectApis = []; this.projectLists = []
          this.referenceCatalogMode = 'UNAVAILABLE'; this.varsLoadError = true
          this.referenceCatalogError = error.message || '引用目录读取失败'
          return null
        } finally {
          if (this.referenceRequestCurrent(requestId)) this.loadingVars = false
        }
      }
      this.referenceCatalogPromise = load()
      return this.referenceCatalogPromise
    },
    applyReferenceCatalog(variables, objectTree, models, functions, apis, lists) {
      this.projectFunctions = functions; this.projectApis = apis; this.projectLists = lists
      this.projectVars = variables.map(variable => {
        const label = makeRefLabel(variable, variable.varSource === 'CONSTANT' ? 'constant' : 'variable', '')
        return { ...variable, varCode: variable.scriptName || variable.varCode, varLabel: label.label + ' ' + label.code,
          varLabelText: label.label, varCodeText: label.code }
      })
      this.projectRefs = buildReferenceCatalog(variables, objectTree, models).refs
      this.appendExternalApiRefs(this.projectRefs, apis)
    },
    normalizeObjectFieldScriptName(field, objScriptName) {
      const raw = (field && (field.scriptName || field.varCode)) || ''
      return this.stripObjectPrefix(raw, objScriptName)
    },
    stripObjectPrefix(raw, objScriptName) {
      const prefix = objScriptName ? objScriptName + '.' : ''
      return prefix && raw.indexOf(prefix) === 0 ? raw.substring(prefix.length) : raw
    },
    normalizeVariableTreeResponse(res) {
      const data = res && res.data ? res.data : res
      if (Array.isArray(data)) return data
      if (data && Array.isArray(data.tree)) return data.tree
      return []
    },
    normalizeListResponse(res) {
      const data = res && res.data ? res.data : res
      if (Array.isArray(data)) return data
      if (data && Array.isArray(data.records)) return data.records
      return []
    },
    flattenObjectVariables(vars) {
      const result = []
      const visit = (rows) => {
        const list = rows || []
        list.forEach(row => {
          result.push(row)
          if (row.children && row.children.length) visit(row.children)
        })
      }
      visit(vars)
      return result
    },
    refTypeForVar(v) {
      return v && v.varSource === 'CONSTANT' ? 'CONSTANT' : 'VARIABLE'
    },
    appendModelOutputRefs(refs, models) {
      (models || []).forEach(m => {
        const modelCode = m.modelCode || ''
        if (!modelCode) return
        const modelLabel = m.modelName || modelCode
        const inputFields = m.inputFields || []
        const outputFields = m.outputFields || []
        outputFields.forEach(field => {
          const outputCode = (field && (field.scriptName || field.fieldName)) || ''
          if (!outputCode) return
          const refCode = `${modelCode}.${outputCode}`
          const fieldLabel = (field.fieldLabel || field.fieldName || outputCode)
          const labelSource = {
            id: field.id,
            modelId: m.id,
            modelCode,
            modelName: modelLabel,
            varCode: outputCode,
            scriptName: outputCode,
            varLabel: modelLabel + '/' + fieldLabel,
            varType: field.fieldType || 'STRING',
            refType: 'MODEL_OUTPUT',
            modelInputFields: inputFields
          }
          refs.push({
            refCode,
            refLabel: makeRefLabel(labelSource, 'model', ''),
            varType: labelSource.varType,
            varObj: Object.assign({}, field, labelSource),
            category: 'model',
            refType: 'MODEL_OUTPUT',
            modelCode,
            modelId: m.id,
            modelLabel,
            modelVersion: m.businessVersion ?? m.publishedVersion ?? m.currentVersion ?? m.version,
            modelInputFields: inputFields
          })
        })
      })
    },
    appendExternalApiRefs,

    /**
     * 为实时设计加载可见资源。全局规则用 0 查询，项目规则用定义的 projectId。
     * 设计器入口先等待修订守卫，避免先加载当前项目再覆盖历史快照。
     *
     * @param {string|number} definitionId 规则定义主键
     * @param {object} [options] 目录内部调用传 managed、requestId 和共享的 definitionPromise，页面通常省略
     */
    async loadProjectVars(definitionId, options = {}) {
      if (this.usesDesignerReferenceCatalog && !options.managed) {
        const guard = this.draftGuardPromise
        if (guard) await guard
        if (guard !== this.draftGuardPromise) return null
        const { key } = designerCatalogRequest(this.viewRevision, definitionId, this.viewRefreshToken)
        // The guard already loads this source before the page initializes dirty tracking.
        // Clearing it again here would temporarily disable editing and lose that initialization.
        if (key === this.referenceCatalogKey && this.referenceCatalogPromise) return this.referenceCatalogPromise
        return this.viewRevision ? this.loadDesignerReferenceCatalog(this.viewRevision, { livePreview: this.designerReferencePreview }) : null
      }
      const requestId = options.requestId ?? ++this.referenceCatalogRequestId
      const route = this.$route
      this.loadingVars = true
      this.varsLoadError = false
      try {
        const defRes = await (options.definitionPromise || getDefinition(definitionId))
        if (!this.referenceRequestCurrent(requestId)) return
        const def = defRes && defRes.data ? defRes.data : defRes
        if (!options.definitionPromise && /^\/designer\/(?!expression\/)/.test(route?.path || '') &&
            String(route.params.id) === String(definitionId) && def?.ruleName) {
          syncWorkspaceTabTitle(this.$store, route, def.ruleName)
        }
        // 全局规则统一使用 0 查询当前资源，兼容旧记录未填写 projectId 的情况。
        const pid = def?.scope === 'GLOBAL' ? 0 : def?.projectId
        if (pid == null) throw new Error('规则缺少所属项目，无法加载当前可用字段')
        this.projectIdForRefs = pid
        const optionalDirectory = error => {
          if (options.managed) throw error
          return []
        }

        // 按当前用户权限并发读取资源。受管目录中任一已授权请求失败，整份目录都不能用于编辑。
        const [varRes, objRes, funcRes, modelRes, listRes, apiRes] = await Promise.all([
          hasPermission(['variable:view','builtin-variable:view','constant:view','builtin-constant:view']) ? listVariablesByProject(pid).catch(optionalDirectory) : [],
          hasPermission(['object:view','builtin-object:view']) ? getVariableTree(pid).catch(optionalDirectory) : [],
          hasPermission(['function:view', 'builtin-function:view']) ? listAllFunctionsByProject(pid).catch(optionalDirectory) : [],
          hasPermission('model:view') ? listAllModelsByProject(pid).catch(optionalDirectory) : [],
          hasPermission('list:view') ? Promise.resolve(listLibraries({ pageNum: 1, pageSize: 1000, projectId: pid, status: 1 })).catch(optionalDirectory) : [],
          hasPermission('datasource:view') ? Promise.resolve(listAvailableApiConfigs(pid)).catch(optionalDirectory) : []
        ])
        if (!this.referenceRequestCurrent(requestId)) return
        this.projectFunctions = this.normalizeListResponse(funcRes)
        this.projectLists = this.normalizeListResponse(listRes)
        this.projectApis = this.normalizeListResponse(apiRes)

        // 统一解包平台响应，兼容直接返回列表或分页记录的调用方。
        const allVars = this.normalizeListResponse(varRes)

        // objRes 是 { tree: [...], objectIdMap: {...} }，需要取 tree 属性
        const objectTree = this.normalizeVariableTreeResponse(objRes)
        const models = this.normalizeListResponse(modelRes)

        // 兼容旧逻辑：projectVars 扁平存储，同时格式化 varLabel 供 PropertyPanel 等直接引用
        this.projectVars = allVars.map(v => {
          const refLabel = makeRefLabel(v, v.varSource === 'CONSTANT' ? 'constant' : 'variable', '')
          return {
            ...v,
            varCode: v.scriptName || v.varCode,
            varLabel: refLabel.label + ' ' + refLabel.code,
            varLabelText: refLabel.label,
            varCodeText: refLabel.code
          }
        })

        const refs = buildReferenceCatalog(allVars, objectTree, models).refs
        this.appendExternalApiRefs(refs, this.projectApis)

        // 1. 普通变量（排除常量）
        // 2. 常量：单段 scriptName（或 varCode）
        // 3. 对象字段：对象 scriptName.字段 scriptName
        this.projectRefs = refs

        this._trySyncModelVarRefs()

        const enumRefs = refs.filter(r => r.varType === 'ENUM')
        await Promise.all(enumRefs.map(r => this.loadVarOptionsForRef(r.refCode, r.varObj, requestId)))
      } catch (e) {
        if (!this.referenceRequestCurrent(requestId)) return
        if (options.managed) throw e
        this.projectVars = []
        this.projectRefs = []
        this.projectLists = []
        this.projectApis = []
        this.varsLoadError = true
      } finally {
        if (this.referenceRequestCurrent(requestId)) this.loadingVars = false
      }
    },

    /**
     * 按元数据主键获取实时枚举值。冻结目录只读取快照自带的枚举。
     *
     * @param {string} refCode 枚举展示缓存的键
     * @param {object} varObj 变量或数据对象字段，objectField 决定使用哪类接口
     * @param {number} [requestId] 所属目录的请求序号，切换版本后不再回填旧结果
     */
    async loadVarOptionsForRef(refCode, varObj, requestId = this.referenceCatalogRequestId) {
      if (this.referenceCatalogMode !== 'LIVE') return
      if (!varObj || !varObj.id) return
      try {
        const api = varObj.objectField ? getDataObjectFieldOptions : getVariableOptions
        const res = await api(varObj.id)
        if (!this.referenceRequestCurrent(requestId) || this.referenceCatalogMode !== 'LIVE') return
        // request 保留平台响应外层；枚举数据位于 data，兼容直接返回数组的调用方。
        const opts = Array.isArray(res) ? res : (Array.isArray(res?.data) ? res.data : [])
        this.varOptionsByCode[refCode] = opts
      } catch (e) {
        if (!this.referenceRequestCurrent(requestId)) return
        this.varOptionsByCode[refCode] = []
      }
    },

    /**
     * 页签重新激活或保存后刷新引用。设计器按正在查看的来源重新确认目录，
     * 其他页面按已加载项目刷新。afterSave 仅在服务端确认保存后传 true。
     */
    async refreshProjectRefs({ afterSave = false } = {}) {
      if (this.usesDesignerReferenceCatalog) return this.viewRevision
        ? this.loadDesignerReferenceCatalog(this.viewRevision, { livePreview: this.designerReferencePreview, afterSave }) : null
      if (this.projectIdForRefs == null) return
      this.loadingVars = true
      this.varsLoadError = false
      try {
        const pid = this.projectIdForRefs
        const [varRes, objRes, funcRes, modelRes, listRes, apiRes] = await Promise.all([
          listVariablesByProject(pid).catch(() => []),
          getVariableTree(pid).catch(() => []),
          listAllFunctionsByProject(pid).catch(() => []),
          listAllModelsByProject(pid).catch(() => []),
          hasPermission('list:view') ? Promise.resolve(listLibraries({ pageNum: 1, pageSize: 1000, projectId: pid, status: 1, ...(Number(pid) === 0 ? { scope: 'GLOBAL' } : {}) })).catch(() => []) : [],
          hasPermission('datasource:view') ? Promise.resolve(listAvailableApiConfigs(pid)).catch(() => []) : []
        ])
        if (pid !== this.projectIdForRefs) return
        // 等待列表期间若切换项目，上方的项目检查会丢弃旧响应。
        this.projectFunctions = this.normalizeListResponse(funcRes)
        this.projectLists = this.normalizeListResponse(listRes)
        this.projectApis = this.normalizeListResponse(apiRes)

        const allVars = this.normalizeListResponse(varRes)

        // objRes 是 { tree: [...], objectIdMap: {...} }，需要取 tree 属性
        const objectTree = this.normalizeVariableTreeResponse(objRes)
        const models = this.normalizeListResponse(modelRes)

        // 兼容旧逻辑：projectVars 扁平存储，同时格式化 varLabel 供 PropertyPanel 等直接引用
        this.projectVars = allVars.map(v => {
          const refLabel = makeRefLabel(v, v.varSource === 'CONSTANT' ? 'constant' : 'variable', '')
          return {
            ...v,
            varCode: v.scriptName || v.varCode,
            varLabel: refLabel.label + ' ' + refLabel.code,
            varLabelText: refLabel.label,
            varCodeText: refLabel.code
          }
        })

        const refs = buildReferenceCatalog(allVars, objectTree, models).refs
        this.appendExternalApiRefs(refs, this.projectApis)
        this.projectRefs = refs
        this._trySyncModelVarRefs()
        const enumRefs = refs.filter(r => r.varType === 'ENUM')
        await Promise.all(enumRefs.map(r => this.loadVarOptionsForRef(r.refCode, r.varObj)))
      } catch (e) {
        this.projectApis = []
        this.varsLoadError = true
      } finally {
        this.loadingVars = false
      }
    },

    /**
     * 按类型与主键在当前目录中定位，兼容字符串和数字形式的同一个 ID。
     *
     * @param {string|number} id 资源主键
     * @param {string} refType 选择器记录的资源类型，不能由 ID 或展示编码推断
     * @returns {object|null} 对应的资源元数据。缺少类型或无法确认身份时返回 null
     */
    getVarByIdentity(id, refType) {
      if (id == null || id === '' || !refType) return null
      const ref = this.projectRefs.find(item => {
        const optionId = item._varId != null ? item._varId : (item.id != null ? item.id : (item.varObj && item.varObj.id))
        const optionType = item._refType || item.refType || (item.varObj && item.varObj.refType) || (item._ref && item._ref.refType)
        return String(optionId) === String(id) && optionType === refType
      })
      return ref ? ref.varObj : null
    },

    varPickerOptionKey(option) {
      if (!option) return ''
      const refType = option._refType || option.refType || (option.varObj && option.varObj.refType) || (option._ref && option._ref.refType) || ''
      const id = option._varId != null ? option._varId : (option.id != null ? option.id : (option.varObj && option.varObj.id))
      if (id != null && id !== '') return `${refType || 'REF'}:${id}`
      return ''
    },

    findVarPickerOptionByModelItem(item) {
      if (item == null || item === '') return null
      const source = typeof item === 'string' || typeof item === 'number' ? { varCode: item } : item
      const id = source._varId != null ? source._varId : (source.id != null ? source.id : (source.varObj && source.varObj.id))
      const refType = source._refType || source.refType || (source.varObj && source.varObj.refType) || (source._ref && source._ref.refType)
      if (id != null && id !== '' && refType) {
        const byId = this.varPickerOptions.find(option => {
          const optionId = option._varId != null ? option._varId : (option.id != null ? option.id : (option.varObj && option.varObj.id))
          const optionType = option._refType || option.refType || (option.varObj && option.varObj.refType) || (option._ref && option._ref.refType)
          return String(optionId) === String(id) && optionType === refType
        })
        if (byId) return byId
      }
      return null
    },

    /**
     * 递归收集动作、分支、参数及默认动作中的引用供选择器展示。
     * 新增一种操作数位置时，同时检查 syncActionDataVarRefs 和后端字段分析是否覆盖该位置。
     *
     * @param {object[]} actionData 设计器保存的动作数组
     * @returns {object[]} 引用项列表，可能有重复项，由上层按类型和主键去重
     */
    collectActionDataVarItems(actionData) {
      const result = []
      const pushOperand = operand => {
        collectOperandReferences(operand).forEach(reference => result.push({
          varCode: reference.code || reference.path,
          varType: reference.valueType,
          _varId: reference.refId,
          _refType: reference.refType
        }))
      }
      const pushValue = value => {
        if (!value) return
        if (typeof value === 'string') result.push({ varCode: value })
        else result.push(value)
      }
      const pushField = (holder, field) => {
        if (!holder || !holder[field]) return
        const keys = this.actionDataFieldRefKeys(field)
        const item = { varCode: holder[field] }
        if (keys && holder[keys.id]) {
          item._varId = holder[keys.id]
          item._refType = holder[keys.refType]
        } else if (holder._varId) {
          item._varId = holder._varId
          item._refType = holder._refType
        }
        pushValue(item)
      }
      const walkActions = actions => {
        const list = actions || []
        list.forEach(action => {
          ['targetOperand', 'valueOperand', 'leftOperand', 'rightOperand', 'matchOperand', 'listOperand', 'checkOperand', 'trueOperand', 'falseOperand'].forEach(field => pushOperand(action[field]))
          ;(action.args || []).forEach(pushOperand)
          ;(action.inOperands || []).forEach(pushOperand)
          ;(action.parts || []).forEach(part => pushOperand(part.operand))
          ;(action.entries || []).forEach(entry => pushOperand(entry.valueOperand))
          pushField(action, 'target')
          pushField(action, 'condVar')
          pushField(action, 'matchVar')
          pushField(action, 'checkVar')
          if (action.varCode || action._varId) pushValue(action)
          if (Array.isArray(action.actions)) walkActions(action.actions)
          if (Array.isArray(action.defaultActions)) walkActions(action.defaultActions)
          ;(action.branches || []).forEach(branch => {
            pushOperand(branch.leftOperand)
            pushOperand(branch.rightOperand)
            pushField(branch, 'condVar')
            walkActions(branch.actions)
          })
          ;(action.cases || []).forEach(item => {
            pushOperand(item.valueOperand)
            walkActions(item.actions)
          })
        })
      }
      walkActions(actionData)
      return result
    },

    actionDataFieldRefKeys(field) {
      const map = {
        target: { id: '_targetVarId', refType: '_targetRefType' },
        condVar: { id: '_condVarId', refType: '_condVarRefType' },
        matchVar: { id: '_matchVarId', refType: '_matchVarRefType' },
        checkVar: { id: '_checkVarId', refType: '_checkVarRefType' }
      }
      return map[field] || null
    },

    /**
     * 按稳定身份回填嵌套动作中的操作数和旧字段。失效引用保留在原位，交由校验报告定位。
     *
     * @param {object[]} actionData 待原地同步的动作数组
     * @returns {boolean} 是否修改了任一引用
     */
    syncActionDataVarRefs(actionData) {
      if (!Array.isArray(actionData)) return false
      let changed = false
      const syncOperand = (holder, field) => {
        if (!holder || !holder[field]) return
        const result = syncOperandReference(holder[field], this.varPickerOptions)
        if (result.changed) {
          holder[field] = result.operand
          changed = true
        }
      }
      const syncOperandArray = values => {
        (values || []).forEach((operand, index) => {
          const result = syncOperandReference(operand, this.varPickerOptions)
          if (result.changed) {
            values[index] = result.operand
            changed = true
          }
        })
      }
      const syncField = (holder, field) => {
        if (!holder || !holder[field]) return
        const keys = this.actionDataFieldRefKeys(field)
        const id = keys && holder[keys.id] ? holder[keys.id] : holder._varId
        const refType = keys && holder[keys.refType] ? holder[keys.refType] : holder._refType
        if (!id) return
        const ref = this.findRefByVarId(id, refType)
        if (!ref) return
        if (holder[field] !== ref.refCode) { holder[field] = ref.refCode; changed = true }
        if (keys && holder[keys.refType] !== ref.refType) { holder[keys.refType] = ref.refType; changed = true }
      }
      const walk = actions => {
        const rows = actions || []
        rows.forEach(action => {
          ['targetOperand', 'valueOperand', 'leftOperand', 'rightOperand', 'matchOperand', 'listOperand', 'checkOperand', 'trueOperand', 'falseOperand'].forEach(field => syncOperand(action, field))
          syncOperandArray(action.args)
          syncOperandArray(action.inOperands)
          ;(action.parts || []).forEach(part => syncOperand(part, 'operand'))
          ;(action.entries || []).forEach(entry => syncOperand(entry, 'valueOperand'))
          syncField(action, 'target')
          syncField(action, 'condVar')
          syncField(action, 'matchVar')
          syncField(action, 'checkVar')
          if (Array.isArray(action.actions)) walk(action.actions)
          if (Array.isArray(action.defaultActions)) walk(action.defaultActions)
          const branches = action.branches || []
          branches.forEach(branch => {
            syncOperand(branch, 'leftOperand')
            syncOperand(branch, 'rightOperand')
            syncField(branch, 'condVar')
            walk(branch.actions)
          })
          const cases = action.cases || []
          cases.forEach(item => {
            syncOperand(item, 'valueOperand')
            walk(item.actions)
          })
        })
      }
      walk(actionData)
      return changed
    },

    getVarOptions(refCode) {
      const opts = this.varOptionsByCode[refCode] || []
      return opts.map(o => ({ value: o.optionValue, label: o.optionLabel || o.optionValue }))
    },

    /** 与变量管理表格中类型标签配色一致 */
    varTypeColor(varType) {
      return varTypeTagColor(varType)
    },

    /** 与变量管理中类型中文名一致 */
    varTypeLabel(varType) {
      return _varTypeLabel(varType)
    },

    /**
     * 当 projectRefs 和 model 都加载完成后，尝试同步设计器 model 中的变量引用。
     * 各设计器可实现 _syncModelVarRefs() 来定义自身的同步逻辑。
     */
    _trySyncModelVarRefs() {
      if (this.usesDesignerReferenceCatalog && (this.loadingVars || this.referenceCatalogMode === 'UNAVAILABLE')) return
      if (this.projectRefs && this.projectRefs.length > 0 && this.contentLoaded && typeof this._syncModelVarRefs === 'function') {
        if (typeof this.syncDesignerReferenceMetadata === 'function') {
          this.syncDesignerReferenceMetadata(() => this._syncModelVarRefs())
        } else {
          this._syncModelVarRefs()
        }
      }
    },

    /** 按 varId 和 refType 共同定位当前目录的引用，返回完整引用项或 null。 */
    findRefByVarId(varId, refType) {
      if (!varId || !refType) return null
      return this.projectRefs.find(r => r.varObj && String(r.varObj.id) === String(varId) && r.refType === refType) || null
    },

    /**
     * 资源改名后更新设计器中的编码、标签和类型。不会根据旧编码补猜缺失的 ID。
     *
     * @param {object} item 原地更新的模型项，须有 varCode、_varId 和 _refType
     * @returns {boolean} 是否实际修改了模型项
     */
    syncVarItem(item) {
      if (!item || !item.varCode) return false
      if (item._varId && item._refType) {
        const ref = this.findRefByVarId(item._varId, item._refType)
        if (ref) {
          let changed = false
          if (item.varCode !== ref.refCode) { item.varCode = ref.refCode; changed = true }
          if (typeof ref.refLabel === 'object') {
            const newLabel = ref.refLabel.label + ' ' + ref.refLabel.code
            if (item.varLabel !== newLabel) { item.varLabel = newLabel; changed = true }
          } else {
            if (item.varLabel !== ref.refLabel) { item.varLabel = ref.refLabel; changed = true }
          }
          if (ref.varType && item.varType !== ref.varType) { item.varType = ref.varType; changed = true }
          if (item._refType !== ref.refType) { item._refType = ref.refType; changed = true }
          return changed
        }
      }
      return false
    }
  }
}
