import { createVersionDraft } from '@/api/resourceVersions'
import { saveGovernanceDraft } from '@/api/governance'

// 版本来自不可变的治理快照，首次保存创建独立草稿。之后始终按申请主键和摘要更新。
export async function saveDetailVersion(type, id, selected, snapshot, changeSummary) {
  const data = { snapshotJson: JSON.stringify(snapshot), changeSummary }
  if (selected.group === 'VERSION') {
    return createVersionDraft(type, id, { ...data, sourceVersionId: selected.row.id, publishMode: 'NEW' })
  }
  if (!selected.editable || !selected.row.snapshotDigest) throw new Error('当前草稿已冻结或不属于当前账号')
  return saveGovernanceDraft(selected.row.id, { ...data, expectedSnapshotDigest: selected.row.snapshotDigest })
}

export function savedDetailVersion(selection, draft) {
  if (!draft?.id || !draft.snapshotDigest || draft.status !== 'EDITING'
    || String(draft.resourceId) !== String(selection.snapshot.id)
    || (selection.group === 'VERSION' && String(draft.sourceVersionId) !== String(selection.row.id))
    || (selection.group === 'REVISION' && String(draft.id) !== String(selection.row.id))) {
    throw new Error('保存响应与所选资源或草稿不匹配，请重新核对')
  }
  return { ...selection, row: draft, group: 'REVISION', editable: true, testable: false,
    value: 'DRAFT:' + draft.id, label: '草稿 #' + draft.id }
}
