<template>
  <section class="flow-trace-graph" :class="{ 'is-execution': pathMode }" :style="canvasPalette" :aria-label="graphTitle">
    <div class="flow-trace-graph__head">
      <div>
        <div class="flow-trace-graph__title">{{ graphTitle }}</div>
        <div class="flow-trace-graph__subtitle">点击节点或连线查看条件、表达式和{{ snapshot ? '配置' : '结果' }}</div>
      </div>
      <div v-if="!snapshot" class="flow-trace-graph__legend" aria-label="执行状态图例">
        <span v-for="item in statusLegend" :key="item.value" class="flow-trace-legend-item">
          <i class="flow-trace-legend-dot" :class="'is-' + item.value" aria-hidden="true"></i>
          {{ item.label }}
        </span>
      </div>
    </div>

    <div class="flow-trace-graph__body">
      <div class="flow-trace-canvas-wrap">
        <div ref="canvas" class="flow-trace-canvas" :class="{ 'snapshot-graph__canvas': snapshot }" data-testid="flow-trace-canvas"></div>
        <div v-if="graphMounted" class="flow-trace-tools" role="group" aria-label="执行图视图操作">
          <graph-toolbar preview name="执行图" @center="resetView" v-model="zoomInput" v-model:target="navigationTarget"
        :mini-map-visible="miniMapVisible" :count="selectedModelIds.length" :zoom-presets="zoomPresets"
        :zoom-percent="zoomPercent" :options="navigationOptions"
        @download-png="downloadPng" @reset-to-best-layout="arrangeView" @align-selected-nodes="alignSelectedNodes"
        @toggle-mini-map="toggleMiniMap" @zoom-in="zoom(true)" @zoom-out="zoom(false)" @fit-graph="fitGraph"
        @on-zoom-input-change="onZoomInputChange" @search-graph-elements="searchText = $event"
        @locate-graph-navigation-item="locateElement" @reset="restoreSnapshot">
        <el-select v-model="globalEdgeLineType" class="toolbar-edge-select" size="small" aria-label="连线类型" @change="arrangeView">
          <el-option label="折线" value="polyline" />
          <el-option label="直线" value="line" />
          <el-option label="弧线" value="bezier" />
        </el-select>
        <el-button size="small" :aria-pressed="gridVisible" @click="toggleGrid">网格</el-button>
        <canvas-background-settings
          :grid-visible="gridVisible"
          :snap-grid-enabled="snapGridEnabled"
          :grid-size="gridSize"
          :grid-type="gridType"
          :grid-thickness="gridThickness"
          :grid-color="gridColor"
          :background-opacity="backgroundOpacity"
          :background-color="backgroundColor"
          :background-enabled="backgroundEnabled"
          :edge-animation-enabled="edgeAnimationEnabled"
          :show-edge-animation="false"
          @change="onCanvasSettingsChange"
        />
      </graph-toolbar>
        </div>
        <div v-if="!graphMounted" class="flow-trace-fallback" data-testid="flow-trace-fallback">
          <async-state v-if="graphLoading || graphError" compact :loading="graphLoading" :error="graphError" loading-text="正在加载执行图…" @retry="retryGraph" />
          <div class="flow-trace-fallback__title">执行节点</div>
          <div class="flow-trace-fallback__list">
            <button
              v-for="node in graphSnapshot.nodes"
              :key="node.id"
              type="button"
              class="flow-trace-fallback__node"
              :class="'is-' + node.properties.traceStatus"
              @click="selectNode(node)"
            >
              <span>{{ node.properties.nodeName }}</span>
              <small v-if="!snapshot">{{ statusLabel(node.properties.traceStatus) }}</small>
            </button>
          </div>
        </div>
      </div>

      <aside class="flow-trace-detail" data-testid="flow-trace-detail">
        <div class="flow-trace-detail__head">
          <span class="flow-trace-detail__eyebrow">{{ snapshot ? '配置详情' : '执行详情' }}</span>
          <button
            v-if="selected"
            type="button"
            class="flow-trace-detail__clear"
            aria-label="清除执行详情"
            @click="selected = null"
          >
            清除
          </button>
        </div>
        <template v-if="selected">
          <div class="flow-trace-detail__title-row">
            <strong>{{ selected.title }}</strong>
            <el-tag v-if="selectedChange" :type="changeTone[selectedChange.status]">{{ changeLabels[selectedChange.status] }}</el-tag>
            <span v-if="!snapshot" class="flow-trace-status" :class="'is-' + selected.status">
              {{ statusLabel(selected.status) }}
            </span>
          </div>
          <div class="flow-trace-detail__meta">{{ selected.typeLabel }}</div>

          <div v-if="selectedChange?.status === 'modified'" class="flow-trace-detail__section">
            <strong>{{ selected.kind === 'node' ? '节点变化' : '连线变化' }}</strong>
            <div v-for="(field, i) in selectedChange.fields" :key="i" class="change-value">
              {{ field.label }} <del>{{ field.leftText }}</del> → <ins>{{ field.rightText }}</ins>
            </div>
          </div>
          <runtime-assignment v-if="selected.execution?.write" :key="selected.snapshot.id" :write="selected.execution.write" />
          <template v-else-if="selected.kind === 'node' && selected.execution">
            <div v-if="selected.execution.conditions && selected.execution.conditions.length" class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">判断条件</div>
              <div v-for="(condition, index) in selected.execution.conditions" :key="index" class="flow-trace-condition">
                <content-reference mode="trace" wrap :value="condition.leftOperand || condition" />
                <span>{{ condition.operator }}</span>
                <content-reference mode="trace" wrap :value="condition.rightOperand || { kind: 'LITERAL', value: condition.compareDisplay, valueType: condition.varType }" />
                <b :class="condition.result ? 'is-hit' : 'is-miss'">{{ condition.result ? '满足' : '不满足' }}</b>
                <div v-if="condition.actualValue !== undefined" class="flow-trace-condition__actual">实际值 <code>{{ displayValue(condition.actualValue) }}</code></div>
                <div v-if="condition.rightOperand && condition.rightOperand.kind !== 'LITERAL' && condition.compareValue !== undefined" class="flow-trace-condition__actual">比较值 <code>{{ displayValue(condition.compareValue) }}</code></div>
              </div>
            </div>
            <div v-if="selected.execution.expression" class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">规则表达式</div>
              <pre tabindex="0">{{ selected.execution.expression }}</pre>
            </div>
            <div v-if="selected.execution.resultDisplay !== undefined || selected.execution.result !== undefined" class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">执行结果</div>
              <trace-result-fields v-if="selected.execution.resultFields?.length" :fields="selected.execution.resultFields" />
              <pre v-else tabindex="0">{{ selected.execution.result !== undefined ? displayValue(selected.execution.result) : selected.execution.resultDisplay }}</pre>
            </div>
            <div v-if="selected.execution.actions && selected.execution.actions.length" class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">动作赋值</div>
              <div v-for="(action, index) in selected.execution.actions" :key="index" class="flow-trace-action">
                <content-reference mode="trace" wrap :value="action.targetOperand || { varCode: action.targetVar, varLabel: action.targetLabel }" />
                <span>=</span>
                <code>{{ action.valueDisplay }}</code>
              </div>
            </div>
            <div v-if="selected.execution.funcArgs?.length" class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">函数参数</div>
              <div v-for="(arg, index) in selected.execution.funcArgs" :key="index" class="flow-trace-action">
                <span>{{ arg.label }}</span><span>=</span><code>{{ arg.value }}</code>
              </div>
            </div>
            <details v-if="selected.execution.engineTrace" :key="selected.snapshot.id" class="flow-trace-detail__section">
              <summary class="flow-trace-detail__label">引擎表达式追踪</summary>
              <pre tabindex="0">{{ displayValue(selected.execution.engineTrace) }}</pre>
            </details>
          </template>

          <template v-if="selected.kind === 'edge'">
            <div class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">分支条件</div>
              <pre tabindex="0">{{ selected.condition || displayValue(selected.conditionConfig || '无条件直连') }}</pre>
            </div>
            <div v-if="selected.sourceName || selected.targetName" class="flow-trace-detail__section">
              <div class="flow-trace-detail__label">路径</div>
              <div class="flow-trace-path">{{ selected.sourceName }} <span>→</span> {{ selected.targetName }}</div>
            </div>
          </template>
          <graph-config v-if="snapshot || !selected.execution" :selected="selected" :model="modelData"
            :graph="graphSnapshot" :evidence="evidence" @select="selectById" />
          <details :key="selected.kind + selected.snapshot.id" class="flow-trace-detail__section">
            <summary class="flow-trace-detail__label">{{ selected.kind === 'node' ? '节点配置' : '连线配置' }}</summary>
            <pre tabindex="0">{{ displayValue(selected.snapshot) }}</pre>
          </details>
        </template>
        <div v-else class="flow-trace-detail__empty">
          <span class="flow-trace-detail__empty-icon">↗</span>
          <strong>选择图中元素</strong>
          <span>点击节点查看{{ snapshot ? '节点配置' : '实际执行结果' }}，点击连线查看分支条件及路径。</span>
        </div>
      </aside>
    </div>
  </section>
