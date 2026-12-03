import { describe, expect, it } from 'vitest'
import { layoutArchivedSample } from '@/components/flow/archivedSampleLayout'
import { prepareLogicFlowDataForRender } from '@/components/flow/edgeLineType'
import drawings from '../../fixtures/archivedStrategyDrawing.cjs'

const { archivedStrategyDrawing, checkArchivedMerge } = drawings
function segments(graph) {
  return graph.edges.flatMap(edge => edge.pointsList.slice(1).map((end, i) => {
    const start = edge.pointsList[i]
    expect(start).not.toEqual(end)
    expect(start.x === end.x || start.y === end.y).toBe(true)
    return { edge, start, end }
  }))
}

describe('已交付演示策略的原始布局', () => {
  it.each(['legacy-CREDIT_ADMISSION', 'legacy-CREDIT_ADMISSION_PLUS', 'seed-CREDIT_ADMISSION'])(
    '%s 的七项检查沿一条竖直主线依次执行，拒绝分支由判断向右引出',
    name => {
      const graph = layoutArchivedSample(archivedStrategyDrawing(name), 'polyline')
      const byId = new Map(graph.nodes.map(n => [n.id, n]))
      let previous = graph.nodes.find(n => n.properties.nodeName === '初始化决策结果、额度、利率和期数')
      for (const stageName of ['基础准入', '内部反欺诈', '外部反欺诈', '多头筛查', '收入核验', '外部评分', '异步征信准入']) {
        const stage = graph.nodes.find(n => n.properties.nodeName === stageName)
        const gate = graph.nodes.find(n => n.properties.nodeName === stageName + '结果')
        for (const target of [stage, gate]) {
          const edge = graph.edges.find(e => e.sourceNodeId === previous.id && e.targetNodeId === target.id)
          expect(target.x).toBe(previous.x)
          expect(target.y).toBeGreaterThan(previous.y)
          expect(edge.pointsList).toHaveLength(2)
          previous = target
        }
        const reject = graph.edges.find(e => e.sourceNodeId === gate.id && byId.get(e.targetNodeId).properties.nodeName === stageName + '拒绝返回')
        expect(reject.pointsList).toHaveLength(2)
        expect(reject.endPoint.y).toBe(reject.startPoint.y)
        expect(reject.endPoint.x).toBeGreaterThan(reject.startPoint.x)
      }
    })
  for (const name of ['seed-CREDIT_ADMISSION', 'legacy-CREDIT_ADMISSION', 'legacy-CREDIT_ADMISSION_PLUS',
    'kyc-KYC_FACE_LIVENESS', 'current-LLDJ']) {
    it(name + ' 打开后每条支线均可独立辨认且保持业务引用', () => {
      const original = archivedStrategyDrawing(name)
      const saved = structuredClone(original)
      const graph = prepareLogicFlowDataForRender(original, 'polyline')
      expect(original).toEqual(saved)
      expect(graph.nodes.map(n => [n.x, n.y])).not.toEqual(saved.nodes.map(n => [n.x, n.y]))
      expect(graph.nodes.map(n => [n.id, n.type, n.properties])).toEqual(saved.nodes.map(n => [n.id, n.type, n.properties]))
      expect(graph.edges.map(e => [e.id, e.sourceNodeId, e.targetNodeId, e.properties, e.text?.value]))
        .toEqual(saved.edges.map(e => [e.id, e.sourceNodeId, e.targetNodeId, e.properties, e.text?.value]))
      const paths = segments(graph)
      const onTrunk = checkArchivedMerge(expect, name, graph, new Map(graph.edges.map(e => [e.id, e.pointsList])))
      for (const edge of graph.edges.filter(e => e.text?.value)) {
        const caption = edge.text
        const split = graph.nodes.find(n => n.id === edge.sourceNodeId)?.type === 'exclusive-gateway'
        const candidates = split ? [edge.pointsList.slice(-2)] :
          edge.pointsList.slice(1).map((end, i) => [edge.pointsList[i], end])
        expect(candidates.some(([a, b]) => (a.x + b.x) / 2 === caption.x && (a.y + b.y) / 2 === caption.y),
          edge.id + ' 标签应居中压在本分支线上').toBe(true)
      }
      for (const [index, { start, end, edge }] of paths.entries()) {
        for (const node of graph.nodes.filter(n => ![edge.sourceNodeId, edge.targetNodeId].includes(n.id))) {
          const dx = node.properties.width / 2, dy = node.properties.height / 2
          expect(Math.min(start.x, end.x) > node.x + dx || Math.max(start.x, end.x) < node.x - dx ||
            Math.min(start.y, end.y) > node.y + dy || Math.max(start.y, end.y) < node.y - dy,
          edge.id + ' 穿越 ' + node.properties.nodeName).toBe(true)
        }
        for (const other of paths.slice(index + 1).filter(s => s.edge.id !== edge.id)) {
          for (const [axis, cross] of [['x', 'y'], ['y', 'x']]) {
            if (start[cross] !== end[cross] || other.start[cross] !== other.end[cross] || start[cross] !== other.start[cross]) continue
            const low = Math.max(Math.min(start[axis], end[axis]), Math.min(other.start[axis], other.end[axis]))
            const high = Math.min(Math.max(start[axis], end[axis]), Math.max(other.start[axis], other.end[axis]))
            if (!onTrunk(edge.id, other.edge.id, axis, start[cross], low, high)) {
              expect(high - low, edge.id + ' 与 ' + other.edge.id + ' 意外共线').toBeLessThanOrEqual(30)
            }
          }
          const a = start.y === end.y ? { start, end } : other
          const b = a === other ? { start, end } : other
          if (a.start.y !== a.end.y || b.start.x !== b.end.x) continue
          expect(b.start.x > Math.min(a.start.x, a.end.x) && b.start.x < Math.max(a.start.x, a.end.x) &&
            a.start.y > Math.min(b.start.y, b.end.y) && a.start.y < Math.max(b.start.y, b.end.y),
          edge.id + ' 与 ' + other.edge.id + ' 交叉').toBe(false)
        }
      }
      expect(layoutArchivedSample(graph, 'polyline')).toBe(graph)
      // Transfer serializers may return either array in a different order.
      const reordered = { nodes: [...original.nodes].reverse(), edges: [...original.edges].reverse() }
      const reopened = layoutArchivedSample(reordered, 'polyline')
      expect(reopened.nodes).toEqual([...graph.nodes].reverse())
      expect(reopened.edges).toEqual([...graph.edges].reverse())
    })
  }

  it('保留手调节点、折线、锚点、标签和线型', () => {
    for (const edit of [
      g => g.nodes[2].x++,
      g => g.edges[2].pointsList[1].y++,
      g => { g.edges[1].sourceAnchorId = g.edges[1].sourceNodeId + '_2' },
      g => g.edges.find(e => e.text).text.x++,
      g => { g.edges[0].properties.edgeLineType = 'bezier' },
    ]) {
      const graph = archivedStrategyDrawing('current-LLDJ')
      edit(graph)
      expect(layoutArchivedSample(graph, 'polyline')).toBe(graph)
    }
    const graph = archivedStrategyDrawing('current-LLDJ')
    expect(layoutArchivedSample(graph, 'line')).toBe(graph)
  })

  it('上版保存的授信流程与首次打开得到同一条汇合干线，手动改过的旧图保留原样', () => {
    const saved = archivedStrategyDrawing('saved-CREDIT_ADMISSION')
    const original = archivedStrategyDrawing('legacy-CREDIT_ADMISSION')
    const migrated = layoutArchivedSample(saved, 'polyline')
    const fresh = layoutArchivedSample(original, 'polyline')
    expect(migrated.nodes).toEqual(fresh.nodes)
    expect(migrated.edges).toEqual(fresh.edges)
    expect(layoutArchivedSample(migrated, 'polyline')).toBe(migrated)
    saved.edges.find(e => e.text).text.y++
    expect(layoutArchivedSample(saved, 'polyline')).toBe(saved)
  })

  it.each(['legacy-CREDIT_ADMISSION', 'legacy-CREDIT_ADMISSION_PLUS'])('%s 八路先汇入左侧竖线，再以半个节点宽的直线进入结论', name => {
    const graph = layoutArchivedSample(archivedStrategyDrawing(name), 'polyline')
    const hub = graph.nodes.find(n => n.properties.nodeName === '授信结论分层')
    const incoming = graph.edges.filter(e => e.targetNodeId === hub.id)
    expect(incoming).toHaveLength(8)
    expect(new Set(incoming.map(e => e.startPoint.x)).size).toBe(1)
    for (const edge of incoming) {
      expect(edge.endPoint.x).toBe(hub.x - hub.properties.width / 2)
      const bend = edge.pointsList.at(-2)
      expect(bend.y).toBe(edge.endPoint.y)
      expect(edge.endPoint.x - bend.x).toBe(hub.properties.width / 2)
      expect(bend.x - edge.startPoint.x).toBe(hub.properties.width / 2)
    }
    const outgoing = graph.edges.find(e => e.sourceNodeId === hub.id)
    expect(outgoing.endPoint.x - outgoing.startPoint.x).toBeGreaterThanOrEqual(60)
  })
})
