<template>
  <el-dialog :model-value="visible" :title="title" width="min(900px, 94vw)" :close-on-click-modal="false" :before-close="beforeClose" destroy-on-close>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <p v-if="mode === 'runtime' && controlsLoading" role="status">正在读取此修订的授权配置…</p>
    <el-form v-else-if="mode === 'runtime' && controlsLoaded" size="small" label-width="120px" :disabled="!writable || busy">
      <python-upload-fields v-model:form="runtime" :project-id="projectId" />
    </el-form>
    <template v-else-if="mode !== 'runtime'">
      <div class="config-bar">
        <el-radio-group v-model="tab" size="small" aria-label="契约编辑模式">
          <el-radio-button value="field">字段</el-radio-button>
          <el-radio-button value="json">完整 Schema</el-radio-button>
          <el-radio-button value="diff">差异</el-radio-button>
        </el-radio-group>
        <el-button v-if="writable" size="small" @click="$refs.schemaFile.click()">导入 Schema</el-button>
        <input ref="schemaFile" type="file" hidden accept=".json,application/json" @change="importSchema" />
      </div>
      <el-form v-if="tab === 'field'" label-width="110px" size="small" :disabled="busy">
        <el-form-item label="规范字段"><el-select v-model="selected" filterable clearable placeholder="选择字段">
          <el-option v-for="name in names" :key="name" :label="name" :value="name" />
        </el-select></el-form-item>
        <template v-if="selected">
          <el-form-item v-if="catalog?.nativePath" label="原始路径"><code>{{ catalog.nativePath }}</code></el-form-item>
          <el-form-item v-if="catalog?.aliases?.length" label="兼容输入名">{{ catalog.aliases.join('、') }}</el-form-item>
          <el-form-item label="可接受类型"><el-select :model-value="types" multiple :disabled="!writable" @update:model-value="setTypes">
            <el-option v-for="value in jsonTypes" :key="value" :label="value" :value="value" />
          </el-select></el-form-item>
          <el-form-item label="字段校验">
            <div class="validation-options">
              <el-switch :model-value="required" :disabled="!writable || invalidProperty !== null" aria-label="必填" active-text="必填" @update:model-value="setRequired" />
              <el-switch :model-value="nullable" :disabled="!writable || invalidProperty !== null || !canToggleNull"
                aria-label="允许传 null" active-text="允许传 null" @update:model-value="setNullable" />
            </div>
            <span class="hint">必填要求提供该字段。null 和空字符串分别校验，修改须符合 Python 类型注解。如有验分用例，还会核对预期结果。</span>
          </el-form-item>
          <el-form-item label="字段 Schema">
            <code-input :key="selected" :model-value="propertyText" :height="180" :read-only="!writable"
              label="字段 Schema" @update:model-value="editProperty" />
            <span class="hint">{{ mode === 'input' ? '默认值、约束、数组元素及对象子字段可在此编辑。' : '可编辑字段约束、数组元素及对象子字段。' }}</span>
          </el-form-item>
        </template>
        <el-empty v-else-if="!names.length" description="开放对象支持通过完整 Schema 声明字段" :image-size="48" />
      </el-form>
      <monaco-diff-editor v-else-if="tab === 'diff'" :original="initial" :modified="schemaText" language="json" :show-reference-decorations="false" />
      <code-input v-else v-model="schemaText" :height="340" label="完整 Schema" :read-only="!writable || busy" />
    </template>
    <template #footer><el-button :disabled="busy" @click="beforeClose(() => {})">{{ writable ? '取消' : '关闭' }}</el-button>
      <el-button v-if="canStart" type="primary" @click="$emit('create-draft')">创建编辑草稿</el-button>
      <el-button v-if="writable" type="primary" :loading="busy" :disabled="!dirty || (mode === 'runtime' && !controlsLoaded)" @click="save">确认并校验草稿</el-button></template>
  </el-dialog>
</template>

<script>
import CodeInput from '@/components/common/CodeInput.vue'
import MonacoDiffEditor from '@/components/rule/versionDiff/MonacoDiffEditor.vue'
import PythonUploadFields from './PythonUploadFields.vue'
import { readPythonModelControls, savePythonModelFiles } from '@/api/pythonModel'
import { createPythonConfigForm, pythonConfigJson, schemaAllowsNull, schemaTypes } from '@/utils/pythonModel'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'

