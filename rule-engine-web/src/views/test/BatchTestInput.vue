<template>
  <section class="uiue-card batch-input">
    <input hidden ref="file" type="file" accept=".xlsx" aria-label="上传批量测试文件" @change="upload" />
    <test-run-summary v-if="record && ['RUNNING', 'INTERRUPTED', 'COMPLETED', 'FAILED', 'CANCELLED'].includes(record.status)"
      :key="record.id" :record="record" />
    <div class="input-title">
      <strong>输入预览</strong>
      <span>共 {{ rows.length }} 笔</span>
      <el-button size="small" :disabled="!ready || busy || rows.length >= 500" @click="edit(-1)">新增一笔</el-button>
      <el-button size="small" :disabled="!rows.length || busy" @click="download(true)">下载已填模板</el-button>
    </div>
    <p v-if="filename" class="file-label">{{ filename }}</p>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <p v-if="busy" role="status">正在处理工作簿…</p>
    <el-empty v-if="!rows.length" description="上传填好的模板或新增一笔，核对输入后再执行" />
    <template v-else>
      <el-table size="small" :data="pageRows" border show-overflow-tooltip>
        <el-table-column label="序号" width="60" type="index" :index="offset + 1" />
        <el-table-column v-for="field in fields" :key="field.scriptName" min-width="180">
          <template #header>{{ field.label }}<br />{{ field.scriptName }}</template>
          <template #default="{ row }">{{ showCell(readParamPath(row, field.scriptName)) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="128" fixed="right" :show-overflow-tooltip="false">
          <template #default="{ $index }">
            <el-button size="small" link type="primary" @click="edit(offset + $index)">编辑</el-button>
            <el-button size="small" link type="danger" @click="remove(offset + $index)">移除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination v-if="rows.length > 10" size="small" v-model:current-page="page" :page-size="10" :total="rows.length" layout="prev, pager, next" />
    </template>
    <el-dialog v-model="visible" append-to-body width="min(680px, 94vw)" :title="index < 0 ? '新增一笔' : '编辑第 ' + (index + 1) + ' 笔'">
      <p>按原字段和对象层级填写 JSON。修改后须重新提交生产审批。</p>
      <el-input type="textarea" v-model="draft" :rows="14" aria-label="本笔输入 JSON" />
      <el-alert v-if="draftError" :title="draftError" type="error" :closable="false" />
      <template #footer>
        <el-button @click="visible = false">取消</el-button>
        <el-button v-if="index >= 0" @click="edit(index)">恢复原值</el-button>
        <el-button type="primary" @click="save">确认修改</el-button>
      </template>
    </el-dialog>
  </section>
</template>
<script>
import { parseTestRunFile, testRunTemplate } from '@/api/testRuns'
import { parseExactJson, stringifyExactJson, isExactNumber } from '@/utils/exactJson'
import { readParamPath } from '@/utils/testSchema'
import TestRunSummary from './TestRunSummary.vue'
import { saveWorkbook, showCell, validateRunRows } from './testRunTools'

export default {
  components: { TestRunSummary },
  props: {
    target: { type: Object, required: true }, fields: { type: Array, required: true },
    blankRow: { type: Function, required: true }, fileDigest: { type: String, default: '' },
    rows: { type: Array, required: true }, record: { type: Object, default: null }, ready: Boolean,
  },
  emits: ['replace', 'uploading'],
  data: () => ({ busy: false, sequence: 0, error: '', filename: '', page: 1, visible: false, draft: '', draftError: '', index: -1 }),
  computed: {
    offset() { return (this.page - 1) * 10 },
    pageRows() { return this.rows.slice(this.offset, this.offset + 10) },
  },
  watch: {
    rows() {
      this.sequence++
      this.busy = false
      this.visible = false
      this.error = ''
      if (!this.fileDigest) this.filename = ''
      this.$emit('uploading', false)
      this.page = Math.min(this.page, Math.ceil(this.rows.length / 10) || 1)
    },
  },
  beforeUnmount() { this.sequence++ },
  methods: {
    readParamPath, showCell,
    chooseFile() { if (!this.busy && this.ready) this.$refs.file.click() },
    async upload(event) {
      const file = event.target.files?.[0]
      event.target.value = ''
      if (!file || this.busy || !this.ready) return
      this.$emit('uploading', true)
      if (!/\.xlsx$/i.test(file.name) || file.size > 10 * 1024 * 1024) { this.error = '请上传不超过 10 MiB 的 XLSX 文件'; this.$emit('uploading', false); return }
      const sequence = ++this.sequence
      this.busy = true
      this.error = ''
      try {
        const { data } = await parseTestRunFile(this.target, file)
        if (sequence !== this.sequence) return
        if (!data.fileDigest || !Array.isArray(data.rows)) throw new Error('解析结果缺少文件摘要或输入行')
        validateRunRows(data.rows, this.target.mode === 'OFFLINE')
        this.filename = file.name
        this.page = 1
        this.$emit('replace', data)
      } catch (error) {
        if (sequence === this.sequence) this.error = error.message || '上传失败'
      } finally {
        if (sequence === this.sequence) { this.busy = false; this.$emit('uploading', false) }
      }
    },
    async download(filled) {
      if (this.busy || !this.ready) return
      const sequence = ++this.sequence
      this.busy = true
      this.error = ''
      try {
        const response = await testRunTemplate({ ...this.target, rows: filled ? this.rows : [] })
        if (sequence === this.sequence) saveWorkbook(response.data, (this.target.mode === 'OFFLINE' ? '离线测试' : '生产调用') + (filled ? '-已填模板' : '-模板'))
      } catch (error) {
        if (sequence === this.sequence) this.error = error.message || '下载失败'
      } finally { if (sequence === this.sequence) this.busy = false }
    },
    edit(index) {
      this.index = index
      this.draftError = ''
      this.draft = stringifyExactJson(index < 0 ? this.blankRow() : this.rows[index], 2)
      this.visible = true
    },
    save() {
      try {
        const value = parseExactJson(this.draft)
        if (!value || typeof value !== 'object' || Array.isArray(value) || isExactNumber(value)) throw new Error('输入须为 JSON 对象')
        const rows = [...this.rows]
        rows[this.index < 0 ? rows.length : this.index] = value
        validateRunRows(rows, this.target.mode === 'OFFLINE')
        this.$emit('replace', { rows })
        this.visible = false
      } catch (error) { this.draftError = error.message }
    },
    remove(index) { this.$emit('replace', { rows: this.rows.filter((_, i) => i !== index) }) },
  },
}
</script>
<style scoped>
.batch-input { overflow: auto; max-height: 100%; }
.input-title { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-bottom: 12px; }
.input-title span { flex: 1; color: var(--tianshu-text-tertiary); font-size: 12px; white-space: nowrap; }
.input-title .el-button { margin: 0; }
.file-label { overflow-wrap: anywhere; color: var(--tianshu-text-secondary); font-size: 12px; }
.el-pagination { margin-top: 12px; }
</style>
