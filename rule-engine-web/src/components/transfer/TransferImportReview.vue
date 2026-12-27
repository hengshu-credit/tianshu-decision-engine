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
    <p class="review-intro">
      自动比对会优先检查所选业务版本，内容一致时复用，否则新增独立版本。仅复用时需指定一致的版本。
      已有资源保留当前生产版，勾选切换后仍需在回执中确认测试并手动切换。首次发布自动成为最新版。
      <span v-if="rows.some(row => row.sourceLatest === '未声明')">部分离线制品未注明是否为导出时的最新版。</span>
    </p>
    <div class="selection-bar">
      <span v-if="snapshots">已选 {{ snapshots }} 个 SFTP 文件变量将改读目标项目内置 SFTP。复用的变量保持不变。</span>
      <span aria-live="polite">原始 ZIP 整包送审。可核对资源中，已选 {{ picked.size }} 项，未选 {{ rows.length - picked.size }} 项。当前匹配 {{ filtered.length }} 项</span>
      <el-button link @click="select(filtered, true)">选择全部匹配项</el-button>
      <el-button link @click="picked = new Set()">清空勾选</el-button>
    </div>
    <div v-if="picked.size" class="selection-bar">
      <el-button v-if="connectionRows.length" type="primary" plain @click="configureCredentials(connectionRows)">
        配置目标环境凭据（{{ connectionRows.length }}）
      </el-button>
      <el-button v-if="pythonRows.length" type="primary" plain @click="pythonVisible = true">
        配置 Python 环境（{{ pythonRows.length }}）
      </el-button>
      <span>勾选项审批后处理</span>
      <el-button
        v-for="opt in [
          ['DRAFT', '草稿'],
          ['SUBMIT', '提交'],
          ['PUBLISH', '发布独立版'],
        ]"
        :key="opt[0]"
        link
        @click="
          rows
            .filter((r) => picked.has(r.rowId) && choices[r.rowId].action !== 'REUSE')
            .forEach((r) => setDelivery(r, opt[0]))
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
      <el-table-column width="44" align="center" fixed>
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
      <el-table-column label="资源归属" align="center">
        <el-table-column min-width="124">
          <template #header>
            <column-filter v-for="(label, key) in { projectName: '项目', projectCode: '编码' }" :key="key"
              :label="label" :choices="values(key)" v-model="filters[key]" />
          </template>
          <template #default="{ row }">
            <span class="cell-text" :title="row.projectName">{{ row.projectName }}</span>
            <span class="cell-note" :title="row.projectCode">{{ row.projectCode }}</span>
            <span v-if="row.member && row.member !== row.projectCode" class="cell-note" :title="row.member">来源 {{ row.member }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" min-width="104">
          <template #default="{ row }">
            <span class="cell-text" :title="row.typeLabel">{{ row.typeLabel }}</span>
            <span class="cell-note" :title="row.subtype">{{ row.builtin === '是' ? '内置 · ' : '' }}{{ row.subtype }}</span>
          </template>
        </el-table-column>
      </el-table-column>
      <el-table-column label="离线制品" align="center">
        <el-table-column min-width="152">
          <template #header>
            <column-filter v-for="(label, key) in { resourceCode: '编码', resourceName: '名称' }" :key="key"
              :label="label" :choices="values(key)" v-model="filters[key]" />
          </template>
          <template #default="{ row }">
            <strong class="cell-text" :title="row.resourceCode">{{ row.resourceCode || row.key }}</strong>
            <span class="cell-note" :title="row.resourceName">{{ row.resourceName || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column min-width="110">
          <template #header>
            <column-filter v-for="(label, key) in { sourceVersion: '版本', sourceLatest: '最新' }" :key="key"
              :label="label" :choices="values(key)" v-model="filters[key]" />
          </template>
          <template #default="{ row }">
            <span class="cell-text">{{ row.sourceVersion === '未声明' ? '未声明' : 'v' + row.sourceVersion }}</span>
            <span class="cell-note">{{ row.sourceLatest === '是' ? '最新版' : row.sourceLatest === '否' ? '指定版本' : '未声明' }}</span>
          </template>
        </el-table-column>
      </el-table-column>
      <el-table-column label="生产目标" align="center">
        <el-table-column label="目标资源" min-width="186">
          <template #header>
            <column-filter v-for="col in targetColumns" :key="col.key"
              :label="'目标' + col.label" :choices="values(col.key)" v-model="filters[col.key]" />
          </template>
          <template #default="{ row }">
            <template v-if="canMapTarget(row) && (choices[row.rowId].action !== 'CREATE' || actions(row).length === 1)">
              <transfer-target-picker
                :row="row"
                :target="targets[row.rowId]"
                @change="changeTarget(row, $event)"
              />
            </template>
            <div class="target-fields">
              <template v-for="col in targetColumns" :key="col.key">
                <el-input
                  v-if="editing(row, col.key)"
                  ref="editor"
                  v-model="buffer"
                  :aria-label="col.label"
                  @keydown.enter.stop="commit(row, col.key)"
                  @keydown.esc.stop="cancel"
                  @blur="commit(row, col.key)"
                />
                <button v-else type="button" class="cell-value"
                  :data-review-cell="row.rowId + '|' + col.key"
                  :disabled="choices[row.rowId].action === 'REUSE' || row.resourceType === 'PROJECT'"
                  :title="col.label + ' · ' + display(row, col.key)"
                  @dblclick="edit(row, col.key)" @keydown.enter.prevent="edit(row, col.key)">
                  {{ display(row, col.key) }}
                </button>
              </template>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="目标业务版本" min-width="166">
          <template #default="{ row }">
            <span v-if="draftTarget(row)">未首次发布</span>
            <template v-else-if="canMapTarget(row) && choices[row.rowId].targetId">
              <el-select
                :model-value="choices[row.rowId].targetVersion == null ? 'AUTO' : choices[row.rowId].expectedTargetSnapshot"
                :loading="targets[row.rowId].loading"
                :aria-label="row.resourceCode + ' 目标业务版本'"
                @visible-change="$event && loadVersions(row)"
                @change="selectVersion(row, $event)"
              >
                <el-option v-if="choices[row.rowId].action !== 'REUSE'" value="AUTO" label="自动匹配" />
                <el-option
                  v-if="!targets[row.rowId].versions.length && choices[row.rowId].targetVersion"
                  :value="choices[row.rowId].expectedTargetSnapshot"
                  :label="'v' + choices[row.rowId].targetVersion"
                />
                <el-option
                  v-for="version in targets[row.rowId].versions"
                  :key="version.snapshot"
                  :value="version.snapshot"
                  :disabled="!version.digest"
                  :label="'v' + version.version + ' · 修订 ' + version.revision + (version.latest ? ' · 当前生产' : '')"
                />
              </el-select>
              <span v-if="targets[row.rowId].error" class="target-error" role="alert">{{ targets[row.rowId].error }}</span>
              <div v-else-if="targets[row.rowId].current" class="version-note">
                <span class="cell-note" :title="'目标 ID ' + targets[row.rowId].id">当前生产 v{{ targets[row.rowId].current.version }}</span>
                <el-button v-if="targets[row.rowId].manual" link type="primary" size="small" @click="changeTarget(row, null)">恢复自动</el-button>
              </div>
            </template>
            <span v-else>{{ choices[row.rowId].targetId ? (row.baselineVersion ? 'v' + row.baselineVersion : '—') : '待新建' }}</span>
          </template>
        </el-table-column>
      </el-table-column>
      <el-table-column label="迁移安排" align="center">
      <el-table-column label="内容比较" min-width="102"
        ><template #header
          ><column-filter
            label="内容比较"
            :choices="values('comparison')"
            :model-value="filters.comparison"
            @update:model-value="filters.comparison = $event" /></template
        ><template #default="{ row }">
          <el-button link type="primary" @click="compare = row">{{ comparison(row) }}</el-button>
          <span v-if="row.associations?.length || row.versionAssociations?.length" class="cell-note">含关联</span>
        </template></el-table-column
      >
      <el-table-column label="迁移操作" min-width="144"
        ><template #header
          ><column-filter
            label="迁移操作"
            :choices="values('action')"
            :model-value="filters.action"
            @update:model-value="filters.action = $event" /></template
        ><template #default="{ row }">
          <el-select
            :model-value="choices[row.rowId].action"
            @change="changeAction(row, $event)"
            :aria-label="row.resourceCode + ' 迁移操作'"
            :disabled="actions(row).length === 1"
          >
            <el-option v-for="item in actions(row)" :key="item[0]" :value="item[0]" :label="item[1]" />
          </el-select> </template
      ></el-table-column>
      <el-table-column label="审批后处理" min-width="148"
        ><template #header
          ><column-filter
            label="审批后处理"
            :choices="values('delivery')"
            :model-value="filters.delivery"
            @update:model-value="filters.delivery = $event" /></template
        ><template #default="{ row }">
          <el-select
            v-if="choices[row.rowId].action !== 'REUSE' && !row.pythonDraftOnly && row.resourceType !== 'PROJECT'"
            :model-value="deliveryFor(row)"
            @change="setDelivery(row, $event)"
            :aria-label="row.resourceCode + ' 审批后处理'"
          >
            <el-option value="DRAFT" label="草稿" /><el-option value="SUBMIT" label="提交" /><el-option
              value="PUBLISH"
              label="发布独立版"
            />
          </el-select>
          <span v-else-if="row.pythonDraftOnly && choices[row.rowId].action !== 'REUSE'">草稿</span>
          <span v-else-if="choices[row.rowId].action === 'CREATE'">发布项目</span>
          <span v-else>复用现有内容</span>
          <el-button v-if="row.pythonEnvironment && choices[row.rowId].action !== 'REUSE' && picked.has(row.rowId)"
            link :type="selectedPython(row) ? 'primary' : 'warning'" :aria-label="row.resourceCode + ' Python 环境'" @click="pythonVisible = true">
            {{ selectedPython(row)?.id.slice(0, 12) || '待配置环境' }}
          </el-button>
          <el-button v-if="pendingDeliveries[row.rowId]" link type="warning" @click="configureCredentials([row])">待补填配置</el-button>
          <span v-else-if="choices[row.rowId].protectedEnvironment" class="cell-note">凭据已填写，送审前复核</span>
          <span v-else-if="needsCredentials(row)" class="cell-note" :title="row.credentialMissing.join('、')">缺少{{ row.credentialMissing.join('、') }}</span>
          <span v-if="!choices[row.rowId].targetId || draftTarget(row)" class="cell-note">首次发布自动最新</span>
          <span v-else-if="row.builtin === '是' || row.resourceType === 'PROJECT'" class="cell-note">保持现状</span>
          <span v-else-if="!canManageProduction(row.destinationProjectId)" class="cell-note">无切换权限</span>
          <el-checkbox v-else v-model="choices[row.rowId].latest"
            :aria-label="row.resourceCode + ' 验证后切换'"
            :disabled="choices[row.rowId].delivery !== 'PUBLISH' && choices[row.rowId].action !== 'REUSE'">验证后切换</el-checkbox>
        </template>
      </el-table-column>
      </el-table-column>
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
      <el-table-column prop="field" label="问题字段">
        <template #default="{ row }">{{ row.field === 'credentials' ? '目标环境凭据' : row.field === 'pythonEnvironmentVersionId' ? 'Python 环境' : row.field }}</template>
      </el-table-column><el-table-column
        prop="message"
        label="原因"
        min-width="200"
      />
      <el-table-column label="操作" width="112"
        ><template #default="{ row }"
          ><el-button v-if="row.field === 'credentials' && row.rowId" link type="primary" @click="repair(row)">重新配置</el-button>
          <el-button v-else-if="row.field === 'pythonEnvironmentVersionId' && pythonRows.length" link type="primary" @click="pythonVisible = true">配置环境</el-button>
          <el-button v-else-if="row.rowId" link @click="locate(row)">定位</el-button></template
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
        <span>自动比对 {{ impact.automatic }} 项</span>
        <span v-if="impact.switches">计划验证后切换 {{ impact.switches }} 项</span>
        <span>仅复用 {{ impact.reused }} 项</span>
        <span>计划发布 {{ impact.publish }} 项</span>
        <span v-if="impact.incomplete" role="alert">还有 {{ impact.incomplete }} 项配置待补齐</span>
      </div>
      <el-button :disabled="busy" @click="visible = false">返回</el-button>
      <el-button type="primary" :loading="busy" :disabled="!picked.size" @click="submit"
        >提交迁移审批（{{ picked.size }}）</el-button
      >
    </template>
    <el-dialog :model-value="!!compare" title="内容比较" append-to-body width="760px" @close="compare = null">
      <template v-if="compare">
        <div class="snapshot-pair">
          <section>
            <strong>离线制品 · {{ compare.resourceCode }}</strong>
            <span>业务版本 {{ compare.sourceVersion }} · 是否最新 {{ compare.sourceLatest }}</span>
            <span>快照 {{ compare.sourceSnapshotId || '未声明' }}</span>
            <code>{{ compare.sourceDigest || '未提供摘要' }}</code>
          </section>
          <section>
            <strong>生产目标 · {{ compareChoice.targetCode }}</strong>
            <span v-if="compareChoice.targetId">对照版本 {{ compareChoice.targetVersion ?? targets[compare.rowId].current?.version ?? '未声明' }} · ID {{ compareChoice.targetId }}</span>
            <span v-else>准备新建</span>
            <span>快照 {{ compareChoice.expectedTargetSnapshot || '—' }}</span>
            <code>{{ compareChoice.expectedTargetDigest || '未提供摘要' }}</code>
          </section>
        </div>
        <transfer-association-panel
          v-if="compare.associations?.length"
          :associations="compare.associations"
          :resource-bindings="choices[compare.rowId].resourceBindings"
          :field-bindings="choices[compare.rowId].fieldBindings"
          @update:resource-bindings="choices[compare.rowId].resourceBindings = $event"
          @update:field-bindings="choices[compare.rowId].fieldBindings = $event"
          @search="(item, original) => $emit('search', item, original || item)"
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
        <p v-if="!sameBaseline(compare)">已更换对照目标。送审前将按所选版本重新预检，内容不一致时无法仅复用。</p>
        <el-table v-else :data="compare.differences" empty-text="没有可见字段差异" max-height="360">
          <el-table-column prop="field" label="字段" /><el-table-column
            prop="source"
            label="离线制品"
            show-overflow-tooltip
          /><el-table-column prop="target" label="生产内容" show-overflow-tooltip />
        </el-table>
      </template>
    </el-dialog>
    <transfer-environment-dialog ref="credentials" @bind="bindCredentials" />
    <el-dialog v-model="pythonVisible" title="配置 Python 环境" append-to-body width="min(720px, 92vw)" :close-on-click-modal="false">
      <p class="review-intro">默认复用满足要求的已发布环境。新环境须先发布并重新预检，导入的 Python 模型仅生成草稿。</p>
      <div v-for="row in pythonRows" :key="row.rowId">
        <strong>{{ row.projectName }} · {{ row.resourceCode }} · {{ row.resourceName }}</strong>
        <transfer-python-setup v-model="pythonSelections[row.rowId]" :definition="row.pythonEnvironment" :busy="busy" @recheck="$emit('recheck-python')" />
      </div>
      <p v-if="busy" role="status">正在重新预检 Python 环境…</p>
      <p v-else-if="pythonError" role="alert" class="target-error">{{ pythonError }}</p>
      <template #footer><el-button :disabled="busy" @click="pythonVisible = false">返回核对表</el-button></template>
    </el-dialog>
  </el-dialog>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { defineComponent, h, resolveComponent } from 'vue'
import TransferEnvironmentDialog from './TransferEnvironmentDialog.vue'
import TransferPythonSetup from './TransferPythonSetup.vue'
import { pythonCandidates, pythonSelection } from './transferPython'
import TransferTargetPicker from './TransferTargetPicker.vue'
import { applyBaseline, applyTarget, canManageProduction, canMapTarget, initialChoice, publishedVersions, reviewActions, reviewTarget } from './transferTargets'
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
const targetColumns = [
  { key: 'targetCode', label: '编码' },
  { key: 'targetName', label: '名称' },
]
export default {
  name: 'TransferImportReview',
  components: { TransferEnvironmentDialog, TransferPythonSetup, ColumnFilter, TransferAssociationPanel, TransferVersionBindingRow, TransferTargetPicker },
  props: { busy: Boolean, activity: Object, pythonError: String },
  emits: ['submit', 'search', 'recheck-python'],
  data: () => ({
    visible: false,
    rows: [],
    choices: {},
    pendingDeliveries: {},
    credentialFieldsByRow: {},
    credentialEditing: [],
    pythonSelections: {},
    pythonVisible: false,
    targets: {},
    picked: new Set(),
    page: 1,
    size: DEFAULT_TABLE_PAGE_SIZE,
    filters: {},
    keyword: '',
    compare: null,
    activeCell: null,
    buffer: '',
    issues: [],
    targetColumns,
    mainFilters: [
      { key: 'scopeLabel', label: '项目范围' },
      { key: 'typeLabel', label: '内容类型' },
      { key: 'subtype', label: '细分类型' },
      { key: 'builtin', label: '是否内置' },
    ],
  }),
  computed: {
    compareChoice() { return this.compare && this.choices[this.compare.rowId] },
    connectionRows() {
      return this.rows.filter(row => this.picked.has(row.rowId) && row.credentialFields?.length)
    },
    pythonRows() {
      return this.rows.filter(row => row.pythonEnvironment && this.picked.has(row.rowId) && this.choices[row.rowId].action !== 'REUSE')
    },
    snapshots() {
      return this.rows.filter(row => row.sftpFile && this.picked.has(row.rowId) && this.choices[row.rowId].action !== 'REUSE').length
    },
    impact() {
      const result = { automatic: 0, switches: 0, reused: 0, publish: 0, incomplete: 0 }
      for (const id of this.picked) {
        const choice = this.choices[id]
        if (choice.action === 'REUSE') result.reused++
        else if ((this.pendingDeliveries[id] || choice.delivery) === 'PUBLISH') result.publish++
        if (this.pendingDeliveries[id]) result.incomplete++
        if (choice.action === 'NEW_VERSION') result.automatic++
        if (choice.latest && choice.targetId) result.switches++
      }
      result.incomplete += this.pythonRows.filter(row => !this.selectedPython(row)).length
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
    resetPythonSelections() {
      this.pythonSelections = {}
      this.pythonVisible = false
    },
    selectedPython(row) {
      const id = this.pythonSelections[row.rowId]?.id
      return pythonCandidates(row.pythonEnvironment).find(item => item.id === id)
    },
    clearFilters() {
      this.keyword = ''
      this.filters = {}
    },
    open(rows, keep = false) {
      const choices = {}, targets = {}, picked = new Set()
      for (const row of rows) {
        targets[row.rowId] = (keep && this.targets[row.rowId]) || reviewTarget(row)
        choices[row.rowId] = (keep && this.choices[row.rowId]) || initialChoice(row, targets[row.rowId])
        if (row.pythonEnvironment) {
          this.pythonSelections[row.rowId] = pythonSelection(row.pythonEnvironment, this.pythonSelections[row.rowId])
        }
        if (keep ? this.picked.has(row.rowId) : row.initiallySelected !== false) picked.add(row.rowId)
      }
      if (!keep) {
        this.pendingDeliveries = {}
        this.credentialFieldsByRow = {}
        this.pythonVisible = false
      }
      this.credentialEditing = []
      this.rows = rows
      this.choices = choices
      this.targets = targets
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
      if (k === 'comparison') return this.comparison(row)
      const val = k === 'delivery' ? this.deliveryFor(row) : this.choices[row.rowId]?.[k] ?? row[k]
      if (k === 'action') return this.actions(row).find((item) => item[0] === val)?.[1] || String(val)
      if (k === 'delivery') return { DRAFT: '草稿', SUBMIT: '提交', PUBLISH: '发布独立版' }[val] || String(val)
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
    canMapTarget,
    canManageProduction,
    actions(row) {
      return reviewActions(row, this.targets[row.rowId])
    },
    sameBaseline(row) {
      const choice = this.choices[row.rowId]
      return String(choice.targetId ?? '') === String(row.targetId ?? '')
        && String(choice.expectedTargetSnapshot ?? '') === String(row.targetSnapshotId ?? '')
    },
    draftTarget(row) {
      const choice = this.choices[row.rowId]
      return row.draftOnlyTarget && choice.targetId && String(choice.targetId) === String(row.targetId)
    },
    deliveryFor(row) {
      return this.pendingDeliveries[row.rowId] || this.choices[row.rowId].delivery
    },
    needsCredentials(row) {
      return !!row.credentialMissing?.length && !this.choices[row.rowId].protectedEnvironment && this.sameBaseline(row)
    },
    configureCredentials(rows, retry = false, message = '') {
      this.credentialEditing = rows
      this.$refs.credentials.open(rows.map(row => ({
        ...row,
        targetCode: this.choices[row.rowId].targetCode,
        configuredPaths: this.sameBaseline(row) ? row.configuredPaths : [],
        previous: this.choices[row.rowId].protectedEnvironment,
        filled: this.credentialFieldsByRow[row.rowId] || [],
      })), false, retry, message)
    },
    repair(issue) {
      const row = this.connectionRows.find(r => r.rowId === issue.rowId)
      if (row) this.configureCredentials([row], true, issue.message)
    },
    bindCredentials(tokens, fields = {}, retry = false) {
      const edited = this.credentialEditing.length ? this.credentialEditing : this.connectionRows
      for (const row of edited) {
        const id = row.rowId
        const choice = this.choices[id]
        const delivery = this.deliveryFor(row)
        if (tokens[id]) choice.protectedEnvironment = tokens[id]
        else delete choice.protectedEnvironment
        this.credentialFieldsByRow[id] = fields[id] || []
        this.setDelivery(row, delivery)
      }
      this.credentialEditing = []
      this.issues = this.issues.filter(issue => !edited.some(row => row.rowId === issue.rowId && issue.field === 'credentials'))
      if (retry) this.$nextTick(() => this.submit())
    },
    forgetCredentials(row) {
      delete this.credentialFieldsByRow[row.rowId]
      delete this.pendingDeliveries[row.rowId]
      delete this.choices[row.rowId].protectedEnvironment
    },
    comparison(row) {
      const choice = this.choices[row.rowId]
      if (choice.protectedEnvironment) return '待复核'
      if (row.reusedDraft && this.sameBaseline(row)) return '复用草稿'
      if (this.draftTarget(row)) return '新增草稿'
      if (!choice.targetId) return '待新建'
      if (this.sameBaseline(row)) return row.comparison || '待核对'
      return row.sourceDigest && row.sourceDigest === choice.expectedTargetDigest ? '摘要一致' : '待复核'
    },
    setDelivery(row, delivery) {
      const choice = this.choices[row.rowId]
      if (row.pythonDraftOnly || row.resourceType === 'PROJECT' || choice.action === 'REUSE') return
      if (delivery !== 'DRAFT' && this.needsCredentials(row)) {
        this.pendingDeliveries[row.rowId] = delivery
        choice.delivery = 'DRAFT'
      } else {
        delete this.pendingDeliveries[row.rowId]
        choice.delivery = delivery
      }
      if (choice.targetId && delivery !== 'PUBLISH') choice.latest = false
    },
    changeAction(row, action) {
      if (!this.actions(row).some(item => item[0] === action)) return
      const choice = this.choices[row.rowId]
      const target = this.targets[row.rowId]
      const delivery = this.deliveryFor(row)
      if (action !== choice.action) this.forgetCredentials(row)
      if (action === 'CREATE' || choice.action === 'CREATE') applyTarget(row, choice, target, action)
      else {
        choice.action = action
        choice.latest = false
        if (action === 'REUSE') {
          choice.targetCode = target.code
          choice.targetName = target.name
          if (!choice.targetVersion) applyBaseline(choice, target, target.current)
        }
      }
      if (row.credentialFields?.length) this.setDelivery(row, delivery)
    },
    async changeTarget(row, candidate) {
      if (!canMapTarget(row)) return
      const delivery = this.deliveryFor(row)
      this.forgetCredentials(row)
      const target = reviewTarget(row, candidate)
      this.targets[row.rowId] = target
      applyTarget(row, this.choices[row.rowId], target, this.actions(row)[0][0])
      if (row.credentialFields?.length) this.setDelivery(row, delivery)
      if (candidate) await this.loadVersions(row)
    },
    async loadVersions(row) {
      const target = this.targets[row.rowId]
      if (target.loading || !target.id || target.versions.length) return
      target.loading = true
      target.error = ''
      try {
        await publishedVersions(row.resourceType, target)
        // 同资源的不同来源行可选择不同版本。换目标、换包后忽略原请求。
        if (this.targets[row.rowId] !== target) return
        const choice = this.choices[row.rowId]
        if (choice.action !== 'CREATE' && !choice.targetVersion)
          applyBaseline(choice, target, choice.action === 'REUSE' ? target.current : null)
      } catch (error) {
        target.error = error.message || '读取版本失败，请重新展开重试'
      } finally {
        target.loading = false
      }
    },
    selectVersion(row, snapshot) {
      const target = this.targets[row.rowId]
      const choice = this.choices[row.rowId]
      if (target.loading || choice.action === 'CREATE') return
      const version = target.versions.find(item => item.snapshot === snapshot)
      if (!version?.digest && !(snapshot === 'AUTO' && choice.action === 'NEW_VERSION')) return
      const delivery = this.deliveryFor(row)
      this.forgetCredentials(row)
      applyBaseline(choice, target, version)
      if (row.credentialFields?.length) this.setDelivery(row, delivery)
      choice.latest = false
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
      this.choices[row.rowId][k] = this.buffer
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
        const labels = { targetId: '目标资源', targetVersion: '目标业务版本', action: '迁移操作', delivery: '审批后处理', latest: '验证后切换' }
        if (['targetCode', 'targetName'].includes(issue.field) && this.choices[row.rowId].action !== 'REUSE')
          this.edit(row, issue.field)
        else if (labels[issue.field]) {
          const control = this.$refs.table?.$el?.querySelectorAll('[aria-label="' + CSS.escape(row.resourceCode + ' ' + labels[issue.field]) + '"]')
          const selected = [...(control || [])].find(el => el.closest('tr')?.querySelector('[data-review-cell="' + CSS.escape(row.rowId + '|targetCode') + '"]'))
          if (selected) selected.focus()
          else this.compare = row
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
      const rows = []
      const switches = new Set()
      for (const row of this.rows) {
        if (!this.picked.has(row.rowId)) continue
        const choice = this.choices[row.rowId]
        const target = this.targets[row.rowId]
        const issue = (field, message) => this.issues.push({
          rowId: row.rowId, member: row.member, code: row.resourceCode, version: choice.targetVersion, field, message,
        })
        if (this.pendingDeliveries[row.rowId] || (choice.action !== 'REUSE' && choice.delivery !== 'DRAFT' && this.needsCredentials(row)))
          issue('credentials', '缺少' + row.credentialMissing.join('、') + '，请补填目标环境配置后重新提交')
        else if (!this.actions(row).some(item => item[0] === choice.action)) issue('action', '请选择有效的迁移操作')
        else if (canMapTarget(row) && choice.targetId) {
          const id = row.resourceType + ':' + choice.targetId
          if (choice.latest && switches.has(id)) issue('latest', '同一资源只能选择一个待切换版本')
          if (choice.latest) switches.add(id)
          if (choice.latest && ((choice.delivery !== 'PUBLISH' && choice.action !== 'REUSE') || !canManageProduction(row.destinationProjectId)))
            issue('latest', '请选择有权限的独立发布版本，再登记生产切换意向')
          else if (target.loading) issue('targetVersion', '正在读取目标版本，请稍后重试')
          else if (!this.draftTarget(row) && (target.error || !choice.expectedTargetSnapshot || !choice.expectedTargetDigest))
            issue('targetVersion', target.error || '请展开目标业务版本，核对生产快照')
          else if (choice.action === 'REUSE' && !choice.targetVersion) issue('targetVersion', '请指定要复用的版本')
        }
        const decision = { ...choice }
        if (row.pythonEnvironment && choice.action !== 'REUSE') {
          const selected = this.selectedPython(row)
          if (!selected) issue('pythonEnvironmentVersionId', '请选择已发布的 Python 环境，或完成新环境发布后重新预检')
          else decision.pythonEnvironmentVersionId = selected.id
        }
        rows.push(decision)
      }
      if (!this.issues.length) this.$emit('submit', rows)
      else if (this.issues.every(issue => issue.field === 'credentials')) {
        const missing = new Set(this.issues.map(issue => issue.rowId))
        this.configureCredentials(this.connectionRows.filter(row => missing.has(row.rowId)), true,
          (missing.size === 1 ? this.issues[0].message : '发布前需要补齐 ' + missing.size + ' 项连接配置') +
            '。当前方案尚未送审，也未创建草稿。')
      }
    },
  },
}
</script>
<style scoped>
.review-body { min-width: 0; }
.review-intro { margin: 12px 0; line-height: 1.6; color: var(--el-text-color-regular); }
.cell-text, .cell-note { display: block; overflow: hidden; text-overflow: ellipsis; }
.target-fields { display: flex; gap: 6px; align-items: center; }
.target-fields > * { min-width: 0; flex: 1; }
.target-fields .cell-value { font-size: 12px; color: var(--el-text-color-secondary); cursor: text; }
.target-fields .cell-value:disabled { cursor: default; }
.target-fields .cell-value:enabled:hover { color: var(--el-color-primary); text-decoration: underline; }
.version-note { display: flex; gap: 4px; align-items: center; flex-wrap: wrap; }
.review-table :deep(.el-checkbox) { display: flex; height: 24px; }
.review-table :deep(.el-checkbox__label) { font-size: 12px; }
.cell-note, .target-error { display: block; font-size: 12px; line-height: 1.5; color: var(--el-text-color-secondary); }
.target-error { white-space: normal; color: var(--el-color-danger); }
.snapshot-pair { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(280px, 100%), 1fr)); gap: 16px; margin-bottom: 16px; }
.snapshot-pair section { display: grid; gap: 8px; padding: 12px; border: 1px solid var(--el-border-color); border-radius: 8px; overflow-wrap: anywhere; }
.snapshot-pair code { color: var(--el-text-color-secondary); }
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
  padding: 0 8px;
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
