import { shallowMount } from '@test-utils'
import { nextTick } from 'vue'
import LineageGraph from '@/views/lineage/LineageGraph.vue'
import * as lineageApi from '@/api/lineage'

test('点击色块打开节点信息，实际拖动只更新位置', () => {
  const wrapper = mountPage()
  const model = { x: 100, y: 100, properties: { nodeId: 'VARIABLE:1' } }
  const ctx = wrapper.vm
  ctx.lf = { getNodeModelById: () => model, getTransform: () => ({ SCALE_X: 1 }), selectElementById: vi.fn(), graphModel: { moveNode2Coordinate: vi.fn() }, destroy: vi.fn() }
  ctx.beginLogicFlowNodeDrag('CURRENT', { button: 0, clientX: 10, clientY: 20 })
  document.dispatchEvent(new MouseEvent('pointerup'))
  expect(ctx.selectedNodeId).toBe('VARIABLE:1')
  expect(ctx.lf.selectElementById).toHaveBeenCalledWith('CURRENT')
  ctx.selectedNodeId = null
  ctx.beginLogicFlowNodeDrag('CURRENT', { button: 0, clientX: 10, clientY: 20 })
  document.dispatchEvent(new MouseEvent('pointermove', { clientX: 40, clientY: 50 }))
  document.dispatchEvent(new MouseEvent('pointerup'))
  expect(ctx.selectedNodeId).toBeNull()
  expect(ctx.lf.graphModel.moveNode2Coordinate).toHaveBeenCalled()
  wrapper.unmount()
})



function graphResponse() {
  return {
    startNode: {
      id: 'VARIABLE:1', refId: 1, type: 'VARIABLE', code: 'score', label: '评分',
      hasUpstream: true, hasDownstream: true
    },
    nodes: [
      { id: 'DATASOURCE:8', refId: 8, type: 'DATASOURCE', code: 'credit', label: '征信源', hasUpstream: true, hasDownstream: true },
      { id: 'API:7', refId: 7, type: 'API', code: 'score_api', label: '评分API', hasUpstream: true, hasDownstream: true },
      { id: 'VARIABLE:1', refId: 1, type: 'VARIABLE', code: 'score', label: '评分', hasUpstream: true, hasDownstream: true },
      { id: 'RULE:9', refId: 9, type: 'RULE', code: 'approve', label: '审批规则', hasUpstream: true, hasDownstream: true },
      { id: 'VARIABLE:2', refId: 2, type: 'VARIABLE', code: 'result', label: '结果', hasUpstream: true, hasDownstream: true }
    ],
    edges: [
      { from: 'DATASOURCE:8', to: 'API:7', label: '包含API' },
      { from: 'API:7', to: 'VARIABLE:1', label: '接口取数' },
      { from: 'VARIABLE:1', to: 'RULE:9', label: '规则输入' },
      { from: 'RULE:9', to: 'VARIABLE:2', label: '规则输出' }
    ]
  }
}

function mountPage() {
  lineageApi.listLineageOptions.mockResolvedValue({
    data: [{ type: 'VARIABLE', id: 1, displayName: '风险分 (riskScore)' }]
  })
  return shallowMount(LineageGraph, {
    mocks: {
      $message: { warning: vi.fn(), error: vi.fn() }
    },
    stubs: {
      'graph-toolbar': false,
      'el-form': true,
      'el-form-item': true,
      'el-select': true,
      'el-option': true,
      'el-radio-group': true,
      'el-radio-button': true,
      'el-button': true
    }
  })
}

// 复现 credit_apply_count_1m：项目直连结果，多个规则共享项目和对象字段。
function sharedOutputGraph() {
  const startNode = { id: 'VARIABLE:311', refId: 311, type: 'VARIABLE', code: 'credit_apply_count_1m', label: '近1个月授信申请次数' }
  const object = { id: 'DATA_OBJECT:12', refId: 12, type: 'DATA_OBJECT', code: 'request' }
  return {
    startNode,
    nodes: [startNode,
      { id: 'PROJECT:4', refId: 4, type: 'PROJECT', code: 'project' },
      ...[32, 34, 30].map(id => ({ id: `RULE:${id}`, refId: id, type: 'RULE', code: `rule${id}`, hasUpstream: true })),
      { id: 'DATA_FIELD:125', refId: 125, type: 'DATA_FIELD', code: 'gaid', dataObject: object }
    ],
    edges: [
      { from: 'PROJECT:4', to: startNode.id, label: '项目包含' },
      ...[32, 34, 30].flatMap(id => [
        { from: 'PROJECT:4', to: `RULE:${id}`, label: '项目包含' },
        { from: 'DATA_FIELD:125', to: `RULE:${id}`, label: '规则输入' },
        { from: `RULE:${id}`, to: startNode.id, label: '规则输出' }
      ])
    ]
  }
}

afterEach(() => vi.clearAllMocks())

