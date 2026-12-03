import DecisionFlow from '@/views/designer/DecisionFlow.vue'
import DecisionTree from '@/views/designer/DecisionTree.vue'

const DESIGNERS = [
  ['决策流', DecisionFlow],
  ['决策树', DecisionTree]
]

function createHorizontalGraph() {
  return {
    nodes: [
      { id: 'start', type: 'start-event', x: 100, y: 100, properties: {} },
      { id: 'task', type: 'script-task', x: 100, y: 300, properties: { actionData: [] } }
    ],
    edges: [{
      id: 'edge-1',
      type: 'polyline',
      sourceNodeId: 'start',
      targetNodeId: 'task',
      sourceAnchorId: 'start_1',
      targetAnchorId: 'task_3',
      startPoint: { x: 125, y: 100 },
      endPoint: { x: 20, y: 300 },
      properties: {}
    }]
  }
}

describe.each(DESIGNERS)('%s画布持久化', (name, designer) => {
  test('对齐只移动所选业务节点，只读和忙碌状态都保持画布与历史原样', () => {
    const selected = [
      { id: 'start', x: 60, y: 100, width: 50, height: 50 },
      { id: 'task', x: 250, y: 280, width: 160, height: 42 },
      { id: 'group', x: 120, y: 10, width: 300, height: 200, isGroup: true },
    ]
    const graphModel = { selectNodes: selected, modelToHistoryData: vi.fn(() => ({})), moveNode2Coordinate: vi.fn() }
    const history = { add: vi.fn() }
    const context = { lf: { graphModel, history }, canEditDraft: false, designerBusy: false }
    designer.methods.alignSelectedNodes.call(context, 'top')
    context.canEditDraft = true
    context.designerBusy = true
    designer.methods.alignSelectedNodes.call(context, 'top')
    expect(graphModel.moveNode2Coordinate).not.toHaveBeenCalled()
    expect(history.add).not.toHaveBeenCalled()
    context.designerBusy = false
    designer.methods.alignSelectedNodes.call(context, 'distribute-x')
    expect(history.add).not.toHaveBeenCalled()
    designer.methods.alignSelectedNodes.call(context, 'top')
    expect(graphModel.moveNode2Coordinate.mock.calls).toEqual([['task', 250, 96]])
    expect(history.add).toHaveBeenCalledTimes(2)
  })

  test('切换主题立即更新默认画布，缓存页恢复时补齐主题且离开后不残留监听', () => {
    const root = document.documentElement
    const originalStyle = root.getAttribute('style')
    const grid = vi.fn()
    const background = vi.fn()
    const context = {
      lf: {
        graphModel: { updateGridOptions: grid, updateBackgroundOptions: background },
        destroy: vi.fn(),
      },
      gridColor: '', backgroundEnabled: false, backgroundColor: '',
      backgroundOpacity: 1,
      gridVisible: true, gridSize: 20, gridType: 'dot', gridThickness: 1,
      loadRuleCallOptions: vi.fn(), loadContent: vi.fn(),
      stopPropertyResize: vi.fn(), clearSelectedEdgeAnimation: vi.fn(),
    }
    context.getThemeCanvasColor = designer.methods.getThemeCanvasColor.bind(context)
    context.applyCanvasSettings = designer.methods.applyCanvasSettings.bind(context)
    context.initLogicFlow = context.applyCanvasSettings
    const switchTheme = (surface, border) => {
      root.style.setProperty('--tianshu-bg-workspace', surface)
      root.style.setProperty('--tianshu-border-strong', border)
      window.dispatchEvent(new CustomEvent('tianshu-theme-change'))
    }
    try {
      switchTheme('#f6f8fc', '#94a3b8')
      designer.mounted.call(context)
      switchTheme('#0f1629', '#53617d')
      expect(background).toHaveBeenLastCalledWith({ backgroundColor: '#0f1629', opacity: 1 })
      expect(grid.mock.lastCall[0].config.color).toBe('#53617d')

      designer.deactivated.call(context)
      background.mockClear()
      switchTheme('#f6f8fc', '#94a3b8')
      expect(background).not.toHaveBeenCalled()
      designer.activated.call(context)
      expect(background).toHaveBeenLastCalledWith({ backgroundColor: '#f6f8fc', opacity: 1 })
      expect(grid.mock.lastCall[0].config.color).toBe('#94a3b8')

      context.backgroundOpacity = 0
      context.applyCanvasSettings()
      expect(background).toHaveBeenLastCalledWith({ backgroundColor: '#f6f8fc', opacity: 0 })

      context.gridColor = '#123456'
      context.backgroundEnabled = true
      context.backgroundColor = '#456789'
      context.backgroundOpacity = 0.6
      switchTheme('#0f1629', '#53617d')
      expect(background).toHaveBeenLastCalledWith({ backgroundColor: '#456789', opacity: 0.6 })
      expect(grid.mock.lastCall[0].config.color).toBe('#123456')
    } finally {
      designer.beforeUnmount.call(context)
      background.mockClear()
      switchTheme('#f6f8fc', '#94a3b8')
      expect(background).not.toHaveBeenCalled()
      if (originalStyle === null) root.removeAttribute('style')
      else root.setAttribute('style', originalStyle)
    }
  })

  test('加载时按ID同步连线引用，通过画布属性API保留条件和连线配置', () => {
    const conditionConfig = { type: 'group', children: [] }
    const properties = { leftVarId: 19, leftRefType: 'VARIABLE', leftVarLabel: '旧名称', conditionConfig, priority: 4 }
    const context = {
      projectRefs: [{ varObj: { id: 19 }, refType: 'VARIABLE', refLabel: { label: '新名称', code: 'riskFlag' } }],
      lf: { getGraphData: () => ({ nodes: [], edges: [{ id: 'edge-1', properties }] }), setProperties: vi.fn() },
      syncActionDataVarRefs: vi.fn(() => false),
      syncConditionConfigVarRefs: vi.fn(() => false),
    }

    designer.methods._syncModelVarRefs.call(context)

    expect(context.lf.setProperties).toHaveBeenCalledWith('edge-1', {
      ...properties, leftVarLabel: '新名称 riskFlag', leftRefType: 'VARIABLE', conditionConfig, priority: 4,
    })
    expect(context.syncConditionConfigVarRefs).toHaveBeenCalledWith(conditionConfig)
  })

  test('默认分支不凭空生成空条件，已配置的半填条件仍保留供校验', () => {
    const context = {
      createConditionRootFromVisual: designer.methods.createConditionRootFromVisual,
      syncCondVisualFromExpr: designer.methods.syncCondVisualFromExpr,
    }
    const empty = designer.methods.parseConditionConfig.call(context, null, '')
    expect(empty.children).toEqual([])
    const partial = designer.methods.createConditionRootFromVisual({ leftVar: 'age', leftVarId: 91, leftRefType: 'VARIABLE', rightValue: '' })
    expect(partial.children).toHaveLength(1)
    expect(designer.methods.parseConditionConfig.call(context, partial, '').children).toHaveLength(1)
  })

  test('未选完子规则也可暂存，不通过前端校验阻断保存', async () => {
    const model = { nodes: [{ id: 'call', type: 'rule', ruleId: null }], edges: [] }
    const context = {
      buildBackendModel: () => model,
      repairLegacyRuleCallRefs: vi.fn(),
      validateRuleCallsInModel: () => ['请选择规则'],
      showRuleCallErrors: vi.fn(),
      saveDraftModel: vi.fn().mockResolvedValue({ compileSuccess: false }),
      refreshProjectRefs: vi.fn(), $message: { success: vi.fn() },
    }
    await designer.methods.performDesignerSave.call(context)
    expect(context.saveDraftModel).toHaveBeenCalledWith(JSON.stringify(model))
  })

  test('仅查看默认分支再暂存时，不会将它改成始终为真的条件分支', () => {
    const context = {
      activeElement: { baseType: 'edge' }, edgeCondMode: 'visual',
      edgeConditionRoot: { type: 'group', op: 'AND', children: [] },
      edgeProps: { conditionExpr: '', conditionConfig: null }, onEdgeChange: vi.fn(),
    }
    designer.methods.persistEdgeConditionDraft.call(context)
    expect(context.edgeProps.conditionExpr).toBe('')
    expect(context.edgeProps.conditionConfig).toBeNull()
  })

  test('旧配置的显式恒真表达式不能因查看属性被改成默认分支，主动清空条件才转换', () => {
    const root = { type: 'group', op: 'AND', children: [] }
    const context = {
      activeElement: { baseType: 'edge' }, edgeCondMode: 'visual',
      edgeConditionRoot: root,
      edgeProps: { conditionExpr: 'true', conditionConfig: root }, onEdgeChange: vi.fn(),
    }
    designer.methods.persistEdgeConditionDraft.call(context)
    expect(context.edgeProps.conditionExpr).toBe('true')
    expect(context.onEdgeChange).not.toHaveBeenCalled()
    designer.methods.persistEdgeConditionDraft.call(context, true)
    expect(context.edgeProps.conditionExpr).toBe('')
    expect(context.edgeProps.conditionConfig).toBeNull()
  })

  test.each(['legacy', 'logicflow'])('%s 模型加载、编译序列化与再次加载保留脚本引用 ID', async format => {
    let graph = { nodes: [], edges: [] }
    const conditionExpression = 'taxpayerType == "一般纳税人"'
    const scriptVarRefs = [{ refCode: 'taxpayerType', varId: 255, refType: 'VARIABLE' }]
    const source = {
      nodes: [
        { id: 'start', type: 'start', x: 100, y: 100 },
        { id: 'end', type: 'end', x: 300, y: 100 }
      ],
      edges: [{ id: 'condition', source: 'start', target: 'end', conditionExpression }],
      scriptVarRefs
    }
    if (format === 'logicflow') source.logicflow = designer.methods.convertLegacyModel(source)
    const context = {
      viewRevision: { modelJson: JSON.stringify(source) },
      lf: {
        render: vi.fn(data => { graph = data }),
        getGraphData: () => graph,
        setDefaultEdgeType: vi.fn(),
        graphModel: { edges: [] }
      },
      convertLegacyModel: designer.methods.convertLegacyModel,
      lfTypeToBackend: designer.methods.lfTypeToBackend,
      refreshStartNodeState: vi.fn(),
      updateZoom: vi.fn(),
      _syncModelVarRefs: vi.fn(),
      initializeDesignerDraftTracking: vi.fn(),
      serializeDesignerDraft() {
        return JSON.stringify(designer.methods.buildBackendModel.call(this, false))
      },
      $nextTick: callback => callback(),
      $message: { error: vi.fn() }
    }

    await designer.methods.loadContent.call(context)
    const serialized = context.serializeDesignerDraft()
    expect(context.$message.error).not.toHaveBeenCalled()
    expect(JSON.parse(serialized)).toMatchObject({
      scriptVarRefs,
      edges: [{ conditionExpression }]
    })

    context.viewRevision = { modelJson: serialized }
    await designer.methods.loadContent.call(context)
    expect(JSON.parse(context.serializeDesignerDraft()).scriptVarRefs).toEqual(scriptVarRefs)

    context.viewRevision = { modelJson: JSON.stringify({ ...source, scriptVarRefs: undefined }) }
    await designer.methods.loadContent.call(context)
    expect(JSON.parse(context.serializeDesignerDraft()).scriptVarRefs).toEqual([])
  })

  test('锚点轻微拖动且未创建连线时仍打开快捷新增菜单', () => {
    const payload = { data: { id: 'task_1' }, nodeModel: { id: 'task' }, e: { clientX: 106, clientY: 100 } }
    const context = { anchorGesture: null, openAnchorMenu: vi.fn() }

    designer.methods.onAnchorMouseDown.call(context, {
      ...payload,
      e: { clientX: 100, clientY: 100 }
    })
    designer.methods.onAnchorDrag.call(context, payload)
    designer.methods.onAnchorDragEnd.call(context, payload)

    expect(context.openAnchorMenu).toHaveBeenCalledWith(payload)
    expect(context.anchorGesture).toBeNull()
  })

  test('锚点明显拖动时不打开快捷新增菜单', () => {
    const payload = { data: { id: 'task_1' }, nodeModel: { id: 'task' }, e: { clientX: 120, clientY: 100 } }
    const context = { anchorGesture: null, openAnchorMenu: vi.fn() }

    designer.methods.onAnchorMouseDown.call(context, {
      ...payload,
      e: { clientX: 100, clientY: 100 }
    })
    designer.methods.onAnchorDrag.call(context, payload)
    designer.methods.onAnchorDragEnd.call(context, payload)

    expect(context.openAnchorMenu).not.toHaveBeenCalled()
    expect(context.anchorGesture).toBeNull()
  })

  test('图首次渲染完成后再创建默认开启的小地图', () => {
    const miniMap = { isShow: false, show: vi.fn(), hide: vi.fn() }
    const context = { miniMapVisible: true, lf: { extension: { miniMap } } }

    designer.methods.onGraphRendered.call(context)

    expect(miniMap.show).toHaveBeenCalledTimes(1)
    expect(miniMap.hide).not.toHaveBeenCalled()
  })

  test('缩放输入使用目标绝对比例并同步 LogicFlow 实际百分比', () => {
    let scale = 1.1
    const context = {
      zoomInput: '125%',
      zoomPercent: 110,
      lf: {
        getTransform: () => ({ SCALE_X: scale }),
        zoom: vi.fn(targetScale => { scale = targetScale }),
      },
      updateZoom: designer.methods.updateZoom,
      $nextTick: callback => callback(),
    }

    designer.methods.onZoomInputChange.call(context)

    expect(context.lf.zoom).toHaveBeenCalledWith(1.25)
    expect(context.zoomPercent).toBe(125)
    expect(context.zoomInput).toBe('125%')
  })

  test('收到画布变换事件时立即显示实际缩放比例', () => {
    const context = {
      zoomPercent: 100,
      zoomInput: '100%',
      lf: { getTransform: () => ({ SCALE_X: 1 }) },
      $nextTick: vi.fn(),
    }

    designer.methods.updateZoom.call(context, { SCALE_X: 1.26 })

    expect(context.zoomPercent).toBe(126)
    expect(context.zoomInput).toBe('126%')
    expect(context.$nextTick).not.toHaveBeenCalled()
  })

  test('分组仅写入 logicflow 画布数据，不进入业务节点和连线', () => {
    const graph = {
      nodes: [
        { id: 'group-1', type: 'dynamic-group', x: 200, y: 150, properties: { children: ['start-1', 'task-1'] } },
        { id: 'start-1', type: 'start-event', x: 120, y: 150, properties: { nodeName: '开始' } },
        { id: 'task-1', type: 'script-task', x: 280, y: 150, properties: { nodeName: '执行动作', actionData: [] } }
      ],
      edges: [
        { id: 'edge-1', type: 'polyline', sourceNodeId: 'start-1', targetNodeId: 'task-1', properties: {} }
      ]
    }
    const context = {
      lf: {
        getGraphData: () => graph,
        graphModel: { edges: [{ id: 'edge-1', virtual: false }] }
      },
      activeElement: null,
      edgeCondMode: 'script',
      edgeConditionRoot: null,
      globalEdgeLineType: 'polyline',
      lfTypeToBackend: designer.methods.lfTypeToBackend
    }

    const model = designer.methods.buildBackendModel.call(context)

    expect(model.nodes.map(node => node.id)).toEqual(['start-1', 'task-1'])
    expect(model.edges.map(edge => edge.id)).toEqual(['edge-1'])
    expect(model.logicflow.nodes.map(node => node.id)).toEqual(['group-1', 'start-1', 'task-1'])
    expect(model.logicflow.nodes[0].properties.children).toEqual(['start-1', 'task-1'])
  })

  test('一键美化只渲染布局副本且不触发保存', () => {
    const graph = createHorizontalGraph()
    const snapshot = JSON.parse(JSON.stringify(graph))
    const context = {
      lf: {
        getGraphData: vi.fn(() => graph),
        graphModel: { edges: graph.edges.map(edge => ({ id: edge.id, virtual: false })) },
        render: vi.fn(),
        fitView: vi.fn()
      },
      handleSave: vi.fn(),
      handleCompile: vi.fn(),
      updateZoom: vi.fn(),
      $nextTick: callback => callback(),
      $message: { info: vi.fn(), success: vi.fn(), error: vi.fn() }
    }

    designer.methods.beautifyGraph.call(context)

    expect(context.lf.render).toHaveBeenCalledTimes(1)
    const rendered = context.lf.render.mock.calls[0][0]
    expect(rendered).not.toBe(graph)
    expect(rendered.nodes[1].x).toBeGreaterThan(rendered.nodes[0].x)
    expect(rendered.nodes[1].y).toBe(rendered.nodes[0].y)
    expect(context.handleSave).not.toHaveBeenCalled()
    expect(context.handleCompile).not.toHaveBeenCalled()
    expect(graph).toEqual(snapshot)
  })
})

