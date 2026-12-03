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
module.exports = { archivedStrategyDrawing }
