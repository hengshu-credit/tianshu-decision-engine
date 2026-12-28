<template>
  <el-select v-if="identity" class="fp-version-select" :model-value="selected" :placeholder="selectionNotice"
    size="small" :loading="loading" :disabled="disabled" :title="title" aria-label="选择字段版本" @visible-change="load" @change="change">
    <el-option value="LATEST" :label="latestLabel" />
    <el-option-group v-if="versions.length" label="指定业务版本">
      <el-option v-for="entry in versions" :key="versionKey(entry)" :value="versionKey(entry)" :label="versionLabel(entry)"
        :disabled="entry.disabled" :title="entry.reason || `使用业务 v${entry.displayVersion}，跟随该版本的覆盖发布`" />
    </el-option-group>
  </el-select>
  <span v-else>{{ fallback }}</span>
</template>
<script>
import { listFieldVersions, getFieldVersion, getFieldVersionFields } from '@/api/fieldPickerVersion'
import { businessVersionChoices, fieldVersionOptionLabel, pickerVersionLabel, pickerVersionNumber, resourceVersionIdentity } from '@/utils/resourceVersion'
export default {
  name: 'FieldVersionSelect',
  props: { item: { type: Object, default: null }, selection: { type: Object, default: () => ({}) }, disabled: Boolean },
  emits: ['change', 'loading'],
  data: () => ({ versions: [], loading: false, loaded: false, requestNumber: 0 }),
  computed: {
    identity() { return resourceVersionIdentity(this.item) },
    identityKey() { return this.identity ? `${this.identity.refType}:${this.identity.refId}:${this.identity.ownerId}` : '' },
    // 下拉目录只返回每个业务号的头修订。展示当前记录，同时保留原始引用锚点，避免重复选项。
    selectedEntry() {
      const item = this.selection
      if (item.versionSource !== 'BUSINESS_VERSION' || item.displayVersion == null || !item.versionOwnerId
        || String(item.versionOwnerId) !== this.identity?.ownerId) return item
      return this.versions.find(row => row.versionSource === 'BUSINESS_VERSION'
        && String(row.versionOwnerId) === this.identity.ownerId
        && String(row.displayVersion) === String(item.displayVersion)) || item
    },
    legacy() { return this.selection.versionMode === 'FIXED' && this.selection.versionSource !== 'BUSINESS_VERSION' },
    selected() {
      if (this.selection.versionMode !== 'FIXED') return 'LATEST'
      if (this.legacy) return undefined
      const key = this.versionKey(this.selectedEntry)
      return this.versions.some(row => this.versionKey(row) === key) ? key : undefined
    },
    selectionNotice() {
      if (this.legacy) return '沿用原配置'
      if (this.selection.versionMode !== 'FIXED') return this.latestLabel
      return this.loaded ? '所选版本不可用' : this.versionLabel(this.selection)
    },
    production() { return this.versions.find(entry => entry.latest === true) },
    latest() { return this.production?.displayVersion ?? this.production?.version
      ?? (!this.loaded && this.item?.versionMode !== 'FIXED' ? pickerVersionNumber(this.item) : null) },
    latestLabel() { return this.latest != null ? `最新版 · v${this.latest}` : '最新版' },
    fallback() { return pickerVersionLabel(this.item) },
    title() {
      if (this.selected === 'LATEST') return `跟随${this.latestLabel}`
      if (this.legacy) return '原引用保持不变，重新选择最新版或业务版本后替换'
      return `指定业务版本 ${this.versionLabel(this.selectedEntry)}，跟随该版本的覆盖发布`
    },
  },
  watch: {
    identityKey() {
      // 原请求已失效，其 finally 不再更新状态，切换时同步解除父表单的保存锁。
      this.requestNumber++
      this.versions = []
      this.loaded = false
      if (this.loading) this.$emit('loading', false)
      this.loading = false
    },
  },
  beforeUnmount() { this.requestNumber++; this.$emit('loading', false) },
  methods: {
    versionKey(entry) { return (entry.versionSource ? entry.versionSource + ':' : '') + String(entry.versionId) },
    versionLabel: fieldVersionOptionLabel,
    async load(visible) {
      if (!visible) { this.loaded = false; return }
      if (!this.identity || this.loaded || this.loading) return
      const request = ++this.requestNumber
      this.loading = true
      try {
        const response = await listFieldVersions(this.identity)
        if (request !== this.requestNumber) return
        this.versions = businessVersionChoices(response.data, this.identity.ownerId)
        this.loaded = true
      } catch (error) {
        if (request === this.requestNumber) { this.versions = []; this.$message?.error(error.message || '版本加载失败') }
      }
      finally { if (request === this.requestNumber) this.loading = false }
    },
    async change(value) {
      if (this.disabled || !this.identity) return
      const selected = this.versions.find(entry => this.versionKey(entry) === value)
      if (value !== 'LATEST' && (!selected || selected.disabled)) return
      const request = ++this.requestNumber
      if (value === 'LATEST') { this.loading = false; this.$emit('loading', false); this.$emit('change', { versionMode: 'LATEST', versionId: null, version: this.latest, versionOwnerId: this.identity.ownerId }); return }
      this.loading = true
      this.$emit('loading', true)
      try {
        const versionId = selected.versionId
        const response = await (this.item._versionGroup ? getFieldVersionFields(this.identity, versionId, selected.versionSource) : getFieldVersion(this.identity, versionId, selected.versionSource))
        if (request !== this.requestNumber) return
        const result = response.data
        if (result?.versionSource !== 'BUSINESS_VERSION' || String(result.versionId) !== String(versionId)
          || String(result.versionOwnerId) !== this.identity.ownerId || String(result.displayVersion) !== String(selected.displayVersion)
          || (!this.item._versionGroup && (String(result.refId) !== this.identity.refId || result.refType !== this.identity.refType))) {
          throw new Error('返回的业务版本与所选字段不一致，请重新选择')
        }
        this.$emit('change', { ...result, versionMode: 'FIXED' })
      } catch (error) { if (request === this.requestNumber) this.$message?.error(error.message || '该版本中没有此字段，请选择其他版本') }
      finally { if (request === this.requestNumber) { this.loading = false; this.$emit('loading', false) } }
    },
  },
}
</script>
<style scoped>
.fp-version-select { width:100%; }
.fp-version-select :deep(.el-select__wrapper) { border-radius:0; min-height:26px; padding:2px 6px; font-size:11px; }
</style>
