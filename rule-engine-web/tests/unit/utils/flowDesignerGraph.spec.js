import {
  FLOW_MENU_OPTIONS,
  FLOW_THEME_COLOR,
  addConnectedNode,
  blurActiveDesignerControl,
  calculateGroupBounds,
  createAnchorGesture,
  createFlowNodeData,
  findAvailableNodePosition,
  getBusinessGraphData,
  getPersistableGraphData,
  createDynamicGroup,
  isAnchorClickGesture,
  isDesignerInteractiveTarget,
  layoutGraphByAnchors,
  resolveAnchorDirection,
  resolveEdgeDirections,
  updateAnchorGesture
} from '@/components/flow/flowDesignerGraph'
import { layoutArchivedSample } from '@/components/flow/archivedSampleLayout'
import drawings from '../../fixtures/archivedStrategyDrawing.cjs'

function expectMergeTrunk(edges, axis, cross, targetPort) {
  const end = edges[0].endPoint
  const lane = edges.find(edge => edge.startPoint[cross] !== end[cross]).pointsList[1][axis]
  for (const edge of edges) {
    const start = edge.startPoint
    expect(edge.targetAnchorId).toBe(edge.targetNodeId + '_' + targetPort)
    expect(edge.endPoint).toEqual(end)
    expect(lane).toBeGreaterThan(Math.min(start[axis], end[axis]))
    expect(lane).toBeLessThan(Math.max(start[axis], end[axis]))
    const branchEnd = { ...start, [axis]: lane }
    const bends = start[cross] === end[cross] ? [] : [branchEnd, { ...end, [axis]: lane }]
    expect(edge.pointsList).toEqual([start, ...bends, end])
    if (edge.text?.value) {
      expect(edge.text).toMatchObject({ [axis]: (start[axis] + lane) / 2, [cross]: start[cross] })
    }
  }
}

