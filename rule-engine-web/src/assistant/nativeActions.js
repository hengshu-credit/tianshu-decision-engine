import request from '@/api/request'
import { getCurrentUser, hasPermission } from '@/security/permissionState'
import { commitAction, prepareAction, summaryOnly } from './engineActions'

const path = '/rule/ai/native-actions'
const identity = () => {
  const user = getCurrentUser()
  return user?.userId && JSON.stringify([user.userId, user.permissionVersion])
}

// 仅领取服务端按进程密钥和账户验证过的操作。iframe 消息不能发起业务写入。
export async function runNativeAction(action, guard, signal) {
  const tool = { tool: action.tool, mode: action.mode, engine: true }
  const receipt = {}
  const options = {
    tool, guard, signal, args: action.arguments,
    markRun() { guard() },
    update(data) { Object.assign(receipt, data) },
  }
  const prepared = await prepareAction(options)
  if (prepared) await commitAction(prepared, options)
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
