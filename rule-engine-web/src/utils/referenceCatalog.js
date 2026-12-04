function flattenObjectFields(rows, out = []) {
  const fields = rows || []
  fields.forEach(row => {
    out.push(row)
    if (row && row.children && row.children.length) flattenObjectFields(row.children, out)
  })
  return out
}

function stripPrefix(value, prefix) {
  const text = value || ''
  const fullPrefix = prefix ? prefix + '.' : ''
  return fullPrefix && text.indexOf(fullPrefix) === 0 ? text.substring(fullPrefix.length) : text
}

function refEntry({ id, refType, refCode, label, varType, category, varObj, extra = {} }) {
  const refLabel = { label: label || '', code: refCode || '' }
  return {
    id,
    _varId: id,
    _refType: refType,
    refType,
    refCode,
    refLabel,
    displayName: [refLabel.label, refLabel.code].filter(Boolean).join(' '),
    varType: varType || '',
    category,
    varObj: Object.assign({ refType }, varObj || {}),
    ...extra
  }
}

export function buildReferenceCatalog(variables = [], objectTree = [], models = []) {
  const variableById = new Map(variables.map(variable => [String(variable.id), variable]))
  const refs = []
  const options = {
    variable: [],
    constant: [],
    dataObject: [],
    model: []
  }
  const seenRefs = new Set()
  const addRef = (entry, groupKey) => {
    const key = `${entry.refType || 'REF'}:${entry.id == null ? entry.refCode : entry.id}`
    if (seenRefs.has(key)) return
    seenRefs.add(key)
    refs.push(entry)
    options[groupKey].push(entry)
  }

  ;(variables || []).forEach(variable => {
    const constant = variable.varSource === 'CONSTANT'
    const refType = constant ? 'CONSTANT' : 'VARIABLE'
    const entry = refEntry({
      id: variable.id,
      refType,
      refCode: variable.scriptName || variable.varCode || '',
      label: variable.varLabel || '',
      varType: variable.varType,
      category: constant ? 'constant' : 'standalone',
      varObj: variable,
      extra: {
        sourceType: constant ? 'constant' : 'variable',
        varSource: variable.varSource,
        recordResult: variable.recordResult === true,
        constantValue: constant ? variable.defaultValue : undefined
      }
    })
    addRef(entry, constant ? 'constant' : 'variable')
  })

  ;(objectTree || []).forEach(group => {
    const object = group.object || group
    const objectCode = object.scriptName || object.objectCode || ''
    const objectLabel = object.objectLabel || object.objectCode || ''
    const objectVersion = object.displayVersion ?? object.currentVersion ?? object.version
    const fields = group.flatVariables || flattenObjectFields(group.variables)
    const fieldById = new Map((fields || []).map(field => [String(field.id), field]))
    ;(fields || []).forEach(field => {
      let anchor = field
      const visited = new Set()
      while ((!anchor.refVariableId || anchor.referenceMode === 'STRUCTURE') && anchor.parentFieldId && !visited.has(anchor.id)) {
        visited.add(anchor.id)
        const parent = fieldById.get(String(anchor.parentFieldId))
        if (!parent) break
        anchor = parent
      }
      const source = anchor.referenceMode === 'STRUCTURE' ? null : variableById.get(String(anchor.refVariableId))
      const fieldPath = stripPrefix(field.referencePath || field.scriptName || field.varCode || '', objectCode)
      const refCode = [objectCode, fieldPath].filter(Boolean).join('.')
      const fieldLabel = stripPrefix(field.varLabel || field.varCode || fieldPath, objectCode)
      const displayLabel = [objectLabel, fieldLabel].filter(Boolean).join('/')
      const entry = refEntry({
        id: field.id,
        refType: 'DATA_OBJECT',
        refCode,
        label: displayLabel,
        varType: field.varType,
        category: 'object',
        varObj: Object.assign({ objectField: true }, field),
        extra: {
          sourceType: 'dataObject',
          varSource: source?.varSource || 'INPUT',
          recordResult: field.recordResult === true || source?.recordResult === true,
          objectCode,
          objectId: object.id,
          objectVersion,
          objectType: object.objectType,
          objectRawCode: object.objectCode || '',
          objectLabel
        }
      })
      addRef(entry, 'dataObject')
    })
    if (object.id != null && objectCode) addRef(refEntry({
      id: object.id, refType: 'DATA_OBJECT_ROOT', refCode: objectCode, label: objectLabel,
      varType: 'OBJECT', category: 'object', varObj: object,
      extra: { rootReference: true, sourceType: 'dataObject', varSource: object.sourceType || 'INPUT',
        objectId: object.id, objectCode, objectLabel, objectType: object.objectType, objectVersion },
    }), 'dataObject')
  })

  ;(models || []).forEach(model => {
    const modelCode = model.modelCode || ''
    if (!modelCode) return
    const modelLabel = model.modelName || modelCode
    const modelVersion = model.displayVersion ?? model.businessVersion ?? model.currentVersion ?? model.version
    const modelFormat = model.modelFormat
    const inputFields = model.inputFields || []
    ;(model.outputFields || []).forEach(field => {
      const outputCode = field.fieldName || field.featureName || field.scriptName || ''
      if (!outputCode) return
      const entry = refEntry({
        id: field.id,
        refType: 'MODEL_OUTPUT',
        refCode: `${modelCode}.${outputCode}`,
        label: `${modelLabel}/${field.fieldLabel || field.fieldName || outputCode}`,
        varType: field.fieldType,
        category: 'model',
        varObj: Object.assign({}, field, {
          modelId: model.id,
          modelCode,
          modelName: modelLabel,
          modelInputFields: inputFields
        }),
        extra: { sourceType: 'model', varSource: 'MODEL', recordResult: field.recordResult === true, modelCode, modelId: model.id, modelVersion, modelFormat, modelLabel, modelInputFields: inputFields }
      })
      addRef(entry, 'model')
    })
    if (model.id != null) addRef(refEntry({
      id: model.id, refType: 'MODEL', refCode: modelCode, label: modelLabel, varType: 'OBJECT', category: 'model', varObj: model,
      extra: { rootReference: true, sourceType: 'model', varSource: 'MODEL', modelId: model.id, modelCode, modelLabel,
        modelVersion, modelFormat, modelInputFields: inputFields },
    }), 'model')
  })

  return {
    refs,
    groups: [
      { key: 'variable', label: '普通变量', options: options.variable },
      { key: 'constant', label: '常量', options: options.constant },
      { key: 'dataObject', label: '数据对象字段', options: options.dataObject },
      { key: 'model', label: '模型', options: options.model }
    ]
  }
}

