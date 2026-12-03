import ScriptEditor from '@/views/designer/ScriptEditor.vue'

test('脚本字段栏提供模型输出，保持可插入的稳定引用ID', () => {
  const field = { _varId: 7, _refType: 'MODEL_OUTPUT', varCode: 'model.score', _ref: { category: 'model' } }
  const items = ScriptEditor.computed.scriptPickerItems.call({ varPickerOptions: [field], projectFunctions: [] })
  expect(items).toEqual([field])
})

describe('ScriptEditor stable references for Unicode identifiers', () => {
  test('冻结修订保留原脚本及全部历史绑定，未确认的草稿改名仍保留旧 ID', () => {
    const ref = { refCode: 'oldLimit', varId: '9007199254740993', refType: 'VARIABLE' }
    const script = 'return currentLimit;'
    for (const context of [
      { referenceCatalogMode: 'FROZEN', script, scriptVarRefs: [ref] },
      { referenceCatalogMode: 'LIVE', script, scriptVarRefs: [ref], pendingBindingRenames: [{ ref, nextCode: 'currentLimit' }] },
    ]) {
      expect(JSON.parse(ScriptEditor.methods.serializeDesignerDraft.call(context))).toEqual({ script, scriptVarRefs: [ref] })
    }
    expect(ScriptEditor.computed.pendingBindingRenames.call({ canEditDraft: false, referenceCatalogMode: 'FROZEN' })).toEqual([])
  })
  function context(script, refCode) {
    return {
      script,
      scriptVarRefs: [{ refCode, varId: 101, refType: 'DATA_OBJECT' }],
      escapeRegex: ScriptEditor.methods.escapeRegex,
    }
  }

  test.each(['申请信息.手机号', '申请信息.申请人姓名', '$申请人', 'customer.name'])(
    'preview and save preserve the selected stable ID for %s',
    (refCode) => {
      const value = context(`return ${refCode};`, refCode)
      const expected = [...value.scriptVarRefs]
      expect(JSON.parse(ScriptEditor.methods.serializeDesignerDraft.call(value)).scriptVarRefs).toEqual(expected)
      ScriptEditor.methods.syncScriptVarRefsFromScript.call(value)
      expect(value.scriptVarRefs).toEqual(expected)
    }
  )

  test.each([
    ['其他申请信息.手机号', '申请信息.手机号'],
    ['申请信息.手机号扩展', '申请信息.手机号'],
    ['billingAmount', 'amount'],
    ['customer.name2', 'customer.name'],
    ['return 1;', '申请信息.手机号'],
  ])('preview and save discard a reference not independently used in %s', (script, refCode) => {
    const value = context(script, refCode)
    expect(JSON.parse(ScriptEditor.methods.serializeDesignerDraft.call(value)).scriptVarRefs).toEqual([])
    ScriptEditor.methods.syncScriptVarRefsFromScript.call(value)
    expect(value.scriptVarRefs).toEqual([])
  })
})
