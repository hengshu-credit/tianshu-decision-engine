function createDesignerApiData() {
  const routes = new Map([
    ['/api/rule/definition/project-list/1', { records: [], total: 0 }],
    ['/api/rule/variable/project/1', [
      {
        id: 1,
        varCode: 'age',
        varLabel: '年龄',
        varType: 'Integer',
        varSource: 'INPUT',
        scriptName: 'age'
      },
      {
        id: 2,
        varCode: 'income',
        varLabel: '收入',
        varType: 'NUMBER',
        varSource: 'INPUT',
        scriptName: 'income'
      },
      {
        id: 3,
        varCode: 'MAX_AGE',
        varLabel: '最大年龄',
        varType: 'Integer',
        varSource: 'CONSTANT',
        scriptName: 'MAX_AGE'
      }
    ]],
    ['/api/rule/dataobject/tree/1', [
      {
        object: {
          id: 10,
          objectCode: 'TaxRequest',
          objectLabel: '税务请求',
          scriptName: 'TaxRequest'
        },
        variables: [
          {
            id: 4,
            varCode: 'amount',
            varLabel: '金额',
            varType: 'NUMBER',
            varSource: 'OBJECT',
            scriptName: 'amount',
            objectField: true
          }
        ]
      }
    ]],
    ['/api/rule/function/project/1/all', []],
    ['/api/rule/model/project/1/all', [
      {
        id: 20,
        modelCode: 'creditModel',
        modelName: '信用模型',
        modelType: 'LR',
        status: 1,
        outputFields: [
          {
            id: 201,
            modelId: 20,
            fieldName: 'score',
            scriptName: 'score',
            fieldLabel: '评分',
            fieldType: 'NUMBER'
          }
        ]
      }
    ]],
    ['/api/rule/list/library', { records: [], total: 0 }],
    ['POST /api/rule/expression/compile', {
      success: true,
      compiledScript: 'age'
    }],
    ['POST /api/rule/expression/schema', {
      inputs: [
        {
          refType: 'VARIABLE',
          refId: 1,
          scriptName: 'age',
          label: '年龄',
          valueType: 'INTEGER'
        }
      ],
      runtimeNodes: [],
      sampleParams: { age: 18 },
      diagnostics: []
    }],
    ['POST /api/rule/expression/test', {
      success: true,
      result: 18,
      executeTimeMs: 3
    }]
  ])

  const definitions = [
    { id: 101, modelType: 'TABLE', ruleCode: 'decision_table' },
    { id: 102, modelType: 'TREE', ruleCode: 'decision_tree' },
    { id: 103, modelType: 'FLOW', ruleCode: 'decision_flow' },
    { id: 104, modelType: 'RULE_SET', ruleCode: 'rule_set' },
    { id: 105, modelType: 'CROSS', ruleCode: 'cross_table' },
    { id: 106, modelType: 'SCORE', ruleCode: 'scorecard' },
    { id: 107, modelType: 'CROSS_ADV', ruleCode: 'advanced_cross_table' },
    { id: 108, modelType: 'SCORE_ADV', ruleCode: 'advanced_scorecard' },
    { id: 109, modelType: 'SCRIPT', ruleCode: 'ql_script' }
  ]
  for (const [module, ids] of [['variable', [1, 2, 3]], ['dataobject', [10]], ['model', [20]]]) {
    for (const id of ids) routes.set(`/api/rule/${module}/picker-versions/${id}`, [{ versionId: id + 500, version: 1, latest: true, ownerId: id }])
  }
  for (const definition of definitions) {
    const initialModelJson = definition.modelType === 'SCORE_ADV'
      ? JSON.stringify({ initialScore: 0, resultVar: { varCode: 'score' }, dimensionGroups: [], thresholds: [] })
      : '{}'
    routes.set(`/api/rule/definition/${definition.id}`, {
      ...definition,
      projectId: 1,
      ruleName: `E2E ${definition.ruleCode}`,
      scope: 'PROJECT',
      status: 0
    })
    routes.set(`/api/rule/definition/content/${definition.id}`, {
      definitionId: definition.id,
      modelJson: initialModelJson,
      scriptMode: definition.modelType === 'SCRIPT' ? 'script' : 'visual'
    })
    routes.set(`/api/rule/definition/${definition.id}/revisions`, [
      {
        id: 2000 + definition.id,
        definitionId: definition.id,
        revisionNo: 1,
        state: 'DRAFT',
        lockVersion: 0,
        modelJson: initialModelJson,
        createTime: '2026-07-23 12:00:00'
      }
    ])
    routes.set(`/api/rule/definition/versions/${definition.id}`,
      definition.id === 101
        ? [{
            id: 81,
            definitionId: 101,
            version: 2,
            publishBy: 'e2e',
            publishTime: '2026-07-23 12:00:00',
            changeLog: '本地版本快照'
          }]
        : [])
  }

  for (const definition of definitions) {
    // 每个来源有明确的目录身份；历史画布不能靠未匹配接口的空分页结果继续编辑。
    routes.set(`/api/rule/definition/${definition.id}/reference-catalog`, ({ url }) => {
      const sourceType = url.searchParams.get('sourceType')
      const sourceId = url.searchParams.get('sourceId')
      return {
        status: 'AVAILABLE', referenceNamespace: sourceType === 'VERSION' ? 'ARTIFACT_SOURCE' : 'LOCAL',
        imported: false, selectedArtifactImported: false, localEditingAllowed: true,
        executionIdentity: { definitionId: String(definition.id), sourceType, sourceId },
        variables: routes.get('/api/rule/variable/project/1'),
        objectTree: routes.get('/api/rule/dataobject/tree/1'),
        functions: routes.get('/api/rule/function/project/1/all'),
        models: routes.get('/api/rule/model/project/1/all'),
        rules: [], apis: [], lists: [], diagnostics: [],
      }
    })
    routes.set(`/api/rule/definition/${definition.id}/published-versions`, routes.get(`/api/rule/definition/versions/${definition.id}`))
    routes.set(`POST /api/rule/definition/${definition.id}/designer/compile`, {
      compileSuccess: true, compiledScript: 'return 1;', preflightReport: { valid: true, errors: [], warnings: [] }
    })
  }
  routes.set('/api/rule/definition/101/versions/81', {
    id: 81, definitionId: 101, version: 2, modelJson: '{}',
  })
  return routes
}

module.exports = { createDesignerApiData }
