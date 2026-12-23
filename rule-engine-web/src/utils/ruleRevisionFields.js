import { getRuleRevisionFieldView } from '@/api/definition'

// 详情字段表和开放接口映射使用相同的修订字段，不按当前工作区的字段名称回填。
export async function readRevisionFields(definitionId, revisionId) {
  const response = await getRuleRevisionFieldView(definitionId, revisionId)
  const view = response?.data !== undefined ? response.data : response
  if (!view || String(view.definitionId) !== String(definitionId) || String(view.revisionId) !== String(revisionId)
      || view.readOnly !== true || !['AVAILABLE', 'UNAVAILABLE', 'INVALID'].includes(view.status)) {
    throw new Error('字段视图响应与所选修订不一致，请重试')
  }
  if (view.status === 'AVAILABLE' && (!Array.isArray(view.inputFields) || !Array.isArray(view.outputFields)
      || !['FROZEN_ARTIFACT', 'DRAFT_ANALYSIS'].includes(view.source))) {
    throw new Error('字段视图内容不完整，请重试')
  }
  return view
}
