import { h, ref } from 'vue'
import LatestVersionCheckbox from '@/components/common/LatestVersionCheckbox.vue'

// 对应服务端 ResourceVersionLines.canPublishIndependent，首次发布及生命周期动作不改变既定流程。
const versionedTypes = new Set([
  'PROJECT', 'VARIABLE', 'DATA_OBJECT', 'MODEL', 'RULE', 'EXPERIMENT', 'FUNCTION',
  'LIST_LIBRARY', 'EXTERNAL_DATASOURCE', 'EXTERNAL_API', 'DATABASE', 'SFTP', 'FIELD_VALIDATION', 'BILLING_CONFIG', 'BILLING_POLICY',
])

export function canChooseLatest(draft) {
  return !!draft?.baseVersionId && !!draft.snapshotDigest && versionedTypes.has(draft.resourceType)
    && ['UPDATE', 'RESTORE'].includes(draft.action) && draft.restoreMode !== 'REUSE'
    && (!draft.publishMode || draft.publishMode === 'NEW' || (draft.publishMode === 'NEW_FIXED' && draft.action === 'RESTORE'))
}

export function isOverwrite(draft) {
  return draft?.publishMode === 'OVERWRITE' || draft?.restoreMode === 'REUSE'
}

export function overwriteImpact(target) {
  const version = target?.version ? ' v' + target.version + ' ' : '该业务版本'
  const latest = target?.latest === true ? '跟随最新版的引用也会更新。'
    : target?.latest === false ? '当前最新版保持不变。' : '若覆盖当前最新版，跟随最新版的引用也会更新。'
  return `审批通过后，指定${version}的引用将使用新修订。${latest}固定快照保持不变。`
}

export function newVersionMode(setLatest) {
  return setLatest ? 'NEW' : 'NEW_FIXED'
}

// 不改变已有草稿的策略时，保留原来的并发基准和提交契约。
export function publicationOptions(draft, setLatest) {
  if (!canChooseLatest(draft) || setLatest === (draft.publishMode !== 'NEW_FIXED')) return undefined
  return { publishMode: newVersionMode(setLatest) }
}

export function submissionArgs(draft, comment, options) {
  const args = [draft.id, comment, draft.snapshotDigest]
  if (options) args.push(options)
  return args
}

// 每次确认都单独创建选择状态，批量提交允许逐条选择，不影响覆盖、停用或首次发布。
export function publicationConfirmation(question, drafts, title) {
  if (drafts.some(isOverwrite)) question += '\n' + overwriteImpact()
  const rows = drafts.map(draft => ({
    draft, selected: canChooseLatest(draft) ? ref(draft.publishMode !== 'NEW_FIXED') : null,
  }))
  const text = title ? [question, ...drafts.map(title)].join('\n') : question
  const message = !rows.some(row => row.selected) ? text : () => h('div', [
    h('div', question),
    ...rows.map(({ draft, selected }) => h('div', { key: draft.id }, [
      title ? h('div', title(draft)) : null,
      selected && h(LatestVersionCheckbox, {
        modelValue: selected.value,
        'onUpdate:modelValue': value => { selected.value = value },
      }),
    ])),
  ])
  return {
    message,
    options(draft) {
      const row = rows.find(item => item.draft === draft)
      return row?.selected ? publicationOptions(draft, row.selected.value) : undefined
    },
  }
}
