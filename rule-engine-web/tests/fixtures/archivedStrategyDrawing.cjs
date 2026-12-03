const drawings = require('./archivedStrategyDrawings.json')

// Geometry-only excerpts of the published PLUS, KYC and LLDJ archives. Rebuild the
// normal LogicFlow representation without distributing model or customer data.
function archivedStrategyDrawing(name) {
  const drawing = drawings[name]
  const nodes = drawing.nodes.map(([id, type, x, y, nodeName]) => {
    const width = type === 'script-task' ? 160 : type.endsWith('gateway') ? 56 : 50
    const height = type === 'script-task' ? 42 : width
    return { id, type, x, y, properties: { nodeName, width, height } }
  })
  const edges = drawing.edges.map(([id, from, to, sourcePort, targetPort, coordinates, text]) => {
    const sourceNodeId = nodes[from].id, targetNodeId = nodes[to].id
    const pointsList = []
    for (let i = 0; i < coordinates.length; i += 2) pointsList.push({ x: coordinates[i], y: coordinates[i + 1] })
    return { id, type: 'polyline', sourceNodeId, targetNodeId, sourceAnchorId: sourceNodeId + '_' + sourcePort,
      targetAnchorId: targetNodeId + '_' + targetPort, pointsList, startPoint: pointsList[0], endPoint: pointsList.at(-1),
      text, properties: { priority: 10, conditionName: text?.value || '' } }
  })
  return { nodes, edges }
}

// Check the routed SVG/LogicFlow coordinates against the expected business junction.
// Return only the shared trunk and its short leg into the target as allowed overlaps.
function checkArchivedMerge(expect, name, graph, paths) {
  const admission = name.startsWith('legacy-CREDIT_ADMISSION')
  const liveness = name === 'kyc-KYC_FACE_LIVENESS'
  if (!admission && !liveness) return () => false
  const target = graph.nodes.find(n => admission ? n.properties.nodeName === '授信结论分层' : n.type === 'join-gateway')
  const sources = graph.edges.filter(e => e.targetNodeId === target.id)
  expect(sources).toHaveLength(admission ? 8 : 5)
  const ids = new Set(sources.map(e => e.id))
  const routes = sources.map(e => paths.get(e.id))
  const bent = routes.find(p => p.length === 4)
  expect(bent).toBeDefined()
  const end = bent[3], trunkX = bent[1].x
  expect(trunkX).toBeLessThan(end.x)
  for (const path of routes) {
    const start = path[0]
    expect(start.x).toBeLessThan(trunkX)
    expect(path).toEqual(start.y === end.y ? [start, end] :
      [start, { x: trunkX, y: start.y }, { x: trunkX, y: end.y }, end])
  }
  return (firstId, secondId, axis, coordinate, low, high) => ids.has(firstId) && ids.has(secondId) &&
    (axis === 'y' ? coordinate === trunkX : coordinate === end.y && low >= trunkX && high <= end.x)
}

module.exports = { archivedStrategyDrawing, checkArchivedMerge }
