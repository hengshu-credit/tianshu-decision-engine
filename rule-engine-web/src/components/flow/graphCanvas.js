import { markRaw } from 'vue'
import LogicFlow from '@logicflow/core'
import '@logicflow/core/es/index.css'
import '@/styles/logicflow-extension.css'
import '@/styles/lineage-node.css'
import { registerAnchoredEdges } from './anchoredEdges'
import { registerCustomNodes } from './nodes'
import { createGroupMiniMap, registerThemedDynamicGroup } from './dynamicGroupNode'

const PRIMARY = 'var(--el-color-primary)'

// 还原已保存的节点或历史记录时保留精确坐标，拖动节点时仍使用当前吸附设置。
export function withExactGraphCoordinates(lf, restore) {
  if (!lf.graphModel.editConfigModel?.snapGrid) return restore()
  lf.updateEditConfig({ snapGrid: false })
  try {
    return restore()
  } finally {
    lf.updateEditConfig({ snapGrid: true })
  }
}

// 决策树、决策流、血缘图共享网格、连线主题与节点注册；业务交互由调用方配置。
export function createGraphCanvas(options) {
  // @logicflow/core 在 CJS/ESM 互操作场景下可能把构造函数挂在 default.default；
  // 统一取出构造函数，避免生产构建中画布被误判为不可用。
  const LogicFlowConstructor = typeof LogicFlow === 'function'
    ? LogicFlow
    : LogicFlow && typeof LogicFlow.default === 'function'
    ? LogicFlow.default
    : LogicFlow && LogicFlow.default && typeof LogicFlow.default.default === 'function'
    ? LogicFlow.default.default
    : LogicFlow && LogicFlow.default && typeof LogicFlow.default.LogicFlow === 'function'
    ? LogicFlow.default.LogicFlow
    : LogicFlow && typeof LogicFlow.LogicFlow === 'function'
    ? LogicFlow.LogicFlow
    : null
  if (!LogicFlowConstructor) return null
  const edgeStyle = () => ({
    stroke: PRIMARY,
    hoverStroke: PRIMARY,
    selectedStroke: PRIMARY,
    strokeWidth: 1.5,
  })
  const defaults = {
    background: {
      backgroundColor: 'var(--tianshu-bg-workspace)',
      opacity: 1,
    },
    grid: {
      size: 20,
      visible: true,
      type: 'dot',
      config: { color: 'var(--tianshu-border-strong)', thickness: 1 },
    },
    snapGrid: true,
    style: {
      nodeText: { overflowMode: 'ellipsis', fontSize: 12 },
      // 用画布色描出字形轮廓，线上的文字仍可辨认；透明命中区也覆盖多行间隙。
      edgeText: {
        fontSize: 12, fill: 'var(--tianshu-text-primary)', stroke: 'var(--tianshu-bg-workspace)',
        strokeWidth: 3, strokeLinejoin: 'round', 'paint-order': 'stroke fill',
        background: { fill: 'none', 'pointer-events': 'all' },
      },
      polyline: edgeStyle(),
      line: edgeStyle(),
      bezier: edgeStyle(),
      edgeAnimation: {
        stroke: PRIMARY,
        strokeDasharray: '12,4,6,4',
        strokeDashoffset: '100%',
        animationName: 'lf_animate_dash',
        animationDuration: '20s',
        animationIterationCount: 'infinite',
        animationTimingFunction: 'linear',
        animationDirection: 'normal',
      },
      arrow: { stroke: PRIMARY, fill: PRIMARY },
      anchor: { stroke: PRIMARY, fill: 'var(--tianshu-bg-surface)', r: 4 },
      anchorHover: { stroke: PRIMARY, fill: PRIMARY, r: 5 },
      anchorLine: { stroke: PRIMARY },
    },
  }
  const { alignFlowAnchors, inheritEdgeColor, style: customStyle = {}, ...customOptions } = options || {}
  if (customOptions.plugins?.some(plugin => plugin.pluginName === 'dynamicGroup')) {
    customOptions.plugins = customOptions.plugins.map(plugin =>
      plugin.pluginName === 'miniMap' ? createGroupMiniMap(plugin) : plugin
    )
  }
  const style = {
    ...defaults.style,
    ...customStyle,
    polyline: { ...defaults.style.polyline, ...(customStyle.polyline || {}) },
    line: { ...defaults.style.line, ...(customStyle.line || {}) },
    bezier: { ...defaults.style.bezier, ...(customStyle.bezier || {}) },
    // The built-in solid marker rotates its tip to offset / 4 (2.5px at the default size).
    arrow: { ...(inheritEdgeColor ? {} : defaults.style.arrow), ...(alignFlowAnchors ? { refX: (customStyle.arrow?.offset ?? 10) / 4 } : {}), ...(customStyle.arrow || {}) },
  }
  const lf = markRaw(new LogicFlowConstructor({ ...defaults, ...customOptions, style }))
  if (alignFlowAnchors) registerAnchoredEdges(lf)
  registerCustomNodes(lf)
  registerThemedDynamicGroup(lf)
  return lf
}
