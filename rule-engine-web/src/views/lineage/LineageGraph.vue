<template>
  <div
    class="uiue-list-page lineage-page"
    :class="{ 'is-embedded': embedded, 'fill-height': fillHeight }"
  >
    <dismissible-guidance guide-id="lineage.intro" label="血缘分析提示" v-if="!embedded" heading="血缘分析">
      从变量、规则、项目、API、数据库、名单或模型出发，查看上游依赖与下游引用关系。
    </dismissible-guidance>
    <guidance-group guide-id="lineage.steps" label="血缘分析引导" v-if="!embedded" :items="lineageGuideCards" />

    <div v-if="!embedded" class="query-panel">
      <el-form :inline="true" size="small">
        <el-form-item label="节点类型">
          <el-select
            v-model="query.nodeType"
            style="width: 130px"
            @change="onNodeTypeChange"
          >
            <el-option
              v-for="item in nodeTypeOptions"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="起点">
          <el-select
            v-model="query.nodeId"
            filterable
            remote
            reserve-keyword
            clearable
            :remote-method="loadOptions"
            @change="resetGraph"
            :loading="optionLoading"
            placeholder="输入编码或名称搜索"
            style="width: 320px"
          >
            <el-option
              v-for="item in options"
              :key="item.type + '-' + item.id"
              :label="item.displayName"
              :value="item.id"
            />
          </el-select>
          <span v-if="optionError" class="option-error" role="alert">
            {{ optionError }} <el-button link size="small" @click="loadOptions(optionKeyword)">重试搜索</el-button>
          </span>
        </el-form-item>
        <el-form-item label="方向">
          <el-radio-group v-model="query.direction" @change="onDirectionChange">
            <el-radio-button value="ALL">全部</el-radio-button>
            <el-radio-button value="UPSTREAM">上游</el-radio-button>
            <el-radio-button value="DOWNSTREAM">下游</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item>
          <el-button
            type="primary"
            :icon="ElIconShare"
            :loading="loading"
            :disabled="!query.nodeId"
            @click="loadGraph"
            >生成血缘图</el-button
          >
        </el-form-item>
      </el-form>
    </div>

    <div class="lineage-canvas-header">
      <div class="legend-row">
        <span
          v-for="item in nodeTypeOptions"
          :key="item.value"
          class="legend-item"
        >
          <i :style="{ background: nodeColor(item.value) }" />{{ item.label }}
        </span>
      </div>
      <div v-if="startNode" class="graph-toolbar" :inert="!lf" @pointerdown.stop>
        <el-button size="small" :icon="ElIconDownload" aria-label="下载PNG血缘图" @click="downloadPng">下载 PNG</el-button>
        <el-button size="small" :icon="ElIconMagicStick" @click="resetToBestLayout">一键美化</el-button>
        <canvas-align-menu :count="selectedModelIds.length" selection-hint="按住 Shift、Ctrl 或 ⌘ 点击多个节点后对齐" @align="alignSelectedNodes" />
        <el-button size="small" :icon="ElIconMapLocation" :class="{ 'is-tool-active': miniMapVisible }" :aria-pressed="miniMapVisible" @click="toggleMiniMap">小地图</el-button>
        <el-button-group size="small">
          <el-button :icon="ElIconZoomIn" aria-label="放大血缘图" title="放大" @click="zoomIn" />
          <el-button :icon="ElIconZoomOut" aria-label="缩小血缘图" title="缩小" @click="zoomOut" />
          <el-button :icon="ElIconRank" aria-label="适配血缘图" title="适配画布" @click="fitGraph" />
        </el-button-group>
        <el-select
          v-model="zoomInput"
          class="zoom-input"
          size="small"
          filterable
          allow-create
          default-first-option
          aria-label="血缘图缩放比例"
          @change="onZoomInputChange"
          @keyup.enter="onZoomInputChange"
        >
          <el-option v-for="preset in zoomPresets" :key="preset" :label="`${preset}%`" :value="`${preset}%`" />
        </el-select>
        <span class="zoom-percent">{{ zoomPercent }}%</span>
        <graph-designer-navigator
          v-model:target="graphNavigationTarget"
          :options="graphNavigationOptions"
          :issues="[]"
          :show-mini-map="false"
          :show-issues="false"
          @search="searchGraphElements"
          @locate="locateGraphNavigationItem"
        />
        <el-select v-model="globalEdgeLineType" class="toolbar-edge-select" size="small" aria-label="连线类型" @change="renderLineageGraph">
          <el-option label="折线" value="polyline" />
          <el-option label="直线" value="line" />
          <el-option label="弧线" value="bezier" />
        </el-select>
        <canvas-background-settings
          :grid-visible="gridVisible"
          :snap-grid-enabled="snapGridEnabled"
          :grid-size="gridSize"
          :grid-type="gridType"
          :grid-thickness="gridThickness"
          :grid-color="gridColor || themeGridColor"
          :background-opacity="backgroundOpacity"
          :background-color="backgroundColor || themeBackgroundColor"
          :background-enabled="backgroundEnabled"
          :edge-animation-enabled="edgeAnimationEnabled"
          :show-edge-animation="false"
          @change="onCanvasSettingsChange"
        />
        <el-button size="small" :icon="ElIconRefreshLeft" aria-label="重置血缘图" @click="resetView">重置</el-button>
      </div>
    </div>

    <div class="lineage-graph-layout">
      <transition name="panel-slide">
        <aside v-if="selectedNode" class="lineage-node-panel" data-testid="lineage-node-info-panel">
          <div class="lineage-node-panel__header">
            <span>节点信息</span>
            <button type="button" aria-label="关闭节点信息" @click="closeNodePanel">×</button>
          </div>
          <div class="lineage-node-panel__type" :style="{ color: nodeColor(selectedNode.type) }">
            {{ nodeTypeLabel(selectedNode.type) }}
          </div>
          <dl class="lineage-node-panel__details">
            <div><dt>内容</dt><dd><content-reference :value="{ ...selectedNode, refType: selectedNode.type }" wrap /></dd></div>
            <div><dt>节点 ID</dt><dd class="is-code">{{ selectedNode.id || '-' }}</dd></div>
            <div><dt>业务 ID</dt><dd>{{ selectedNode.refId ?? '-' }}</dd></div>
            <div v-if="selectedNode.versionLabel || selectedNode.version != null"><dt>版本</dt><dd>{{ selectedNode.versionLabel || `v${selectedNode.version}` }}</dd></div>
            <div><dt>关系方向</dt><dd>{{ selectedNodeMeta.direction }}</dd></div>
            <div><dt>上游节点</dt><dd>{{ selectedNodeMeta.upstreamCount }}</dd></div>
            <div><dt>下游节点</dt><dd>{{ selectedNodeMeta.downstreamCount }}</dd></div>
            <div v-if="selectedNode.dataObject"><dt>所属对象</dt><dd>{{ selectedNode.dataObject.label || selectedNode.dataObject.code }}</dd></div>
            <div v-if="selectedNode.projectCode"><dt>所属项目</dt><dd>{{ selectedNode.projectCode }}</dd></div>
          </dl>
          <div v-if="selectedNode.description || selectedNode.nodeDesc" class="lineage-node-panel__section">
            <div class="lineage-node-panel__section-title">节点说明</div>
            <p>{{ selectedNode.description || selectedNode.nodeDesc }}</p>
          </div>
          <div v-if="selectedNodeMeta.relatedLabels.length" class="lineage-node-panel__section">
            <div class="lineage-node-panel__section-title">直接关联</div>
            <ul class="lineage-node-panel__related">
              <li v-for="item in selectedNodeMeta.relatedLabels" :key="item.id">
                <span>{{ item.direction === 'UPSTREAM' ? '上游' : '下游' }}</span>{{ item.label }}
                <small v-if="item.calls.length">{{ item.calls.join('、') }}</small>
              </li>
            </ul>
          </div>
          <div class="lineage-node-panel__hint">点击画布空白处可关闭面板</div>
        </aside>
      </transition>

      <div
        ref="graphWrap"
        class="graph-wrap"
        :aria-busy="loading || canvasLoading"
        :style="fillHeight ? undefined : { height: graphHeight + 'px' }"
      >
        <async-state v-if="(!startNode && loading) || graphError" class="canvas-load-state" :loading="loading" :error="graphError" loading-text="正在读取血缘关系…" @retry="loadGraph" />
        <async-state v-else-if="startNode && (canvasLoading || canvasError)" class="canvas-load-state" :loading="canvasLoading" :error="canvasError" loading-text="正在加载血缘图…" @retry="retryCanvas" />
        <div v-else-if="!startNode" class="empty-graph">请选择起点后生成血缘图</div>
        <div ref="graphContainer" class="graph-canvas" :class="{ 'is-hidden': !startNode, 'dense-relations': visibleGraph.edges.length > 24 }" aria-label="血缘关系图" />
      </div>
    </div>
  </div>