describe('flowDesignerGraph', () => {
  test('清理设计器输入控件焦点但不干扰画布外的普通焦点', () => {
    const wrapper = document.createElement('div')
    wrapper.className = 'el-input'
    const input = document.createElement('input')
    wrapper.appendChild(input)
    document.body.appendChild(wrapper)
    input.focus()

    expect(document.activeElement).toBe(input)
    expect(blurActiveDesignerControl()).toBe(true)
    expect(document.activeElement).not.toBe(input)

    const button = document.createElement('button')
    document.body.appendChild(button)
    button.focus()
    expect(blurActiveDesignerControl()).toBe(false)
    expect(document.activeElement).toBe(button)

    wrapper.remove()
    button.remove()
  })

  test('识别设计器空白点击与输入控件点击', () => {
    const blank = document.createElement('div')
    const input = document.createElement('input')
    const selectWrapper = document.createElement('div')
    selectWrapper.className = 'el-select'

    expect(isDesignerInteractiveTarget(blank)).toBe(false)
    expect(isDesignerInteractiveTarget(input)).toBe(true)
    expect(isDesignerInteractiveTarget(selectWrapper)).toBe(true)
  })

  test('锚点移动不超过可视拖线阈值时仍按单击处理', () => {
    const gesture = updateAnchorGesture(
      createAnchorGesture({ e: { clientX: 100, clientY: 100 } }),
      { e: { clientX: 108, clientY: 100 } }
    )

    expect(isAnchorClickGesture(gesture)).toBe(true)
  })

  test('锚点移动超过可视拖线阈值时保留手工拖拽语义', () => {
    const gesture = updateAnchorGesture(
      createAnchorGesture({ e: { clientX: 100, clientY: 100 } }),
      { e: { clientX: 112, clientY: 100 } }
    )

    expect(isAnchorClickGesture(gesture)).toBe(false)
  })

  test('四向锚点按相对节点中心识别方向', () => {
    const node = { x: 200, y: 160 }

    expect(resolveAnchorDirection({ x: 200, y: 100 }, node)).toBe('top')
    expect(resolveAnchorDirection({ x: 280, y: 160 }, node)).toBe('right')
    expect(resolveAnchorDirection({ x: 200, y: 220 }, node)).toBe('bottom')
    expect(resolveAnchorDirection({ x: 120, y: 160 }, node)).toBe('left')
  })

  test('新增节点位置沿锚点方向推进并避开已有节点', () => {
    const source = { id: 'source', x: 100, y: 100 }
    const nodes = [source, { id: 'occupied', x: 280, y: 100 }]

    expect(findAvailableNodePosition(nodes, source, 'right')).toEqual({ x: 460, y: 100 })
    expect(findAvailableNodePosition(nodes, source, 'bottom')).toEqual({ x: 100, y: 280 })
  })

  test('快捷新增节点复用设计器节点默认业务属性', () => {
    const node = createFlowNodeData('end-event', { x: 320, y: 260, terminationScope: 'ALL_RULES' })

    expect(node).toMatchObject({
      type: 'end-event',
      x: 320,
      y: 260,
      properties: {
        nodeName: '跳出整体规则',
        terminationScope: 'ALL_RULES',
        actionData: []
      }
    })
    expect(node.properties.nodeCode).toMatch(/^END_EVENT_/)
  })

  test('新增下一个节点后使用相对锚点自动连线并选中新节点', () => {
    const sourceNode = {
      id: 'source',
      x: 100,
      y: 100,
      isAllowConnectedAsSource: vi.fn(() => ({ isAllPass: true, msg: '' }))
    }
    const targetNode = {
      id: 'target',
      anchors: [
        { id: 'target_top', x: 280, y: 80 },
        { id: 'target_right', x: 360, y: 100 },
        { id: 'target_bottom', x: 280, y: 120 },
        { id: 'target_left', x: 200, y: 100 }
      ],
      isAllowConnectedAsTarget: vi.fn(() => ({ isAllPass: true, msg: '' }))
    }
    const lf = {
      getGraphData: vi.fn(() => ({ nodes: [{ id: 'source', x: 100, y: 100 }], edges: [] })),
      addNode: vi.fn(() => targetNode),
      addEdge: vi.fn(() => ({ id: 'edge-1' })),
      deleteNode: vi.fn(),
      selectElementById: vi.fn()
    }

    const result = addConnectedNode(lf, {
      sourceNode,
      sourceAnchor: { id: 'source_right', x: 180, y: 100 },
      type: 'script-task',
      direction: 'right'
    })

    expect(lf.addNode).toHaveBeenCalledWith(expect.objectContaining({ type: 'script-task', x: 280, y: 100 }))
    expect(lf.addEdge).toHaveBeenCalledWith(expect.objectContaining({
      sourceNodeId: 'source',
      targetNodeId: 'target',
      sourceAnchorId: 'source_right',
      targetAnchorId: 'target_left'
    }))
    expect(lf.selectElementById).toHaveBeenCalledWith('target')
    expect(result).toEqual({ node: targetNode, edge: { id: 'edge-1' } })
  })

  test('自动连线规则拒绝时回滚已新增节点', () => {
    const sourceNode = {
      id: 'source',
      x: 100,
      y: 100,
      isAllowConnectedAsSource: vi.fn(() => ({ isAllPass: false, msg: '禁止连接' }))
    }
    const targetNode = {
      id: 'target',
      anchors: [{ id: 'target_left', x: 200, y: 100 }],
      isAllowConnectedAsTarget: vi.fn(() => ({ isAllPass: true, msg: '' }))
    }
    const lf = {
      getGraphData: vi.fn(() => ({ nodes: [{ id: 'source', x: 100, y: 100 }] })),
      addNode: vi.fn(() => targetNode),
      addEdge: vi.fn(),
      deleteNode: vi.fn()
    }

    expect(() => addConnectedNode(lf, {
      sourceNode,
      sourceAnchor: { id: 'source_right', x: 180, y: 100 },
      type: 'script-task',
      direction: 'right'
    })).toThrow('禁止连接')
    expect(lf.deleteNode).toHaveBeenCalledWith('target')
    expect(lf.addEdge).not.toHaveBeenCalled()
  })

  test('分组边界包含所有成员并预留内边距', () => {
    const models = [
      { getBounds: () => ({ minX: 20, maxX: 180, minY: 60, maxY: 140 }) },
      { getBounds: () => ({ minX: 190, maxX: 350, minY: 150, maxY: 210 }) }
    ]

    expect(calculateGroupBounds(models, 25)).toEqual({ x: 185, y: 135, width: 380, height: 200 })
  })

  test('将至少两个选中业务节点创建为可折叠动态分组', () => {
    const models = {
      a: { id: 'a', isGroup: false, getBounds: () => ({ minX: 20, maxX: 180, minY: 60, maxY: 140 }) },
      b: { id: 'b', isGroup: false, getBounds: () => ({ minX: 190, maxX: 350, minY: 150, maxY: 210 }) }
    }
    const group = { id: 'group-1' }
    const lf = {
      extension: { dynamicGroup: { nodeGroupMap: new Map() } },
      getSelectElements: vi.fn(() => ({ nodes: [{ id: 'a' }, { id: 'b' }] })),
      getNodeModelById: vi.fn(id => models[id]),
      addNode: vi.fn(() => group),
      clearSelectElements: vi.fn(),
      selectElementById: vi.fn()
    }

    expect(createDynamicGroup(lf)).toBe(group)
    expect(lf.addNode).toHaveBeenCalledWith(expect.objectContaining({
      type: 'dynamic-group',
      properties: expect.objectContaining({ children: ['a', 'b'], collapsible: true, autoResize: true })
    }))
    expect(lf.clearSelectElements).toHaveBeenCalled()
    expect(lf.selectElementById).toHaveBeenCalledWith('group-1')
  })

  test('画布持久化保留分组但过滤折叠虚拟边，业务图过滤分组', () => {
    const graph = {
      nodes: [
        { id: 'group', type: 'dynamic-group', properties: { children: ['a', 'b'] } },
        { id: 'a', type: 'start-event' },
        { id: 'b', type: 'script-task' }
      ],
      edges: [
        { id: 'real', sourceNodeId: 'a', targetNodeId: 'b' },
        { id: 'virtual', sourceNodeId: 'group', targetNodeId: 'b' }
      ]
    }
    const lf = {
      getGraphData: () => graph,
      graphModel: { edges: [{ id: 'real', virtual: false }, { id: 'virtual', virtual: true }] }
    }

    const canvasGraph = getPersistableGraphData(lf)
    expect(canvasGraph.nodes.map(node => node.id)).toEqual(['group', 'a', 'b'])
    expect(canvasGraph.edges.map(edge => edge.id)).toEqual(['real'])
    expect(getBusinessGraphData(canvasGraph)).toEqual({
      nodes: [graph.nodes[1], graph.nodes[2]],
      edges: [graph.edges[0]]
    })
  })

  test('快捷菜单不提供开始节点且决策树不提供聚合节点', () => {
    expect(FLOW_THEME_COLOR).toBe('var(--el-color-primary)')
    expect(FLOW_MENU_OPTIONS.flow.map(item => item.type)).toEqual([
      'exclusive-gateway', 'script-task', 'join-gateway', 'end-event'
    ])
    expect(FLOW_MENU_OPTIONS.tree.map(item => item.type)).toEqual([
      'exclusive-gateway', 'script-task', 'end-event'
    ])
  })

  test('连线方向优先按端点坐标识别并兼容默认锚点 ID', () => {
    const source = { id: 'source', x: 100, y: 100 }
    const target = { id: 'target', x: 300, y: 100 }

    expect(resolveEdgeDirections({
      sourceAnchorId: 'source_1',
      targetAnchorId: 'target_3'
    }, source, target)).toMatchObject({ x: 1, y: 0, sourceDirection: 'right', targetDirection: 'left' })

    expect(resolveEdgeDirections({
      sourceAnchorId: 'source_1',
      targetAnchorId: 'target_3',
      startPoint: { x: 100, y: 50 },
      endPoint: { x: 300, y: 150 }
    }, source, target)).toMatchObject({ x: 0, y: -1, sourceDirection: 'top', targetDirection: 'bottom' })
  })

  test.each([
    ['右到左锚点保持向右', 'source_1', 'target_3', 'x', 1],
    ['左到右锚点保持向左', 'source_3', 'target_1', 'x', -1],
    ['下到上锚点保持向下', 'source_2', 'target_0', 'y', 1],
    ['上到下锚点保持向上', 'source_0', 'target_2', 'y', -1]
  ])('%s', (name, sourceAnchorId, targetAnchorId, axis, sign) => {
    const graph = {
      nodes: [
        { id: 'source', type: 'start-event', x: 400, y: 300, properties: {} },
        { id: 'target', type: 'script-task', x: 420, y: 320, properties: {} }
      ],
      edges: [{ id: 'edge', sourceNodeId: 'source', targetNodeId: 'target', sourceAnchorId, targetAnchorId, properties: {} }]
    }

    const result = layoutGraphByAnchors(graph)
    const source = result.nodes.find(node => node.id === 'source')
    const target = result.nodes.find(node => node.id === 'target')

    expect(Math.sign(target[axis] - source[axis])).toBe(sign)
  })

  test('混合锚点按每条边形成二维分支且不修改输入图', () => {
    const graph = {
      nodes: [
        { id: 'root', type: 'start-event', x: 100, y: 100, properties: { nodeName: '开始' } },
        { id: 'right', type: 'script-task', x: 120, y: 120, properties: { actionData: [{ type: 'assign' }] } },
        { id: 'bottom', type: 'script-task', x: 140, y: 140, properties: {} },
        { id: 'corner', type: 'script-task', x: 160, y: 160, properties: {} }
      ],
      edges: [
        { id: 'right-edge', sourceNodeId: 'root', targetNodeId: 'right', sourceAnchorId: 'root_1', targetAnchorId: 'right_3', properties: { conditionName: '右' } },
        { id: 'bottom-edge', sourceNodeId: 'root', targetNodeId: 'bottom', sourceAnchorId: 'root_2', targetAnchorId: 'bottom_0', properties: { conditionName: '下' } },
        { id: 'corner-edge', sourceNodeId: 'right', targetNodeId: 'corner', sourceAnchorId: 'right_1', targetAnchorId: 'corner_0', properties: { conditionName: '右下' } }
      ]
    }
    const snapshot = JSON.parse(JSON.stringify(graph))

    const result = layoutGraphByAnchors(graph)
    const root = result.nodes.find(node => node.id === 'root')
    const right = result.nodes.find(node => node.id === 'right')
    const bottom = result.nodes.find(node => node.id === 'bottom')
    const corner = result.nodes.find(node => node.id === 'corner')

    expect(right.x).toBeGreaterThan(root.x)
    expect(bottom.y).toBeGreaterThan(root.y)
    expect(corner.x).toBeGreaterThan(right.x)
    expect(corner.y).toBeGreaterThan(right.y)
    expect(graph).toEqual(snapshot)
    expect(result).not.toBe(graph)
    expect(result.nodes[1].properties).not.toBe(graph.nodes[1].properties)
  })

  test('多段链路在节点移动前冻结锚点方向，避免旧端点坐标误导后续连线', () => {
    const graph = {
      nodes: [
        { id: 'root', type: 'start-event', x: 100, y: 100, properties: {} },
        { id: 'middle', type: 'script-task', x: 100, y: 300, properties: {} },
        { id: 'end', type: 'script-task', x: 100, y: 500, properties: {} }
      ],
      edges: [
        {
          id: 'first', sourceNodeId: 'root', targetNodeId: 'middle',
          sourceAnchorId: 'root_1', targetAnchorId: 'middle_3',
          startPoint: { x: 125, y: 100 }, endPoint: { x: 20, y: 300 }
        },
        {
          id: 'second', sourceNodeId: 'middle', targetNodeId: 'end',
          sourceAnchorId: 'middle_1', targetAnchorId: 'end_3',
          startPoint: { x: 180, y: 300 }, endPoint: { x: 20, y: 500 }
        }
      ]
    }

    const result = layoutGraphByAnchors(graph)
    const root = result.nodes.find(node => node.id === 'root')
    const middle = result.nodes.find(node => node.id === 'middle')
    const end = result.nodes.find(node => node.id === 'end')

    expect(middle.x).toBeGreaterThan(root.x)
    expect(end.x).toBeGreaterThan(middle.x)
    expect(end.y).toBe(middle.y)
  })

  test('多入边节点置于所有前驱之后并保持居中', () => {
    const graph = {
      nodes: [
        { id: 'far', type: 'script-task', x: 100, y: 100, properties: {} },
        { id: 'near', type: 'script-task', x: 300, y: 300, properties: {} },
        { id: 'target', type: 'script-task', x: 360, y: 320, properties: {} }
      ],
      edges: [
        { id: 'far-edge', sourceNodeId: 'far', targetNodeId: 'target', sourceAnchorId: 'far_1', targetAnchorId: 'target_3' },
        { id: 'near-edge', sourceNodeId: 'near', targetNodeId: 'target', sourceAnchorId: 'near_1', targetAnchorId: 'target_3' }
      ]
    }

    const result = layoutGraphByAnchors(graph)
    const far = result.nodes.find(node => node.id === 'far')
    const near = result.nodes.find(node => node.id === 'near')
    const target = result.nodes.find(node => node.id === 'target')

    expect(target.y).toBe((far.y + near.y) / 2)
    expect(target.x).toBeGreaterThan(near.x)
  })

  test('同一水平方向的多个分支在同一层级纵向展开，避免连线穿过相邻节点', () => {
    const graph = {
      nodes: [
        { id: 'root', type: 'start-event', x: 100, y: 100, properties: {} },
        { id: 'branch-a', type: 'script-task', x: 120, y: 100, properties: {} },
        { id: 'branch-b', type: 'script-task', x: 140, y: 100, properties: {} }
      ],
      edges: [
        { id: 'edge-a', sourceNodeId: 'root', targetNodeId: 'branch-a', sourceAnchorId: 'root_1', targetAnchorId: 'branch-a_3' },
        { id: 'edge-b', sourceNodeId: 'root', targetNodeId: 'branch-b', sourceAnchorId: 'root_1', targetAnchorId: 'branch-b_3' }
      ]
    }

    const result = layoutGraphByAnchors(graph)
    const branchA = result.nodes.find(node => node.id === 'branch-a')
    const branchB = result.nodes.find(node => node.id === 'branch-b')

    expect(branchA.x).toBeGreaterThan(result.nodes[0].x)
    expect(branchB.x).toBe(branchA.x)
    expect((branchA.y + branchB.y) / 2).toBe(result.nodes[0].y)
    expect(branchB.y).not.toBe(branchA.y)
  })

  test('同一垂直方向的多个分支在同一层级横向展开，避免连线穿过相邻节点', () => {
    const graph = {
      nodes: [
        { id: 'root', type: 'start-event', x: 100, y: 100, properties: {} },
        { id: 'branch-a', type: 'script-task', x: 100, y: 120, properties: {} },
        { id: 'branch-b', type: 'script-task', x: 100, y: 140, properties: {} }
      ],
      edges: [
        { id: 'edge-a', sourceNodeId: 'root', targetNodeId: 'branch-a', sourceAnchorId: 'root_2', targetAnchorId: 'branch-a_0' },
        { id: 'edge-b', sourceNodeId: 'root', targetNodeId: 'branch-b', sourceAnchorId: 'root_2', targetAnchorId: 'branch-b_0' }
      ]
    }

    const result = layoutGraphByAnchors(graph)
    const branchA = result.nodes.find(node => node.id === 'branch-a')
    const branchB = result.nodes.find(node => node.id === 'branch-b')

    expect(branchA.y).toBeGreaterThan(result.nodes[0].y)
    expect(branchB.y).toBe(branchA.y)
    expect((branchA.x + branchB.x) / 2).toBe(result.nodes[0].x)
    expect(branchB.x).not.toBe(branchA.x)
  })

  test('布局后动态分组覆盖成员并保留 children 和折叠状态', () => {
    const graph = {
      nodes: [
        { id: 'group', type: 'dynamic-group', x: 100, y: 100, properties: { children: ['source', 'target'], isCollapsed: true, width: 100, height: 100 } },
        { id: 'source', type: 'start-event', x: 100, y: 100, properties: {} },
        { id: 'target', type: 'script-task', x: 100, y: 200, properties: {} }
      ],
      edges: [{
        id: 'edge', sourceNodeId: 'source', targetNodeId: 'target', sourceAnchorId: 'source_1', targetAnchorId: 'target_3',
        startPoint: { x: 125, y: 100 }, endPoint: { x: 20, y: 200 }, pointsList: [{ x: 125, y: 100 }]
      }]
    }

    const result = layoutGraphByAnchors(graph)
    const group = result.nodes.find(node => node.id === 'group')
    const source = result.nodes.find(node => node.id === 'source')
    const target = result.nodes.find(node => node.id === 'target')
    const minX = Math.min(source.x - 25, target.x - 80)
    const maxX = Math.max(source.x + 25, target.x + 80)

    expect(group.properties.children).toEqual(['source', 'target'])
    expect(group.properties.isCollapsed).toBe(true)
    expect(group.x - group.properties.width / 2).toBeLessThanOrEqual(minX)
    expect(group.x + group.properties.width / 2).toBeGreaterThanOrEqual(maxX)
    expect(result.edges[0]).not.toHaveProperty('startPoint')
    expect(result.edges[0]).not.toHaveProperty('endPoint')
    expect(result.edges[0]).not.toHaveProperty('pointsList')
  })

  test('缺少锚点信息时沿原节点主要相对方向稳定回退', () => {
    const graph = {
      nodes: [
        { id: 'source', type: 'start-event', x: 300, y: 300, properties: {} },
        { id: 'target', type: 'script-task', x: 80, y: 320, properties: {} }
      ],
      edges: [{ id: 'edge', sourceNodeId: 'source', targetNodeId: 'target' }]
    }

    const result = layoutGraphByAnchors(graph)

    expect(result.nodes[1].x).toBeLessThan(result.nodes[0].x)
  })

  test('没有连线的工具栏节点使用紧凑网格排布而不是向画布边缘发散', () => {
    const graph = {
      nodes: Array.from({ length: 6 }, (_, index) => ({
        id: `node-${index}`,
        type: index === 0 ? 'start-event' : 'script-task',
        x: 400,
        y: 300,
        properties: {},
      })),
      edges: [],
    }

    const result = layoutGraphByAnchors(graph)
    const xs = result.nodes.map(node => node.x)
    const ys = result.nodes.map(node => node.y)
    const positions = new Set(result.nodes.map(node => `${node.x}:${node.y}`))

    expect(positions.size).toBe(6)
    expect(Math.max(...xs) - Math.min(...xs)).toBeLessThanOrEqual(480)
    expect(Math.max(...ys) - Math.min(...ys)).toBeLessThanOrEqual(280)
  })

  test.each([
    ['right', 1, 3, 'x', 'y', 1], ['left', 3, 1, 'x', 'y', -1],
    ['bottom', 2, 0, 'y', 'x', 1], ['top', 0, 2, 'y', 'x', -1]
  ])('%s 同锚点的四个分支均匀居中，汇合后回到中线，重复美化不漂移', (_name, sourceAnchor, targetAnchor, axis, crossAxis, sign) => {
    const nodes = ['root', 'a', 'b', 'c', 'd', 'join', 'end'].map((id, index) => ({
      id, type: id === 'join' ? 'join-gateway' : 'script-task', x: 300 + index * 20, y: 300 + index * 10
    }))
    const connect = (source, target) => ({ id: `${source}-${target}`, sourceNodeId: source, targetNodeId: target, sourceAnchorId: `${source}_${sourceAnchor}`, targetAnchorId: `${target}_${targetAnchor}` })
    const graph = { nodes, edges: ['a', 'b', 'c', 'd'].flatMap(id => [connect('root', id), connect(id, 'join')]).concat(connect('join', 'end')) }
    const layout = layoutGraphByAnchors(graph)
    const byId = Object.fromEntries(layout.nodes.map(node => [node.id, node]))
    const branches = ['a', 'b', 'c', 'd'].map(id => byId[id]).sort((a, b) => a[crossAxis] - b[crossAxis])
    expect(branches.reduce((sum, node) => sum + node[crossAxis], 0) / 4).toBe(byId.root[crossAxis])
    const spacing = branches[1][crossAxis] - branches[0][crossAxis]
    expect(spacing).toBeGreaterThan(0)
    branches.slice(1).forEach((node, index) => expect(node[crossAxis] - branches[index][crossAxis]).toBe(spacing))
    branches.forEach(node => {
      expect((node[axis] - byId.root[axis]) * sign).toBeGreaterThan(0)
      expect((byId.join[axis] - node[axis]) * sign).toBeGreaterThan(0)
    })
    expect(byId.join[crossAxis]).toBe(byId.root[crossAxis])
    expect(byId.end[crossAxis]).toBe(byId.root[crossAxis])
    expect(layoutGraphByAnchors(layout)).toEqual(layout)
  })

  test('嵌套分支按子树宽度留白，保留引用且不重叠', () => {
    const nodes = ['root', 'a', 'b', 'a1', 'a2', 'a3', 'b1', 'b2', 'b3'].map((id, index) => ({
      id, type: 'script-task', x: 100 + index, y: 100, properties: { actionData: [{ _varId: 7 }] }
    }))
    const edges = [['root', 'a'], ['root', 'b'], ...['a', 'b'].flatMap(id => [1, 2, 3].map(i => [id, id + i]))]
      .map(([source, target]) => ({ sourceNodeId: source, targetNodeId: target, sourceAnchorId: source + '_1', targetAnchorId: target + '_3' }))
    const graph = { nodes, edges }
    const snapshot = JSON.stringify(graph)
    const result = layoutGraphByAnchors(graph)
    const byId = Object.fromEntries(result.nodes.map(node => [node.id, node]))
    expect((byId.a.y + byId.b.y) / 2).toBe(byId.root.y)
    for (const id of ['a', 'b']) expect((byId[id + '1'].y + byId[id + '3'].y) / 2).toBe(byId[id].y)
    result.nodes.forEach((node, index) => result.nodes.slice(index + 1).forEach(other => {
      expect(Math.abs(node.x - other.x) >= 196 || Math.abs(node.y - other.y) >= 78).toBe(true)
    }))
    expect(JSON.stringify(graph)).toBe(snapshot)
    expect(result.nodes[1].properties).toEqual(nodes[1].properties)
  })

  test.each([
    ['right', 1, 3, 'x', 'y', 1], ['left', 3, 1, 'x', 'y', -1],
    ['bottom', 2, 0, 'y', 'x', 1], ['top', 0, 2, 'y', 'x', -1]
  ])('%s 分支共用折线主干，中间菱形位于两侧主干中点', (_name, sourceAnchor, targetAnchor, axis, crossAxis, sign) => {
    const point = (main, cross) => ({ [axis]: main * sign, [crossAxis]: cross })
    const graph = {
      nodes: [
        { id: 'root', type: 'exclusive-gateway', ...point(300, 300) },
        { id: 'd', type: 'script-task', ...point(540, 180) },
        { id: 'middle', type: 'exclusive-gateway', ...point(540, 420) },
        ...['a', 'b', 'c'].map((id, index) => ({ id, type: 'script-task', ...point(780, 260 + index * 160) }))
      ],
      edges: [['root', 'd'], ['root', 'middle'], ['middle', 'a'], ['middle', 'b'], ['middle', 'c']]
        .map(([source, target]) => ({
          id: `${source}-${target}`, type: 'polyline', sourceNodeId: source, targetNodeId: target,
          sourceAnchorId: `${source}_${sourceAnchor}`, targetAnchorId: `${target}_${targetAnchor}`,
          properties: { conditionName: target, leftVarId: 7, leftRefType: 'VARIABLE' }
        }))
    }
    const snapshot = JSON.parse(JSON.stringify(graph))
    const result = layoutGraphByAnchors(graph)
    const edges = Object.fromEntries(result.edges.map(edge => [edge.id, edge]))
    const middle = result.nodes.find(node => node.id === 'middle')
    const inLane = edges['root-middle'].pointsList[1][axis]
    const outLane = edges['middle-a'].pointsList[1][axis]
    expect(edges['root-d'].pointsList[1][axis]).toBe(inLane)
    expect(edges['middle-c'].pointsList[1][axis]).toBe(outLane)
    expect(middle[axis]).toBe((inLane + outLane) / 2)
    expect(middle[axis] % 20).toBeCloseTo(0)
    expect(Math.abs(edges['root-middle'].endPoint[axis] - inLane))
      .toBe(Math.abs(outLane - edges['middle-a'].startPoint[axis]))
    expect(edges['root-middle'].endPoint[axis]).toBe(middle[axis] - sign * 28)
    result.edges.forEach((edge, index) => {
      expect(edge.properties).toEqual(graph.edges[index].properties)
      expect(edge.sourceAnchorId).toBe(graph.edges[index].sourceAnchorId)
      expect(edge.targetAnchorId).toBe(graph.edges[index].targetAnchorId)
      expect(edge.pointsList[0]).toEqual(edge.startPoint)
      expect(edge.pointsList.at(-1)).toEqual(edge.endPoint)
      edge.pointsList.slice(1).forEach((p, i) => {
        const previous = edge.pointsList[i]
        expect(p.x === previous.x || p.y === previous.y).toBe(true)
      })
    })
    expect(graph).toEqual(snapshot)
    expect(layoutGraphByAnchors(result)).toEqual(result)
  })

  test('四个同向检测分支按优先级展开，标签跟随目标，混用的聚合入口重新对齐', () => {
    const names = ['YuNet', 'Intel 0100', 'SCRFD', '其他']
    const tasks = names.map((name, i) => ({ id: name, type: 'script-task', x: 600, y: 600 - i * 140 }))
    const nodes = [{ id: 'choose', type: 'exclusive-gateway', x: 300, y: 300 }, ...tasks,
      { id: 'join', type: 'join-gateway', x: 800, y: 300 }]
    const edges = tasks.flatMap(({ id }, i) => [
      { type: 'polyline', sourceNodeId: 'choose', targetNodeId: id, sourceAnchorId: 'choose_1',
        targetAnchorId: id + '_3', text: { value: id, x: 0, y: 0 },
        properties: { conditionName: id, priority: i < 3 ? (i + 1) * 10 : 1, conditionExpr: i < 3 ? 'model == ' + i : '' } },
      { type: 'polyline', sourceNodeId: id, targetNodeId: 'join', sourceAnchorId: id + '_1',
        targetAnchorId: 'join_' + (i < 2 ? 3 : 2), startPoint: { x: 50, y: 40 } },
    ])
    const layout = layoutGraphByAnchors({ nodes, edges }, { gridSize: 20 })
    const join = layout.nodes.at(-1)
    const branches = layout.nodes.slice(1, -1)
    expect(branches.map(node => node.y)).toEqual(branches.map(node => node.y).sort((a, b) => a - b))
    expect(new Set(branches.map(node => node.x)).size).toBe(1)
    expect(join.y).toBe((branches[0].y + branches[3].y) / 2)
    branches.forEach((node, i) => {
      const branch = layout.edges[i * 2], merge = layout.edges[i * 2 + 1]
      expect(branch.text.value).toBe(i < 3 ? 'P' + (i + 1) * 10 + ' · ' + names[i] + '\nmodel == ' + i : names[i])
      expect(branch.text.y).toBe(node.y)
      expect(branch.text.x).toBeGreaterThan(branch.pointsList.at(-2).x)
      expect(branch.text.x).toBeLessThan(node.x - 80)
      expect(merge.startPoint).toEqual({ x: node.x + 80, y: node.y })
      expect(merge.targetAnchorId).toBe('join_3')
      expect(merge.endPoint).toEqual({ x: join.x - 28, y: join.y })
    })
    expect(layoutGraphByAnchors(layout, { gridSize: 20 })).toEqual(layout)
  })

  test.each(['line', 'bezier'])('%s 美化保留连线类型，交给原有渲染器重新计算路径', type => {
    const graph = {
      nodes: [{ id: 'a', type: 'start-event', x: 100, y: 100 }, { id: 'b', type: 'script-task', x: 300, y: 200 }],
      edges: [{ id: 'a-b', type, sourceNodeId: 'a', targetNodeId: 'b', sourceAnchorId: 'a_1', targetAnchorId: 'b_3', pointsList: [{ x: 0, y: 0 }] }]
    }
    const result = layoutGraphByAnchors(graph)
    expect(result.edges[0].type).toBe(type)
    expect(result.edges[0]).not.toHaveProperty('pointsList')
  })

  test.each([['x', 'y', 1, 3], ['y', 'x', 2, 0], ['x', 'y', 3, 1], ['y', 'x', 0, 2]])(
    '从 %s 轴沿 %s 轴分档（端口 %i），六路出边独立折弯、入边共用主干、标签位于各自支线中点',
    (axis, cross, out, into) => {
      const tasks = Array.from({ length: 6 }, (_, i) => ({ id: 'tier-' + i, type: 'script-task', x: 0, y: 0 }))
      const edge = (from, to) => ({ id: from + '-' + to, type: 'polyline', sourceNodeId: from,
        targetNodeId: to, sourceAnchorId: from + '_' + out, targetAnchorId: to + '_' + into })
      const graph = {
        nodes: [{ id: 'choose', type: 'exclusive-gateway', x: 0, y: 0 }, ...tasks, { id: 'join', type: 'join-gateway', x: 0, y: 0 }],
        edges: tasks.flatMap(node => [edge('choose', node.id), { ...edge(node.id, 'join'), text: node.id }]),
      }
      const layout = layoutGraphByAnchors(graph, { gridSize: 20 })
      const outgoing = layout.edges.filter(e => e.sourceNodeId === 'choose')
      for (const sign of [-1, 1]) {
        const side = outgoing.filter(e => Math.sign(e.endPoint[cross] - e.startPoint[cross]) === sign)
        expect(side).toHaveLength(3)
        expect(new Set(side.map(e => e.pointsList[1][axis])).size).toBe(3)
      }
      const incoming = layout.edges.filter(e => e.targetNodeId === 'join')
      expect(incoming.map(e => e.text.value)).toEqual(tasks.map(n => n.id))
      expectMergeTrunk(incoming, axis, cross, into)
      const bent = incoming.find(e => e.pointsList.length > 2)
      expect(Math.abs(bent.endPoint[axis] - bent.pointsList.at(-2)[axis])).toBe(80)
      expect(layoutGraphByAnchors(layout, { gridSize: 20 })).toEqual(layout)
      expect(layoutGraphByAnchors(graph, { gridSize: 20, horizontalGap: 240, verticalGap: 160 })).toEqual(layout)
    })

  test.each([
    ['legacy-CREDIT_ADMISSION', false], ['legacy-CREDIT_ADMISSION_PLUS', false], ['legacy-CREDIT_ADMISSION_PLUS', true],
  ])('%s 八路结果共用距授信结论 80px 的竖线，兼容历史端口 %s', (name, legacyPorts) => {
    const graph = layoutArchivedSample(drawings.archivedStrategyDrawing(name), 'polyline')
    const target = graph.nodes.find(node => node.properties.nodeName === '授信结论分层')
    const original = graph.edges.filter(edge => edge.targetNodeId === target.id)
    expect(original).toHaveLength(8)
    if (legacyPorts) {
      // 历史版本把首尾两路存到了目标节点的顶端与底端。
      original[0].targetAnchorId = target.id + '_0'
      original.at(-1).targetAnchorId = target.id + '_2'
    }
    const result = layoutGraphByAnchors(graph, { gridSize: 20 })
    const merged = result.edges.filter(edge => edge.targetNodeId === target.id)
    expectMergeTrunk(merged, 'x', 'y', 3)
    const bent = merged.find(edge => edge.pointsList.length > 2)
    expect(bent.endPoint.x - bent.pointsList.at(-2).x).toBe(80)
    const hub = result.nodes.find(node => node.id === target.id)
    const after = result.edges.find(edge => edge.sourceNodeId === hub.id)
    const next = result.nodes.find(node => node.id === after.targetNodeId)
    expect(next.x - hub.x).toBe(240)
    expect(layoutGraphByAnchors(result, { gridSize: 20 })).toEqual(result)
    for (const [index, edge] of merged.entries()) {
      expect(edge).toMatchObject({ id: original[index].id, sourceNodeId: original[index].sourceNodeId,
        properties: original[index].properties })
      expect(edge.text).toBe(original[index].text)
      for (const node of result.nodes.filter(n => n.id !== edge.sourceNodeId && n.id !== target.id)) {
        const { width, height } = node.properties
        edge.pointsList.slice(1).forEach((b, i) => {
          const a = edge.pointsList[i]
          expect(Math.max(a.x, b.x) < node.x - width / 2 || Math.min(a.x, b.x) > node.x + width / 2 ||
            Math.max(a.y, b.y) < node.y - height / 2 || Math.min(a.y, b.y) > node.y + height / 2,
          edge.id + ' 穿过 ' + node.properties.nodeName).toBe(true)
        })
      }
    }
  })

  test('不同方向汇入时只统一同方向的折线入口，保留弧线和单独的垂直入口', () => {
    const graph = {
      nodes: ['a', 'down', 'b', 'curve', 'target'].map(id => ({ id, type: 'script-task', x: 0, y: 0 })),
      edges: [
        ['a', 1, 0, 'polyline'], ['b', 1, 3, 'polyline'],
        ['down', 2, 0, 'polyline'], ['curve', 1, 2, 'bezier'],
      ].map(([source, out, into, type]) => ({
        id: source, type, sourceNodeId: source, targetNodeId: 'target',
        sourceAnchorId: source + '_' + out, targetAnchorId: 'target_' + into,
      })),
    }
    const layout = layoutGraphByAnchors(graph, { rootColumns: 1 })
    expectMergeTrunk(layout.edges.slice(0, 2), 'x', 'y', 3)
    expect(layout.edges[2].targetAnchorId).toBe('target_0')
    expect(layout.edges[3].targetAnchorId).toBe('target_2')
    expect(layout.edges[3]).not.toHaveProperty('pointsList')
  })

  test('主干靠近目标时遇到障碍，沿节点间空隙重新选取公共折点', () => {
    const graph = {
      nodes: ['a', 'root', 'b', 'block', 'target'].map(id => ({
        id, type: id === 'target' ? 'join-gateway' : 'script-task', x: 0, y: 0,
      })),
      edges: [['root', 'block'], ['a', 'target'], ['b', 'target']].map(([source, target]) => ({
        type: 'polyline', sourceNodeId: source, targetNodeId: target,
        sourceAnchorId: source + '_1', targetAnchorId: target + '_3',
      })),
    }
    const layout = layoutGraphByAnchors(graph, { rootColumns: 1, gridSize: 20 })
    const obstacle = layout.nodes.find(n => n.id === 'block')
    const incoming = layout.edges.slice(1)
    expectMergeTrunk(incoming, 'x', 'y', 3)
    // 目标端口前的默认通道被 block 横向覆盖；可用通道在其左边界外。
    const end = incoming[0].endPoint
    expect(Math.abs((end.x - 80) - obstacle.x)).toBeLessThan(80)
    const bent = incoming.find(edge => edge.pointsList.length > 2)
    expect(bent.pointsList[1].x).toBeLessThan(obstacle.x - 80)
    expect(obstacle.y).toBeGreaterThan(Math.min(bent.startPoint.y, end.y))
    expect(obstacle.y).toBeLessThan(Math.max(bent.startPoint.y, end.y))
  })

  test('同一节点两侧均有分支时，节点仍在汇入与分出主干正中', () => {
    const nodes = ['root', 'a', 'b', 'middle', 'c', 'd'].map(id => ({
      id, type: id === 'middle' ? 'exclusive-gateway' : 'script-task', x: 0, y: 0,
    }))
    const edges = [['root', 'a'], ['root', 'b'], ['a', 'middle'], ['b', 'middle'], ['middle', 'c'], ['middle', 'd']]
      .map(([from, to]) => ({ type: 'polyline', sourceNodeId: from, targetNodeId: to,
        sourceAnchorId: from + '_1', targetAnchorId: to + '_3' }))
    const layout = layoutGraphByAnchors({ nodes, edges }, { gridSize: 20 })
    const middle = layout.nodes.find(n => n.id === 'middle')
    const incoming = layout.edges.filter(edge => edge.targetNodeId === middle.id)
    const outgoing = layout.edges.filter(edge => edge.sourceNodeId === middle.id)
    expectMergeTrunk(incoming, 'x', 'y', 3)
    expect(new Set(outgoing.map(edge => edge.pointsList[1].x)).size).toBe(1)
    expect(middle.x).toBe((incoming[0].pointsList[1].x + outgoing[0].pointsList[1].x) / 2)
  })

  test('两端口之间不足一个网格时仍能建立公共折线', () => {
    const nodes = ['a', 'b', 'join'].map(id => ({ id, type: 'script-task', x: 0, y: 0 }))
    const edges = nodes.slice(0, 2).map(({ id }) => ({
      type: 'polyline', sourceNodeId: id, targetNodeId: 'join', sourceAnchorId: id + '_1', targetAnchorId: 'join_3',
    }))
    const graph = layoutGraphByAnchors({ nodes, edges }, { rootColumns: 1, horizontalGap: 166 })
    expect(graph.edges[0].endPoint.x - graph.edges[0].startPoint.x).toBe(6)
    expectMergeTrunk(graph.edges, 'x', 'y', 3)
    expect(graph.edges[0].endPoint.x - graph.edges[0].pointsList[1].x).toBe(3)
  })
})
