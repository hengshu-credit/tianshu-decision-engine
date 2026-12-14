// 规则设计器和只读预览共用背景设置和选中动画。保持 LogicFlow 本身按需加载。
export default {
  onCanvasSettingsChange(patch) {
    Object.assign(this, patch || {})
    if (patch && patch.backgroundEnabled && !this.backgroundColor) {
      this.backgroundColor = this.getThemeCanvasColor()
    }
    this.applyCanvasSettings()
    this.syncSelectedEdgeAnimation()
  },

  getThemeCanvasColor() {
    return getComputedStyle(document.documentElement).getPropertyValue('--tianshu-bg-workspace').trim() || '#0f1629'
  },

  applyCanvasSettings() {
    if (!this.lf) return
    this.lf.graphModel?.updateGridOptions?.({
      visible: this.gridVisible,
      size: this.gridSize,
      type: this.gridType,
      config: {
        ...(this.lf.graphModel.grid?.config || {}),
        color: this.gridColor || getComputedStyle(document.documentElement).getPropertyValue('--tianshu-border-strong').trim(),
        thickness: this.gridThickness,
      },
    })
    this.lf.updateEditConfig?.({ snapGrid: this.snapGridEnabled })
    this.lf.graphModel?.updateBackgroundOptions?.({
      backgroundColor: this.backgroundEnabled ? (this.backgroundColor || this.getThemeCanvasColor()) : this.getThemeCanvasColor(),
      opacity: this.backgroundOpacity,
    })
  },

  syncSelectedEdgeAnimation() {
    if (!this.lf) return
    this.animatedEdgeIds.forEach((edgeId) => this.lf.closeEdgeAnimation?.(edgeId))
    this.animatedEdgeIds = []
    if (!this.edgeAnimationEnabled || !this.activeElement) return
    const graph = this.lf.getGraphData?.() || { edges: [] }
    const edgeIds = this.activeElement.baseType === 'edge'
      ? [this.activeElement.id]
      : (graph.edges || [])
          .filter((edge) => edge.sourceNodeId === this.activeElement.id || edge.targetNodeId === this.activeElement.id)
          .map((edge) => edge.id)
    edgeIds.forEach((edgeId) => this.lf.openEdgeAnimation?.(edgeId))
    this.animatedEdgeIds = edgeIds
  },

  clearSelectedEdgeAnimation() {
    if (!this.lf) return
    this.animatedEdgeIds.forEach((edgeId) => this.lf.closeEdgeAnimation?.(edgeId))
    this.animatedEdgeIds = []
  },
}
