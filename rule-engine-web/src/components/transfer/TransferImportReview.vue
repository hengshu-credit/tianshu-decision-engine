<template>
  <el-dialog
    v-model="visible"
    title="核对导入资源"
    width="94vw"
    class="transfer-review-dialog"
    :close-on-click-modal="false"
    :close-on-press-escape="!busy"
    :show-close="!busy"
    destroy-on-close
  >
    <div :inert="busy" class="review-body">
    <div class="uiue-search-container uiue-filter-toolbar review-filters">
      <el-input v-model="keyword" clearable aria-label="搜索迁移资源" placeholder="搜索编码或名称" />
      <label v-for="filter in mainFilters" :key="filter.key"
        >{{ filter.label }}
        <el-select
          v-model="filters[filter.key]"
          multiple
          collapse-tags
          clearable
          filterable
          :aria-label="filter.label"
        >
          <el-option v-for="value in values(filter.key)" :key="value" :value="value" :label="value" />
        </el-select>
      </label>
      <el-button v-if="keyword || Object.values(filters).some(items => items?.length)" link type="primary" @click="clearFilters">清空筛选</el-button>
    </div>
    <p v-if="rows.some((r) => r.sourceLatest === '未声明')">
      此包有资源未注明导出时的版本选择。双击生产内容的“是否最新”可指定发布后是否切换最新版。
    </p>
    <div class="selection-bar">
      <span v-if="snapshots">已选 {{ snapshots }} 个 SFTP 文件变量将改读目标项目内置 SFTP。复用的变量保持不变。</span>
      <span aria-live="polite">原始 ZIP 整包送审。可核对资源中，已选 {{ picked.size }} 项，未选 {{ rows.length - picked.size }} 项。当前匹配 {{ filtered.length }} 项</span>
      <el-button link @click="select(filtered, true)">选择全部匹配项</el-button>
      <el-button link @click="picked = new Set()">清空勾选</el-button>
    </div>
    <div v-if="picked.size" class="selection-bar">
      <span>勾选项审批后处理</span>
      <el-button
        v-for="opt in [
          ['DRAFT', '草稿'],
          ['SUBMIT', '提交'],
          ['PUBLISH', '发布'],
        ]"
        :key="opt[0]"
        link
        @click="
          rows
            .filter((r) => picked.has(r.rowId) && choices[r.rowId].action !== 'REUSE')
            .forEach((r) => (choices[r.rowId].delivery = r.pythonDraftOnly ? 'DRAFT' : opt[0]))
        "
        >{{ opt[1] }}</el-button
      >
    </div>
    <el-table
      ref="table"
      :data="pageRows"
      row-key="rowId"
      height="min(54vh, 640px)"
      border
      class="review-table"
      empty-text="没有匹配的资源"
    >
      <el-table-column width="48" align="center" fixed>
        <template #header
          ><el-checkbox
            :aria-label="'勾选本页'"
            :model-value="pageRows.length > 0 && pageRows.every((r) => picked.has(r.rowId))"
            :indeterminate="
              pageRows.some((r) => picked.has(r.rowId)) && pageRows.some((r) => !picked.has(r.rowId))
            "
            @change="select(pageRows, $event)"
        /></template>
        <template #default="{ row }"
          ><el-checkbox
            :model-value="picked.has(row.rowId)"
            :aria-label="'勾选 ' + row.resourceCode"
            @change="select([row], $event)"
        /></template>
      </el-table-column>
      <el-table-column
        v-for="col in identityColumns"
        :key="col.key"
        :prop="col.key"
        :label="col.label"
        :min-width="col.width"
        show-overflow-tooltip
      >
        <template v-if="['projectCode', 'projectName'].includes(col.key)" #header
          ><column-filter
            :label="col.label"
            :choices="values(col.key)"
            :model-value="filters[col.key]"
            @update:model-value="filters[col.key] = $event"
        /></template>
      </el-table-column>
      <el-table-column label="离线制品" align="center">
        <el-table-column
          v-for="col in sourceColumns"
          :key="col.key"
          :prop="col.key"
          :label="col.label"
          :min-width="col.width"
          show-overflow-tooltip
        >
          <template #header
            ><column-filter
              :label="col.label"
              :choices="values(col.key)"
              :model-value="filters[col.key]"
              @update:model-value="filters[col.key] = $event"
          /></template>
        </el-table-column>
      </el-table-column>
      <el-table-column label="生产内容" align="center">
        <el-table-column
          v-for="col in targetColumns"
          :key="col.key"
          :label="col.label"
          :min-width="col.width"
        >
          <template #header
            ><column-filter
              :label="col.label"
              :choices="values(col.key)"
              :model-value="filters[col.key]"
              @update:model-value="filters[col.key] = $event"
          /></template>
          <template #default="{ row }">
            <el-select
              v-if="editing(row, col.key) && col.key === 'latest'"
              ref="editor"
              v-model="buffer"
              :aria-label="col.label"
              @change="commit(row, col.key)"
              @keydown.esc.stop="cancel"
              ><el-option label="是" :value="true" :disabled="!!row.targetId && row.canOverwriteVersion !== true" /><el-option label="否" :value="false"
            /></el-select>
            <el-input
              v-else-if="editing(row, col.key)"
              ref="editor"
              v-model="buffer"
              :aria-label="col.label"
              @keydown.enter.stop="commit(row, col.key)"
              @keydown.esc.stop="cancel"
              @blur="commit(row, col.key)"
            />
            <button
              v-else
              type="button"
              class="cell-value"
              :data-review-cell="row.rowId + '|' + col.key"
              :disabled="row.builtin === '是'"
              :title="display(row, col.key)"
              @dblclick="edit(row, col.key)"
              @keydown.enter.prevent="edit(row, col.key)"
            >
              {{ display(row, col.key) }}
            </button>
          </template>
        </el-table-column>
      </el-table-column>
      <el-table-column label="内容比较" min-width="126"
        ><template #header
          ><column-filter
            label="内容比较"
            :choices="values('comparison')"
            :model-value="filters.comparison"
            @update:model-value="filters.comparison = $event" /></template
        ><template #default="{ row }">
          <el-button link @click="compare = row">{{ row.comparison }}</el-button>
        </template></el-table-column
      >
      <el-table-column label="迁移操作" width="143"
        ><template #header
          ><column-filter
            label="迁移操作"
            :choices="values('action')"
            :model-value="filters.action"
            @update:model-value="filters.action = $event" /></template
        ><template #default="{ row }">
          <el-select
            v-model="choices[row.rowId].action"
            :aria-label="row.resourceCode + ' 迁移操作'"
            :disabled="row.builtin === '是'"
          >
            <el-option v-for="item in actions(row)" :key="item[0]" :value="item[0]" :label="item[1]" />
          </el-select> </template
      ></el-table-column>
      <el-table-column label="审批后处理" width="128"
        ><template #header
          ><column-filter
            label="审批后处理"
            :choices="values('delivery')"
            :model-value="filters.delivery"
            @update:model-value="filters.delivery = $event" /></template
        ><template #default="{ row }">
          <el-select
            v-if="choices[row.rowId].action !== 'REUSE' && !row.pythonDraftOnly"
            v-model="choices[row.rowId].delivery"
            :aria-label="row.resourceCode + ' 审批后处理'"
          >
            <el-option value="DRAFT" label="草稿" /><el-option value="SUBMIT" label="提交" /><el-option
              value="PUBLISH"
              label="发布"
            />
          </el-select>
          <span v-else-if="row.pythonDraftOnly && choices[row.rowId].action !== 'REUSE'">草稿</span>
          <span v-else>复用现有内容</span>
        </template></el-table-column
      >
    </el-table>
    <el-pagination
      v-model:current-page="page"
      v-model:page-size="size"
      :page-sizes="[10, 20, 30, 50, 100]"
      :total="filtered.length"
      layout="total, sizes, prev, pager, next"
    />
    <el-table v-if="issues.length" :data="issues" max-height="200" aria-label="导入检查问题">
      <el-table-column prop="member" label="项目" /><el-table-column
        prop="code"
        label="资源"
      /><el-table-column prop="version" label="目标版本" />
      <el-table-column prop="field" label="问题字段" /><el-table-column
        prop="message"
        label="原因"
        min-width="200"
      />
      <el-table-column label="操作" width="88"
        ><template #default="{ row }"
          ><el-button v-if="row.rowId" link @click="locate(row)">定位</el-button></template
        ></el-table-column
      >
    </el-table>
    </div>
    <template #footer>
      <div v-if="busy" role="status" class="review-progress">
        <span>{{ activity?.phase }} · {{ activity?.percent }}%</span>
        {{ activity?.entries.at(-1)?.message }}
      </div>
      <div v-else class="review-progress">
        <span v-if="impact.overwrites">覆盖 {{ impact.overwrites }} 项</span>
        <span>复用 {{ impact.reused }} 项</span>
        <span>审批后发布 {{ impact.publish }} 项</span>
      </div>
      <el-button :disabled="busy" @click="visible = false">返回</el-button>
      <el-button type="primary" :loading="busy" :disabled="!picked.size" @click="submit"
        >提交迁移审批（{{ picked.size }}）</el-button
      >
    </template>
    <el-dialog :model-value="!!compare" title="内容比较" append-to-body width="760px" @close="compare = null">
      <template v-if="compare">
        <p>
          {{ compare.resourceCode }} · 制品 {{ compare.sourceVersion }} · 生产
          {{ compare.baselineVersion || '无对应版本' }}
        </p>
        <transfer-association-panel
          v-if="compare.associations?.length"
          :associations="compare.associations"
          :resource-bindings="choices[compare.rowId].resourceBindings"
          :field-bindings="choices[compare.rowId].fieldBindings"
          @update:resource-bindings="choices[compare.rowId].resourceBindings = $event"
          @update:field-bindings="choices[compare.rowId].fieldBindings = $event"
          @search="(item) => $emit('search', item)"
        />
        <div v-for="ref in compare.versionAssociations || []" :key="ref.referenceKey">
          <span v-if="ref.includedLatest">随目标最新版 · {{ ref.path }}</span>
          <span v-else-if="ref.includedModel">绑定随包固定版 · {{ ref.path }}</span>
          <transfer-version-binding-row
            v-else
            :source="ref"
            :model-value="choices[compare.rowId].versionBindings[ref.referenceKey] || {}"
            @update:model-value="choices[compare.rowId].versionBindings[ref.referenceKey] = $event"
          />
        </div>
        <el-table :data="compare.differences" empty-text="没有可见字段差异" max-height="360">
          <el-table-column prop="field" label="字段" /><el-table-column
            prop="source"
            label="离线制品"
            show-overflow-tooltip
          /><el-table-column prop="target" label="生产内容" show-overflow-tooltip />
        </el-table>
      </template>
    </el-dialog>
  </el-dialog>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { defineComponent, h, resolveComponent } from 'vue'
