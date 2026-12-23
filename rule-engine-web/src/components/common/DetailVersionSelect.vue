<template>
  <div class="detail-version-select" data-testid="detail-version-control">
    <rule-designer-version-select
      :label="label" :test-id="isRule ? 'lifecycle-revision-selector' : 'detail-version-select'"
      :model-value="selected?.value || current.value" :options="options"
      :disabled="disabled || switching" :loading="loading" :allow-delete="false"
      @visible-change="load" @change="choose"
    />
    <rule-designer-dialogs :choice="choice" @resolve="resolveChoice" />
  </div>
</template>

<script>
import RuleDesignerDialogs from '@/components/rule/RuleDesignerDialogs.vue'
import RuleDesignerVersionSelect from '@/components/rule/RuleDesignerVersionSelect.vue'
import { listPublishedVersions, getVersionById } from '@/api/definition'
import { getResourceVersions } from '@/api/resourceVersions'
import { parseMetadataResponse } from '@/utils/metadataResponse'

const stateLabels = {
  DRAFT: '草稿', REVIEW: '评审中', REJECTED: '已驳回', APPROVED: '已批准', PUBLISHED: '已发布', OFFLINE: '已下线',
  EDITING: '草稿', PENDING: '审批中', CONFLICT: '审批冲突',
}
const withTime = time => time ? ' / ' + time : ''
const revisionOption = row => ({
  value: 'REVISION:' + row.id, group: 'REVISION', row,
  label: (stateLabels[row.state] || '修订') + ' · ' + (row.revisionNo || row.id) + withTime(row.updateTime),
})