</template>

<script>
import GraphToolbar from '@/components/flow/GraphToolbar.vue'
import CanvasBackgroundSettings from '@/components/flow/CanvasBackgroundSettings.vue'
import canvasInteraction from '@/components/flow/canvasInteraction'
import { alignedPositions } from '@/utils/canvasAlignment'
import { changeLabels, changeTone } from '@/components/rule/preview/previewChanges'
import RuntimeAssignment from '@/components/rule/preview/RuntimeAssignment.vue'
import TraceResultFields from '@/components/rule/preview/TraceResultFields.vue'
import GraphConfig from '@/components/rule/preview/GraphConfig.vue'
import { layoutArchivedSample } from '@/components/flow/archivedSampleLayout'
import { layoutGraphByAnchors } from '@/components/flow/flowDesignerGraph'
import { prepareGatewayEdges } from '@/components/flow/gatewayBranches'
import ContentReference from './ContentReference.vue'
import AsyncState from './AsyncState.vue'

const NODE_TYPES = {
  start: 'start-event',
  end: 'end-event',
  task: 'script-task',
  decision: 'exclusive-gateway',
  join: 'join-gateway',
}

const NODE_TYPE_LABELS = {
  start: '开始节点',
  end: '结束节点',
  task: '动作节点',
  decision: '判断节点',
  join: '聚合节点',
}

const STATUS_LABELS = {
  hit: '命中',
  done: '已执行',
  miss: '未命中',
  skipped: '未执行',
  pending: '未到达',
}

