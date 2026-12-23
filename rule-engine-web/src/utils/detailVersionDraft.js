import { createVersionDraft } from '@/api/resourceVersions'
import { saveGovernanceDraft } from '@/api/governance'

// 首次发布及已预留固定版本的迁移申请沿用原发布流程。
export function canChoosePublishTarget(draft, selected) {
  return !!(selected || draft?.baseVersionId) && ['UPDATE', 'RESTORE'].includes(draft?.action)
    && draft.restoreMode !== 'REUSE' && (draft.publishMode !== 'NEW_FIXED' || draft.action === 'RESTORE')
}

// 来源与保存目标独立。跨草稿复制时由服务端核对双方的身份和摘要并携带来源凭据。
export async function saveDetailVersion(type, id, selected, snapshot, changeSummary, choice) {
  const data = { snapshotJson: JSON.stringify(snapshot), changeSummary }
  const target = choice.target
  const fromDraft = selected.group === 'REVISION'
  if (fromDraft && (!selected.editable || !selected.row.snapshotDigest)) throw new Error('当前草稿已冻结或不属于当前账号')
  if (fromDraft && target && String(selected.row.id) === String(target.id)) {
    return saveGovernanceDraft(target.id, { ...data, expectedSnapshotDigest: selected.row.snapshotDigest })
  }
  return createVersionDraft(type, id, {
    ...data, publishMode: 'NEW',
    ...(fromDraft ? { sourceDraftId: selected.row.id, sourceDraftDigest: selected.row.snapshotDigest }
      : { sourceVersionId: selected.row.id }),
    ...(target && { targetDraftId: target.id, expectedSnapshotDigest: target.snapshotDigest }),
  })
}

export function savedDetailVersion(selection, draft, choice) {
  const expected = choice ? choice.target : selection.group === 'REVISION' ? selection.row : null
  if (!draft?.id || !draft.snapshotDigest || draft.status !== 'EDITING'
    || String(draft.resourceId) !== String(selection.snapshot.id)
    || (selection.group === 'VERSION' && String(draft.sourceVersionId) !== String(selection.row.id))
    || (expected && String(draft.id) !== String(expected.id))
    || (!expected && selection.group === 'REVISION' && String(draft.id) === String(selection.row.id))) {
    throw new Error('保存响应与所选资源或草稿不匹配，请重新核对')
  }
  return { ...selection, row: draft, group: 'REVISION', editable: true, testable: false,
    value: 'DRAFT:' + draft.id, label: '草稿 #' + draft.id }
}