</template>

<script>
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import ContentReference from '@/components/common/ContentReference.vue'
import AsyncState from '@/components/common/AsyncState.vue'
import { markRaw } from 'vue'
import {
  Share as ElIconShare,
  MagicStick as ElIconMagicStick,
  MapLocation as ElIconMapLocation,
  ZoomIn as ElIconZoomIn,
  ZoomOut as ElIconZoomOut,
  Rank as ElIconRank,
  RefreshLeft as ElIconRefreshLeft,
  Download as ElIconDownload,
} from '@element-plus/icons-vue'
import { getLineageGraph, listLineageOptions } from '@/api/lineage'
import { lineageLayout } from '@/utils/lineageLayers'
import { alignedPositions } from '@/utils/canvasAlignment'
import { LINEAGE_NODE_COLORS, LINEAGE_NODE_WIDTH as CARD_W, LINEAGE_NODE_HEIGHT as CARD_H } from '@/components/flow/lineageNodeConstants'
import GraphDesignerNavigator from '@/components/flow/GraphDesignerNavigator.vue'
import CanvasBackgroundSettings from '@/components/flow/CanvasBackgroundSettings.vue'
import CanvasAlignMenu from '@/components/flow/CanvasAlignMenu.vue'

const LEVEL_STEP = 360
const ROW_STEP = 104
const PADDING_X = 48
const PADDING_Y = 48
const MIN_CANVAS_W = 960
const MIN_CANVAS_H = 440
const MIN_SCALE = 0.4
const MAX_SCALE = 2