export function applyFrozenReferenceLabels(refs, labels) {
  for (const ref of refs) {
    const label = labels?.[`${ref.refType}:${ref.id}`]
    // Older script projections used the script identifier as their field label.
    if (typeof label !== 'string' || !label || label === ref.refCode && ref.refLabel?.label) continue
    ref.refLabel = { ...ref.refLabel, label }
    ref.displayName = [label, ref.refCode].filter(Boolean).join(' ')
  }
}

export function buildDetailReferenceState(catalog) {
  const source = catalog || { refs: [], groups: [] }
  const itemByKey = new Map()
  const items = (source.refs || []).map(ref => {
    const item = {
      id: ref.id,
      _varId: ref.id,
      refType: ref.refType,
      _refType: ref.refType,
      varCode: ref.refCode,
      varCodeText: ref.refCode,
      scriptName: ref.refCode,
      varLabel: ref.displayName,
      varLabelText: ref.refLabel && ref.refLabel.label,
      varType: ref.varType,
      varSource: ref.varSource,
      recordResult: ref.recordResult,
      sourceType: ref.sourceType,
      rootReference: ref.rootReference,
      _ref: ref,
      sourceLabel: ref.objectLabel || ref.modelLabel || '',
      sourceCode: ref.objectCode || ref.modelCode || '',
      objectLabel: ref.objectLabel || '',
      objectCode: ref.objectCode || '',
      modelLabel: ref.modelLabel || '',
      modelCode: ref.modelCode || '',
      modelInputFields: ref.modelInputFields || [],
      constantValue: ref.constantValue,
      varObj: ref.varObj
    }
    itemByKey.set(`${ref.refType || 'VARIABLE'}:${ref.id}`, item)
    return item
  })
  const groups = (source.groups || []).map(group => ({
    key: group.key,
    label: group.label,
    options: (group.options || []).map(ref => itemByKey.get(`${ref.refType || 'VARIABLE'}:${ref.id}`)).filter(Boolean)
  }))
  return { items, groups }
}

/** 将统一引用目录转换为 VarPicker/OperandPicker 的扁平选项。 */
export function buildPickerOptions(catalog) {
  return ((catalog && catalog.refs) || []).map(ref => ({
    id: ref.id,
    varCode: ref.refCode,
    varLabel: ref.displayName,
    varLabelText: ref.refLabel && ref.refLabel.label,
    varCodeText: ref.refCode,
    varType: ref.varType,
    varObj: ref.varObj,
    refType: ref.refType,
    sourceType: ref.sourceType,
    varSource: ref.varSource,
    recordResult: ref.recordResult,
    constantValue: ref.constantValue,
    relativePath: ref.relativePath,
    rootReference: ref.rootReference,
    objectId: ref.objectId,
    apiId: ref.apiId,
    apiCode: ref.apiCode,
    apiLabel: ref.apiLabel,
    _varId: ref.id,
    _refType: ref.refType,
    _ref: Object.assign({}, ref, {
      id: ref.id,
      refType: ref.refType
    })
  }))
}

export function buildDetailReferenceMap(state) {
  const map = {}
  const items = (state && state.items) || []
  items.forEach(item => {
    const refType = item.refType
    if (item.id != null && refType) {
      map[`${refType}:${item.id}`] = item
    }
  })
  return map
}

export function resolveDetailReference(referenceMap, row) {
  if (!referenceMap || !row) return null
  const refType = row.refType || row._refType
  const refId = row.varId == null ? row._varId : row.varId
  if (refId == null || !refType) return null
  return referenceMap[`${refType}:${refId}`] || null
}