const PATH_COLOR = 'var(--tianshu-status-success-solid)'
const OTHER_COLOR = 'var(--trace-edge-neutral)'

const STATUS_STYLES = {
  hit: { stroke: 'var(--tianshu-success-text)', fill: 'var(--tianshu-success-bg)' },
  done: { stroke: 'var(--tianshu-info-text)', fill: 'var(--tianshu-info-bg)' },
  miss: { stroke: 'var(--tianshu-danger-text)', fill: 'var(--tianshu-danger-bg)' },
  skipped: { stroke: 'var(--tianshu-text-tertiary)', fill: 'var(--tianshu-bg-muted)' },
  pending: { stroke: 'var(--tianshu-border-strong)', fill: 'var(--tianshu-bg-surface)' },
}

// 双格式快照的业务条件保存在 nodes/edges，画布形状和坐标保存在 logicflow。
function snapshotElements(model, key) {
  const records = model?.[key] || []
  const shapes = model?.logicflow?.[key]
  if (!Array.isArray(shapes)) return Array.isArray(records) ? records : []
  if (!Array.isArray(records) || !records.length) return shapes
  const byId = new Map(records.map(record => [record.id, record]))
  return shapes.map(shape => ({ ...byId.get(shape.id), ...shape }))
}

export default {
  components: { GraphToolbar, CanvasBackgroundSettings, RuntimeAssignment, TraceResultFields, GraphConfig, ContentReference, AsyncState },
  name: 'FlowTraceGraph',
  props: {
    modelData: { type: Object, default: null },
    modelType: { type: String, default: 'FLOW' }, snapshot: Boolean, initial: String,
    changes: { type: Array, default: () => [] }, evidence: { type: Object, default: null },
    cards: { type: Array, default: () => [] },
  },
  data() {
    return {
      animatedEdgeIds: [], selectedModelIds: [], edgeAnimationEnabled: true,
      globalEdgeLineType: 'polyline', snapGridEnabled: true, gridSize: 20, gridType: 'dot', gridThickness: 1,
      gridColor: '', backgroundColor: '', backgroundOpacity: 1, backgroundEnabled: false,
      changeLabels, changeTone, zoomInput: '100%', zoomPresets: [25, 50, 75, 100, 125, 150, 200],
      lf: null,
      graphMounted: false,
      graphLoading: false,
      graphError: '',
      graphImportFailed: false,
      graphRequestId: 0,
      zoomPercent: 100,
      searchText: '',
      navigationTarget: '',
      gridVisible: true,
      miniMapVisible: false,
      selected: null,
    }
  },
  computed: {
    pathMode() { return !this.snapshot && ['FLOW', 'TREE'].includes(this.modelType) },
    canvasPalette() {
      if (!this.pathMode || !this.backgroundEnabled || !this.backgroundColor) return null
      // 颜色选择器支持透明色，按与当前画布底色叠加后的亮度选择中性色。
      const context = document.createElement('canvas').getContext('2d')
      if (!context) return null
      context.fillStyle = this.getThemeCanvasColor()
      context.fillRect(0, 0, 1, 1)
      context.globalAlpha = this.backgroundOpacity
      context.fillStyle = this.backgroundColor
      context.fillRect(0, 0, 1, 1)
      const [r, g, b] = context.getImageData(0, 0, 1, 1).data
      return { '--trace-edge-neutral': r * 0.299 + g * 0.587 + b * 0.114 < 128 ? '#fff' : '#172033' }
    },
    graphTitle() { return ({ TABLE: '决策表', TREE: '决策树', FLOW: '决策流' }[this.modelType] || '规则') + (this.snapshot ? '配置预览' : '执行图') },
    selectedChange() { return this.changes.find(c => c.kind === this.selected?.kind && c.id === this.selected?.snapshot.id) },
    activeElement() {
      return this.selected && this.selectedModelIds.length < 2 ? { id: this.selected.snapshot.id, baseType: this.selected.kind } : null
    },
    navigationOptions() {
      const { nodes, edges } = this.graphSnapshot
      const keyword = this.searchText.trim().toLowerCase()
      return [
        ...nodes.map(n => ({ key: n.id, kind: 'NODE', label: n.properties.nodeName })),
        ...edges.map(e => ({ key: e.id, kind: 'EDGE', label: e.trace.sourceName + ' → ' + e.trace.targetName + ' · ' + e.trace.title })),
      ].filter(item => (item.label + ' ' + item.key).toLowerCase().includes(keyword))
    },
    statusLegend() {
      if (this.pathMode) return [
        { value: 'hit', label: '执行路径' }, { value: 'other', label: '其他连线' },
        { value: 'done', label: '已执行' }, { value: 'miss', label: '条件未满足' },
      ]
      return [
        { value: 'hit', label: '命中路径' },
        { value: 'done', label: '已执行' },
        { value: 'miss', label: '条件未满足' },
        { value: 'skipped', label: '未执行分支' },
      ]
    },
    graphSnapshot() {
      const drawing = this.modelData?.logicflow
      const layout = layoutArchivedSample(drawing, this.modelData?.defaultEdgeLineType)
      const sourceNodes = snapshotElements(this.modelData, 'nodes')
      const sourceEdges = snapshotElements(this.modelData, 'edges')
      const evidence = this.evidence || this.cardEvidence(sourceNodes, sourceEdges)
      const nodeDetails = this.buildNodeDetails(sourceNodes, evidence)
      const nodeById = new Map(nodeDetails.map(item => [item.node.id, item]))
      const nodes = nodeDetails.map(item => item.node)
      const edges = sourceEdges.map((edge, index) => {
        const sourceId = edge.sourceNodeId || edge.source
        const targetId = edge.targetNodeId || edge.target
        const sourceNode = nodeById.get(sourceId)
        const targetNode = nodeById.get(targetId)
        const id = edge.id ?? 'trace-edge-' + index
        const status = evidence.edges.get(id) || 'pending'
        const condition = edge.conditionExpression || edge.conditionExpr || edge.properties?.conditionExpr || ''
        const conditionConfig = edge.conditionConfig || edge.properties?.conditionConfig
        const name = edge.name || edge.properties?.conditionName
        const label = name || edge.text?.value || (typeof edge.text === 'string' ? edge.text : '') || condition
        const diff = this.changes.find(c => c.kind === 'edge' && c.id === edge.id)
        const style = this.snapshot
          ? { stroke: diff ? 'var(--tianshu-' + changeTone[diff.status] + '-text)' : 'var(--el-color-primary)' }
          : STATUS_STYLES[status] || STATUS_STYLES.pending
        const stroke = this.pathMode ? (status === 'hit' ? PATH_COLOR : OTHER_COLOR) : style.stroke
        return {
          ...edge,
          id,
          type: edge.type || 'polyline',
          sourceNodeId: sourceId,
          targetNodeId: targetId,
          text: label ? { ...(typeof edge.text === 'object' ? edge.text : {}), value: label } : undefined,
          properties: {
            ...(edge.properties || {}),
            conditionName: name || '',
            conditionExpr: condition,
            conditionConfig,
            traceStatus: this.snapshot ? undefined : status,
            changed: !!diff,
            style: {
              ...(edge.properties && edge.properties.style ? edge.properties.style : {}),
              stroke,
              selectedStroke: this.pathMode ? stroke : 'var(--el-color-primary)',
              hoverStroke: stroke,
              strokeWidth: this.pathMode && status === 'hit' ? 3.5 : 2, vectorEffect: 'non-scaling-stroke',
              strokeDasharray: !this.pathMode && !this.snapshot && (status === 'skipped' || status === 'pending') ? '6 4' : undefined,
            },
          },
          trace: {
            kind: 'edge',
            status,
            title: label || (conditionConfig ? '条件分支' : '无条件直连'),
            typeLabel: '分支连线',
            condition,
            conditionConfig,
            snapshot: edge.id != null ? edge : { ...edge, id },
            sourceName: sourceNode ? sourceNode.node.properties.nodeName : sourceId,
            targetName: targetNode ? targetNode.node.properties.nodeName : targetId,
          },
        }
      })
      // Keep execution evidence and the unmodified snapshot in the detail panel.
      if (layout !== drawing) {
        nodes.forEach((node, i) => Object.assign(node, { x: layout.nodes[i].x, y: layout.nodes[i].y }))
        edges.forEach((edge, i) => {
          const { startPoint, endPoint, pointsList, sourceAnchorId, targetAnchorId, text } = layout.edges[i]
          Object.assign(edge, { startPoint, endPoint, pointsList, sourceAnchorId, targetAnchorId })
          if (text && edge.text) Object.assign(edge.text, { x: text.x, y: text.y })
        })
      }
      return { nodes, edges: ['FLOW', 'TREE'].includes(this.modelType) ? prepareGatewayEdges(nodes, edges, this.modelData?.edges) : edges }
    },
  },
  watch: {
    zoomPercent(value) { this.zoomInput = value + '%' },
    graphSnapshot: {
      deep: true,
      handler() {
        this.selected = null
        if (this.lf) this.renderGraph()
      },
    },
  },
  mounted() {
    this.renderGraph()
    if (typeof ResizeObserver !== 'undefined') {
      this.canvasObserver = new ResizeObserver(([entry]) => {
        if (!this.lf || !entry.contentRect.width || !entry.contentRect.height) return
        this.lf.resize(entry.contentRect.width, entry.contentRect.height)
        this.fitGraph()
      })
      this.canvasObserver.observe(this.$refs.canvas)
    }
  },
  beforeUnmount() {
    this.graphRequestId++
    this.canvasObserver?.disconnect()
    if (this.lf && typeof this.lf.destroy === 'function') this.lf.destroy()
    this.lf = null
  },
  methods: {
    ...canvasInteraction,
    syncSelectedEdgeAnimation() {
      if (!this.pathMode) return canvasInteraction.syncSelectedEdgeAnimation.call(this)
      if (!this.lf || this.animatedEdgeIds.length) return
      for (const edge of this.lf.graphModel.edges) {
        if (edge.properties.traceStatus !== 'hit') continue
        this.lf.openEdgeAnimation(edge.id)
        this.animatedEdgeIds.push(edge.id)
      }
    },
    selectById(id) {
      const element = [...this.graphSnapshot.nodes, ...this.graphSnapshot.edges].find(el => el.id === id)
      if (element) {
        this.selectedModelIds = []
        this.selected = element.trace
        this.syncCanvasSelection()
      }
    },
    onZoomInputChange() {
      const percent = parseFloat(this.zoomInput)
      if (Number.isFinite(percent)) this.zoom(Math.max(0.1, Math.min(2, percent / 100)))
      this.zoomInput = this.zoomPercent + '%'
    },
    alignSelectedNodes(kind) {
      const selected = this.selectedModelIds.map(id => this.lf.getNodeModelById(id)).filter(Boolean)
      const changes = alignedPositions(selected, kind)
      for (const { id, x, y } of changes) this.lf.graphModel.moveNode2Coordinate(id, x, y)
      if (changes.length) this.fitGraph()
    },
    displayValue(value) {
      return typeof value === 'string' && value.length ? value : JSON.stringify(value, null, 2)
    },
    zoom(direction) {
      const { SCALE_X, SCALE_Y, TRANSLATE_X, TRANSLATE_Y } = this.lf.getTransform()
      const { clientWidth, clientHeight } = this.$refs.canvas
      this.lf.zoom(direction, [(clientWidth / 2 - TRANSLATE_X) / SCALE_X, (clientHeight / 2 - TRANSLATE_Y) / SCALE_Y])
    },
    fitGraph() {
      const lf = this.lf
      const el = this.$refs.canvas
      if (!lf || !el?.clientWidth || !el.clientHeight || !lf.graphModel.nodes.length) return
      // 只调整绘制层次，保留分支在原图中的顺序，避免静态边盖住共用线段上的路径动画。
      for (const edge of lf.graphModel.edges) {
        const { traceStatus, style, changed } = edge.properties
        const layer = traceStatus === 'hit' || changed ? 0 : style?.strokeDasharray ? -2 : -1
        if (edge.zIndex !== layer) lf.setElementZIndex(edge.id, layer)
      }
      const { width, height } = lf.graphModel.getVirtualRectSize()
      const scale = Math.min((el.clientWidth - 48) / width, (el.clientHeight - 84) / height)
      lf.zoom(Math.max(0.1, Math.min(2, scale)))
      lf.translateCenter()
    },
    resetView() {
      this.lf.resetZoom()
      this.lf.translateCenter()
    },
    toggleGrid() {
      this.gridVisible = !this.gridVisible
      this.lf.graphModel.updateGridOptions({ visible: this.gridVisible })
    },
    toggleMiniMap() {
      this.miniMapVisible = !this.miniMapVisible
      const map = this.lf.extension.miniMap
      if (this.miniMapVisible) map.show()
      else map.hide()
    },
    locateElement(id) {
      const node = this.graphSnapshot.nodes.find(item => item.id === id)
      const edge = this.graphSnapshot.edges.find(item => item.id === id)
      this.selected = node?.trace || edge?.trace || null
      if (node) this.lf.focusOn(id)
      else if (edge) {
        const { startPoint, endPoint } = this.lf.getEdgeModelById(id)
        this.lf.focusOn({ x: (startPoint.x + endPoint.x) / 2, y: (startPoint.y + endPoint.y) / 2 })
      }
      if (this.selected) this.lf.selectElementById(id)
    },
    syncCanvasSelection() {
      const lf = this.lf
      if (!lf) return
      const id = this.selected?.snapshot.id
      if (!id || this.selected.kind === 'edge') this.selectedModelIds = []
      else if (!this.selectedModelIds.includes(id)) this.selectedModelIds = [id]
      lf.clearSelectElements()
      const ids = this.selectedModelIds.length ? this.selectedModelIds : id ? [id] : []
      ids.forEach(key => lf.selectElementById(key, true, false))
      this.syncSelectedEdgeAnimation()
    },
    arrangeView() {
      if (!this.lf) return
      const snapshot = this.graphSnapshot
      const edges = snapshot.edges.map(edge => ({ ...edge, type: this.globalEdgeLineType }))
      const layout = layoutGraphByAnchors({ nodes: snapshot.nodes, edges },
        { gridSize: this.snapGridEnabled ? this.gridSize : 0 })
      this.clearSelectedEdgeAnimation()
      this.lf.render(layout)
      this.syncCanvasSelection()
      this.fitGraph()
    },
    restoreSnapshot() {
      this.selected = null
      this.selectedModelIds = []
      this.navigationTarget = ''
      this.searchText = ''
      this.globalEdgeLineType = 'polyline'
      if (this.miniMapVisible) this.toggleMiniMap()
      this.arrangeView()
    },
    async downloadPng() {
      try {
        await this.lf.getSnapshot(this.graphTitle + '.png', { fileType: 'png', padding: 32, partial: false,
          backgroundColor: getComputedStyle(this.$refs.canvas.parentElement).backgroundColor })
      } catch (error) { this.$message.error(error.message || '执行图下载失败') }
    },
    statusLabel(status) {
      return STATUS_LABELS[status] || '未知状态'
    },
    normalizedNodes() {
      const source = this.modelData && this.modelData.logicflow
        ? this.modelData.logicflow
        : this.modelData || {}
      return Array.isArray(source.nodes) ? source.nodes : []
    },
    buildNodeDetails(sourceNodes, evidence) {
      const candidates = sourceNodes.map((raw, index) => {
        const type = raw.type && NODE_TYPES[raw.type] ? raw.type : Object.keys(NODE_TYPES).find(key => NODE_TYPES[key] === raw.type) || 'task'
        const properties = raw.properties || {}
        return {
          raw,
          type,
          node: {
            ...raw,
            id: raw.id || `trace-node-${index}`,
            type: NODE_TYPES[type],
            x: Number.isFinite(Number(raw.x)) ? Number(raw.x) : 180 + index * 220,
            y: Number.isFinite(Number(raw.y)) ? Number(raw.y) : 240,
            properties: {
              ...properties,
              nodeName: properties.nodeName || raw.name || (type === 'start' ? '开始' : type === 'end' ? '结束' : type === 'join' ? '聚合' : '未命名节点'),
              nodeCode: properties.nodeCode || raw.id || `trace-node-${index}`,
            },
          },
        }
      })
      const cardsByNode = new Map()
      for (const card of this.cards) {
        if (card.nodeId != null && !cardsByNode.has(card.nodeId)) cardsByNode.set(card.nodeId, card)
      }
      return candidates.map(item => {
        const trace = {
          kind: 'node',
          title: item.node.properties.nodeName,
          typeLabel: NODE_TYPE_LABELS[item.type],
          status: evidence.nodes.get(item.node.id) || 'pending',
          execution: cardsByNode.get(item.node.id) || evidence.cards?.get(item.node.id),
        }
        const style = STATUS_STYLES[trace.status] || STATUS_STYLES.pending
        item.node.trace = { ...trace, snapshot: item.raw }
        if (this.snapshot) return { ...item, trace }
        item.node.properties = {
          ...item.node.properties,
          traceStatus: trace.status,
          traceStatusText: '',
          style: {
            ...(item.node.properties.style || {}),
            stroke: style.stroke,
            fill: style.fill,
            strokeWidth: trace.status === 'hit' ? 3 : 2,
          },
        }
        return { ...item, trace }
      })
    },
    // 只有旧卡片、没有表达式树时，沿唯一可确认的顺序读取。多条出边没有 ID 证据时停止。
    cardEvidence(nodes, edges) {
      const result = { nodes: new Map(), edges: new Map(), cards: new Map() }
      if (this.snapshot || !this.cards.length) return result
      const byId = new Map(nodes.map(node => [node.id, node]))
      const is = (node, type) => node.type === type || node.type === NODE_TYPES[type]
      const ends = nodes.filter(node => is(node, 'end'))
      const output = this.cards.findLast(card => card?.targetVar === '_result' || card?.stepType === 'end')
      if (output && ends.length === 1) result.cards.set(ends[0].id, output)
      let node = nodes.find(node => is(node, 'start'))
      let cursor = 0
      while (node && !result.nodes.has(node.id)) {
        const card = this.cards[cursor]
        let status = 'done'
        if (is(node, 'task') || is(node, 'decision')) {
          if (!card || card === output || (card.nodeId != null && card.nodeId !== node.id)) break
          if (is(node, 'decision') !== (card.stepType === 'decision')) break
          result.cards.set(node.id, card)
          if (is(node, 'decision')) status = card.status === 'hit' ? 'hit' : 'miss'
          cursor++
        }
        result.nodes.set(node.id, status)
        const out = edges.filter(edge => (edge.sourceNodeId ?? edge.source) === node.id)
        if (out.length !== 1 || status === 'miss') break
        const edge = out[0]
        node = byId.get(edge.targetNodeId ?? edge.target)
        if (node) result.edges.set(edge.id, 'hit')
      }
      return result
    },
    retryGraph() {
      // 下载失败的模块可能被浏览器缓存；刷新前明确提示保留测试输入。
      if (this.graphImportFailed) window.location.reload()
      else this.renderGraph()
    },
    async renderGraph() {
      const canvas = this.$refs.canvas
      if (!canvas) return
      const requestId = ++this.graphRequestId
      this.graphLoading = true
      this.graphError = ''
      this.graphImportFailed = false
      let imported = false
      try {
        // 追踪面板实际展示后才加载画布，不阻塞规则测试等页面的首次导航。
        const [{ createGraphCanvas }, { MiniMap, Snapshot }] = await Promise.all([
          import('@/components/flow/graphCanvas'), import('@logicflow/extension'),
        ])
        imported = true
        if (requestId !== this.graphRequestId) return
        if (this.lf && typeof this.lf.destroy === 'function') this.lf.destroy()
        this.lf = createGraphCanvas({
          alignFlowAnchors: true,
          inheritEdgeColor: this.pathMode,
          style: this.pathMode ? {
            edgeAnimation: {
              stroke: PATH_COLOR, strokeDasharray: '10 5', strokeDashoffset: '30',
              animationName: 'lf_animate_dash', animationDuration: '0.9s',
              animationIterationCount: 'infinite', animationTimingFunction: 'linear',
            },
          } : {},
          snapGrid: false,
          container: canvas,
          plugins: [MiniMap, Snapshot],
          pluginsOptions: { miniMap: { width: 160, height: 100, rightPosition: 10, bottomPosition: 10, isShowHeader: false, isShowCloseIcon: false } },
          isSilentMode: true,
          stopScrollGraph: false,
          stopZoomGraph: false,
          adjustNodePosition: false,
          keyboard: { enabled: false },
        })
      } catch (error) {
        if (requestId !== this.graphRequestId) return
        this.graphImportFailed = !imported
        this.lf = null
      } finally {
        if (requestId === this.graphRequestId) this.graphLoading = false
      }
      if (!this.lf) {
        this.graphMounted = false
        this.graphError = this.graphImportFailed
          ? '执行图资源下载失败，请保存测试输入后刷新页面；仍可通过下方节点查看详情'
          : '执行图加载失败，可重试或通过下方节点查看详情'
        return
      }
      this.graphMounted = true
      this.gridVisible = true
      this.miniMapVisible = false
      this.navigationTarget = ''
      this.searchText = ''
      this.lf.updateEditConfig?.({ hideAnchors: false })
      this.lf.setZoomMiniSize?.(0.1)
      this.lf.setZoomMaxSize?.(2)
      this.applyCanvasSettings()
      this.arrangeView()
      if (this.initial) this.selectById(this.initial)
      if (typeof this.lf.on === 'function') {
        this.lf.on('graph:transform', ({ transform }) => {
          this.zoomPercent = Math.round(transform.SCALE_X * 100)
        })
        if (this.pathMode) {
          this.lf.on('node:dbclick,edge:dbclick', () => { this.selected = null })
        }
        this.lf.on('node:click', payload => {
          const id = payload && payload.data && payload.data.id
          const node = this.graphSnapshot.nodes.find(item => item.id === id)
          if (!node) return
          const event = payload.e
          const multi = event?.shiftKey || event?.ctrlKey || event?.metaKey
          const toggle = this.pathMode && this.selectedModelIds.length === 1 && this.selectedModelIds[0] === id
          const ids = new Set(multi || toggle ? this.selectedModelIds : [])
          if (ids.has(id)) ids.delete(id)
          else ids.add(id)
          this.selectedModelIds = [...ids]
          this.selected = this.graphSnapshot.nodes.find(n => n.id === this.selectedModelIds.at(-1))?.trace || null
          this.syncCanvasSelection()
        })
        this.lf.on('edge:click', payload => {
          const id = payload && payload.data && payload.data.id
          const edge = this.graphSnapshot.edges.find(item => item.id === id)
          if (edge) this.selected = this.pathMode && this.selected?.kind === 'edge' && this.selected.snapshot.id === id ? null : edge.trace
        })
      }
      this.fitGraph()
    },
    selectNode(node) {
      this.selected = this.pathMode && this.selected?.kind === 'node' && this.selected.snapshot.id === node?.id ? null : node?.trace || null
    },
  },
}
</script>