export default {
  emits: ['graph-loaded'],
  props: {
    embedded: { type: Boolean, default: false },
    fillHeight: { type: Boolean, default: false },
    packageOnly: { type: Boolean, default: false },
    initialNodeType: { type: String, default: '' },
    initialNodeId: { type: [String, Number], default: '' },
    initialDirection: { type: String, default: 'ALL' },
    initialGraph: { type: Object, default: null },
  },
  data() {
    return {
      lineageGuideCards: [
        {
          key: 'start',
          label: '选择起点',
          detail: '先选择节点类型，再输入编码或名称搜索起点；适合从变量、规则、API、DB、SFTP、名单或模型定位影响范围。',
        },
        {
          key: 'expand',
          label: '两跳展开',
          detail: '首次展示上下游各两层关系；数据对象默认收起字段，点击加号展开。共享节点只显示一次，收起分支仍保留其他路径的引用。',
        },
        {
          key: 'limits',
          label: '静态分析边界',
          detail: '血缘基于结构化配置和脚本静态分析生成；复杂动态脚本引用需结合规则测试与执行日志复核。',
        },
      ],
      loading: false,
      graphRequestId: 0,
      directionRequestId: 0,
      graphError: '',
      canvasLoading: false,
      canvasError: '',
      canvasImportFailed: false,
      canvasDisposed: false,
      optionLoading: false,
      optionRequestId: 0,
      optionKeyword: '',
      optionError: '',
      options: [],
      startNode: null,
      upstreamRoots: [],
      downstreamRoots: [],
      knownNodes: {},
      knownEdges: [],
      loadedDirections: { UPSTREAM: false, DOWNSTREAM: false },
      expandedObjects: {},
      expandedFields: {},
      loadedHierarchy: {},
      hierarchyLoading: {},
      graphHeight: 440,
      viewport: { x: 0, y: 0, scale: 1 },
      positionOverrides: {},
      positionOffset: { left: 0, top: 0 },
      preservedCurrentPosition: null,
      skipGraphRender: false,
      preserveGraphViewport: false,
      pointerInteraction: null,
      lf: null,
      selectedNodeId: null,
      selectedModelIds: [],
      miniMapVisible: false,
      globalEdgeLineType: 'line',
      minZoom: MIN_SCALE,
      zoomInput: '100%',
      zoomPresets: [50, 75, 100, 125, 150, 200],
      gridVisible: true,
      snapGridEnabled: true,
      gridSize: 20,
      gridType: 'dot',
      gridThickness: 1,
      gridColor: '',
      themeGridColor: '',
      themeBackgroundColor: '',
      backgroundOpacity: 1,
      backgroundColor: '',
      backgroundEnabled: false,
      edgeAnimationEnabled: false,
      graphNavigationTarget: '',
      graphNavigationKeyword: '',
      ElIconMagicStick: markRaw(ElIconMagicStick),
      ElIconMapLocation: markRaw(ElIconMapLocation),
      ElIconZoomIn: markRaw(ElIconZoomIn),
      ElIconZoomOut: markRaw(ElIconZoomOut),
      ElIconRank: markRaw(ElIconRank),
      ElIconRefreshLeft: markRaw(ElIconRefreshLeft),
      ElIconDownload: markRaw(ElIconDownload),
      query: { nodeType: 'VARIABLE', nodeId: '', direction: 'ALL' },
      nodeTypeOptions: [
        { label: '项目', value: 'PROJECT' },
        { label: '变量', value: 'VARIABLE' },
        { label: '数据对象', value: 'DATA_OBJECT' },
        { label: '规则', value: 'RULE' },
        { label: '模型', value: 'MODEL' },
        { label: 'API', value: 'API' },
        { label: '函数', value: 'FUNCTION' },
        { label: '数据库', value: 'DB' },
        { label: 'SFTP', value: 'SFTP' },
        { label: '名单', value: 'LIST' },
        { label: '外数源', value: 'DATASOURCE' },
      ],
      ElIconShare: markRaw(ElIconShare),
    }
  },
  name: 'LineageGraph',
  components: { GuidanceGroup, DismissibleGuidance, ContentReference, AsyncState, GraphDesignerNavigator, CanvasBackgroundSettings, CanvasAlignMenu },
  watch: {
    initialGraph: {
      deep: true,
      handler(graph) {
        if (graph?.startNode) this.loadInitialGraph(graph)
        else this.resetGraph()
      },
    },
    startNode: {
      flush: 'post',
      handler(node) {
        const graphWrap = this.$refs.graphWrap
        if (!graphWrap) return
        graphWrap.removeEventListener('wheel', this.onCanvasWheel)
        if (node) graphWrap.addEventListener('wheel', this.onCanvasWheel, { passive: false })
      },
    },
    graphData: {
      flush: 'post',
      handler() {
        if (this.skipGraphRender) {
          this.skipGraphRender = false
          return
        }
        this.alignPreservedCurrentPosition()
        this.renderLineageGraph()
      },
    },
    selectedModelIds: 'highlightSelectedRelations',
    selectedNodeId() {
      this.$nextTick(() => {
        this.resizeCanvas()
      })
    },
  },
  beforeUnmount() {
    this.graphRequestId++
    this.optionRequestId++
    this.canvasDisposed = true
    window.removeEventListener('tianshu-theme-change', this.applyCanvasSettings)
    this.$refs.graphWrap?.removeEventListener('wheel', this.onCanvasWheel)
    this.resizeObserver?.disconnect()
    window.removeEventListener('resize', this.resizeGraph)
    this.lf?.destroy()
    this.lf = null
  },
  mounted() {
    window.addEventListener('tianshu-theme-change', this.applyCanvasSettings)
    this.resizeGraph()
    window.addEventListener('resize', this.resizeGraph)
    if (typeof ResizeObserver !== 'undefined') {
      this.resizeObserver = new ResizeObserver(() => {
        this.resizeGraph()
        this.resizeCanvas()
      })
      this.resizeObserver.observe(this.$refs.graphWrap)
      const main = this.$el.closest('.layout-main')
      if (main && !this.embedded) this.resizeObserver.observe(main)
    }
    this.renderLineageGraph()
  },
  created() {
    if (this.initialNodeType) this.query.nodeType = this.initialNodeType
    if (this.initialNodeId) this.query.nodeId = this.initialNodeId
    if (this.initialDirection) this.query.direction = this.initialDirection
    if (this.initialGraph) {
      this.loadInitialGraph(this.initialGraph)
    } else if (this.query.nodeId) {
      this.loadGraph()
      if (!this.embedded) this.loadOptions('')
    } else {
      this.loadOptions('')
    }
  },
  computed: {
    showUpstream() {
      return this.query.direction !== 'DOWNSTREAM'
    },
    showDownstream() {
      return this.query.direction !== 'UPSTREAM'
    },
    branchPaths() {
      const result = []
      const collect = (branches, side, depth, parentId) => {
        const list = branches || []
        list.forEach((branch) => {
          result.push({ branch, side, depth, parentId })
          if (branch.expanded && branch.children.length) {
            collect(branch.children, side, depth + 1, branch.instanceId)
          }
        })
      }
      if (this.showUpstream)
        collect(this.upstreamRoots, 'UPSTREAM', 1, 'CURRENT')
      if (this.showDownstream)
        collect(this.downstreamRoots, 'DOWNSTREAM', 1, 'CURRENT')
      return result
    },
    fieldChildren() {
      const children = new Map()
      Object.values(this.knownNodes).forEach(node => {
        if (!node.dataObject) return
        const parentId = node.parentNodeId || node.dataObject.id
        if (!children.has(parentId)) children.set(parentId, [])
        children.get(parentId).push(node)
      })
      return children
    },
    visibleGraph() {
      const nodes = new Map()
      const edges = new Map()
      const currentId = this.startNode?.id
      const canonicalId = id => id === currentId ? 'CURRENT' : id
      const objects = new Map()
      const addNode = item => {
        const id = item.branch.node.id
        if (id === currentId) return
        const previous = nodes.get(id)
        if (!previous) nodes.set(id, item)
        else if (!item.branch.cycle && previous.branch.cycle) nodes.set(id, item)
      }
      const addEdge = (fromId, toId, label) => {
        if (fromId === toId) return
        const key = `${fromId}->${toId}:${label}`
        edges.set(key, { key, fromId, toId, label })
      }
      this.branchPaths.forEach(item => {
        const { branch } = item
        const object = branch.node.dataObject || (branch.node.type === 'DATA_OBJECT' ? branch.node : null)
        if (object) {
          if (!objects.has(object.id)) objects.set(object.id, { ...item, node: object })
        } else {
          addNode(item)
        }
      })
      if (this.startNode?.type === 'DATA_OBJECT') {
        objects.set(currentId, { node: this.startNode, side: this.query.direction === 'UPSTREAM' ? 'UPSTREAM' : 'DOWNSTREAM' })
      }
      // 对象保持靠近依赖节点；字段按父子关系向上游左侧或下游右侧逐级展开。
      objects.forEach(item => {
        const addHierarchy = (node, parentId, path) => {
          if (path.has(node.id)) return
          const objectGroup = node.type === 'DATA_OBJECT'
          const expanded = Boolean((objectGroup ? this.expandedObjects : this.expandedFields)[node.id])
          addNode({ ...item, branch: {
            node, instanceId: canonicalId(node.id), objectGroup, fieldGroup: !objectGroup,
            expanded, loading: this.hierarchyLoading[node.id], children: [],
            hasMore: node.hasFieldChildren || (this.fieldChildren.get(node.id) || []).length > 0,
          } })
          if (parentId) {
            const upstream = item.side === 'UPSTREAM'
            addEdge(canonicalId(upstream ? node.id : parentId), canonicalId(upstream ? parentId : node.id),
              upstream ? (parentId === item.node.id ? '所属对象' : '所属字段') : '包含字段')
          }
          if (expanded || node.id === currentId && !objectGroup) {
            const nextPath = new Set([...path, node.id])
            ;(this.fieldChildren.get(node.id) || []).forEach(child => addHierarchy(child, node.id, nextPath))
          }
        }
        addHierarchy(this.knownNodes[item.node.id] || item.node, null, new Set())
      })
      const displayId = id => {
        const visited = new Set()
        let node = this.knownNodes[id]
        while (node?.dataObject && id !== currentId && !nodes.has(id) && !visited.has(id)) {
          visited.add(id)
          id = node.parentNodeId || node.dataObject.id
          node = this.knownNodes[id]
        }
        return canonicalId(id)
      }
      const objectForField = id => id === currentId ? undefined : objects.get(this.knownNodes[id]?.dataObject?.id)
      // 收起分支不删除共享依赖；靠近当前节点的一端始终汇总到对象，避免字段绕过对象直连规则。
      this.knownEdges.forEach(edge => {
        if (edge.label === '包含字段') return
        const sourceObject = objectForField(edge.from)
        const targetObject = objectForField(edge.to)
        const sameObject = sourceObject && sourceObject.node.id === targetObject?.node.id
        const fromId = sourceObject?.side === 'UPSTREAM' && !sameObject
          ? canonicalId(sourceObject.node.id) : displayId(edge.from)
        const toId = targetObject?.side === 'DOWNSTREAM' && !sameObject
          ? canonicalId(targetObject.node.id) : displayId(edge.to)
        addEdge(fromId, toId, edge.label || '')
      })
      const visibleIds = new Set(['CURRENT', ...nodes.keys()])
      return {
        nodes: [...nodes.values()],
        edges: [...edges.values()].filter(edge => visibleIds.has(edge.fromId) && visibleIds.has(edge.toId)),
      }
    },
    visibleBranches() {
      return this.visibleGraph.nodes
    },
    mindMapLayout() {
      const nodeIds = ['CURRENT', ...this.visibleBranches.map(item => item.branch.instanceId)]
      const layout = lineageLayout(nodeIds, this.visibleGraph.edges, 'CURRENT')
      const points = [...layout.positions.values(), ...[...layout.routes.values()].flat()]
      const minLayer = Math.min(...points.map(point => point.layer))
      const maxLayer = Math.max(...points.map(point => point.layer))
      const contentWidth = CARD_W + (maxLayer - minLayer) * LEVEL_STEP
      const width = Math.max(
        MIN_CANVAS_W,
        PADDING_X * 2 + contentWidth
      )
      const minRow = Math.min(...points.map(point => point.row))
      const maxRow = Math.max(...points.map(point => point.row))
      const rowStep = this.snapGridEnabled ? Math.ceil(ROW_STEP / this.gridSize) * this.gridSize : ROW_STEP
      const contentHeight = CARD_H + (maxRow - minRow) * rowStep
      const height = Math.max(MIN_CANVAS_H, PADDING_Y * 2 + contentHeight)
      const position = point => ({
        left: (width - contentWidth) / 2 + (point.layer - minLayer) * LEVEL_STEP,
        top: (height - contentHeight) / 2 + (point.row - minRow) * rowStep,
      })
      const positions = Object.fromEntries([...layout.positions].map(([id, point]) => [id, position(point)]))
      const routes = Object.fromEntries([...layout.routes].map(([key, route]) => [key, route.map(position)]))
      return { width, height, positions, routes, currentCenterX: positions.CURRENT.left + CARD_W / 2 }
    },
    canvasSize() {
      return { width: this.mindMapLayout.width, height: this.mindMapLayout.height }
    },
    viewportTransformStyle() {
      return { transform: `translate(${this.viewport.x}px, ${this.viewport.y}px) scale(${this.viewport.scale})` }
    },
    zoomPercent() {
      return Math.round(this.viewport.scale * 100)
    },
    edgeLines() {
      return this.visibleGraph.edges.map(edge => {
        const from = this.nodePosition(edge.fromId)
        const to = this.nodePosition(edge.toId)
        const forward = from.left < to.left
        const x1 = from.left + (forward ? CARD_W : 0)
        const y1 = from.top + CARD_H / 2
        const x2 = to.left + (forward ? 0 : CARD_W)
        const y2 = to.top + CARD_H / 2
        const route = this.mindMapLayout.routes[edge.key] || []
        const points = [{ x: x1, y: y1 }, ...route.map(point => ({ x: point.left + CARD_W / 2, y: point.top + CARD_H / 2 })), { x: x2, y: y2 }]
        const path = points.slice(1).reduce((value, point, index) => {
          const previous = points[index]
          const controlX = (previous.x + point.x) / 2
          return `${value} C ${controlX} ${previous.y}, ${controlX} ${point.y}, ${point.x} ${point.y}`
        }, `M ${x1} ${y1}`)
        return { ...edge, path, labelX: (x1 + x2) / 2, labelY: (y1 + y2) / 2 - 8 }
      })
    },
    selectedNode() {
      if (!this.selectedNodeId) return null
      return this.selectedNodeId === this.startNode?.id
        ? this.startNode : this.knownNodes[this.selectedNodeId] || null
    },
    selectedNodeMeta() {
      const node = this.selectedNode
      if (!node) return { direction: '-', upstreamCount: 0, downstreamCount: 0, relatedLabels: [] }
      const incoming = this.knownEdges.filter(edge => edge.to === node.id)
      const outgoing = this.knownEdges.filter(edge => edge.from === node.id)
      const branch = this.findBranch(node.id)
      const related = new Map()
      for (const [edges, endpoint, direction] of [[incoming, 'from', 'UPSTREAM'], [outgoing, 'to', 'DOWNSTREAM']]) {
        for (const edge of edges) {
          const ref = edge[endpoint], id = direction + ':' + ref
          if (!related.has(id)) related.set(id, { id, direction, label: this.knownNodes[ref]?.label || this.knownNodes[ref]?.code || ref, calls: [] })
          if (edge.label?.startsWith('调用规则 · ')) related.get(id).calls.push(edge.label)
        }
      }
      return {
        direction: node.id === this.startNode?.id ? '当前节点' : branch?.direction === 'UPSTREAM' ? '上游' : '下游',
        upstreamCount: new Set(incoming.map(edge => edge.from)).size,
        downstreamCount: new Set(outgoing.map(edge => edge.to)).size,
        relatedLabels: [...related.values()].slice(0, 8),
      }
    },
    graphNavigationOptions() {
      const keyword = this.graphNavigationKeyword.trim().toLowerCase()
      const nodes = this.graphData.nodes.map(node => ({
        key: node.id,
        kind: 'NODE',
        label: `${node.properties.nodeLabel || node.properties.nodeCode} (${node.properties.nodeCode || '-'})${node.properties.nodeVersionLabel ? ` · ${node.properties.nodeVersionLabel}` : ''}`,
        refType: node.properties.nodeType,
        refId: node.properties.nodeId,
      }))
      if (!keyword) return nodes
      return nodes.filter(item => `${item.label} ${item.refType} ${item.refId}`.toLowerCase().includes(keyword))
    },
    graphData() {
      if (!this.startNode) return { nodes: [], edges: [] }
      const nodes = [
        this.toGraphNode('CURRENT', this.startNode, {
          current: true,
          toggleable: this.startNode.type === 'DATA_OBJECT' && !this.packageOnly,
          toggleLabel: this.expandedObjects[this.startNode.id] ? '收起字段' : '展开字段',
          expanded: this.expandedObjects[this.startNode.id],
          loading: this.hierarchyLoading[this.startNode.id],
        }),
        ...this.visibleBranches.map(({ branch, side }) => this.toGraphNode(branch.instanceId, branch.node, {
          cycle: branch.cycle,
          side,
          toggleable: this.canToggle(branch),
          toggleLabel: branch.objectGroup
            ? (branch.expanded ? '收起字段' : '展开字段')
            : (branch.expanded ? '收起节点' : '展开节点'),
          expanded: branch.expanded,
          loading: branch.loading,
        })),
      ]
      const byId = new Map(nodes.map(node => [node.id, node]))
      const edges = this.visibleGraph.edges.map(edge => {
        const source = byId.get(edge.fromId)
        const target = byId.get(edge.toId)
        const forward = source.x < target.x
        const route = this.mindMapLayout.routes[edge.key] || []
        const startPoint = { x: source.x + CARD_W / 2, y: source.y }
        const endPoint = { x: target.x - CARD_W / 2, y: target.y }
        // 共享依赖的跨层通道仅提供布局点，绘制、拖动后的重算和箭头均交给 LogicFlow。
        const geometry = {}
        if (this.globalEdgeLineType === 'polyline' && forward && route.length && !this.positionOverrides[edge.fromId] && !this.positionOverrides[edge.toId]) {
          const pointsList = [startPoint]
          const waypoints = [...route.map(point => ({ x: point.left + CARD_W / 2, y: point.top + CARD_H / 2 })), endPoint]
          waypoints.forEach(point => {
            const previous = pointsList.at(-1)
            const midX = (previous.x + point.x) / 2
            pointsList.push({ x: midX, y: previous.y }, { x: midX, y: point.y }, point)
          })
          Object.assign(geometry, { startPoint, endPoint, pointsList })
        }
        return {
          id: edge.key,
          type: this.globalEdgeLineType,
          sourceNodeId: edge.fromId,
          targetNodeId: edge.toId,
          ...(forward ? { sourceAnchorId: `${edge.fromId}_1`, targetAnchorId: `${edge.toId}_3` } : {}),
          text: edge.label || '',
          ...geometry,
        }
      })
      return { nodes, edges }
    },
  },
  methods: {
    retryCanvas() {
      if (!this.canvasImportFailed) return this.loadCanvas()
      // 浏览器可能缓存失败的 ES 模块，重复 import 同一 URL 无法恢复。
      // 用户明确刷新时保留独立血缘页的起点；嵌入图由父页面重新提供上下文。
      if (!this.embedded) {
        const target = this.$router.resolve({
          path: this.$route.path,
          query: { ...this.$route.query, nodeType: this.query.nodeType, nodeId: String(this.query.nodeId), direction: this.query.direction },
        })
        window.history.replaceState(window.history.state, '', target.href)
      }
      window.location.reload()
    },
    async loadCanvas() {
      if (this.canvasDisposed || this.canvasLoading || this.lf || !this.startNode || !this.$refs.graphContainer) return
      this.canvasLoading = true
      this.canvasError = ''
      this.canvasImportFailed = false
      let imported = false
      try {
        const [{ createGraphCanvas }, { MiniMap, Snapshot }] = await Promise.all([
          import('@/components/flow/graphCanvas'),
          import('@logicflow/extension'),
        ])
        imported = true
        // 下载期间允许切换菜单或更换起点，离开的页面不得再创建画布。
        if (this.canvasDisposed || !this.startNode || this.lf) return
        this.initLogicFlow(createGraphCanvas, { MiniMap, Snapshot })
        if (!this.lf) throw new Error('画布初始化失败')
        this.renderLineageGraph()
      } catch (error) {
        if (this.canvasDisposed) return
        this.lf?.destroy()
        this.lf = null
        this.canvasImportFailed = !imported
        this.canvasError = imported ? '血缘图加载失败，请重新加载' : '血缘图资源下载失败，请刷新页面重新加载'
      } finally {
        this.canvasLoading = false
      }
    },
    initLogicFlow(createGraphCanvas, { MiniMap, Snapshot }) {
      this.lf = createGraphCanvas({
        container: this.$refs.graphContainer,
        plugins: [MiniMap, Snapshot],
        pluginsOptions: {
          miniMap: {
            width: 180,
            height: 120,
            showEdge: true,
            isShowHeader: false,
            isShowCloseIcon: false,
            rightPosition: 16,
            bottomPosition: 16,
          },
        },
        edgeType: this.globalEdgeLineType,
        style: { edgeText: { background: { fill: 'var(--tianshu-bg-surface)' } } },
        keyboard: { enabled: false },
        history: false,
        adjustEdge: false,
        adjustEdgeStartAndEnd: false,
        adjustNodePosition: false,
        // 血缘卡片自行处理拖动，多选矩形会遮住选区内的卡片和展开按钮。
        disabledTools: ['multiple-select-tool'],
        stopMoveGraph: false,
        stopZoomGraph: true,
        hideAnchors: true,
        nodeTextEdit: false,
        edgeTextEdit: false,
        stopScrollGraph: true,
        // 自动布局和卡片拖动各自吸附网格，重绘时保留居中、等距计算出的精确坐标。
        snapGrid: false,
      })
      if (!this.lf) return
      this.applyCanvasSettings()
      this.lf.setZoomMiniSize(MIN_SCALE)
      this.lf.setZoomMaxSize(MAX_SCALE)
      this.lf.on('node:click', ({ data, e }) => this.selectCanvasNode(data.id, data.properties.nodeId, e))
      this.lf.on('edge:click', () => {
        this.selectedModelIds.forEach(id => this.lf.deselectElementById(id))
        this.selectedModelIds = []
        this.selectedNodeId = null
      })
      this.lf.on('blank:click', this.closeNodePanel)
      this.lf.on('graph:transform', this.updateZoom)
      this.lf.on('graph:rendered', this.onGraphRendered)
      this.lf.on('lineage:dragstart', ({ data, e }) => this.beginLogicFlowNodeDrag(data.id, e))
      this.lf.on('node:drop', ({ data }) => {
        const left = data.x - CARD_W / 2
        const top = data.y - CARD_H / 2
        this.skipGraphRender = true
        this.positionOverrides = {
          ...this.positionOverrides,
          [data.id]: { left, top },
        }
        const element = this.$refs.graphContainer?.querySelector(`[data-lineage-model-id="${data.id}"]`)
        if (element) {
          element.style.left = `${left}px`
          element.style.top = `${top}px`
          element.style.transform = `translate(${-left}px, ${-top}px)`
        }
      })
      this.lf.on('lineage:toggle', ({ data }) => {
        if (data.id === 'CURRENT') {
          this.toggleObject(this.startNode.id)
          return
        }
        const branch = this.visibleBranches.find(item => item.branch.instanceId === data.id)?.branch
        if (branch) this.toggleBranch(branch)
      })
    },
    onGraphRendered() {
      const miniMap = this.lf?.extension?.miniMap
      if (!miniMap) return
      if (this.miniMapVisible) miniMap.show()
      else miniMap.hide()
    },
    toggleMiniMap() {
      this.miniMapVisible = !this.miniMapVisible
      this.onGraphRendered()
    },
    resetView() {
      this.positionOverrides = {}
      this.viewport = { x: 0, y: 0, scale: 1 }
      this.lf?.resetZoom()
      this.blurToolbarFocus()
      this.$nextTick(() => this.fitGraph())
    },
    onCanvasSettingsChange(patch) {
      Object.assign(this, patch || {})
      if (patch?.backgroundEnabled && !this.backgroundColor) {
        this.backgroundColor = this.getThemeCanvasColor()
      }
      this.applyCanvasSettings()
    },
    getThemeCanvasColor() {
      return getComputedStyle(document.documentElement).getPropertyValue('--tianshu-bg-workspace').trim() || '#0f1629'
    },
    applyCanvasSettings() {
      this.themeGridColor = getComputedStyle(document.documentElement).getPropertyValue('--el-color-primary-light-7').trim()
      this.themeBackgroundColor = this.getThemeCanvasColor()
      if (!this.lf) return
      this.lf.graphModel?.updateGridOptions?.({
        visible: this.gridVisible,
        size: this.gridSize,
        type: this.gridType,
        config: {
          ...(this.lf.graphModel.grid?.config || {}),
          color: this.gridColor || this.themeGridColor,
          thickness: this.gridThickness,
        },
      })
      this.lf.graphModel?.updateBackgroundOptions?.({
        backgroundColor: this.backgroundEnabled ? (this.backgroundColor || this.themeBackgroundColor) : this.themeBackgroundColor,
        opacity: this.backgroundOpacity,
      })
    },
    searchGraphElements(keyword) {
      this.graphNavigationKeyword = keyword || ''
    },
    locateGraphNavigationItem(key) {
      if (!key) return
      const node = this.graphData.nodes.find(item => item.id === key)
      if (!node) return
      this.selectCanvasNode(node.id, node.properties.nodeId)
      if (this.viewport.scale < 0.75) this.lf?.zoom?.(1)
      this.lf?.focusOn?.(node.id)
    },
    closeNodePanel() {
      this.selectedNodeId = null
      this.selectedModelIds = []
      this.lf?.clearSelectElements()
    },
    selectCanvasNode(id, nodeId, event) {
      const multiple = event?.shiftKey || event?.ctrlKey || event?.metaKey
      this.selectedNodeId = multiple ? null : nodeId
      if (!multiple) {
        this.selectedModelIds = [id]
        this.lf?.selectElementById(id)
      } else if (this.selectedModelIds.includes(id)) {
        this.selectedModelIds = this.selectedModelIds.filter(item => item !== id)
        this.lf?.deselectElementById(id)
      } else {
        this.selectedModelIds = [...this.selectedModelIds, id]
        this.lf?.selectElementById(id, true)
      }
    },
    alignSelectedNodes(kind) {
      const selected = new Set(this.selectedModelIds)
      const nodes = this.graphData.nodes.filter(node => selected.has(node.id))
        .map(({ id, x, y }) => ({ id, x, y, width: CARD_W, height: CARD_H }))
      const changes = alignedPositions(nodes, kind)
      if (!changes.length) return
      const overrides = { ...this.positionOverrides }
      for (const { id, x, y } of changes) {
        overrides[id] = { left: x - CARD_W / 2, top: y - CARD_H / 2 }
      }
      this.preserveGraphViewport = true
      this.positionOverrides = overrides
    },
    resizeCanvas() {
      if (!this.lf) return
      const container = this.$refs.graphContainer
      if (container?.clientWidth && container.clientHeight) this.lf.resize(container.clientWidth, container.clientHeight)
    },
    highlightSelectedRelations() {
      const selected = new Set(this.selectedModelIds)
      this.lf?.graphModel?.edges?.forEach(edge => {
        const dim = selected.size && !selected.has(edge.sourceNodeId) && !selected.has(edge.targetNodeId)
        edge.setStyle('opacity', dim ? 0.18 : 1)
      })
    },
    renderLineageGraph() {
      if (!this.lf) {
        if (!this.canvasError) this.loadCanvas()
        return
      }
      const data = this.graphData
      // LogicFlow 会规范化输入文本对象，避免反写 Vue 的 computed 结果。
      this.lf.render(JSON.parse(JSON.stringify(data)))
      this.$nextTick(() => {
        this.$refs.graphContainer?.querySelectorAll('.lf-edge').forEach(edge => {
          edge.querySelector('path, polyline')?.classList.add('edge-path')
        })
      })
      const visibleIds = new Set(data.nodes.map(node => node.id))
      const visibleSelection = this.selectedModelIds.filter(id => visibleIds.has(id))
      if (visibleSelection.length !== this.selectedModelIds.length) this.selectedModelIds = visibleSelection
      visibleSelection.forEach(id => this.lf.selectElementById(id, true))
      if (visibleSelection.length) this.highlightSelectedRelations()
      if (!data.nodes.some(node => node.properties.nodeId === this.selectedNodeId)) this.selectedNodeId = null
      this.resizeCanvas()
      if (this.preserveGraphViewport) this.preserveGraphViewport = false
      else this.fitGraph()
    },
    beginLogicFlowNodeDrag(modelId, event) {
      if (!this.lf || !modelId || !event || event.button !== 0) return
      const model = this.lf.getNodeModelById(modelId)
      if (!model) return
      const startX = event.clientX
      const startY = event.clientY
      const originX = model.x
      const originY = model.y
      let moved = false
      const onMove = moveEvent => {
        if (Math.abs(moveEvent.clientX - startX) + Math.abs(moveEvent.clientY - startY) <= 4) return
        moved = true
        moveEvent.preventDefault()
        const scale = this.lf.getTransform().SCALE_X || 1
        const x = this.snapCoordinate(originX + (moveEvent.clientX - startX) / scale)
        const y = this.snapCoordinate(originY + (moveEvent.clientY - startY) / scale)
        this.lf.graphModel.moveNode2Coordinate(modelId, x, y, true)
      }
      const onUp = () => {
        document.removeEventListener('pointermove', onMove)
        document.removeEventListener('pointerup', onUp)
        const current = this.lf?.getNodeModelById(modelId)
        if (current) {
          if (!moved) {
            this.selectCanvasNode(modelId, current.properties.nodeId, event)
            return
          }
          this.skipGraphRender = true
          this.positionOverrides = {
            ...this.positionOverrides,
            [modelId]: { left: current.x - CARD_W / 2, top: current.y - CARD_H / 2 },
          }
        }
      }
      document.addEventListener('pointermove', onMove)
      document.addEventListener('pointerup', onUp, { once: true })
    },
    async downloadPng() {
      if (!this.lf || !this.startNode || typeof this.lf.getSnapshot !== 'function') return
      try {
        await this.lf.getSnapshot('lineage-graph.png', {
          fileType: 'png',
          backgroundColor: this.getThemeCanvasColor(),
          padding: 48,
          partial: false,
        })
      } catch (error) {
        this.$message.error(error?.message || '血缘图下载失败，请重试')
      }
    },
    snapCoordinate(value) {
      return this.snapGridEnabled ? Math.round(value / this.gridSize) * this.gridSize : value
    },
    toGraphNode(id, node, properties) {
      const position = this.nodePosition(id)
      const x = position.left + CARD_W / 2
      const y = position.top + CARD_H / 2
      return {
        id,
        type: 'lineage-node',
        x: this.positionOverrides[id] ? x : this.snapCoordinate(x),
        y: this.positionOverrides[id] ? y : this.snapCoordinate(y),
        properties: {
          nodeId: node.id,
          nodeType: node.type,
          nodeTypeLabel: this.nodeTypeLabel(node.type),
          nodeLabel: node.label || node.code,
          nodeCode: node.code,
          valueType: node.valueType || node.varType || node.fieldType,
          nodeVersion: node.version,
          nodeVersionLabel: node.versionLabel || (node.version != null ? `v${node.version}` : ''),
          color: this.nodeColor(node.type),
          ...properties,
          toggleText: properties.loading ? '…' : properties.expanded ? '−' : '+',
        },
      }
    },
    mergeGraph(data) {
      ;[...(data.nodes || []), data.startNode].filter(Boolean).forEach(node => {
        ;[node.dataObject, ...(node.ancestorFields || []), node].filter(Boolean).forEach(item => {
          this.knownNodes[item.id] = { ...this.knownNodes[item.id], ...item }
        })
      })
      const edges = new Map(this.knownEdges.map(edge => [`${edge.from}->${edge.to}:${edge.label || ''}`, edge]))
      ;(data.edges || []).forEach(edge => edges.set(`${edge.from}->${edge.to}:${edge.label || ''}`, edge))
      this.knownEdges = [...edges.values()]
    },
    resizeGraph() {
      const wrap = this.$refs.graphWrap
      if (!wrap || this.fillHeight) return
      // 使用容器在滚动内容中的位置，避免滚动页面时画布不断增高。
      const main = wrap.closest('.layout-main')
      const top = wrap.getBoundingClientRect().top + (main?.scrollTop || 0)
      const bottom = main ? Math.min(window.innerHeight, main.getBoundingClientRect().bottom) : window.innerHeight
      const padding = main ? parseFloat(getComputedStyle(main).paddingBottom) || 0 : 16
      const pagePadding = parseFloat(getComputedStyle(this.$el).paddingBottom) || 0
      const height = Math.max(this.embedded ? 360 : 160, bottom - top - padding - pagePadding)
      if (this.graphHeight !== height) {
        this.graphHeight = height
        this.$nextTick(() => this.fitGraph())
      }
    },
    async toggleObject(id) {
      await this.toggleHierarchy(id, this.expandedObjects)
    },
    async toggleHierarchy(id, expanded) {
      if (this.packageOnly) return
      if (this.hierarchyLoading[id]) return
      this.preserveCurrentPosition()
      const node = this.knownNodes[id]
      if (!expanded[id] && !this.fieldChildren.has(id) && !this.loadedHierarchy[id]) {
        const requestId = this.graphRequestId
        this.hierarchyLoading[id] = true
        try {
          const res = await getLineageGraph({ nodeType: node.type, nodeId: node.refId, direction: 'DOWNSTREAM', maxDepth: 1 })
          if (requestId !== this.graphRequestId) return
          this.mergeGraph(res?.data || {})
          this.loadedHierarchy[id] = true
        } catch (e) {
          if (requestId === this.graphRequestId) this.$message.error('字段层级加载失败，请重试')
          return
        } finally {
          if (requestId === this.graphRequestId) this.hierarchyLoading[id] = false
        }
      }
      expanded[id] = !expanded[id]
    },
    async loadOptions(keyword) {
      const requestId = ++this.optionRequestId
      this.optionKeyword = keyword
      this.optionError = ''
      this.optionLoading = true
      try {
        const res = await listLineageOptions({
          nodeType: this.query.nodeType,
          keyword,
        })
        if (requestId !== this.optionRequestId) return
        this.options = (res && res.data) || []
        const selected = this.options.find(item => String(item.id) === String(this.query.nodeId))
        if (selected) this.query.nodeId = selected.id
      } catch (error) {
        if (requestId !== this.optionRequestId) return
        this.options = []
        this.optionError = error?.message || '无法读取起点列表'
      } finally {
        if (requestId === this.optionRequestId) this.optionLoading = false
      }
    },
    onNodeTypeChange() {
      this.query.nodeId = ''
      this.options = []
      this.resetGraph()
      this.loadOptions('')
    },
    resetGraph() {
      this.graphRequestId++
      this.loading = false
      this.graphError = ''
      this.canvasError = ''
      this.startNode = null
      this.upstreamRoots = []
      this.downstreamRoots = []
      this.knownNodes = {}
      this.knownEdges = []
      this.loadedDirections = { UPSTREAM: false, DOWNSTREAM: false }
      this.expandedObjects = {}
      this.expandedFields = {}
      this.loadedHierarchy = {}
      this.hierarchyLoading = {}
      this.positionOverrides = {}
      this.positionOffset = { left: 0, top: 0 }
      this.preservedCurrentPosition = null
      this.pointerInteraction = null
      this.viewport = { x: 0, y: 0, scale: 1 }
      this.selectedNodeId = null
      this.selectedModelIds = []
    },
    loadInitialGraph(data) {
      if (!data || !data.startNode) return
      this.resetGraph()
      this.query.direction = 'ALL'
      this.startNode = data.startNode
      this.mergeGraph(data)
      this.upstreamRoots = this.buildBranches(data, 'UPSTREAM', Number.MAX_SAFE_INTEGER)
      this.downstreamRoots = this.buildBranches(data, 'DOWNSTREAM', Number.MAX_SAFE_INTEGER)
      this.loadedDirections = { UPSTREAM: true, DOWNSTREAM: true }
      this.$nextTick(() => this.fitGraph())
    },
    fitGraph() {
      if (!this.lf || !this.startNode) return
      const bounds = this.lf.graphModel?.getVirtualRectSize?.()
      const container = this.$refs.graphContainer
      if (bounds && container?.clientWidth && container.clientHeight) {
        // LogicFlow 会拒绝小于缩放下限的 fitView，导致大图停在 100% 且只看得到中心。
        const width = this.lf.graphModel.width || container.clientWidth
        const height = this.lf.graphModel.height || container.clientHeight
        this.minZoom = Math.min(MIN_SCALE, 1 / Math.max((bounds.width + 80) / width, (bounds.height + 80) / height))
        this.lf.setZoomMiniSize(this.minZoom)
      }
      this.lf.fitView(80, 80)
      if (this.lf.getTransform().SCALE_X > 1) {
        this.lf.zoom(1)
        this.lf.translateCenter()
      }
      this.updateZoom()
    },
    resetToBestLayout() {
      this.positionOverrides = {}
      this.positionOffset = { left: 0, top: 0 }
      this.preservedCurrentPosition = null
      this.lf?.resetZoom()
      this.blurToolbarFocus()
      this.$nextTick(() => {
        this.renderLineageGraph()
        this.fitGraph()
      })
    },
    updateZoom(transform) {
      if (this.lf) {
        const current = transform?.transform || transform || this.lf.getTransform()
        const scale = current.SCALE_X || this.viewport.scale
        this.viewport = {
          x: current.TRANSLATE_X ?? this.viewport.x,
          y: current.TRANSLATE_Y ?? this.viewport.y,
          scale,
        }
        this.zoomInput = `${this.zoomPercent}%`
      }
    },
    blurToolbarFocus() {
      const active = typeof document !== 'undefined' ? document.activeElement : null
      if (active?.closest?.('.graph-toolbar')) active.blur()
    },
    zoomIn() {
      this.setZoom(this.viewport.scale + 0.1)
    },
    zoomOut() {
      this.setZoom(this.viewport.scale - 0.1)
    },
    onZoomInputChange() {
      const requested = Number.parseFloat(String(this.zoomInput).replace('%', ''))
      const nextPercent = Number.isFinite(requested)
        ? Math.min(MAX_SCALE * 100, Math.max(this.minZoom * 100, requested))
        : this.zoomPercent
      this.lf?.zoom?.(nextPercent / 100)
      this.updateZoom()
    },
    setZoom(nextScale, clientPoint) {
      const graphWrap = this.$refs.graphWrap
      if (!graphWrap) return
      const scale = Math.max(this.minZoom, Math.min(MAX_SCALE, nextScale))
      const rect = graphWrap.getBoundingClientRect()
      const focusX = clientPoint ? clientPoint.clientX - rect.left : graphWrap.clientWidth / 2
      const focusY = clientPoint ? clientPoint.clientY - rect.top : graphWrap.clientHeight / 2
      const contentX = (focusX - this.viewport.x) / this.viewport.scale
      const contentY = (focusY - this.viewport.y) / this.viewport.scale
      this.viewport = { x: focusX - contentX * scale, y: focusY - contentY * scale, scale }
      if (this.lf) {
        const point = this.getZoomPoint(clientPoint, graphWrap)
        this.lf.zoom(scale, point)
        this.updateZoom()
      }
    },
    getZoomPoint(clientPoint, graphWrap) {
      const graphModel = this.lf?.graphModel
      if (!graphModel?.getPointByClient) return undefined
      const container = this.$refs.graphContainer || graphWrap
      const rect = container.getBoundingClientRect()
      const x = clientPoint?.clientX ?? rect.left + (container.clientWidth || graphWrap.clientWidth) / 2
      const y = clientPoint?.clientY ?? rect.top + (container.clientHeight || graphWrap.clientHeight) / 2
      const point = graphModel.getPointByClient({ x, y })?.canvasOverlayPosition
      return point ? [point.x, point.y] : undefined
    },
    onCanvasWheel(event) {
      if (!this.startNode) return
      event.preventDefault()
      this.setZoom(this.viewport.scale + (event.deltaY > 0 ? -0.1 : 0.1), event)
    },
    beginCanvasPan(event) {
      if (!this.startNode || (event.button != null && event.button !== 0)) return
      if (event.target?.closest?.('.graph-toolbar, .lf-graph')) return
      this.pointerInteraction = { type: 'pan', startX: event.clientX, startY: event.clientY, originX: this.viewport.x, originY: this.viewport.y }
    },
    beginNodeDrag(event, instanceId) {
      if (event.button != null && event.button !== 0) return
      const position = this.nodePosition(instanceId)
      this.pointerInteraction = { type: 'node', instanceId, startX: event.clientX, startY: event.clientY, originLeft: position.left, originTop: position.top }
    },
    onPointerMove(event) {
      const interaction = this.pointerInteraction
      if (!interaction) return
      const deltaX = event.clientX - interaction.startX
      const deltaY = event.clientY - interaction.startY
      if (interaction.type === 'pan') {
        this.viewport = { ...this.viewport, x: interaction.originX + deltaX, y: interaction.originY + deltaY }
        return
      }
      this.positionOverrides[interaction.instanceId] = {
        left: interaction.originLeft + deltaX / this.viewport.scale,
        top: interaction.originTop + deltaY / this.viewport.scale,
      }
    },
    endPointerInteraction() {
      this.pointerInteraction = null
    },
    nodePosition(instanceId) {
      if (this.positionOverrides[instanceId]) return this.positionOverrides[instanceId]
      const position = this.mindMapLayout.positions[instanceId] || { left: 0, top: 0 }
      return {
        left: position.left + this.positionOffset.left,
        top: position.top + this.positionOffset.top,
      }
    },
    async loadGraph() {
      if (!this.query.nodeId) {
        this.$message.warning('请先选择血缘起点')
        return
      }
      this.resetGraph()
      this.$emit('graph-loaded', null)
      const requestId = this.graphRequestId
      const query = { ...this.query, maxDepth: 2 }
      this.loading = true
      try {
        const res = await getLineageGraph(query)
        if (requestId !== this.graphRequestId) return
        const data = (res && res.data) || {}
        if (!data.startNode) {
          this.graphError = '未找到该起点，请重新选择或重新加载'
          return
        }
        this.startNode = data.startNode
        this.$emit('graph-loaded', data)
        this.mergeGraph(data)
        if (query.direction !== 'DOWNSTREAM') {
          this.upstreamRoots = this.buildBranches(data, 'UPSTREAM', 2)
          this.loadedDirections.UPSTREAM = true
        }
        if (query.direction !== 'UPSTREAM') {
          this.downstreamRoots = this.buildBranches(data, 'DOWNSTREAM', 2)
          this.loadedDirections.DOWNSTREAM = true
        }
        this.$nextTick(() => this.fitGraph())
      } catch (error) {
        if (requestId === this.graphRequestId) this.graphError = error?.message || '血缘关系读取失败，请重新加载'
      } finally {
        if (requestId === this.graphRequestId) this.loading = false
      }
    },
    async onDirectionChange(direction) {
      if (!this.query.nodeId) return
      if (!this.startNode) {
        if (this.loading || this.graphError) return this.loadGraph()
        return
      }
      const graphId = this.graphRequestId
      const directionId = ++this.directionRequestId
      const isCurrent = () => graphId === this.graphRequestId && directionId === this.directionRequestId
      this.graphError = ''
      const required =
        direction === 'ALL' ? ['UPSTREAM', 'DOWNSTREAM'] : [direction]
      const missing = required.filter((item) => !this.loadedDirections[item])
      this.loading = missing.length > 0
      if (!missing.length) return
      try {
        for (const item of missing) {
          const res = await getLineageGraph({
            nodeType: this.query.nodeType,
            nodeId: this.query.nodeId,
            direction: item,
            maxDepth: 2,
          })
          if (!isCurrent()) return
          const data = (res && res.data) || {}
          if (data.startNode?.id !== this.startNode.id) {
            this.graphError = '未找到该起点，请重新选择或重新加载'
            return
          }
          this.mergeGraph(data)
          if (item === 'UPSTREAM')
            this.upstreamRoots = this.buildBranches(data, item, 2)
          if (item === 'DOWNSTREAM')
            this.downstreamRoots = this.buildBranches(data, item, 2)
          this.loadedDirections[item] = true
        }
      } catch (error) {
        if (isCurrent()) this.graphError = error?.message || '所选方向的血缘关系读取失败，请重新加载'
      } finally {
        if (isCurrent()) this.loading = false
      }
    },
    buildBranches(data, direction, maxDepth) {
      const start = data && data.startNode
      if (!start || !start.id) return []
      return this.createBranches(data, direction, maxDepth, start.id, [
        start.id,
      ])
    },
    buildDirectChildren(parent, data) {
      return this.createBranches(
        data,
        parent.direction,
        1,
        parent.node.id,
        parent.path
      )
    },
    createBranches(data, direction, maxDepth, parentNodeId, parentPath) {
      const nodeMap = {}
      ;((data && data.nodes) || []).forEach((node) => {
        if (node && node.id) nodeMap[node.id] = node
      })
      if (data && data.startNode && data.startNode.id) {
        nodeMap[data.startNode.id] = data.startNode
      }
      const adjacency = {}
      ;((data && data.edges) || []).forEach((edge) => {
        const parentId = direction === 'UPSTREAM' ? edge.to : edge.from
        const childId = direction === 'UPSTREAM' ? edge.from : edge.to
        if (!adjacency[parentId]) adjacency[parentId] = []
        adjacency[parentId].push({ childId, edge })
      })
      const build = (nodeId, path, depth) => {
        if (depth > maxDepth) return []
        return (adjacency[nodeId] || [])
          .map((item) => {
            const node = nodeMap[item.childId]
            if (!node) return null
            const cycle = path.includes(node.id)
            const nextPath = path.concat(node.id)
            const hasMore =
              !cycle &&
              Boolean(
                direction === 'UPSTREAM' ? node.hasUpstream : node.hasDownstream
              )
            const children =
              cycle || depth >= maxDepth
                ? []
                : build(node.id, nextPath, depth + 1)
            return {
              instanceId: node.id === this.startNode?.id ? 'CURRENT' : node.id,
              node,
              direction,
              relationLabel: item.edge.label || '',
              path: nextPath,
              children,
              expanded: children.length > 0,
              loaded: cycle || depth < maxDepth || !hasMore,
              loading: false,
              hasMore,
              cycle,
            }
          })
          .filter(Boolean)
      }
      return build(parentNodeId, parentPath, 1)
    },
    async toggleBranch(branch) {
      if (branch?.objectGroup) {
        await this.toggleObject(branch.node.id)
        return
      }
      if (branch?.fieldGroup) {
        await this.toggleHierarchy(branch.node.id, this.expandedFields)
        return
      }
      if (!branch || branch.loading || branch.cycle) return
      this.preserveCurrentPosition()
      const matching = []
      const collect = branches => branches.forEach(item => {
        if (!item.cycle && item.node.id === branch.node.id && item.direction === branch.direction) matching.push(item)
        collect(item.children)
      })
      collect([...this.upstreamRoots, ...this.downstreamRoots])
      if (branch.expanded) {
        matching.forEach(item => { item.expanded = false })
        return
      }
      if (matching.every(item => item.loaded)) {
        matching.forEach(item => { item.expanded = item.children.length > 0 })
        return
      }
      matching.forEach(item => { item.loading = true })
      const requestId = this.graphRequestId
      try {
        const res = await getLineageGraph({
          nodeType: branch.node.type,
          nodeId: branch.node.refId,
          direction: branch.direction,
          maxDepth: 1,
        })
        if (requestId !== this.graphRequestId) return
        this.mergeGraph((res && res.data) || {})
        matching.forEach(item => {
          item.children = this.buildDirectChildren(item, (res && res.data) || {})
          item.loaded = true
          item.hasMore = item.children.length > 0
          item.expanded = item.children.length > 0
        })
      } catch (e) {
        if (requestId === this.graphRequestId) this.$message.error('血缘分支加载失败，请重试')
      } finally {
        matching.forEach(item => { item.loading = false })
      }
    },
    preserveCurrentPosition() {
      if (!this.lf || !this.startNode) return
      const current = this.nodePosition('CURRENT')
      if (!current) return
      this.preserveGraphViewport = true
      this.preservedCurrentPosition = { left: current.left, top: current.top }
    },
    alignPreservedCurrentPosition() {
      if (!this.preservedCurrentPosition || !this.startNode) return
      const next = this.mindMapLayout.positions.CURRENT
      if (!next) return
      this.positionOffset = {
        left: this.preservedCurrentPosition.left - next.left,
        top: this.preservedCurrentPosition.top - next.top,
      }
      this.preservedCurrentPosition = null
    },
    canToggle(branch) {
      if (branch?.objectGroup && this.packageOnly) return false
      if (branch?.fieldGroup) return Boolean(branch.hasMore)
      return Boolean(
        branch && (branch.objectGroup || (!branch.cycle && (branch.hasMore || branch.children.length)))
      )
    },
    nodeColor(type) {
      return LINEAGE_NODE_COLORS[type] || '#64748B'
    },
    findBranch(nodeId) {
      const queue = [...this.upstreamRoots, ...this.downstreamRoots]
      while (queue.length) {
        const branch = queue.shift()
        if (branch.node?.id === nodeId) return branch
        queue.push(...(branch.children || []))
      }
      return null
    },
    nodeTypeLabel(type) {
      const found = this.nodeTypeOptions.find((item) => item.value === type)
      if (found) return found.label
      if (type === 'DATA_FIELD') return '数据字段'
      return type
    },
  },
}
</script>

