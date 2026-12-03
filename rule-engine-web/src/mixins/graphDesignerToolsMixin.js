import { buildGraphNavigationItems, collectGraphConfigurationIssues } from '@/utils/graphDesignerTools'

export default {
  data() {
    return {
      graphSelectionModifier: '',
      graphNavigationTarget: '',
      graphNavigationOptions: [],
      graphConfigurationIssues: [],
      graphMiniMapVisible: false
    }
  },
  mounted() {
    this.bindGraphSelectionKeys()
  },
  activated() {
    this.bindGraphSelectionKeys()
  },
  deactivated() {
    this.unbindGraphSelectionKeys()
  },
  beforeUnmount() {
    this.unbindGraphSelectionKeys()
  },
  methods: {
    bindGraphSelectionKeys() {
      window.addEventListener('keydown', this.updateGraphSelectionModifier)
      window.addEventListener('keyup', this.updateGraphSelectionModifier)
      window.addEventListener('blur', this.updateGraphSelectionModifier)
    },
    unbindGraphSelectionKeys() {
      window.removeEventListener('keydown', this.updateGraphSelectionModifier)
      window.removeEventListener('keyup', this.updateGraphSelectionModifier)
      window.removeEventListener('blur', this.updateGraphSelectionModifier)
      this.updateGraphSelectionModifier({})
    },
    updateGraphSelectionModifier(event) {
      const key = event.shiftKey ? 'shift' : event.metaKey ? 'meta' : event.ctrlKey ? 'ctrl' : ''
      if (key === this.graphSelectionModifier) return
      this.graphSelectionModifier = key
      this.lf?.updateEditConfig({ multipleSelectKey: key })
    },
    graphDataForTools() {
      if (!this.lf || typeof this.lf.getGraphData !== 'function') return { nodes: [], edges: [] }
      return this.lf.getGraphData() || { nodes: [], edges: [] }
    },
    searchGraphElements(keyword) {
      this.graphNavigationOptions = buildGraphNavigationItems(this.graphDataForTools(), keyword).map(function (item, index) {
        return Object.assign({ key: item.kind + ':' + item.elementId + ':' + index }, item)
      })
    },
    locateGraphNavigationItem(key) {
      const item = this.graphNavigationOptions.find(option => option.key === key)
      if (item) {
        this.locateGraphElement(item)
        this.graphNavigationTarget = ''
      }
    },
    async locateGraphElement(item) {
      if (!this.lf || !item || !item.elementId) return
      try {
        this.lf.selectElementById(item.elementId, false, true)
      } catch (e) { /* 画布仍可通过属性面板定位 */ }
      const graph = this.graphDataForTools()
      if (item.baseType === 'edge') {
        const edge = (graph.edges || []).find(value => value.id === item.elementId)
        if (edge && typeof this.selectEdgeData === 'function') this.selectEdgeData(edge)
      } else {
        const node = (graph.nodes || []).find(value => value.id === item.elementId)
        if (node && typeof this.selectNodeData === 'function') this.selectNodeData(node)
      }
      this.updateSelectedBusinessNodeCount?.()
      await this.focusGraphElement(item.elementId)
    },
    async focusGraphElement(elementId) {
      const lf = this.lf
      await this.$nextTick()
      if (!lf || this.lf !== lf) return
      const canvas = this.$refs.canvasContainer
      if (canvas?.clientWidth && canvas?.clientHeight) lf.resize(canvas.clientWidth, canvas.clientHeight)
      lf.focusOn(elementId)
    },
    createGraphValidationReport() {
      const modelType = this.$options.name === 'DecisionTree' ? 'TREE' : 'FLOW'
      this.graphConfigurationIssues = collectGraphConfigurationIssues(this.graphDataForTools(), modelType)
      return {
        scope: 'GRAPH',
        valid: this.graphConfigurationIssues.length === 0,
        errors: this.graphConfigurationIssues.map(issue => ({
          ...issue,
          title: '画布配置问题',
          nextAction: '请定位到对应节点或连线，补全配置后再次点击“检查”。',
        })),
        warnings: [],
        autoOpen: true,
      }
    },
    locateGraphValidationIssue(issue) {
      if (this.designerValidationReport?.scope === 'GRAPH' && issue?.elementId) {
        return this.locateGraphElement(issue)
      }
      return this.locateDesignerIssue(issue)
    },
    toggleGraphMiniMap() {
      const miniMap = this.lf && this.lf.extension && this.lf.extension.miniMap
      if (!miniMap) {
        if (this.$message) this.$message.warning('缩略图尚未初始化')
        return
      }
      this.graphMiniMapVisible = !this.graphMiniMapVisible
      if (this.graphMiniMapVisible) miniMap.show()
      else miniMap.hide()
    }
  }
}