<style scoped>
.flow-trace-graph { margin: 0 0 16px; border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; background: var(--tianshu-bg-surface); overflow: hidden; }
.flow-trace-graph__head { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 12px 16px; border-bottom: 1px solid var(--tianshu-border-subtle); background: var(--tianshu-bg-soft); }
.flow-trace-graph__title { color: var(--tianshu-text-primary); font-size: 14px; font-weight: 700; }
.flow-trace-graph__subtitle { margin-top: 3px; color: var(--tianshu-text-tertiary); font-size: 11px; }
.flow-trace-graph__legend { display: flex; flex-wrap: wrap; gap: 6px 12px; justify-content: flex-end; color: var(--tianshu-text-secondary); font-size: 11px; }
.flow-trace-legend-item { display: inline-flex; gap: 5px; align-items: center; white-space: nowrap; }
.flow-trace-legend-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--tianshu-border-strong); }
.flow-trace-legend-dot.is-hit { background: var(--tianshu-success-text); }
.is-execution { --trace-edge-neutral: var(--tianshu-text-primary); }
[data-theme='dark'] .is-execution { --trace-edge-neutral: #fff; }
.is-execution .flow-trace-legend-dot:is(.is-hit, .is-other) { width: 22px; height: 3px; border-radius: 1px; background: var(--trace-edge-neutral); }
.is-execution .flow-trace-legend-dot.is-hit { background: repeating-linear-gradient(to right, var(--tianshu-status-success-solid) 0 8px, transparent 8px 11px); }
@media (prefers-reduced-motion: reduce) {
  .is-execution :deep(.lf-edge [marker-end]) { animation: none !important; }
}
.flow-trace-legend-dot.is-done { background: var(--tianshu-info-text); }
.flow-trace-legend-dot.is-miss { background: var(--tianshu-danger-text); }
.flow-trace-legend-dot.is-skipped { background: var(--tianshu-text-tertiary); }
.flow-trace-graph__body { display: grid; grid-template-columns: minmax(0, 1fr) clamp(255px, 30%, 380px); min-height: 470px; }
.flow-trace-canvas-wrap { position: relative; min-width: 0; min-height: 470px; background: var(--tianshu-bg-workspace); }
.flow-trace-canvas { width: 100%; height: 470px; }
.flow-trace-tools { display: flex; justify-content: center; align-items: center; padding: 10px; min-width: 0; }
.flow-trace-tools :deep(.graph-toolbar) { flex: 0 1 auto; }
.change-value { font-size: 12px; margin-top: 8px; }
.change-value del { color: var(--tianshu-danger-text); background: var(--tianshu-danger-bg); }
.change-value ins { color: var(--tianshu-success-text); background: var(--tianshu-success-bg); }
.flow-trace-detail { min-width: 0; padding: 14px; border-left: 1px solid var(--tianshu-border-subtle); background: var(--tianshu-bg-surface); }
.flow-trace-detail__head, .flow-trace-detail__title-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.flow-trace-detail__eyebrow, .flow-trace-detail__label { color: var(--tianshu-text-tertiary); font-size: 11px; font-weight: 700; }
.flow-trace-detail__clear { padding: 0; border: 0; background: transparent; color: var(--tianshu-info-text); font-size: 11px; cursor: pointer; }
.flow-trace-detail__title-row { margin-top: 12px; color: var(--tianshu-text-primary); font-size: 13px; }
.flow-trace-detail__title-row strong { min-width: 0; overflow-wrap: anywhere; }
.flow-trace-status { flex-shrink: 0; padding: 2px 7px; border-radius: 10px; font-size: 10px; font-weight: 700; }
.flow-trace-status.is-hit { background: var(--tianshu-success-bg); color: var(--tianshu-success-text); }
.flow-trace-status.is-done { background: var(--tianshu-info-bg); color: var(--tianshu-info-text); }
.flow-trace-status.is-miss { background: var(--tianshu-danger-bg); color: var(--tianshu-danger-text); }
.flow-trace-status.is-skipped, .flow-trace-status.is-pending { background: var(--tianshu-bg-muted); color: var(--tianshu-text-tertiary); }
.flow-trace-detail__meta { margin-top: 4px; color: var(--tianshu-text-tertiary); font-size: 11px; }
.flow-trace-detail__section { margin-top: 14px; padding-top: 10px; border-top: 1px solid var(--tianshu-border-subtle); }
.flow-trace-detail__section pre { max-height: 150px; margin: 6px 0 0; padding: 7px 8px; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; border: 1px solid var(--tianshu-border-subtle); border-radius: 5px; background: var(--tianshu-bg-soft); color: var(--tianshu-text-secondary); font: 11px/1.5 Consolas, Monaco, monospace; }
.flow-trace-condition, .flow-trace-action { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; margin-top: 7px; color: var(--tianshu-text-secondary); font-size: 11px; }
.flow-trace-condition code, .flow-trace-action code { padding: 1px 4px; border-radius: 3px; background: var(--tianshu-info-bg); color: var(--tianshu-info-text); font: 11px Consolas, Monaco, monospace; }
.flow-trace-condition b { margin-left: auto; font-size: 10px; }
.flow-trace-condition b.is-hit { color: var(--tianshu-success-text); }
.flow-trace-condition b.is-miss { color: var(--tianshu-danger-text); }
.flow-trace-path { display: flex; gap: 6px; margin-top: 6px; color: var(--tianshu-text-primary); font-size: 12px; overflow-wrap: anywhere; }
.flow-trace-path span { color: var(--tianshu-text-tertiary); }
.flow-trace-detail__empty { display: flex; flex-direction: column; align-items: center; gap: 6px; padding: 110px 8px 0; color: var(--tianshu-text-tertiary); text-align: center; font-size: 11px; line-height: 1.5; }
.flow-trace-detail__empty strong { color: var(--tianshu-text-secondary); font-size: 12px; }
.flow-trace-detail__empty-icon { display: inline-flex; width: 28px; height: 28px; align-items: center; justify-content: center; border-radius: 50%; background: var(--tianshu-info-bg); color: var(--tianshu-info-text); font-size: 16px; }
.flow-trace-fallback { position: absolute; inset: 0; padding: 18px; overflow: auto; }
.flow-trace-fallback__title { margin-bottom: 10px; color: var(--tianshu-text-secondary); font-size: 12px; font-weight: 700; }
.flow-trace-fallback__list { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.flow-trace-fallback__node { display: flex; flex-direction: column; gap: 3px; min-width: 120px; padding: 9px 11px; border: 1px solid var(--tianshu-border-strong); border-radius: 7px; background: var(--tianshu-bg-surface); color: var(--tianshu-text-primary); text-align: left; cursor: pointer; }
.flow-trace-fallback__node small { color: var(--tianshu-text-tertiary); font-size: 10px; }
.flow-trace-fallback__node.is-hit { border-color: var(--tianshu-success-text); background: var(--tianshu-success-bg); }
.flow-trace-fallback__node.is-done { border-color: var(--tianshu-info-text); background: var(--tianshu-info-bg); }
.flow-trace-fallback__node.is-miss { border-color: var(--tianshu-danger-text); background: var(--tianshu-danger-bg); }
.flow-trace-fallback__node.is-skipped { border-color: var(--tianshu-text-tertiary); background: var(--tianshu-bg-muted); }
.flow-trace-detail { box-sizing: border-box; max-height: 470px; overflow: auto; overflow-wrap: anywhere; }
.flow-trace-detail summary { cursor: pointer; }
.flow-trace-detail__title-row strong, .flow-trace-path,
.flow-trace-condition, .flow-trace-action { max-height: 150px; overflow: auto; }
.flow-trace-condition__actual { flex-basis: 100%; }
.flow-trace-condition code, .flow-trace-action code { white-space: pre-wrap; }
.flow-trace-detail :deep(.content-ref--wrap) { flex-wrap: wrap; }
.flow-trace-detail :deep(.content-ref__segment) { flex: 0 0 auto; width: auto; min-width: min(32px, 100%); padding-inline: 5px; white-space: pre-wrap; overflow-wrap: anywhere; overflow: visible; text-overflow: clip; }
@media (max-width: 860px) { .flow-trace-graph__body { grid-template-columns: minmax(0, 1fr); } .flow-trace-detail { border-top: 1px solid var(--tianshu-border-subtle); border-left: 0; } .flow-trace-detail__empty { padding: 20px 8px; } }
</style>