import TransferAssociationPanel from './TransferAssociationPanel.vue'
import TransferVersionBindingRow from './TransferVersionBindingRow.vue'
const ColumnFilter = defineComponent({
  props: { label: String, choices: Array, modelValue: Array },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h(
        resolveComponent('el-popover'),
        { trigger: 'click', width: 210 },
        {
          reference: () =>
            h(
              'button',
              { type: 'button', class: 'filter-heading', 'aria-label': '筛选' + props.label },
              props.label + ' ▾'
            ),
          default: () =>
            h(
              resolveComponent('el-checkbox-group'),
              {
                modelValue: props.modelValue || [],
                'onUpdate:modelValue': (v) => emit('update:modelValue', v),
              },
              () =>
                props.choices.map((v) => h(resolveComponent('el-checkbox'), { key: v, value: v }, () => v))
            ),
        }
      )
  },
})
const identityColumns = [
  { key: 'builtin', label: '是否内置', width: 84 },
  { key: 'projectName', label: '项目名称', width: 150 },
  { key: 'projectCode', label: '项目编码', width: 140 },
  { key: 'typeLabel', label: '内容类型', width: 98 },
  { key: 'subtype', label: '细分类型', width: 108 },
]
const sourceColumns = [
  { key: 'resourceCode', label: '编码', width: 170 },
  { key: 'resourceName', label: '名称', width: 160 },
  { key: 'sourceVersion', label: '版本', width: 86 },
  { key: 'sourceLatest', label: '是否最新', width: 100 },
]
const targetColumns = [
  { key: 'targetCode', label: '编码', width: 166 },
  { key: 'targetName', label: '名称', width: 160 },
  { key: 'targetVersion', label: '版本', width: 98 },
  { key: 'latest', label: '是否最新', width: 96 },
]
export default {
  name: 'TransferImportReview',
  components: { ColumnFilter, TransferAssociationPanel, TransferVersionBindingRow },
  props: { busy: Boolean, activity: Object },
  emits: ['submit', 'search'],
  data: () => ({
    visible: false,
    rows: [],
    choices: {},
    picked: new Set(),
    page: 1,
    size: DEFAULT_TABLE_PAGE_SIZE,
    filters: {},
    keyword: '',
    compare: null,
    activeCell: null,
    buffer: '',
    issues: [],
    identityColumns,
    sourceColumns,
    targetColumns,
    mainFilters: [
      { key: 'scopeLabel', label: '项目范围' },
      { key: 'typeLabel', label: '内容类型' },
      { key: 'subtype', label: '细分类型' },
      { key: 'builtin', label: '是否内置' },
    ],
  }),
  computed: {
    snapshots() {
      return this.rows.filter(row => row.sftpFile && this.picked.has(row.rowId) && this.choices[row.rowId].action !== 'REUSE').length
    },
    impact() {
      const result = { overwrites: 0, reused: 0, publish: 0 }
      for (const id of this.picked) {
        const choice = this.choices[id]
        if (choice.action === 'REUSE') result.reused++
        else if (choice.delivery === 'PUBLISH') result.publish++
        if (choice.action === 'OVERWRITE' || choice.action === 'OVERWRITE_FIXED'
            || choice.action === 'NEW_VERSION' && choice.latest && choice.targetId) result.overwrites++
      }
      return result
    },
    filtered() {
      const term = this.keyword.trim().toLowerCase()
      const filters = Object.entries(this.filters).filter(([, values]) => values?.length)
      if (!filters.length && !term) return this.rows
      return this.rows.filter(row => {
        if (term && !['resourceCode', 'resourceName', 'targetCode', 'targetName'].some(key =>
          this.display(row, key).toLowerCase().includes(term))) return false
        return filters.every(([key, values]) => values.includes(this.display(row, key)))
      })
    },
    pageRows() {
      return this.filtered.slice((this.page - 1) * this.size, this.page * this.size)
    },
  },
  watch: {
    keyword() { this.page = 1 },
    filters: {
      deep: true,
      handler() {
        this.page = 1
      },
    },
    size() {
      this.page = 1
    },
  },
  methods: {
    clearFilters() {
      this.keyword = ''
      this.filters = {}
    },
    open(rows, keep = false) {
      const choices = {},
        picked = new Set()
      for (const row of rows) {
        choices[row.rowId] = (keep && this.choices[row.rowId]) || {
          member: row.member,
          key: row.key,
          targetId: row.targetId || null,
          expectedTargetSnapshot: row.targetSnapshotId || null,
          expectedTargetDigest: row.targetDigest || null,
          resourceBindings: Object.fromEntries(
            (row.associations || [])
              .filter((a) => a.sameCodeCandidateCount === 1 && a.suggestedTargetId)
              .map((a) => [a.targetKey, String(a.suggestedTargetId)])
          ),
          fieldBindings: {},
          versionBindings: {},
          targetCode: row.targetCode || row.resourceCode,
          targetName: row.targetName || row.resourceName,
          targetVersion: row.baselineVersion,
          latest: row.sourceLatest === '是' && (!row.targetId || row.canOverwriteVersion === true),
          action:
            row.builtin === '是' || (row.resourceType === 'PROJECT' && row.targetId)
              ? 'REUSE'
              : row.resourceType === 'PROJECT' || row.pythonDraftOnly || row.conflictType === 'RULE_CODE_CONFLICT'
                ? 'CREATE'
                : 'NEW_VERSION',
          delivery: row.pythonDraftOnly ? 'DRAFT' : row.defaultDelivery || (row.resourceType === 'PROJECT' ? 'PUBLISH' : 'DRAFT'),
        }
        if (keep ? this.picked.has(row.rowId) : row.initiallySelected !== false) picked.add(row.rowId)
      }
      this.rows = rows
      this.choices = choices
      this.picked = picked
      this.issues = []
      this.activeCell = null
      this.compare = null
      if (!keep) {
        this.page = 1
        this.clearFilters()
      }
      this.visible = true
    },
    display(row, k) {
      const val = this.choices[row.rowId]?.[k] ?? row[k]
      if (k === 'action') return this.actions(row).find((item) => item[0] === val)?.[1] || String(val)
      if (k === 'delivery') return { DRAFT: '草稿', SUBMIT: '提交', PUBLISH: '发布' }[val] || String(val)
      return typeof val === 'boolean' ? (val ? '是' : '否') : String(val ?? '—')
    },
    values(k) {
      return [...new Set(this.rows.map((r) => this.display(r, k)))].sort()
    },
    select(rows, on) {
      const next = new Set(this.picked)
      rows.forEach((r) => (on ? next.add(r.rowId) : next.delete(r.rowId)))
      this.picked = next
    },
    actions(row) {
      if (row.builtin === '是' || (row.resourceType === 'PROJECT' && row.targetId)) return [['REUSE', '复用']]
      if (row.resourceType === 'PROJECT') return [['CREATE', '新建项目']]
      if (row.conflictType === 'RULE_CODE_CONFLICT') return [['CREATE', '另行新增']]
      if (row.pythonDraftOnly) return row.targetId ? [['CREATE', '另行新增'], ['REUSE', '复用']] : [['CREATE', '新建模型']]
      const items = [
        ['NEW_VERSION', '新增版本'],
        ['CREATE', '另行新增'],
      ]
      if (row.targetId) {
        items.push(['REUSE', '复用'])
        if (row.canOverwriteVersion === true) {
          items.push(['OVERWRITE', '覆盖'])
          if (row.baselineVersion) items.push(['OVERWRITE_FIXED', '覆盖指定版本'])
        }
      }
      return items
    },
    editing(row, k) {
      return this.activeCell?.row === row.rowId && this.activeCell?.key === k
    },
    edit(row, k) {
      const wrap = this.$refs.table?.$el?.querySelector('.el-scrollbar__wrap')
      this.activeCell = { row: row.rowId, key: k, top: wrap?.scrollTop, left: wrap?.scrollLeft }
      this.buffer = this.choices[row.rowId][k] ?? ''
      this.$nextTick(() => {
        const refs = this.$refs.editor
        ;(Array.isArray(refs) ? refs[0] : refs)?.focus?.()
      })
    },
    cancel() {
      const cell = this.activeCell
      this.activeCell = null
      if (!cell) return
      this.$nextTick(() => {
        const table = this.$refs.table?.$el
        const wrap = table?.querySelector('.el-scrollbar__wrap')
        if (wrap) {
          wrap.scrollTop = cell.top ?? wrap.scrollTop
          wrap.scrollLeft = cell.left ?? wrap.scrollLeft
        }
        const button = [...(table?.querySelectorAll('[data-review-cell]') || [])].find(
          (el) => el.dataset.reviewCell === cell.row + '|' + cell.key
        )
        button?.focus({ preventScroll: true })
      })
    },
    commit(row, k) {
      if (!this.editing(row, k)) return
      if (k === 'targetVersion' && this.buffer !== '' && !/^[1-9]\d*$/.test(String(this.buffer))) {
        this.issues = [
          {
            rowId: row.rowId,
            member: row.projectCode,
            code: row.resourceCode,
            field: k,
            message: '请输入正整数版本号',
          },
        ]
        return
      }
      this.choices[row.rowId][k] =
        k === 'targetVersion' ? (this.buffer === '' ? null : Number(this.buffer)) : this.buffer
      this.cancel()
    },
    locate(issue) {
      this.clearFilters()
      this.$nextTick(() => this.focusIssue(issue))
    },
    focusIssue(issue) {
      const i = this.rows.findIndex((r) => r.rowId === issue.rowId)
      if (i < 0) return
      this.page = Math.floor(i / this.size) + 1
      this.$nextTick(() => {
        const row = this.rows[i]
        if (['targetCode', 'targetName', 'targetVersion', 'latest'].includes(issue.field))
          this.edit(row, issue.field)
        else if (issue.field === 'action' || issue.field === 'delivery') {
          const label = row.resourceCode + (issue.field === 'action' ? ' 迁移操作' : ' 审批后处理')
          this.$refs.table?.$el?.querySelector('[aria-label="' + CSS.escape(label) + '"]')?.focus()
        } else this.compare = row
      })
    },
    fail(issues) {
      this.visible = true
      this.issues = issues
    },
    submit() {
      if (this.busy || this.activeCell || !this.picked.size) return
      this.issues = []
      const rows = this.rows
        .filter((r) => this.picked.has(r.rowId))
        .map((r) => ({ ...this.choices[r.rowId] }))
      this.$emit('submit', rows)
    },
  },
}
</script>
<style scoped>
.review-body { min-width: 0; }
.review-progress { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 12px; overflow-wrap: anywhere; text-align: left; margin: 0 auto 8px 0; font-size: 13px; }
.review-progress span { font-weight: 600; color: var(--el-text-color-regular); }
.review-filters > .el-input { width: min(240px, 100%); }
.review-filters,
.selection-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
}
.review-filters label {
  display: flex;
  align-items: center;
  gap: 6px;
}
.review-filters .el-select {
  width: 144px;
}
.selection-bar {
  margin: 10px 0;
}
.review-table :deep(.cell) {
  white-space: nowrap;
}
.cell-value,
.review-table :deep(.filter-heading) {
  background: transparent;
  color: inherit;
  border: 0;
  font: inherit;
  padding: 2px;
  cursor: pointer;
}
.cell-value {
  display: block;
  width: 100%;
  text-align: left;
  overflow: hidden;
  text-overflow: ellipsis;
}
.cell-value:focus-visible,
.review-table :deep(.filter-heading:focus-visible) {
  outline: 2px solid var(--el-color-primary);
  outline-offset: -2px;
}
.review-table :deep(.el-input),
.review-table :deep(.el-select) {
  width: 100%;
}
.review-table :deep(td) {
  height: 40px;
}
.el-pagination {
  flex-wrap: wrap;
  gap: 8px;
  margin: 12px 0;
  justify-content: flex-end;
}
</style>
