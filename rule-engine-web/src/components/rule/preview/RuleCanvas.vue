<template>
  <div class="rule-preview-canvas" :style="{ '--drawing-height': height + 'px', '--detail-width': panelWidth + 'px' }">
    <flow-trace-graph :key="side" ref="graph" v-bind="$attrs" :snapshot="snapshot"
      :changes="visibleChanges" :initial="focus" />
    <teleport v-if="host" :to="host.parentElement">
      <canvas-width-handle v-model="preferredWidth" :key="side" @resize="panelWidth = $event" />
    </teleport>
    <teleport v-if="host" :to="host">
      <svg class="canvas-annotations" aria-hidden="true">
        <g v-for="mark in marks" :key="mark.id" :data-id="mark.id" :data-change="mark.status"
          :class="[mark.status, { 'is-selected': mark.selected }]">
          <component v-if="mark.kind === 'node'" :is="mark.shape" v-bind="mark.geometry" class="changed-node" />
          <g v-if="mark.status" :transform="'translate(' + mark.badgeX + ',' + mark.badgeY + ')'">
            <rect width="42" height="19" rx="4" class="change-label" />
            <text x="21" y="13.5" text-anchor="middle">{{ changeLabels[mark.status] }}</text>
          </g>
        </g>
      </svg>
      <editor-height-handle v-model="height" :initial="470" :min="280" :max="1400" label="调整画布高度" />
    </teleport>
  </div>
</template>

<script setup>
import { computed, ref, shallowRef, watch } from 'vue'
import EditorHeightHandle from '@/components/common/EditorHeightHandle.vue'
import FlowTraceGraph from '@/components/common/FlowTraceGraph.vue'
import CanvasWidthHandle from './CanvasWidthHandle.vue'
import { changeLabels } from './previewChanges'

defineOptions({ inheritAttrs: false })
const props = defineProps({
  snapshot: Boolean, initial: String, side: String,
  changes: { type: Array, default: () => [] },
})
const emit = defineEmits(['selection'])
const graph = ref(null)
const focus = ref(props.initial)
watch(() => props.initial, id => { focus.value = id })
defineExpose({ select(id) {
  focus.value = id
  if (id == null && graph.value) graph.value.selected = null
  else graph.value?.selectById(id)
} })
const height = ref(470)
const panelWidth = ref(380)
const preferredWidth = ref(null)
const host = shallowRef(null)
const marks = shallowRef([])
const visibleChanges = computed(() => props.changes.filter(c =>
  c.status !== (props.side === 'before' ? 'added' : 'removed')))

// 贴合原画布的圆形、网关菱形和圆角矩形，轮廓与节点边缘始终相隔固定像素。
function nodeOutline(node, { x, y }, sx, sy) {
  const gap = 4
  const w = node.width * sx / 2
  const h = node.height * sy / 2
  if (node.type === 'start-event' || node.type === 'end-event') {
    return { shape: 'ellipse', geometry: { cx: x, cy: y, rx: w + gap, ry: h + gap } }
  }
  if (node.type === 'exclusive-gateway' || node.type === 'join-gateway') {
    const offset = gap * Math.hypot(w, h)
    const dx = w + offset / h
    const dy = h + offset / w
    const points = [[x,y-dy], [x+dx,y], [x,y+dy], [x-dx,y]].map(p => p.join(',')).join(' ')
    return { shape: 'polygon', geometry: { points } }
  }
  return { shape: 'rect', geometry: {
    x: x - w - gap, y: y - h - gap, width: 2 * (w + gap), height: 2 * (h + gap),
    rx: (node.radius || 0) * sx + gap,
  } }
}