<style lang="scss" scoped>
.lineage-page {
  .canvas-load-state {
    position: absolute;
    inset: 0;
    z-index: 1;
    display: grid;
    place-items: center;
  }
  &.fill-height {
    display: flex;
    flex-direction: column;

    .lineage-graph-layout {
      display: grid;
      flex: 1 0 auto;
    }
  }
  &.is-embedded {
    padding: 0;

    .graph-wrap {
      min-height: 360px;
    }
  }

  .query-panel {
    background: var(--tianshu-bg-surface);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    padding: 12px 12px 0;
    margin-bottom: 12px;
  }
  .option-error {
    width: 100%;
    color: var(--el-color-danger);
  }
  .legend-row {
    display: flex;
    flex: 0 1 auto;
    gap: 12px;
    flex-wrap: wrap;
    align-items: center;
    justify-content: center;
    color: var(--tianshu-text-secondary);
    font-size: 12px;
    margin: 0;
  }
  .lineage-canvas-header {
    display: flex;
    flex-direction: column;
    flex-wrap: nowrap;
    align-items: center;
    justify-content: center;
    gap: 6px;
    min-width: 0;
    margin-bottom: 12px;
  }
  .lineage-canvas-header .legend-row {
    width: 100%;
    justify-content: center;
  }
  .lineage-canvas-header .graph-toolbar {
    align-self: center;
    justify-content: center;
    flex-wrap: wrap;
  }
  .legend-item {
    display: inline-flex;
    align-items: center;
    gap: 4px;
  }
  .legend-item i {
    width: 10px;
    height: 10px;
    border-radius: 2px;
  }
  // 密集图保留所有关系线，仅在指向或选中连线时显示其标签。
  .dense-relations :deep(.lf-edge:not(:hover):not(.lf-edge-selected) .lf-line-text) {
    visibility: hidden;
  }
  .dense-relations :deep(.lf-edge:hover [marker-end]),
  .dense-relations :deep(.lf-edge-selected [marker-end]) {
    stroke-width: 3;
  }

  .lineage-graph-layout {
    position: relative;
    min-width: 0;
  }
  .lineage-node-panel {
    position: absolute;
    top: 0;
    right: 0;
    bottom: 0;
    z-index: 8;
    max-height: none;
    overflow-y: auto;
    width: min(380px, 38vw);
    padding: 16px;
    box-sizing: border-box;
    background: var(--tianshu-bg-surface);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 6px 0 0 6px;
    box-shadow: var(--tianshu-shadow-large, 0 12px 32px rgba(0, 0, 0, 0.24));
  }
  .lineage-node-panel__header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding-bottom: 12px;
    border-bottom: 1px solid var(--tianshu-border-subtle);
    color: var(--tianshu-text-primary);
    font-size: 14px;
    font-weight: 700;
  }
  .lineage-node-panel__header button {
    width: 24px;
    height: 24px;
    border: 0;
    color: var(--tianshu-text-tertiary);
    background: transparent;
    cursor: pointer;
    font-size: 20px;
    line-height: 1;
  }
  .lineage-node-panel__header button:hover {
    color: var(--tianshu-text-primary);
  }
  .lineage-node-panel__type {
    margin: 16px 0 12px;
    font-size: 12px;
    font-weight: 700;
  }
  .lineage-node-panel__details {
    margin: 0;
  }
  .lineage-node-panel__details > div {
    display: grid;
    grid-template-columns: 56px minmax(0, 1fr);
    gap: 8px;
    padding: 8px 0;
    border-bottom: 1px solid var(--tianshu-border-subtle);
  }
  .lineage-node-panel__details dt {
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
  }
  .lineage-node-panel__details dd {
    min-width: 0;
    margin: 0;
    overflow-wrap: anywhere;
    color: var(--tianshu-text-primary);
    font-size: 12px;
  }
  .lineage-node-panel__details dd.is-code {
    font-family: Menlo, Monaco, Consolas, monospace;
  }
  .lineage-node-panel__hint {
    margin-top: 16px;
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
    line-height: 1.5;
  }
  .lineage-node-panel__section {
    margin-top: 16px;
    padding-top: 12px;
    border-top: 1px solid var(--tianshu-border-subtle);
  }
  .lineage-node-panel__section-title {
    margin-bottom: 8px;
    color: var(--tianshu-text-primary);
    font-size: 12px;
    font-weight: 700;
  }
  .lineage-node-panel__section p {
    margin: 0;
    color: var(--tianshu-text-secondary);
    font-size: 12px;
    line-height: 1.6;
    white-space: pre-wrap;
  }
  .lineage-node-panel__related {
    display: grid;
    gap: 6px;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .lineage-node-panel__related li {
    overflow: hidden;
    color: var(--tianshu-text-secondary);
    font-size: 12px;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .lineage-node-panel__related span {
    display: inline-block;
    min-width: 42px;
    margin-right: 6px;
    color: var(--el-color-primary);
  }
  .graph-wrap {
    width: 100%;
    min-width: 0;
    background-color: var(--tianshu-bg-soft);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    min-height: 160px;
    overflow: hidden;
    position: relative;
    touch-action: none;
    cursor: grab;
    user-select: none;
  }
  .empty-graph {
    color: var(--tianshu-text-tertiary);
    text-align: center;
    padding: 128px 0;
  }
  .graph-canvas {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
  }
  .graph-canvas.is-hidden {
    visibility: hidden;
    pointer-events: none;
  }
  :deep(.lf-graph) {
    width: 100%;
    height: 100%;
  }
  .graph-toolbar {
    --designer-toolbar-foreground: var(--tianshu-text-secondary);
    --designer-toolbar-control-background: var(--tianshu-bg-surface);
    --designer-toolbar-control-border: var(--tianshu-border);
    --designer-toolbar-control-hover-background: var(--tianshu-bg-hover);
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    max-width: 100%;
    box-sizing: border-box;
    padding: 6px 8px;
    border: 1px solid var(--designer-toolbar-control-border);
    border-radius: 6px;
    background: var(--tianshu-bg-surface);
    box-shadow: var(--tianshu-shadow-small);
    color: var(--designer-toolbar-foreground);
    z-index: 2;
  }
  .graph-toolbar button {
    min-width: 30px;
    height: 30px;
    padding: 0 8px;
    border: 1px solid var(--designer-toolbar-control-border);
    border-radius: 4px;
    color: var(--designer-toolbar-foreground);
    background: var(--designer-toolbar-control-background);
    cursor: pointer;
  }
  .graph-toolbar button:hover,
  .graph-toolbar button:focus-visible {
    color: var(--designer-toolbar-foreground);
    border-color: var(--el-color-primary-light-5);
    background: var(--designer-toolbar-control-hover-background);
    outline: none;
  }
  .graph-toolbar :deep(.el-button),
  .graph-toolbar :deep(.el-select__wrapper) {
    border-color: var(--designer-toolbar-control-border);
    background: var(--designer-toolbar-control-background);
    color: var(--designer-toolbar-foreground);
  }
  .graph-toolbar :deep(.el-button:hover),
  .graph-toolbar :deep(.el-button:focus-visible),
  .graph-toolbar :deep(.is-tool-active) {
    border-color: var(--el-color-primary-light-5);
    color: var(--el-color-primary);
    background: var(--designer-toolbar-control-hover-background);
  }
  .graph-toolbar :deep(.el-button:not(.is-tool-active):focus:not(:focus-visible)) {
    border-color: var(--designer-toolbar-control-border);
    color: var(--designer-toolbar-foreground);
    background: var(--designer-toolbar-control-background);
    box-shadow: none;
  }
  .graph-toolbar :deep(.el-button + .el-button) {
    margin-left: 0;
  }
  .graph-toolbar :deep(.el-button) {
    --tianshu-button-text: var(--tianshu-primary-text);
    --tianshu-button-soft-hover-bg: var(--tianshu-bg-hover);
    --tianshu-button-soft-active-bg: color-mix(in srgb, var(--el-color-primary) 8%, var(--tianshu-bg-surface));
    --tianshu-button-border: var(--el-color-primary-light-5);
  }
  .graph-toolbar :deep(.toolbar-edge-select) {
    width: 120px;
  }
  .graph-toolbar :deep(.zoom-input) {
    width: 92px;
    flex: 0 0 92px;
  }
  .graph-toolbar :deep(.toolbar-canvas-settings) {
    min-width: 100px;
  }
  .zoom-percent {
    min-width: 44px;
    color: var(--designer-toolbar-foreground);
    font-size: 12px;
    text-align: center;
  }
  @media (max-width: 800px) {
    .lineage-node-panel {
      right: 0;
      z-index: 8;
      width: min(380px, 88vw);
    }
  }

  @media (max-width: 600px) {
    .query-panel :deep(.el-form-item) {
      display: flex;
      margin-right: 0;
    }
    .query-panel :deep(.el-form-item__content) {
      min-width: 0;
    }
    .query-panel .el-select {
      max-width: 100%;
    }
  }

  .panel-slide-enter-active,
  .panel-slide-leave-active {
    transition: transform 0.2s ease, opacity 0.2s ease;
  }
  .panel-slide-enter-from,
  .panel-slide-leave-to {
    transform: translateX(100%);
    opacity: 0;
  }
}
</style>