describe.each(DESIGNERS)('%s锚点连线提示', (name, designer) => {
  test('轻微拖动命中原节点时不提示不允许添加连线', () => {
    const context = {
      anchorGesture: null,
      openAnchorMenu: vi.fn(),
      $message: { warning: vi.fn() }
    }
    const payload = { data: { id: 'task_1' }, nodeModel: { id: 'task' }, e: { clientX: 106, clientY: 100 } }

    designer.methods.onAnchorMouseDown.call(context, {
      ...payload,
      e: { clientX: 100, clientY: 100 }
    })
    designer.methods.onAnchorDrag.call(context, payload)
    designer.methods.handleConnectionNotAllowed?.call(context, { msg: '不允许添加连线' })

    expect(context.$message.warning).not.toHaveBeenCalled()
  })

  test('明显拖动产生非法连线时保留提示', () => {
    const context = {
      anchorGesture: null,
      openAnchorMenu: vi.fn(),
      $message: { warning: vi.fn() }
    }
    const payload = { data: { id: 'task_1' }, nodeModel: { id: 'task' }, e: { clientX: 120, clientY: 100 } }

    designer.methods.onAnchorMouseDown.call(context, {
      ...payload,
      e: { clientX: 100, clientY: 100 }
    })
    designer.methods.onAnchorDrag.call(context, payload)
    designer.methods.handleConnectionNotAllowed?.call(context, { msg: '不允许添加连线' })

    expect(context.$message.warning).toHaveBeenCalledWith('不允许添加连线')
  })
})
