import { pythonFileAccept } from '@/utils/pythonModel'
import { h } from 'vue'
import { ElMessageBox } from 'element-plus'
import request from '@/api/request'
import { getCurrentUser, hasPermission } from '@/security/permissionState'
import { assertArguments, commitAction, inspectNative, prepareAction, summaryOnly } from './engineActions'

const path = '/rule/ai/native-actions'
const identity = () => {
  const user = getCurrentUser()
  return user?.userId && JSON.stringify([user.userId, user.permissionVersion])
}

// 只把用户在控制台选择的原件交给原生上传接口，模型不能传递本地路径或读取二进制。
async function selectModelFile(args) {
  let file
  const picker = h('input', {
    type: 'file', accept: '.pmml,.onnx,.xml,' + pythonFileAccept,
    'aria-label': '选择模型原件', style: { maxWidth: '100%' },
    onChange: event => { file = event.target.files[0] },
  })
  await ElMessageBox.confirm(h('div', [
    h('p', '项目 ' + (String(args.projectId) === '0' ? '全局' : '#' + args.projectId) + ' · ' + args.modelName + ' · ' + args.modelCode),
    h('p', '仅上传到天枢模型服务。Python 包可能触发扫描、预热和验分。'),
    picker,
  ]), '选择模型原件', { confirmButtonText: '上传并创建草稿', cancelButtonText: '取消', closeOnClickModal: false })
  if (!file) throw Error('未选择模型文件')
  return file
}

async function selectPackage(previewOnly) {
  let selected
  const picker = h('input', {
    type: 'file', accept: '.zip', 'aria-label': '选择迁移 ZIP',
    style: { maxWidth: '100%' }, onChange: e => { selected = e.target.files[0] },
  })
  await ElMessageBox.confirm(h('div', [
    h('p', previewOnly ? '配置包只交给天枢进行预检，不提交审批。' :
      '配置包只交给天枢。系统将自动预检并在无冲突时提交迁移审批，审批通过后才执行。'), picker,
  ]), '选择迁移包', { confirmButtonText: previewOnly ? '仅预检' : '预检并送审', cancelButtonText: '取消', closeOnClickModal: false })
  if (!selected) throw Error('未选择配置包')
  return selected
}

// 仅领取服务端按进程密钥和账户验证过的操作。iframe 消息不能发起业务写入。
export async function runNativeAction(action, guard, signal) {
  // 只有菜单指引完全来自本页。服务端已在派单前做过 MCP 预检，不再为菜单重复握手和调用。
  if (action.tool === 'inspect_navigation' && action.mode === 'inspect') {
    guard()
    assertArguments(action.arguments)
    const data = await inspectNative(action.tool, action.arguments)
    guard()
    return { operation: action.tool, mode: action.mode, executed: true, status: '查询完成', data }
  }
  const tool = { tool: action.tool, mode: action.mode, engine: true }
  const receipt = {}
  const options = {
    tool, guard, signal, args: action.arguments,
    markRun() { guard() },
    update(data) { Object.assign(receipt, data) },
  }
  if (action.tool === 'prepare_model_upload') {
    guard()
    options.file = await selectModelFile(action.arguments)
    guard()
  }
  if (action.tool === 'prepare_import' && !action.arguments?.packagePath) {
    guard()
    options.file = await selectPackage(action.arguments?.previewOnly)
    guard()
  }
  const prepared = await prepareAction(options)
  if (action.tool === 'prepare_import' && prepared?.blocked)
    return { operation: action.tool, executed: false, status: prepared.blocked, preview: summaryOnly(prepared.preview) }
  if (prepared) {
    try {
      await commitAction(prepared, options)
    } catch (error) {
      if (receipt.started) throw Error('请求已提交，未取得成功回执。请核查原单，不要重试。' + (error.message || ''))
      throw error
    }
  }
  guard()
  return {
    operation: action.tool, mode: action.mode, executed: true,
    status: receipt.status, data: summaryOnly(receipt.result),
  }
}

export async function receiveNativeActions(channel, signal) {
  const owner = identity()
  const valid = () => owner && owner === identity() && !signal.aborted && hasPermission('account:ai-use')
  while (valid()) {
    try {
      const { data: id } = await request.get(path + '/next', {
        params: { channel }, timeout: 30000, signal, inlineError: true,
      })
      if (!id || !valid()) continue
      const { data: action } = await request.post(path + '/claim', { channel, id }, { inlineError: true, signal })
      if (!action?.id) continue
      const deadline = AbortSignal.timeout(Math.max(0, action.expiresAt - Date.now()))
      const lifetime = AbortSignal.any([signal, deadline])
      const guard = () => {
        if (!valid() || lifetime.aborted) throw Error('登录身份已变化或操作已过期')
      }
      let receipt
      try {
        guard()
        const data = await runNativeAction(action, guard, lifetime)
        receipt = { success: true, data }
      } catch (error) {
        receipt = { success: false, error: error.message || '天枢操作未完成，请核对业务记录' }
      }
      if (valid()) await request.post(path + '/complete', { channel, id: action.id, ...receipt }, { inlineError: true, signal })
    } catch (error) {
      if (!valid() || [401, 403].includes(error.response?.status)) return
      await new Promise((resolve) => setTimeout(resolve, 2000))
    }
  }
}