describe('LineageGraph', () => {
  test('修饰键切换节点选区，居中对齐沿用精确画布坐标并保留未选节点', async () => {
    const wrapper = mountPage()
    try {
      const vm = wrapper.vm
      vm.loadInitialGraph(graphResponse())
      vm.positionOffset = { left: 13, top: 21 }
      await nextTick()
      const mockCanvas = {
        getNodeModelById: id => vm.graphData.nodes.find(node => node.id === id),
        clearSelectElements: vi.fn(), selectElementById: vi.fn(), deselectElementById: vi.fn(),
        render: vi.fn(), fitView: vi.fn(), getTransform: () => ({ SCALE_X: 1 }), destroy: vi.fn(),
      }
      vm.lf = mockCanvas
      const click = (id, modifiers) => {
        vm.beginLogicFlowNodeDrag(id, { button: 0, clientX: 10, clientY: 10, ...modifiers })
        document.dispatchEvent(new MouseEvent('pointerup'))
      }
      click('CURRENT', {})
      expect(vm.selectedNodeId).toBe('VARIABLE:1')
      click('API:7', { shiftKey: true })
      expect(vm.selectedModelIds).toEqual(['CURRENT', 'API:7'])
      expect(vm.selectedNodeId).toBeNull()
      click('API:7', { ctrlKey: true })
      expect(vm.selectedModelIds).toEqual(['CURRENT'])
      click('API:7', { metaKey: true })
      expect(vm.positionOverrides).toEqual({})

      // 两个节点已经过一次不对称移动，中心线恰好落在网格之间。
      vm.positionOverrides = { CURRENT: { left: 201, top: 20 }, 'API:7': { left: 250, top: 103 } }
      const third = vm.graphData.nodes.find(node => node.id === 'RULE:9')
      vm.alignSelectedNodes('middle')
      await nextTick()
      const rendered = mockCanvas.render.mock.lastCall[0].nodes
      expect(rendered.find(node => node.id === 'CURRENT')).toMatchObject({ x: 301, y: 105.5 })
      expect(rendered.find(node => node.id === 'API:7')).toMatchObject({ x: 350, y: 105.5 })
      expect(rendered.find(node => node.id === 'RULE:9')).toEqual(third)
      expect(mockCanvas.fitView).not.toHaveBeenCalled()
      vm.query.direction = 'DOWNSTREAM'
      await nextTick()
      expect(vm.selectedModelIds).toEqual(['CURRENT'])
      vm.resetGraph()
      expect(vm.positionOverrides).toEqual({})
      expect(vm.selectedModelIds).toEqual([])
    } finally { wrapper.unmount() }
  })
  test('切换节点类型时迟到的候选项和图不会写入新起点', async () => {
    const wrapper = mountPage()
    try {
      await nextTick()
      let finishOptions, finishGraph
      lineageApi.listLineageOptions.mockImplementationOnce(() => new Promise(resolve => { finishOptions = resolve }))
      const oldSearch = wrapper.vm.loadOptions('旧变量')
      wrapper.vm.query.nodeId = 1
      lineageApi.getLineageGraph.mockImplementationOnce(() => new Promise(resolve => { finishGraph = resolve }))
      const oldGraph = wrapper.vm.loadGraph()
      lineageApi.listLineageOptions.mockResolvedValueOnce({ data: [{ type: 'RULE', id: 9, displayName: '新规则' }] })
      wrapper.vm.query.nodeType = 'RULE'
      wrapper.vm.onNodeTypeChange()
      finishOptions({ data: [{ type: 'VARIABLE', id: 1, displayName: '旧变量' }] })
      finishGraph({ data: graphResponse() })
      await Promise.all([oldSearch, oldGraph])
      expect(wrapper.vm.options.map(item => item.type)).toEqual(['RULE'])
      expect(wrapper.vm.startNode).toBeNull()
      expect(wrapper.vm.knownEdges).toEqual([])
    } finally { wrapper.unmount() }
  })

  test('方向在首次出图前改变时，画布取得新方向的关系', async () => {
    const wrapper = mountPage()
    try {
      wrapper.vm.query.nodeId = 1
      wrapper.vm.query.direction = 'UPSTREAM'
      let finishOld
      lineageApi.getLineageGraph.mockImplementationOnce(() => new Promise(resolve => { finishOld = resolve }))
      const old = wrapper.vm.loadGraph()
      const fresh = graphResponse()
      lineageApi.getLineageGraph.mockResolvedValueOnce({ data: fresh })
      wrapper.vm.query.direction = 'DOWNSTREAM'
      await wrapper.vm.onDirectionChange('DOWNSTREAM')
      finishOld({ data: { startNode: fresh.startNode, nodes: [], edges: [] } })
      await old
      expect(wrapper.vm.downstreamRoots.map(item => item.node.id)).toEqual(['RULE:9'])
      expect(wrapper.vm.loadedDirections).toEqual({ UPSTREAM: false, DOWNSTREAM: true })
    } finally { wrapper.unmount() }
  })
  test('初次生成与嵌入图默认使用直线并关闭小地图，仍可手动开关', async () => {
    const wrapper = mountPage()
    try {
      wrapper.vm.loadInitialGraph(graphResponse())
      await nextTick()
      const miniMap = { show: vi.fn(), hide: vi.fn() }
      wrapper.vm.lf = { extension: { miniMap }, destroy: vi.fn() }
      expect(wrapper.vm.graphData.edges.length).toBeGreaterThan(0)
      expect(wrapper.vm.graphData.edges.every(edge => edge.type === 'line')).toBe(true)
      wrapper.vm.onGraphRendered()
      expect(miniMap.show).not.toHaveBeenCalled()
      expect(miniMap.hide).toHaveBeenCalledOnce()
      wrapper.vm.toggleMiniMap()
      expect(miniMap.show).toHaveBeenCalledOnce()
      wrapper.vm.toggleMiniMap()
      expect(miniMap.hide).toHaveBeenCalledTimes(2)
    } finally { wrapper.unmount() }
  })

  test('主题变化刷新默认网格和背景，保留自定义颜色、透明度及当前视角', async () => {
    const root = document.documentElement
    const originalStyle = root.getAttribute('style')
    const wrapper = mountPage()
    await nextTick()
    const updateGridOptions = vi.fn()
    const updateBackgroundOptions = vi.fn()
    const render = vi.fn()
    wrapper.vm.lf = {
      graphModel: { grid: { config: {} }, updateGridOptions, updateBackgroundOptions },
      updateEditConfig: vi.fn(), render, destroy: vi.fn(),
    }
    const switchTheme = (grid, background) => {
      root.style.setProperty('--el-color-primary-light-7', grid)
      root.style.setProperty('--tianshu-bg-workspace', background)
      window.dispatchEvent(new CustomEvent('tianshu-theme-change'))
    }
    try {
      wrapper.vm.viewport = { x: 123, y: -40, scale: 1.25 }
      switchTheme('#c4b5fd', '#0f1629')
      expect(updateGridOptions.mock.lastCall?.[0].config.color).toBe('#c4b5fd')
      expect(updateBackgroundOptions).toHaveBeenLastCalledWith({ backgroundColor: '#0f1629', opacity: 1 })
      wrapper.vm.onCanvasSettingsChange({ backgroundOpacity: 0.35 })
      expect(updateBackgroundOptions).toHaveBeenLastCalledWith({ backgroundColor: '#0f1629', opacity: 0.35 })
      wrapper.vm.onCanvasSettingsChange({ gridColor: '#123456', backgroundEnabled: true, backgroundColor: '#456789' })
      switchTheme('#fbcfe8', '#f6f8fc')
      expect(updateGridOptions.mock.lastCall[0].config.color).toBe('#123456')
      expect(updateBackgroundOptions).toHaveBeenLastCalledWith({ backgroundColor: '#456789', opacity: 0.35 })
      wrapper.vm.onCanvasSettingsChange({ gridColor: '', backgroundEnabled: false, backgroundOpacity: 0 })
      expect(updateGridOptions.mock.lastCall[0].config.color).toBe('#fbcfe8')
      expect(updateBackgroundOptions).toHaveBeenLastCalledWith({ backgroundColor: '#f6f8fc', opacity: 0 })
      expect(wrapper.vm.viewport).toEqual({ x: 123, y: -40, scale: 1.25 })
      expect(render).not.toHaveBeenCalled()
    } finally {
      const remove = vi.spyOn(window, 'removeEventListener')
      const listener = wrapper.vm.applyCanvasSettings
      wrapper.unmount()
      expect(remove).toHaveBeenCalledWith('tianshu-theme-change', listener)
      remove.mockRestore()
      if (originalStyle === null) root.removeAttribute('style')
      else root.setAttribute('style', originalStyle)
    }
  })

  test('LogicFlow真实transform事件同步画布比例和平移及工具栏，不写只读计算属性', async () => {
    const wrapper = mountPage()
    await wrapper.setData({ startNode: graphResponse().startNode })
    wrapper.vm.lf = { getTransform: vi.fn(), destroy: vi.fn() }
    console.warn.mockClear()
    try {
      wrapper.vm.updateZoom({ type: 'zoom', transform: { SCALE_X: 1.4, TRANSLATE_X: 64, TRANSLATE_Y: -12 } })
      await nextTick()
      expect(wrapper.vm.viewport).toEqual({ x: 64, y: -12, scale: 1.4 })
      expect(wrapper.find('.zoom-percent').text()).toBe('140%')
      expect(wrapper.vm.zoomInput).toBe('140%')
      expect(console.warn.mock.calls.filter(args => args.join(' ').includes('zoomPercent'))).toHaveLength(0)
    } finally { wrapper.unmount() }
  })

  test('适配或重置后从画布读取实际缩放并更新两个控件，不能产生readonly警告', async () => {
    const wrapper = mountPage()
    await wrapper.setData({ startNode: graphResponse().startNode })
    wrapper.vm.lf = { getTransform: () => ({ SCALE_X: 0.75, TRANSLATE_X: 20, TRANSLATE_Y: 30 }), destroy: vi.fn() }
    console.warn.mockClear()
    try {
      wrapper.vm.updateZoom()
      await nextTick()
      expect(wrapper.vm.viewport.scale).toBe(0.75)
      expect(wrapper.find('.zoom-percent').text()).toBe('75%')
      expect(wrapper.vm.zoomInput).toBe('75%')
      expect(console.warn.mock.calls.filter(args => args.join(' ').includes('zoomPercent'))).toHaveLength(0)
    } finally { wrapper.unmount() }
  })

  test.each([['250%', 2, '200%'], ['25%', 0.4, '40%']])('输入%s与画布实际40–200%%边界一致', async (input, expected, label) => {
    const wrapper = mountPage()
    await wrapper.setData({ startNode: graphResponse().startNode })
    let scale = 1
    wrapper.vm.lf = {
      getTransform: () => ({ SCALE_X: scale }),
      // 与真实LogicFlow一致：越界请求被拒绝，不能用接受任意值的fake掩盖问题。
      zoom: vi.fn(value => { if (value >= 0.4 && value <= 2) scale = value }),
      destroy: vi.fn(),
    }
    try {
      wrapper.vm.zoomInput = input
      wrapper.vm.onZoomInputChange()
      await nextTick()
      expect(wrapper.vm.lf.zoom).toHaveBeenCalledWith(expected)
      expect(scale).toBe(expected)
      expect(wrapper.vm.zoomInput).toBe(label)
      expect(wrapper.find('.zoom-percent').text()).toBe(label)
    } finally { wrapper.unmount() }
  })

  test.each(['line', 'bezier', 'polyline'])('跨层血缘图一键美化保留 %s 连线和全部依赖', async lineType => {
    const wrapper = mountPage()
    const data = graphResponse()
    data.nodes = data.nodes.slice(0, 3)
    data.nodes.push({ id: 'PROJECT:5', type: 'PROJECT', refId: 5, code: 'project' })
    data.edges = data.edges.slice(0, 2)
    data.edges.push({ from: 'PROJECT:5', to: 'DATASOURCE:8', label: '项目包含' }, { from: 'PROJECT:5', to: 'VARIABLE:1', label: '项目包含' })
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()
    const positions = wrapper.vm.mindMapLayout.positions
    const shortcut = wrapper.vm.edgeLines.find(edge => edge.fromId === 'PROJECT:5' && edge.toId === 'CURRENT')
    expect(positions['DATASOURCE:8'].top).toBe(positions['API:7'].top)
    expect(positions['PROJECT:5'].top).toBe(positions.CURRENT.top)
    expect(positions['API:7'].top).not.toBe(positions.CURRENT.top)
    expect(shortcut.path.match(/ C /g).length).toBeGreaterThan(1)
    expect(wrapper.vm.edgeLines).toHaveLength(4)
    expect(wrapper.vm.mindMapLayout.width).toBeLessThan(1400)
    // 直线用首次出图的默认值，覆盖尚未操作连线选择器的情形。
    if (lineType !== 'line') await wrapper.setData({ globalEdgeLineType: lineType })
    wrapper.vm.positionOverrides = { CURRENT: { left: 0, top: 0 } }
    wrapper.vm.resetToBestLayout()
    expect(wrapper.vm.mindMapLayout.positions).toEqual(positions)
    await nextTick()
    const { nodes, edges } = wrapper.vm.graphData
    expect(edges).toHaveLength(4)
    expect(edges.every(edge => edge.type === lineType)).toBe(true)
    const routed = edges.find(edge => edge.id === shortcut.key)
    if (lineType === 'polyline') {
      const project = nodes.find(node => node.id === 'PROJECT:5')
      const current = nodes.find(node => node.id === 'CURRENT')
      expect(routed.pointsList[0]).toEqual({ x: project.x + 100, y: project.y })
      expect(routed.pointsList.at(-1)).toEqual({ x: current.x - 100, y: current.y })
    } else {
      expect(routed).not.toHaveProperty('pointsList')
    }
    wrapper.unmount()
  })

  test.each(['UPSTREAM', 'DOWNSTREAM'])('%s 对象字段按父子关系向外逐级展开，收起后可恢复', async direction => {
    const wrapper = mountPage()
    const startNode = { id: 'RULE:1', refId: 1, type: 'RULE', code: 'rule' }
    const object = { id: 'DATA_OBJECT:2', refId: 2, type: 'DATA_OBJECT', code: 'request' }
    const parent = { id: 'DATA_FIELD:3', refId: 3, type: 'DATA_FIELD', code: 'profile', dataObject: object, parentNodeId: object.id, hasFieldChildren: true }
    const child = { id: 'DATA_FIELD:4', refId: 4, type: 'DATA_FIELD', code: 'credit', dataObject: object, parentNodeId: parent.id, ancestorFields: [parent], hasFieldChildren: true }
    const leaf = { id: 'DATA_FIELD:5', refId: 5, type: 'DATA_FIELD', code: 'score', dataObject: object, parentNodeId: child.id, ancestorFields: [parent, child] }
    wrapper.vm.query.nodeId = 1
    wrapper.vm.query.nodeType = 'RULE'
    wrapper.vm.query.direction = direction
    const from = direction === 'UPSTREAM' ? child.id : startNode.id
    const to = direction === 'UPSTREAM' ? startNode.id : child.id
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: { startNode, nodes: [startNode, child], edges: [{ from, to, label: '规则字段' }] } })
    await wrapper.vm.loadGraph()
    const branch = id => wrapper.vm.visibleBranches.find(item => item.branch.node.id === id)?.branch
    const ids = () => wrapper.vm.visibleBranches.map(item => item.branch.node.id)
    expect(ids()).toEqual([object.id])
    await wrapper.vm.toggleBranch(branch(object.id))
    expect(ids()).toEqual([object.id, parent.id])
    await wrapper.vm.toggleBranch(branch(parent.id))
    expect(ids()).toEqual([object.id, parent.id, child.id])
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: { startNode: child, nodes: [child, leaf], edges: [{ from: child.id, to: leaf.id, label: '包含字段' }] } })
    await wrapper.vm.toggleBranch(branch(child.id))
    expect(lineageApi.getLineageGraph).toHaveBeenLastCalledWith({ nodeType: 'DATA_FIELD', nodeId: 4, direction: 'DOWNSTREAM', maxDepth: 1 })
    const chain = ['CURRENT', object.id, parent.id, child.id, leaf.id]
    if (direction === 'UPSTREAM') chain.reverse()
    for (let i = 1; i < chain.length; i++) {
      expect(wrapper.vm.nodePosition(chain[i - 1]).left).toBeLessThan(wrapper.vm.nodePosition(chain[i]).left)
      expect(wrapper.vm.edgeLines.some(edge => edge.fromId === chain[i - 1] && edge.toId === chain[i])).toBe(true)
    }
    const before = wrapper.vm.edgeLines.map(edge => edge.key).sort()
    await wrapper.vm.toggleBranch(branch(parent.id))
    expect(ids()).toEqual([object.id, parent.id])
    await wrapper.vm.toggleBranch(branch(parent.id))
    expect(wrapper.vm.edgeLines.map(edge => edge.key).sort()).toEqual(before)
    await wrapper.vm.toggleBranch(branch(object.id))
    expect(ids()).toEqual([object.id])
    wrapper.unmount()
  })

  test('项目直连结果时仍排在规则上游，展开对象不会改变规则依赖层级', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 311
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: sharedOutputGraph() })
    await wrapper.vm.loadGraph()
    const assertForwardEdges = () => {
      for (const edge of wrapper.vm.edgeLines) {
        expect(wrapper.vm.nodePosition(edge.fromId).left, edge.key).toBeLessThan(wrapper.vm.nodePosition(edge.toId).left)
      }
      const rules = wrapper.vm.visibleBranches.filter(item => item.branch.node.type === 'RULE')
      expect(new Set(rules.map(item => wrapper.vm.nodePosition(item.branch.instanceId).left)).size).toBe(1)
    }
    assertForwardEdges()
    await wrapper.vm.toggleBranch(wrapper.vm.visibleBranches.find(item => item.branch.objectGroup).branch)
    assertForwardEdges()
    await wrapper.vm.toggleBranch(wrapper.vm.upstreamRoots.find(branch => branch.node.id === 'RULE:32'))
    assertForwardEdges()
    wrapper.unmount()
  })

  test('收起部分规则保留共享依赖连线，全部收起才隐藏独有对象', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 311
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: sharedOutputGraph() })
    await wrapper.vm.loadGraph()
    const originalEdges = wrapper.vm.edgeLines.map(edge => edge.key).sort()
    const rules = wrapper.vm.upstreamRoots.filter(branch => branch.node.type === 'RULE')
    await wrapper.vm.toggleBranch(rules[0])
    expect(wrapper.vm.edgeLines.map(edge => edge.key).sort()).toEqual(originalEdges)
    await wrapper.vm.toggleBranch(rules[1])
    expect(wrapper.vm.edgeLines.map(edge => edge.key).sort()).toEqual(originalEdges)
    await wrapper.vm.toggleBranch(rules[2])
    expect(wrapper.vm.visibleBranches.some(item => item.branch.node.type === 'DATA_OBJECT')).toBe(false)
    expect(wrapper.vm.edgeLines.filter(edge => edge.label === '项目包含')).toHaveLength(4)
    await wrapper.vm.toggleBranch(rules[0])
    expect(wrapper.vm.edgeLines.map(edge => edge.key).sort()).toEqual(originalEdges)
    wrapper.unmount()
  })

  test('对象在下游时先展示对象再展示字段和依赖规则，不额外跨层', async () => {
    const wrapper = mountPage()
    const data = sharedOutputGraph()
    const object = data.nodes.find(node => node.type === 'DATA_FIELD').dataObject
    data.nodes.push(object)
    data.startNode = data.nodes.find(node => node.type === 'PROJECT')
    data.edges.push({ from: 'PROJECT:4', to: object.id, label: '项目包含' },
      { from: object.id, to: 'DATA_FIELD:125', label: '包含字段' })
    wrapper.vm.query.nodeId = 4
    wrapper.vm.query.nodeType = 'PROJECT'
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()
    const objectBranch = wrapper.vm.visibleBranches.find(item => item.branch.node.type === 'DATA_OBJECT').branch
    const sourceX = wrapper.vm.nodePosition('CURRENT').left
    const objectX = wrapper.vm.nodePosition(objectBranch.instanceId).left
    const ruleX = wrapper.vm.nodePosition('RULE:32').left
    expect(objectX).toBeGreaterThan(sourceX)
    expect(objectX).toBeLessThan(ruleX)
    await wrapper.vm.toggleBranch(objectBranch)
    expect(wrapper.vm.nodePosition('DATA_OBJECT:12').left).toBeLessThan(wrapper.vm.nodePosition('DATA_FIELD:125').left)
    expect(wrapper.vm.nodePosition('DATA_FIELD:125').left).toBeLessThan(wrapper.vm.nodePosition('RULE:32').left)
    wrapper.unmount()
  })
  test('空画布不注册滚轮监听，生成后缩放并阻止页面滚动，重置后移除监听', async () => {
    const addListener = vi.spyOn(Element.prototype, 'addEventListener')
    const removeListener = vi.spyOn(Element.prototype, 'removeEventListener')
    const wrapper = mountPage()
    try {
      const graphWrap = wrapper.find('.graph-wrap').element
      const wheelCalls = () => addListener.mock.calls.filter((args, index) =>
        addListener.mock.contexts[index] === graphWrap && args[0] === 'wheel'
      )
      expect(wheelCalls()).toHaveLength(0)

      wrapper.vm.query.nodeId = 1
      lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })
      await wrapper.vm.loadGraph()
      await nextTick()
      expect(wheelCalls()).toHaveLength(1)
      expect(wheelCalls()[0][2]).toEqual({ passive: false })
      wrapper.vm.viewport = { x: 0, y: 0, scale: 1 }
      const wheel = new WheelEvent('wheel', { deltaY: -100, cancelable: true })
      graphWrap.dispatchEvent(wheel)
      expect(wheel.defaultPrevented).toBe(true)
      expect(wrapper.vm.viewport.scale).toBeCloseTo(1.1)

      wrapper.vm.resetGraph()
      await nextTick()
      expect(removeListener.mock.calls.some((args, index) =>
        removeListener.mock.contexts[index] === graphWrap && args[0] === 'wheel'
      )).toBe(true)
      const emptyWheel = new WheelEvent('wheel', { deltaY: -100, cancelable: true })
      graphWrap.dispatchEvent(emptyWheel)
      expect(emptyWheel.defaultPrevented).toBe(false)
    } finally {
      wrapper.unmount()
      addListener.mockRestore()
      removeListener.mockRestore()
    }
  })

  test('created 后按默认变量类型加载起点选项', async () => {
    const wrapper = mountPage()
    await nextTick()
    await new Promise(resolve => setTimeout(resolve, 0))

    expect(lineageApi.listLineageOptions).toHaveBeenCalledWith({ nodeType: 'VARIABLE', keyword: '' })
    expect(wrapper.vm.options[0].displayName).toBe('风险分 (riskScore)')
    wrapper.unmount()
  })

  test('首次生成在中间节点两侧展示上下游各两跳', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })

    await wrapper.vm.loadGraph()

    expect(lineageApi.getLineageGraph).toHaveBeenCalledWith({
      nodeType: 'VARIABLE', nodeId: 1, direction: 'ALL', maxDepth: 2
    })
    expect(wrapper.vm.upstreamRoots[0].node.id).toBe('API:7')
    expect(wrapper.vm.upstreamRoots[0].children[0].node.id).toBe('DATASOURCE:8')
    expect(wrapper.vm.downstreamRoots[0].node.id).toBe('RULE:9')
    expect(wrapper.vm.downstreamRoots[0].children[0].node.id).toBe('VARIABLE:2')
    expect(wrapper.vm.visibleBranches).toHaveLength(4)

    const current = wrapper.vm.mindMapLayout.positions.CURRENT
    const upstream = wrapper.vm.mindMapLayout.positions[wrapper.vm.upstreamRoots[0].instanceId]
    const downstream = wrapper.vm.mindMapLayout.positions[wrapper.vm.downstreamRoots[0].instanceId]
    expect(upstream.left).toBeLessThan(current.left)
    expect(downstream.left).toBeGreaterThan(current.left)
    expect(wrapper.vm.edgeLines.find(edge => edge.fromId === 'API:7').toId).toBe('CURRENT')
    expect(wrapper.vm.edgeLines.find(edge => edge.toId === 'RULE:9').fromId).toBe('CURRENT')
    wrapper.unmount()
  })

  test('首次生成后将血缘图适配到可视区域', async () => {
    const wrapper = mountPage()
    const graphWrap = wrapper.find('.graph-wrap').element
    Object.defineProperty(graphWrap, 'clientWidth', { value: 800 })
    Object.defineProperty(graphWrap, 'clientHeight', { value: 440 })
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })

    await wrapper.vm.loadGraph()
    await nextTick()

    expect(wrapper.vm.viewport.scale).toBeLessThanOrEqual(1)
    expect(wrapper.vm.viewport.x).toBeGreaterThanOrEqual(0)
    expect(wrapper.vm.viewport.y).toBeGreaterThanOrEqual(0)
    wrapper.unmount()
  })

  test('支持以画布中心缩放并限制缩放范围', () => {
    const wrapper = mountPage()
    const graphWrap = wrapper.find('.graph-wrap').element
    Object.defineProperty(graphWrap, 'clientWidth', { value: 1000 })
    Object.defineProperty(graphWrap, 'clientHeight', { value: 500 })
    graphWrap.getBoundingClientRect = () => ({ left: 0, top: 0, width: 1000, height: 500 })

    wrapper.vm.viewport = { x: 100, y: 50, scale: 1 }
    wrapper.vm.setZoom(1.25)

    expect(wrapper.vm.viewport.scale).toBe(1.25)
    expect(wrapper.vm.viewport.x).toBe(0)
    expect(wrapper.vm.viewport.y).toBe(0)

    wrapper.vm.setZoom(99)
    expect(wrapper.vm.viewport.scale).toBe(2)
    wrapper.vm.setZoom(0)
    expect(wrapper.vm.viewport.scale).toBe(0.4)
    wrapper.unmount()
  })

  test('缩放比例输入按目标比例更新画布', () => {
    const wrapper = mountPage()
    let scale = 1
    wrapper.vm.lf = {
      getTransform: () => ({ SCALE_X: scale }),
      zoom: vi.fn(targetScale => { scale = targetScale }),
      destroy: vi.fn(),
    }
    wrapper.vm.zoomInput = '125%'

    wrapper.vm.onZoomInputChange()

    expect(wrapper.vm.lf.zoom).toHaveBeenCalledWith(1.25)
    expect(wrapper.vm.zoomPercent).toBe(125)
    expect(wrapper.vm.zoomInput).toBe('125%')
    wrapper.unmount()
  })

  test('缩放到鼠标位置时将客户端坐标转换为 LogicFlow 画布坐标', () => {
    const wrapper = mountPage()
    const graphWrap = wrapper.find('.graph-wrap').element
    graphWrap.getBoundingClientRect = () => ({ left: 100, top: 200, width: 1000, height: 500 })
    let scale = 1.25
    const getPointByClient = vi.fn(() => ({ canvasOverlayPosition: { x: 120, y: 80 } }))
    const zoom = vi.fn(targetScale => { scale = targetScale })
    wrapper.vm.lf = {
      getTransform: () => ({ SCALE_X: scale }),
      graphModel: { getPointByClient },
      zoom,
      destroy: vi.fn(),
    }
    wrapper.vm.viewport = { x: 0, y: 0, scale }

    wrapper.vm.setZoom(1.5, { clientX: 280, clientY: 320 })

    expect(getPointByClient).toHaveBeenCalledWith({ x: 280, y: 320 })
    expect(zoom).toHaveBeenCalledWith(1.5, [120, 80])
    expect(wrapper.vm.viewport.scale).toBe(1.5)
    wrapper.unmount()
  })

  test('节点拖动只覆盖当前组件实例坐标并同步更新连线', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })
    await wrapper.vm.loadGraph()
    const branch = wrapper.vm.downstreamRoots[0]
    const instanceId = branch.instanceId
    const originalPosition = wrapper.vm.nodePosition(instanceId)
    const originalPath = wrapper.vm.edgeLines.find(edge => edge.toId === instanceId).path

    wrapper.vm.beginNodeDrag({ clientX: 200, clientY: 160, currentTarget: { setPointerCapture: vi.fn() } }, instanceId)
    wrapper.vm.onPointerMove({ clientX: 264, clientY: 200 })
    wrapper.vm.endPointerInteraction()

    expect(wrapper.vm.positionOverrides[instanceId]).toEqual({
      left: originalPosition.left + 64 / wrapper.vm.viewport.scale,
      top: originalPosition.top + 40 / wrapper.vm.viewport.scale
    })
    expect(wrapper.vm.edgeLines.find(edge => edge.toId === instanceId).path).not.toBe(originalPath)

    const anotherWrapper = mountPage()
    expect(anotherWrapper.vm.positionOverrides).toEqual({})
    anotherWrapper.unmount()
    wrapper.unmount()
  })

  test('LogicFlow 节点拖拽按画布坐标更新模型并保存当前位置', () => {
    const wrapper = mountPage()
    const model = { id: 'RULE:9', x: 100, y: 100 }
    wrapper.vm.lf = {
      getNodeModelById: id => id === model.id ? model : null,
      getTransform: () => ({ SCALE_X: 2 }),
      graphModel: {
        moveNode2Coordinate: vi.fn((id, x, y) => {
          if (id === model.id) Object.assign(model, { x, y })
        }),
      },
      destroy: vi.fn(),
    }

    wrapper.vm.beginLogicFlowNodeDrag(model.id, { button: 0, clientX: 100, clientY: 100 })
    document.dispatchEvent(new MouseEvent('pointermove', { clientX: 180, clientY: 140 }))
    document.dispatchEvent(new MouseEvent('pointerup', { clientX: 180, clientY: 140 }))

    expect(wrapper.vm.lf.graphModel.moveNode2Coordinate).toHaveBeenCalledWith(model.id, 140, 120, true)
    expect(wrapper.vm.positionOverrides[model.id]).toEqual({
      left: model.x - 100,
      top: model.y - 44,
    })
    wrapper.unmount()
  })

  test('可拖动画布且一键最佳分布会清除手工坐标并重新适配', async () => {
    const wrapper = mountPage()
    const graphWrap = wrapper.find('.graph-wrap').element
    Object.defineProperty(graphWrap, 'clientWidth', { value: 1000 })
    Object.defineProperty(graphWrap, 'clientHeight', { value: 500 })
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })
    await wrapper.vm.loadGraph()

    const originalViewport = { ...wrapper.vm.viewport }
    wrapper.vm.beginCanvasPan({ clientX: 100, clientY: 100, currentTarget: { setPointerCapture: vi.fn() } })
    wrapper.vm.onPointerMove({ clientX: 145, clientY: 125 })
    wrapper.vm.endPointerInteraction()
    expect(wrapper.vm.viewport.x).toBe(originalViewport.x + 45)
    expect(wrapper.vm.viewport.y).toBe(originalViewport.y + 25)

    wrapper.vm.positionOverrides = { CURRENT: { left: 16, top: 24 } }
    wrapper.vm.resetToBestLayout()
    expect(wrapper.vm.positionOverrides).toEqual({})
    expect(wrapper.vm.viewport.scale).toBeLessThanOrEqual(1)
    expect(wrapper.find('[aria-label="重置血缘图"]').exists()).toBe(true)
    wrapper.unmount()
  })

  test('第二跳节点按需展开并在收起后复用缓存', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })
    await wrapper.vm.loadGraph()
    const branch = wrapper.vm.upstreamRoots[0].children[0]
    lineageApi.getLineageGraph.mockResolvedValueOnce({
      data: {
        startNode: graphResponse().nodes[0],
        nodes: [
          graphResponse().nodes[0],
          { id: 'PROJECT:5', refId: 5, type: 'PROJECT', code: 'global', label: '全局项目', hasUpstream: false, hasDownstream: true }
        ],
        edges: [{ from: 'PROJECT:5', to: 'DATASOURCE:8', label: '项目包含' }]
      }
    })

    await wrapper.vm.toggleBranch(branch)

    expect(lineageApi.getLineageGraph).toHaveBeenLastCalledWith({
      nodeType: 'DATASOURCE', nodeId: 8, direction: 'UPSTREAM', maxDepth: 1
    })
    expect(branch.children[0].node.id).toBe('PROJECT:5')
    expect(branch.expanded).toBe(true)

    await wrapper.vm.toggleBranch(branch)
    expect(branch.expanded).toBe(false)
    await wrapper.vm.toggleBranch(branch)
    expect(branch.expanded).toBe(true)
    expect(lineageApi.getLineageGraph).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  test('收起父节点会隐藏整条后代分支', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })
    await wrapper.vm.loadGraph()

    await wrapper.vm.toggleBranch(wrapper.vm.upstreamRoots[0])

    expect(wrapper.vm.visibleBranches.map(item => item.branch.node.id)).toEqual([
      'API:7', 'RULE:9', 'VARIABLE:2'
    ])
    wrapper.unmount()
  })

  test('共享业务节点只展示一次且保留不同路径的连线', async () => {
    const wrapper = mountPage()
    const data = graphResponse()
    data.nodes.splice(2, 0,
      { id: 'API:6', refId: 6, type: 'API', code: 'backup_api', label: '备用API', hasUpstream: true, hasDownstream: true })
    data.edges.splice(1, 0,
      { from: 'DATASOURCE:8', to: 'API:6', label: '包含API' },
      { from: 'API:6', to: 'VARIABLE:1', label: '接口取数' })

    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()
    expect(wrapper.vm.visibleBranches.filter(item => item.branch.node.id === 'DATASOURCE:8')).toHaveLength(1)
    expect(wrapper.vm.edgeLines.filter(edge => edge.label === '包含API')).toHaveLength(2)
    await wrapper.vm.toggleBranch(wrapper.vm.upstreamRoots[0])
    expect(wrapper.vm.visibleBranches.filter(item => item.branch.node.id === 'DATASOURCE:8')).toHaveLength(1)
    wrapper.unmount()
  })

  test('当前路径出现循环引用时生成不可继续展开的终止节点', async () => {
    const wrapper = mountPage()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: graphResponse() })
    await wrapper.vm.loadGraph()
    const branch = wrapper.vm.downstreamRoots[0].children[0]
    lineageApi.getLineageGraph.mockResolvedValueOnce({
      data: {
        startNode: graphResponse().nodes[4],
        nodes: [graphResponse().nodes[3], graphResponse().nodes[4]],
        edges: [{ from: 'VARIABLE:2', to: 'RULE:9', label: '规则输入' }]
      }
    })

    await wrapper.vm.toggleBranch(branch)

    expect(branch.children[0].node.id).toBe('RULE:9')
    expect(branch.children[0].cycle).toBe(true)
    expect(wrapper.vm.canToggle(branch.children[0])).toBe(false)
    expect(wrapper.vm.visibleBranches.filter(item => item.branch.node.id === 'RULE:9')).toHaveLength(1)
    expect(wrapper.vm.edgeLines.some(edge => edge.label === '规则输入' && edge.fromId === branch.instanceId)).toBe(true)
    wrapper.unmount()
  })

  test('同一数据对象默认合并字段，展开后保留对象和独立字段节点', async () => {
    const wrapper = mountPage()
    const data = graphResponse()
    const object = { id: 'DATA_OBJECT:30', refId: 30, type: 'DATA_OBJECT', code: 'Request_ABC', label: '申请数据' }
    data.nodes.push(...[31, 32].map(id => ({
      id: `DATA_FIELD:${id}`, refId: id, type: 'DATA_FIELD', code: `field${id}`, label: `字段${id}`, dataObject: object
    })))
    data.edges.push(...[31, 32].map(id => ({ from: `DATA_FIELD:${id}`, to: 'VARIABLE:1', label: '输入' })))
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()
    const objects = () => wrapper.vm.visibleBranches.filter(item => item.branch.node.type === 'DATA_OBJECT')
    const fields = () => wrapper.vm.visibleBranches.filter(item => item.branch.node.type === 'DATA_FIELD')
    expect(objects()).toHaveLength(1)
    expect(fields()).toHaveLength(0)
    expect(objects()[0].branch.node.code).toBe('Request_ABC')
    await wrapper.vm.toggleBranch(objects()[0].branch)
    expect(objects()).toHaveLength(1)
    expect(fields()).toHaveLength(2)
    expect(wrapper.vm.edgeLines.filter(edge => edge.label === '所属对象')).toHaveLength(2)
    const objectPosition = wrapper.vm.nodePosition(objects()[0].branch.instanceId)
    expect(fields().every(item => wrapper.vm.nodePosition(item.branch.instanceId).left < objectPosition.left)).toBe(true)
    expect(wrapper.vm.edgeLines.some(edge => edge.fromId === object.id && edge.toId === 'CURRENT')).toBe(true)
    expect(wrapper.vm.edgeLines.some(edge => edge.fromId.startsWith('DATA_FIELD:') && edge.toId === 'CURRENT')).toBe(false)
    await wrapper.vm.toggleBranch(objects()[0].branch)
    expect(fields()).toHaveLength(0)
    expect(lineageApi.getLineageGraph).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  test('共享节点展开后点击一次即可收起所有路径上的后代', async () => {
    const wrapper = mountPage()
    const data = graphResponse()
    data.nodes.push({ id: 'API:6', refId: 6, type: 'API', code: 'backup', hasUpstream: true })
    data.edges.push({ from: 'API:6', to: 'VARIABLE:1' }, { from: 'DATASOURCE:8', to: 'API:6' })
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: {
      startNode: data.nodes[0],
      nodes: [{ id: 'PROJECT:5', refId: 5, type: 'PROJECT', code: 'project' }],
      edges: [{ from: 'PROJECT:5', to: 'DATASOURCE:8', label: '项目包含' }]
    } })
    const shared = () => wrapper.vm.visibleBranches.find(item => item.branch.node.id === 'DATASOURCE:8').branch
    await wrapper.vm.toggleBranch(shared())
    expect(wrapper.vm.visibleBranches.filter(item => item.branch.node.id === 'PROJECT:5')).toHaveLength(1)
    await wrapper.vm.toggleBranch(wrapper.vm.upstreamRoots[0])
    expect(wrapper.vm.visibleBranches.filter(item => item.branch.node.id === 'PROJECT:5')).toHaveLength(1)
    await wrapper.vm.toggleBranch(shared())
    expect(wrapper.vm.visibleBranches.filter(item => item.branch.node.id === 'PROJECT:5')).toHaveLength(0)
    wrapper.unmount()
  })

  test('提供两跳展开和静态分析边界说明', () => {
    const wrapper = mountPage()

    expect(wrapper.vm.lineageGuideCards.map(item => item.label)).toEqual([
      '选择起点',
      '两跳展开',
      '静态分析边界'
    ])
    expect(wrapper.vm.lineageGuideCards[1].detail).toContain('两层')
    expect(wrapper.vm.lineageGuideCards[2].detail).toContain('静态分析')
    wrapper.unmount()
  })

  test('选中血缘节点后从左侧展示节点信息并可关闭', async () => {
    const wrapper = mountPage()
    const data = graphResponse()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()

    wrapper.vm.selectedNodeId = 'VARIABLE:1'
    await nextTick()
    const panel = wrapper.find('[data-testid="lineage-node-info-panel"]')
    expect(panel.exists()).toBe(true)
    expect(panel.text()).toContain('评分')
    expect(panel.text()).toContain('score')

    wrapper.vm.closeNodePanel()
    await nextTick()
    expect(wrapper.find('[data-testid="lineage-node-info-panel"]').exists()).toBe(false)
    wrapper.unmount()
  })

  test('点击血缘节点打开信息面板时不重新适配画布视角', async () => {
    const wrapper = mountPage()
    const data = graphResponse()
    wrapper.vm.query.nodeId = 1
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data })
    await wrapper.vm.loadGraph()
    await nextTick()

    const fitGraph = vi.spyOn(wrapper.vm, 'fitGraph')
    wrapper.vm.selectedNodeId = 'VARIABLE:1'
    await nextTick()

    expect(fitGraph).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