export default {
  name: 'DetailVersionSelect',
  components: { RuleDesignerVersionSelect, RuleDesignerDialogs },
  props: {
    resourceType: { type: String, required: true },
    resourceId: { type: [String, Number], required: true },
    selected: { type: Object, default: null },
    draftId: { type: [String, Number], default: null },
    activeRevision: { type: Object, default: null },
    revisions: { type: Array, default: () => [] },
    disabled: Boolean,
    dirty: Boolean,
  },
  emits: ['change'],
  data: () => ({ choice: null, catalog: {}, loading: false, switching: false, sequence: 0 }),
  computed: {
    isRule() { return this.resourceType === 'RULE' },
    label() { return { MODEL: '模型版本', RULE: '规则版本', EXPERIMENT: '实验版本' }[this.resourceType] },
    identity() { return [this.resourceType, this.resourceId, this.draftId, this.activeRevision?.id].join(':') },
    current() {
      if (this.isRule && this.activeRevision?.id) return revisionOption(this.activeRevision)
      return { value: 'WORKSPACE', group: 'REVISION', label: this.draftId ? '工作区草稿 #' + this.draftId : '当前工作区' }
    },
    options() {
      const rows = [this.current]
      if (this.isRule) {
        for (const row of this.revisions) {
          if (row.id && row.state !== 'DELETED' && String(row.id) !== String(this.activeRevision?.id)) rows.push(revisionOption(row))
        }
        for (const row of this.catalog.versions || []) {
          if (row.id) rows.push({ group: 'VERSION', value: 'VERSION:' + row.id, row,
            label: '生产 · ' + row.version + (row.latest ? '（当前）' : '') + withTime(row.publishTime) })
        }
      } else {
        const heads = new Map((this.catalog.versions || []).map(row => [String(row.versionId), row]))
        for (const row of this.catalog.history || []) {
          const head = heads.get(String(row.id))
          if (!row.id || row.deleted || head?.deleted) continue
          const latest = String(row.id) === String(this.catalog.latestVersionId)
          rows.push({ group: 'VERSION', value: 'VERSION:' + row.id, row,
            label: (latest ? '当前生产' : '版本') + ' · ' + row.versionNo + ' · 修订 ' + row.revisionNo + withTime(row.createTime),
            testable: !!head && ['ACTIVE', 'ENABLED', 'PUBLISHED', '1'].includes(String(head.status)) })
        }
        for (const row of this.catalog.drafts || []) {
          if (!row.id || String(row.id) === String(this.draftId)) continue
          const owned = row.applicant && (this.catalog.actorNames || [this.catalog.actor]).includes(row.applicant)
          const editable = !!owned && row.status === 'EDITING' && !!row.snapshotDigest
            && ['CREATE', 'UPDATE', 'RESTORE', 'ENABLE'].includes(row.action)
          rows.push({ group: 'REVISION', value: 'DRAFT:' + row.id, row, editable,
            label: (stateLabels[row.status] || '草稿') + ' #' + row.id + withTime(row.updateTime) })
        }
      }
      if (this.selected && !rows.some(item => item.value === this.selected.value)) rows.push(this.selected)
      return rows
    },
  },
  watch: {
    identity: 'reset',
    selected(item) {
      if (this.isRule || item?.group !== 'REVISION' || !item.editable) return
      const others = (this.catalog.drafts || []).filter(row => String(row.id) !== String(item.row.id))
      this.catalog.drafts = [item.row, ...others]
    },
  },
  deactivated() { this.reset() },
  beforeUnmount() { this.reset() },
  methods: {
    ask(choice) {
      this.resolveChoice()
      this.choice = choice
      return new Promise(resolve => { this.pendingChoice = resolve })
    },
    resolveChoice(result = { action: 'cancel' }) {
      this.pendingChoice?.(result)
      this.pendingChoice = null
      this.choice = null
    },
    async chooseSave() {
      const selected = this.selected
      const current = selected.group === 'REVISION' ? selected.row : null
      const owners = this.catalog.actorNames || [this.catalog.actor]
      const drafts = this.isRule
        ? this.revisions.filter(row => row.state === 'DRAFT' && row.lockVersion != null)
        : (this.catalog.drafts || []).filter(row => row.status === 'EDITING' && row.snapshotDigest
          && row.applicant && owners.includes(row.applicant) && ['UPDATE', 'RESTORE'].includes(row.action)
          && row.restoreMode !== 'REUSE' && (row.publishMode !== 'NEW_FIXED' || row.action === 'RESTORE'))
      // 当前草稿可能刚创建或刚保存过，必须使用保存响应中的新摘要和锁版本。
      const targets = drafts.filter(row => String(row.id) !== String(current?.id))
      if (current) targets.unshift(current)
      const result = await this.ask({
        kind: 'save', canOverwrite: !!targets.length, draftId: current ? String(current.id) : '',
        drafts: targets.map(row => ({ id: row.id, label: (this.isRule ? '草稿 · ' + row.revisionNo : '草稿 #' + row.id)
          + (String(row.id) === String(current?.id) ? '（当前）' : '') + withTime(row.updateTime) })),
      })
      if (result.action !== 'save' || selected !== this.selected) return null
      if (result.saveMode === 'NEW') return { mode: 'NEW' }
      const target = targets.find(row => String(row.id) === result.draftId)
      if (!target) throw new Error('请选择要覆盖的草稿')
      return { mode: 'OVERWRITE', target }
    },
    async choosePublish(draft, warnings = [], comment = '') {
      const identity = this.identity
      const { data } = this.isRule ? await listPublishedVersions(this.resourceId, false)
        : await getResourceVersions(this.resourceType, this.resourceId)
      if (identity !== this.identity) return null
      const versions = this.isRule
        ? (data || []).filter(row => row.bindingId && row.generation != null && row.available !== false)
        : (data?.versions || []).filter(row => row.versionId && !row.deleted
          && ['ACTIVE', 'ENABLED', 'PUBLISHED', '1'].includes(String(row.status))).map(row => ({ ...row, bindingId: row.versionId }))
      const prior = versions.find(row => String(row.bindingId) === String(draft.targetVersionId)
        && (!this.isRule || String(row.generation) === String(draft.targetGeneration)))
      const result = await this.ask({
        kind: 'publish', title: '发布' + this.label.slice(0, -2), versions, warnings, comment,
        publishMode: draft.publishMode === 'OVERWRITE' && prior ? 'OVERWRITE'
          : draft.publishMode === 'NEW_FIXED' ? 'NEW_FIXED' : 'NEW',
        fixedOnly: this.isRule && draft.publishMode === 'NEW_FIXED',
        targetVersionId: prior ? String(prior.bindingId) : '',
      })
      if (result.action !== 'publish' || identity !== this.identity) return null
      const options = { publishMode: result.publishMode }
      if (result.publishMode === 'OVERWRITE') {
        const target = versions.find(row => String(row.bindingId) === result.targetVersionId)
        if (!target) throw new Error('请选择要覆盖的已发布版本')
        options.targetVersionId = String(target.bindingId)
        if (this.isRule) options.targetGeneration = target.generation
        else options.expectedTargetSnapshotId = String(target.versionId)
      }
      return { options, comment: result.comment }
    },
    reset() { this.resolveChoice(); this.sequence++; this.catalog = {}; this.loading = false; this.switching = false },
    async load(open) {
      if (!open || this.loading || this.switching || this.disabled) return
      const sequence = ++this.sequence
      this.loading = true
      try {
        const response = this.isRule ? await listPublishedVersions(this.resourceId, false)
          : await getResourceVersions(this.resourceType, this.resourceId)
        if (sequence !== this.sequence) return
        this.catalog = this.isRule ? { versions: response.data || [] } : response.data || {}
      } catch (error) {
        if (sequence !== this.sequence) return
        this.catalog = {}
        if (!error.requestErrorNotified) this.$message.error(error.message || '版本目录加载失败，请重新展开')
      } finally { if (sequence === this.sequence) this.loading = false }
    },
    async choose(value) {
      if (this.disabled || this.switching || value === (this.selected?.value || this.current.value)) return
      const item = this.options.find(option => option.value === value)
      if (!item) return
      const sequence = ++this.sequence
      this.loading = false
      this.switching = true
      try {
        const returning = value === this.current.value
        const snapshot = returning ? null : await this.readSnapshot(item)
        if (sequence !== this.sequence || this.disabled) return
        if (this.dirty) {
          try {
            await this.$confirm(this.selected
              ? '当前版本有未保存的修改，切换后将放弃这些修改。'
              : '当前工作区有未保存的修改。切换版本不会保存这些修改，返回工作区可继续编辑。', '未保存提醒', {
              type: 'warning', confirmButtonText: this.selected ? '放弃并切换' : '切换查看', cancelButtonText: '继续编辑',
            })
          } catch { return }
        }
        if (sequence === this.sequence && !this.disabled) this.$emit('change', returning ? null : { ...item, snapshot })
      } catch (error) {
        if (sequence === this.sequence && !error.requestErrorNotified) this.$message.error(error.message || '版本读取失败')
      } finally { if (sequence === this.sequence) this.switching = false }
    },
    async readSnapshot({ group, row }) {
      if (this.isRule) {
        const snapshot = group === 'VERSION' ? (await getVersionById(this.resourceId, row.id, true)).data : row
        if (!snapshot || String(snapshot.id) !== String(row.id)
          || String(snapshot.definitionId) !== String(this.resourceId)
          || (row.revisionId != null && snapshot.revisionId != null && String(row.revisionId) !== String(snapshot.revisionId))) {
          throw new Error('所选版本与当前规则不匹配')
        }
        return snapshot
      }
      const raw = group === 'VERSION' ? row.snapshotJson
        : row.status === 'EDITING' ? row.draftSnapshotJson : row.submittedSnapshotJson || row.draftSnapshotJson
      const snapshot = raw && parseMetadataResponse(raw)
      if (!snapshot || typeof snapshot !== 'object' || Array.isArray(snapshot) || !Object.keys(snapshot).length
        || row.resourceType && row.resourceType !== this.resourceType
        || [snapshot.id, row.resourceId].some(id => id != null && String(id) !== String(this.resourceId))) {
        throw new Error('所选版本内容不可用，请重新选择')
      }
      return snapshot
    },
  },
}
</script>

<style scoped>
.detail-version-select { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-width: 0; max-width: 100%; }
</style>
