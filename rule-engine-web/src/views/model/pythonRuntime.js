import { reactive } from 'vue'
import { getPythonEnvironment, getPythonRuntimeStatus } from '@/api/pythonModel'
import { PYTHON_PACKAGE } from '@/utils/pythonModel'
import { parseOnnxModelConfig } from '@/constants/onnxTasks'

export function pythonRuntimeLabel(model, runtime, error) {
  if (!model?.publishedVersion) return { label: '未发布', type: 'info' }
  if (model.status === 0) return { label: '已停用', type: 'info' }
  if (error) return { label: '状态获取失败', type: 'danger' }
  if (!runtime) return { label: '查询中…', type: 'info' }
  if (runtime.enabled === false) return { label: '服务未启用', type: 'info' }
  const nodes = runtime.nodes
  if (!Array.isArray(nodes) || !nodes.length) return { label: '暂无节点报告', type: 'info' }
  const ready = nodes.filter(node => node.ready === true).length
  const state = ready === nodes.length ? '已就绪' : ready ? '部分就绪' : '未就绪'
  return { label: state + ' ' + ready + '/' + nodes.length, type: ready === nodes.length ? 'success' : 'warning' }
}

// 同一页内按项目和冻结环境版本复用查询，避免不同项目共享可见性或把上一页的状态写回当前页。
export function loadPythonRows(models, isCurrent) {
  const rows = reactive({})
  const environments = new Map()
  const tasks = []
  for (const model of models) {
    if (model.modelFormat !== PYTHON_PACKAGE) continue
    const project = model.scope === 'GLOBAL' ? null : model.projectId
    const id = parseOnnxModelConfig(model.modelConfig)?.environmentVersionId
    const key = JSON.stringify([project, id])
    if (!environments.has(key)) {
      const environment = reactive({ label: id ? '查询中…' : '未绑定环境', title: id || '' })
      environments.set(key, environment)
      if (id) tasks.push(async () => {
        let data
        try {
          const result = await getPythonEnvironment(id, project)
          data = result.data
        } catch { /* 目录不可用时仍可展示模型绑定的版本。 */ }
        environment.label = data?.name || '环境 ' + id.slice(0, 12)
        environment.title = [data?.name, data?.pythonVersion && 'Python ' + data.pythonVersion, id].filter(Boolean).join(' · ')
      })
    }
    rows[model.id] = { environment: environments.get(key), status: pythonRuntimeLabel(model) }
    if (model.publishedVersion && model.status !== 0) tasks.push(async () => {
      try {
        const { data } = await getPythonRuntimeStatus(model.id)
        rows[model.id].status = pythonRuntimeLabel(model, data, !data)
      } catch {
        rows[model.id].status = pythonRuntimeLabel(model, null, true)
      }
    })
  }

  async function run() {
    while (tasks.length && isCurrent()) await tasks.shift()()
  }
  for (let i = 0; i < 4; i++) run()
  return rows
}