// 按 LogicFlow 当前视口坐标绘制标记。选中轮廓与业务颜色分开，平移、缩放、布局后同步更新。
function updateMarks() {
  const view = graph.value
  const lf = view?.lf
  if (!lf || !view.graphMounted) return
  const { SCALE_X: sx, SCALE_Y: sy, TRANSLATE_X: tx, TRANSLATE_Y: ty } = lf.getTransform()
  const point = p => ({ x: p.x * sx + tx, y: p.y * sy + ty })
  const current = view.selected
  marks.value = visibleChanges.value.flatMap(({ id, kind, status }) => {
    const selected = current?.kind === kind && current.snapshot.id === id
    const mark = { id, kind, selected, status }
    if (kind === 'node') {
      const node = lf.getNodeModelById(id)
      if (!node) return []
      const center = point(node)
      return [{ ...mark, ...nodeOutline(node, center, sx, sy),
        badgeX: center.x - 21, badgeY: center.y - node.height * sy / 2 - 33 }]
    }
    const edge = lf.getEdgeModelById(id)
    if (!edge) return []
    const points = (edge.pointsList?.length ? edge.pointsList : [edge.startPoint, edge.endPoint]).map(point)
    const text = edge.text?.value || ''
    const position = point(text && Number.isFinite(edge.text.x) ? edge.text : edge.textPosition || edge.startPoint)
    const height = text.split('\n').length * 15 * sy + 10
    // 竖向分支旁边的标签向左让出连线和目标节点的空间。
    const vertical = points.some((p, index) => {
      const q = points[index + 1]
      return q && Math.abs(q.x - p.x) < 1 && Math.abs(p.x - position.x) < 18
        && position.y >= Math.min(p.y, q.y) && position.y <= Math.max(p.y, q.y)
    })
    return [{ ...mark,
      badgeX: position.x - (vertical ? 53 : 21), badgeY: position.y - height / 2 - 24 }]
  })
}

watch(() => graph.value?.lf, (lf, old, cleanup) => {
  if (!lf || !graph.value?.$refs.canvas) return
  host.value = graph.value.$refs.canvas.parentElement
  const clear = () => { graph.value.selected = null }
  lf.on('graph:transform', updateMarks)
  lf.on('blank:click', clear)
  updateMarks()
  cleanup(() => {
    lf.off('graph:transform', updateMarks)
    lf.off('blank:click', clear)
    host.value = null
    marks.value = []
  })
}, { flush: 'post' })
watch(() => graph.value?.selected, (choice) => {
  emit('selection', choice)
  if (choice) focus.value = choice.snapshot.id
  else if (graph.value?.graphMounted) focus.value = ''
  graph.value?.syncCanvasSelection?.()
  updateMarks()
}, { flush: 'post' })
</script>

<style>
.rule-preview-canvas .flow-trace-canvas-wrap {
  display: grid; grid-template-columns: minmax(0, 1fr); grid-template-rows: auto var(--drawing-height) 12px;
  min-height: 0; align-self: start;
}
.rule-preview-canvas .flow-trace-graph__body { min-height: 0; }
@media (min-width: 861px) {
  .rule-preview-canvas .flow-trace-graph__body { grid-template-columns: minmax(0,1fr) 12px var(--detail-width); }
  .rule-preview-canvas .flow-trace-detail { grid-area: 1 / 3; border-left: 0; }
}
.rule-preview-canvas .flow-trace-canvas { grid-area: 2 / 1; height: var(--drawing-height); min-width: 0; }
.rule-preview-canvas .lf-anchor { pointer-events: none; }
.rule-preview-canvas .editor-height-handle { grid-area: 3 / 1; z-index: 2; border-top: 1px solid var(--tianshu-border-subtle); }
.rule-preview-canvas .flow-trace-detail { max-height: calc(var(--drawing-height) + 78px); }
.canvas-annotations { grid-area: 2 / 1; z-index: 1; width: 100%; height: 100%; pointer-events: none; fill: none; }
.canvas-annotations g { --mark: #b45a08; }
.canvas-annotations g.added { --mark: #08774f; }
.canvas-annotations g.removed { --mark: #c43236; }
.canvas-annotations g g { --mark: inherit; }
.canvas-annotations .changed-node { stroke: var(--mark); stroke-width: 2; }
.canvas-annotations polygon { stroke-linejoin: round; }
.canvas-annotations .change-label { fill: var(--mark); }
.canvas-annotations text { font-size: 12px; fill: white; font-weight: 600; }
[data-theme="dark"] .rule-preview-canvas .lf-node-content g:has(> rect) > text { fill: var(--tianshu-text-primary); }
</style>