export default {
  name: 'PythonConfigDialog', components: { CodeInput, MonacoDiffEditor, PythonUploadFields },
  props: { visible: Boolean, mode: { type: String, required: true }, model: { type: Object, required: true }, draft: { type: Object, default: null },
    fieldName: { type: String, default: '' }, writable: Boolean, canStart: Boolean },
  emits: ['saved','close','dirty','busy','create-draft'],
  data() { return { initial: '', schemaText: '', runtime: createPythonConfigForm(), baseline: '', selected: '', tab: 'field',
    invalidProperty: null, busy: false, error: '', baseDigest: '', controlsLoading: false, controlsLoaded: false, readSequence: 0,
    jsonTypes: ['string','integer','number','boolean','object','array','null'] } },
  computed: {
    title() { return { input: '输入字段契约', output: '输出字段契约', runtime: 'Python 环境与入口' }[this.mode] },
    key() { return this.mode === 'input' ? 'inputSchema' : 'outputSchema' },
    projectId() { return this.model.scope === 'GLOBAL' ? null : this.model.projectId },
    config() { return typeof this.model.modelConfig === 'string' ? parseExactJson(this.model.modelConfig) : this.model.modelConfig || {} },
    schema() { try { return parseExactJson(this.schemaText) } catch { return {} } },
    names() { return Object.keys(this.schema?.properties || {}) },
    catalog() {
      const path = '/' + this.selected.replaceAll('~','~0').replaceAll('/','~1')
      return this.config.fieldCatalog?.find(item => item.direction === this.mode.toUpperCase() && item.publicPath === path)
    },
    property() { return this.schema?.properties?.[this.selected] || {} },
    propertyText() { return this.invalidProperty ?? stringifyExactJson(this.property, 2) },
    types() { return schemaTypes(this.property).filter(type => type !== 'any') },
    required() { return (this.schema.required || []).includes(this.selected) },
    nullable() { return schemaAllowsNull(this.property, this.schema) },
    canToggleNull() {
      if (this.nullable == null || this.property.oneOf || this.property.$ref) return false
      if (!this.nullable) return true
      if (this.property.anyOf) {
        return this.property.anyOf.some(branch => branch.type === 'null') &&
          this.property.anyOf.some(branch => branch.type !== 'null') &&
          this.property.anyOf.every(branch => branch.type === 'null' || schemaAllowsNull(branch, this.schema) === false)
      }
      return Array.isArray(this.property.type) && this.property.type.some(type => type !== 'null')
    },
    dirty() { return this.mode === 'runtime' ? this.controlsLoaded && JSON.stringify(this.runtime) !== this.baseline : this.schemaText !== this.initial || this.invalidProperty !== null },
  },
  watch: { visible: { immediate: true, handler(open) {
    if (!open) return
    this.error = ''; this.invalidProperty = null; this.tab = 'field'; this.baseDigest = this.draft?.snapshotDigest
    this.initial = stringifyExactJson(this.config[this.key] || { type: 'object', properties: {} }, 2); this.schemaText = this.initial
    this.selected = this.fieldName || this.names[0] || ''
    if (this.mode === 'runtime') this.loadControls()
  } }, selected() { this.invalidProperty = null; this.error = '' }, dirty(value) { this.$emit('dirty', value) }, busy(value) { this.$emit('busy', value) } },
  beforeUnmount() { this.readSequence++; this.runtime = createPythonConfigForm(); this.baseline = ''; this.controlsLoaded = false },
  methods: {
    async loadControls() {
      const request = ++this.readSequence
      this.controlsLoading = true; this.controlsLoaded = false; this.error = ''
      try {
        const { data } = await readPythonModelControls(this.model.id, this.draft?.id, this.model.currentVersion)
        if (request !== this.readSequence) return
        this.runtime = { ...createPythonConfigForm(), ...data.entrypoint, environmentVersionId: data.environmentVersionId,
          warmupJson: data.warmupCases?.length ? stringifyExactJson(data.warmupCases, 2) : '', workers: data.workers && Number(data.workers) }
        this.baseline = JSON.stringify(this.runtime); this.controlsLoaded = true
      } catch (cause) { if (request === this.readSequence) this.error = cause.message || '无权读取或暂时无法读取模型配置' }
      finally { if (request === this.readSequence) this.controlsLoading = false }
    },
    editProperty(text) {
      if (!this.writable) return
      this.invalidProperty = text
      try {
        const value = parseExactJson(text)
        if (!value || Array.isArray(value) || typeof value !== 'object') throw new Error('字段 Schema 必须是 JSON 对象')
        if (Object.hasOwn(value, 'default') && (this.mode === 'output' || this.required)) throw new Error('输出或必填字段不能配置默认值')
        const schema = this.schema
        schema.properties[this.selected] = value; this.schemaText = stringifyExactJson(schema, 2); this.invalidProperty = null; this.error = ''
      } catch (cause) { this.error = cause.message }
    },
    setTypes(types) {
      const next = { ...this.property }
      // 嵌套联合分支可能有独立约束，仅允许在完整 JSON 中作明确修改。
      if (next.anyOf || next.oneOf) { this.tab = 'json'; this.error = '请在完整 Schema 中编辑每个联合分支的约束'; return }
      if (types.length) next.type = types.length === 1 ? types[0] : types
      else delete next.type
      this.editProperty(stringifyExactJson(next, 2))
    },
    setNullable(allow) {
      if (!this.canToggleNull || this.nullable === allow) return
      if (!allow && this.property.default === null) { this.error = '请先移除 null 默认值'; return }
      const next = { ...this.property }
      if (next.anyOf) {
        next.anyOf = allow ? [...next.anyOf, { type: 'null' }] : next.anyOf.filter(branch => branch.type !== 'null')
        if (next.anyOf.length === 1) {
          const [only] = next.anyOf
          delete next.anyOf
          Object.assign(next, only)
        }
      } else if (!allow) {
        const types = next.type.filter(type => type !== 'null')
        next.type = types.length === 1 ? types[0] : types
      } else {
        // 对象、数组及带约束的字段须保留完整分支，默认值和说明仍属于外层字段。
        const branch = {}
        for (const key of Object.keys(next)) {
          if (['title', 'description', 'default', 'examples', '$defs', '$schema'].includes(key)) continue
          branch[key] = next[key]
          delete next[key]
        }
        next.anyOf = [branch, { type: 'null' }]
      }
      this.editProperty(stringifyExactJson(next, 2))
    },
    setRequired(value) {
      if (value && Object.hasOwn(this.property, 'default')) { this.error = '请先移除默认值，再设为必填'; return }
      const schema = this.schema
      const required = new Set(schema.required || [])
      if (value) required.add(this.selected); else required.delete(this.selected)
      schema.required = [...required]; this.schemaText = stringifyExactJson(schema, 2); this.error = ''
    },
    async importSchema(event) {
      const file = event.target.files[0]; event.target.value = ''
      if (!file) return
      try {
        if (file.size > 524288) throw new Error('Schema 文件须小于 512 KiB')
        this.schemaText = stringifyExactJson(parseExactJson(await file.text()), 2); this.tab = 'diff'; this.error = ''; this.invalidProperty = null
      } catch (cause) { this.error = cause.message || '导入失败' }
    },
    async beforeClose(done) {
      if (this.busy) return
      if (this.writable && this.dirty) {
        try { await this.$confirm('放弃未保存的契约或入口修改？', '放弃修改', { type: 'warning' }) } catch { return }
      }
      this.$emit('close'); done()
    },
    async save() {
      if (!this.writable || this.busy || !this.baseDigest || this.invalidProperty !== null || (this.mode === 'runtime' && !this.controlsLoaded)) return
      this.busy = true; this.error = ''
      try {
        const fields = this.mode === 'runtime' ? { pythonConfig: parseExactJson(pythonConfigJson(this.runtime)) } : { [this.key]: parseExactJson(this.schemaText) }
        const { data } = await savePythonModelFiles(this.model.id, this.draft.id, stringifyExactJson({ expectedSnapshotDigest: this.baseDigest,
          expectedFileTreeDigest: this.config.fileTreeDigest || this.config.treeDigest, changes: [], ...fields }))
        this.$emit('dirty', false); this.$emit('saved', data); this.$emit('close')
      } catch (cause) { this.error = cause.message || '契约校验失败' }
      finally { this.busy = false }
    },
  },
}
</script>
<style scoped>
.config-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.validation-options { display: flex; flex-wrap: wrap; gap: 8px 24px; }
.hint { width: 100%; color: var(--tianshu-text-secondary); }
</style>
