<template>
  <div class="uiue-list-page management-list-page">
    <page-help v-if="activeTab !== 'objects' && activeTab !== 'mock'" tabs>
      <dismissible-guidance class="variable-intro" guide-id="variable.intro" label="变量管理提示">
        变量在规则设计时使用，<router-link to="/test">规则测试</router-link>中可加载项目变量作为入参。支持从 Java 实体类、JSON、建表 DDL 批量导入。
      </dismissible-guidance>
      <dismissible-guidance v-if="activeTab === 'validations'" guide-id="variable.validation-draft" label="字段校验审批说明">
        字段校验保存为草稿，发布审批通过后才能引用。新增草稿无下游引用可直接删除，待审批时须先驳回。
      </dismissible-guidance>
      <guidance-group
        guide-id="variable.steps"
        label="变量配置步骤"
        data-testid="variable-config-layers"
        :items="[
          { key: 'fields', label: '基础字段', detail: '编码、名称、脚本名和类型' },
          { key: 'source', label: '取值来源', detail: '输入、接口、数据库、名单或计算' },
          { key: 'validation', label: '按需验证', detail: '可用样例核对结果，也可直接保存送审' },
        ]"
      />
    </page-help>

    <!-- Tabs -->
    <el-tabs
      v-model="activeTab"
      class="var-tabs management-table-region"
      @tab-click="onTabClick"
    >
      <!-- Tab 1: Variable List -->
      <el-tab-pane label="变量列表" v-if="canViewFieldTab('list')" name="list" class="management-table-region">
        <div class="tab-filter-row" @keyup.enter="handleQuery">
          <div class="tab-filter-fields">
          <el-select
            v-model="qp.scope"
            clearable
            filterable
            placeholder="作用范围"
            size="small"
            style="width: 100px"
            @change="handleQuery"
          >
            <el-option label="全局" value="GLOBAL" />
            <el-option label="项目级" value="PROJECT" />
          </el-select>
          <project-filter-select
            v-model:value="qp.projectCode"
            field="projectCode"
            placeholder="项目编码"
            size="small"
            style="width: 110px"
          />
          <project-filter-select
            v-model:value="qp.projectName"
            field="projectName"
            placeholder="项目名称"
            size="small"
            style="width: 130px"
          />
          <el-select
            v-model="qp.varSource"
            clearable
            filterable
            placeholder="来源"
            size="small"
            style="width: 100px"
            @change="handleQuery"
          >
            <el-option label="输入参数" value="INPUT" />
            <el-option label="数据库查询" value="DB" />
            <el-option label="SFTP 文件" value="SFTP" />
            <el-option label="接口调用" value="API" />
            <el-option label="名单查询" value="LIST" />
            <el-option label="计算得出" value="COMPUTED" />
            <el-option label="引擎内部字段" value="ENGINE" />
            <el-option label="衍生变量" value="DERIVED" />
            <el-option label="常量" value="CONSTANT" />
          </el-select>
          <el-select
            popper-class="filter-select-options"
            v-model="qp.varType"
            clearable
            filterable
            placeholder="数据类型"
            size="small"
            style="width: 100px"
            @change="handleQuery"
          >
            <el-option
              v-for="opt in varTypeFilterOptions"
              :key="opt.value"
              :label="opt.label"
              :title="opt.label"
              :value="opt.value"
            />
          </el-select>
          <remote-filter-select
            v-model:value="qp.varCode"
            :fetch-options="fetchVarCodeOptions"
            option-label-key="varCode"
            option-value-key="varCode"
            allow-free-input
            placeholder="变量编码"
            size="small"
            style="width: 120px"
          />
          <remote-filter-select
            v-model:value="qp.varLabel"
            :fetch-options="fetchVarLabelOptions"
            option-label-key="varLabel"
            option-value-key="varLabel"
            allow-free-input
            placeholder="变量名称"
            size="small"
            style="width: 120px"
          />
          <el-button type="primary" @click="handleQuery">查询</el-button>
          <el-button @click="resetQuery">重置</el-button>
          </div>
          <variable-toolbar-actions
            :primary-create-label="primaryCreateLabel"
            :create-permission="fieldTabs[activeTab] + ':create'"
            :column-settings-columns="variableColumns"
            :column-settings-model-value="variableColumnOrder"
            @import="handleImportCmd"
            @create="handlePrimaryCreate"
            @update:column-settings-model-value="variableColumnOrder = $event"
          />
        </div>

        <!-- 1. 普通变量（系统新增） -->
        <div class="var-list-section management-table-region">
          <el-alert v-if="variableListError || variableListRetrying" :closable="false" show-icon
            :type="variableListError ? 'error' : 'info'"
            :title="variableListError || '变量列表查询超时，正在重试…'">
            <el-button v-if="variableListError" link type="primary" @click="loadData(retryVariableAppend)">重新加载</el-button>
          </el-alert>
          <lazy-field-table class="management-table" show-overflow-tooltip row-key="id"
            :data="standaloneVars"
            :more="Boolean(nextVariablePage) && !loading && !variableListError"
            @load-more="loadData(true)"
            :empty-text="variableListError || variableListRetrying ? ' ' : loading ? '正在加载变量…' : '暂无字段，可点击「新建字段」或「批量导入」添加'"
            border
            size="small"
            :aria-busy="loading"
            style="width: 100%"
          >
            <el-table-column v-if="isVariableColumnVisible('scope')" label="作用范围" width="90" align="center">
              <template v-slot="{ row }">
                <el-tag
                  :class="
                    row.scope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'
                  "
                  size="small"
                  >{{ scopeTagLabel(row.scope) }}</el-tag
                >
              </template>
            </el-table-column>
            <el-table-column v-if="isVariableColumnVisible('projectName')"
              label="项目名称"
              min-width="120"
              show-overflow-tooltip
            >
              <template v-slot="{ row }">{{
                row.projectName || (row.scope === 'GLOBAL' ? '—' : '—')
              }}</template>
            </el-table-column>
            <el-table-column v-if="isVariableColumnVisible('varCode')"
              prop="varCode"
              label="变量编码"
              min-width="130"
              show-overflow-tooltip
            />
            <el-table-column v-if="isVariableColumnVisible('varLabel')"
              prop="varLabel"
              label="变量名称"
              min-width="120"
              show-overflow-tooltip
            />
            <el-table-column v-if="isVariableColumnVisible('scriptName')" label="脚本名称" min-width="130">
              <template v-slot="{ row }">
                <code class="script-name-code">{{
                  row.scriptName || '—'
                }}</code>
              </template>
            </el-table-column>
            <el-table-column
              v-if="isVariableColumnVisible('varType')"
              prop="varType"
              label="类型"
              min-width="80"
              align="center"
            >
              <template v-slot="{ row }"
                ><el-tag size="small" :type="typeTagColor(row.varType)">{{
                  typeLabel(row.varType)
                }}</el-tag></template
              >
            </el-table-column>
            <el-table-column
              v-if="isVariableColumnVisible('varSource')"
              prop="varSource"
              label="来源"
              min-width="80"
              align="center"
            >
              <template v-slot="{ row }">
                <el-tag size="small" :type="sourceTagColor(row.varSource)">{{
                  sourceLabel(row.varSource)
                }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column
              prop="defaultValue"
              v-if="isVariableColumnVisible('defaultValue')"
              label="默认值"
              min-width="90"
              show-overflow-tooltip
            />
            <el-table-column
              prop="valueRange"
              v-if="isVariableColumnVisible('valueRange')"
              label="取值范围"
              min-width="120"
              show-overflow-tooltip
            />
            <el-table-column prop="updateTime" label="更新时间" min-width="165" align="center">
              <template #default="{ row }">{{ formatUpdateTime(row.updateTime) }}</template>
            </el-table-column>
            <el-table-column
              label="状态"
              width="160"
              align="center"
              fixed="right"
            >
              <template v-slot="{ row }">
                <governance-resource-status resource-type="VARIABLE" :resource-id="row.id" :status="row.status"><el-tag
                  :type="row.status === 1 ? 'success' : 'info'"
                  size="small"
                  >{{ row.status === 1 ? '启用' : '停用' }}</el-tag
                ></governance-resource-status>
              </template>
            </el-table-column>
            <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情', '编辑', '测试', '版本', '发布', '枚举', '删除'])" align="center" fixed="right">
              <template v-slot="{ row }">
                <el-tag v-if="row.systemConstant" size="small" type="info">{{ row.varSource === 'ENGINE' ? '引擎内部字段' : '系统常量' }} · 只读</el-tag>
                <template v-else>
                <el-button
                  v-if="isTestableSource(row)"
                  link
                  data-action="detail"
                  size="small"
                  type="primary"
                  @click="handleViewSourceDetail(row)"
                  >详情</el-button
                >
                <el-button
                  v-permission="resourcePermission('variable', row, 'edit')"
                  link
                  data-action="edit"
                  size="small"
                  type="warning"
                  @click="editWorkspace('VARIABLE', row, handleEdit, loadCurrentVariable)"
                  >编辑</el-button
                >
                <el-button v-permission="resourcePermission('variable', row, 'edit')"
                  v-if="isTestableSource(row)"
                  link
                  data-action="execute"
                  size="small"
                  type="success"
                  @click="handleTestVariable(row)"
                  >测试</el-button
                >
                <governance-publish-action resource-type="VARIABLE" :resource-id="row.id" :owner="row" />
                <el-button
                  v-if="row.varType === 'ENUM'"
                  v-permission="resourcePermission('variable', row, 'edit')"
                  link
                  data-action="configure"
                  size="small"
                  type="primary"
                  @click="handleVariableRowCommand('options', row)"
                  >枚举</el-button
                >
                <el-button
                  v-permission="resourcePermission('variable', row, 'delete')"
                  link
                  data-action="delete"
                  size="small"
                  type="danger"
                  class="btn-delete"
                  @click="handleVariableRowCommand('delete', row)"
                  >删除</el-button
                >
                </template>
              </template>
            </el-table-column>
          </lazy-field-table>
          <el-pagination
            v-if="lastVariableQuery"
            style="margin-top: 12px; text-align: right"
            :current-page="qp.pageNum"
            :page-size="qp.pageSize"
            :total="standaloneTotal"
            layout="total,sizes,prev,pager,next"
            :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
            @current-change="
              (p) => {
                qp.pageNum = p
                loadData()
              }
            "
            @size-change="
              (s) => {
                qp.pageSize = s
                qp.pageNum = 1
                loadData()
              }
            "
          />
        </div>

      </el-tab-pane>

      <!-- Tab 2: Data Objects -->
      <el-tab-pane label="数据对象" v-if="canViewFieldTab('objects')" lazy name="objects" class="management-table-region">
        <div class="tab-filter-row" @keyup.enter="onObjFilterChange">
          <div class="tab-filter-fields">
          <el-select
            v-model="objQp.scope"
            clearable
            filterable
            placeholder="作用范围"
            size="small"
            style="width: 100px"
            @change="onObjFilterChange"
          >
            <el-option label="全局" value="GLOBAL" />
            <el-option label="项目级" value="PROJECT" />
          </el-select>
          <project-filter-select
            v-model:value="objQp.projectCode"
            field="projectCode"
            placeholder="项目编码"
            size="small"
            style="width: 110px"
          />
          <project-filter-select
            v-model:value="objQp.projectName"
            field="projectName"
            placeholder="项目名称"
            size="small"
            style="width: 130px"
          />
          <el-select
            v-model="objQp.sourceType"
            clearable
            filterable
            placeholder="来源"
            size="small"
            style="width: 100px"
            @change="onObjFilterChange"
          >
            <el-option label="Java 实体" value="JAVA" />
            <el-option label="JSON" value="JSON" />
            <el-option label="DDL" value="DDL" />
            <el-option label="API 外数" value="API" />
            <el-option label="数据库查询" value="DB" />
            <el-option label="手动" value="MANUAL" />
          </el-select>
          <remote-filter-select
            v-model:value="objQp.objectCode"
            :fetch-options="fetchObjectCodeOptions"
            option-label-key="objectCode"
            option-value-key="objectCode"
            allow-free-input
            placeholder="对象名称"
            size="small"
            style="width: 130px"
          />
          <el-button type="primary" @click="onObjFilterChange">查询</el-button>
          <el-button @click="resetObjQuery">重置</el-button>
          </div>
          <variable-toolbar-actions
            :primary-create-label="primaryCreateLabel"
            :create-permission="fieldTabs[activeTab] + ':create'"
            column-settings-storage-key="tianshu:table-columns:data-object-list"
            :column-settings-columns="objectColumns"
            :column-settings-model-value="objectColumnOrder"
            @import="handleImportCmd"
            @create="handlePrimaryCreate"
            @update:column-settings-model-value="objectColumnOrder = $event"
          />
        </div>
        <div
          v-if="filteredObjectTree.length === 0 && !objLoading"
          class="tab-empty"
        >
          暂无数据对象
        </div>
        <div class="management-table-region" v-else :aria-busy="objLoading">
          <lazy-field-table ref="objectTable" class="management-table data-object-table" data-testid="data-object-table"
            :data="objectTableRows" sticky-parents row-key="key" border size="small" show-overflow-tooltip
            :span-method="objectTableSpan" @row-click="handleObjectRowClick" @row-hover="hoveredObjectGuides = $event?.guides ?? []"
          >
            <el-table-column v-for="column in visibleObjectColumns" :key="column.key"
              :column-key="column.key" :label="column.label" :min-width="column.minWidth" :width="column.width"
              :align="column.align || 'left'"
            >
              <template #default="{ row: item }">
                <el-pagination v-if="item.pager" size="small"
                  :aria-label="item.node.object.objectCode + '的字段分页'"
                  :current-page="objectFieldPage(item.node)" :page-size="objectFieldPageSize"
                  :total="objectFieldRootTotal(item.node)" layout="total,prev,pager,next"
                  @current-change="handleObjectFieldPageChange(item.node, $event)"
                />
                <div v-else-if="column.key === 'objectCode'" class="object-tree-cell"
                  :class="{ 'is-object': !item.field }" :style="{ '--tree-depth': item.depth }">
                  <span class="object-tree-guides" aria-hidden="true">
                    <i v-for="guide in item.guides" :key="guide" class="object-tree-guide"
                      :class="{ 'is-active': guide === hoveredObjectGuides.at(-1) || guide === hoveredObjectGuides.at(-2) }"
                    ></i>
                  </span>
                  <button v-if="item.expandable" type="button" class="object-field-toggle"
                    :aria-expanded="item.expanded" :aria-label="'展开或收起 ' + item.code"
                    @click.stop="toggleObjectTableRow(item)"
                  ></button>
                  <span v-else class="object-tree-leaf" aria-hidden="true"></span>
                  <code class="script-name-code" :title="item.code">{{ item.code }}</code>
                </div>
                <template v-else-if="column.key === 'objectLabel'">{{ item.field ? item.field.varLabel : item.node.object.objectLabel }}</template>
                <code v-else-if="column.key === 'scriptName'" class="script-name-code">{{ item.scriptName }}</code>
                <el-tag v-else-if="column.key === 'scope' && !item.field" size="small"
                  :class="item.node.object.scope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'"
                >{{ scopeTagLabel(item.node.object.scope) }}</el-tag>
                <template v-else-if="column.key === 'projectName' && !item.field">{{ item.node.object.projectName || getProjectName(item.node.object.projectId) || '—' }}</template>
                <template v-else-if="column.key === 'objectType'">
                  <el-tag v-if="item.field" size="small" :type="typeTagColor(item.field.varType)">{{ typeLabel(item.field.varType) }}</el-tag>
                  <span v-else>{{ objTypeLabel(item.node.object.objectType) }}</span>
                </template>
                <template v-else-if="column.key === 'source'">
                  <template v-if="item.field">
                    <span v-if="item.field.refVariableId || item.field.refObjectId || item.field.refObjectCode"
                      class="reference-variable-cell" title="字段引用">
                      <strong>{{ objectFieldReferenceLabel(item.field) }}</strong>
                      <code>{{ objectFieldReferenceScriptName(item.field) }}</code>
                    </span>
                  </template>
                  <el-tag v-else-if="item.node.object.sourceType" size="small" type="info">{{ item.node.object.sourceType }}</el-tag>
                </template>
                <template v-else-if="column.key === 'fieldCount'">{{ item.field ? item.field.children?.length : objectFieldTotal(item.node) }}</template>
                <template v-else-if="column.key === 'updateTime' && (!item.field || item.field.updateTime)">{{ formatUpdateTime((item.field || item.node.object).updateTime) }}</template>
                <governance-resource-status v-else-if="column.key === 'status' && !item.field"
                  resource-type="DATA_OBJECT" :resource-id="item.node.object.id" :status="item.node.object.status" />
              </template>
            </el-table-column>
            <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['编辑', '版本', '发布', '添加字段', '删除'])" align="center" fixed="right">
              <template #default="{ row: { node, field: row, pager } }">
                <span v-if="!pager" :key="row?.id ?? node.object.id">
                  <el-button
                    v-permission="resourcePermission('object', node.object, 'edit')"
                    link data-action="edit" size="small" :icon="ElIconEdit"
                    @click.stop="row ? editObjectFieldWorkspace(row, node) : editWorkspace('DATA_OBJECT', node.object, handleEditObject, loadCurrentObject)"
                  >编辑</el-button>
                  <el-button v-if="row?.varType === 'ENUM'"
                    v-permission="resourcePermission('object', node.object, 'edit')"
                    link data-action="configure" size="small" @click.stop="handleOptions(row, true)"
                  >选项</el-button>
                  <governance-publish-action v-if="!row" resource-type="DATA_OBJECT" :resource-id="node.object.id" :owner="node.object" />
                  <el-button v-if="!row"
                    v-permission="resourcePermission('object', node.object, 'edit')"
                    link data-action="add" size="small" :icon="ElIconPlus" @click.stop="handleAddObjectField(node)"
                  >添加字段</el-button>
                  <el-button
                    v-permission="resourcePermission('object', node.object, row ? 'edit' : 'delete')"
                    link data-action="delete" size="small" :icon="ElIconDelete" class="btn-delete" aria-label="删除"
                    @click.stop="row ? handleDeleteObjectField(row) : handleDeleteObject(node.object)"
                  />
                </span>
              </template>
            </el-table-column>
          </lazy-field-table>
          <el-pagination
            style="margin-top: 12px; text-align: right"
            :current-page="objPageNum"
            :page-size="objPageSize"
            :total="filteredObjectTree.length"
            layout="total,prev,pager,next"
            @current-change="handleObjPageChange"
          />
        </div>
      </el-tab-pane>

      <!-- Tab 3: 常量列表（与变量列表相同分页模型，必须有默认值） -->
      <el-tab-pane label="常量列表" v-if="canViewFieldTab('constants')" lazy name="constants" class="management-table-region">
        <div class="tab-filter-row" @keyup.enter="handleConstQuery">
          <div class="tab-filter-fields">
          <el-select
            v-model="constQp.scope"
            clearable
            filterable
            placeholder="作用范围"
            size="small"
            style="width: 100px"
            @change="handleConstQuery"
          >
            <el-option label="全局" value="GLOBAL" />
            <el-option label="项目级" value="PROJECT" />
          </el-select>
          <project-filter-select
            v-model:value="constQp.projectCode"
            field="projectCode"
            placeholder="项目编码"
            size="small"
            style="width: 110px"
          />
          <project-filter-select
            v-model:value="constQp.projectName"
            field="projectName"
            placeholder="项目名称"
            size="small"
            style="width: 130px"
          />
          <el-select
            popper-class="filter-select-options"
            v-model="constQp.varType"
            clearable
            filterable
            placeholder="数据类型"
            size="small"
            style="width: 100px"
            @change="handleConstQuery"
          >
            <el-option
              v-for="opt in varTypeFilterOptions"
              :key="opt.value"
              :label="opt.label"
              :title="opt.label"
              :value="opt.value"
            />
          </el-select>
          <remote-filter-select
            v-model:value="constQp.varCode"
            :fetch-options="fetchConstCodeOptions"
            option-label-key="varCode"
            option-value-key="varCode"
            allow-free-input
            placeholder="常量编码"
            size="small"
            style="width: 120px"
          />
          <remote-filter-select
            v-model:value="constQp.varLabel"
            :fetch-options="fetchConstLabelOptions"
            option-label-key="varLabel"
            option-value-key="varLabel"
            allow-free-input
            placeholder="常量名称"
            size="small"
            style="width: 120px"
          />
          <el-button type="primary" @click="handleConstQuery">查询</el-button>
          <el-button @click="resetConstQuery">重置</el-button>
          </div>
          <variable-toolbar-actions
            :primary-create-label="primaryCreateLabel"
            :create-permission="fieldTabs[activeTab] + ':create'"
            :column-settings-columns="constantColumns"
            :column-settings-model-value="constantColumnOrder"
            @import="handleImportCmd"
            @create="handlePrimaryCreate"
            @update:column-settings-model-value="constantColumnOrder = $event"
          />
        </div>
        <lazy-field-table row-key="id" class="management-table" show-overflow-tooltip
          :aria-busy="constLoading"
          :data="constantRows"
          border
          size="small"
          style="width: 100%"
          empty-text="暂无可用常量"
        >
          <el-table-column label="作用范围" width="90" align="center">
            <template v-slot="{ row }">
              <el-tag
                :class="
                  row.scope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'
                "
                size="small"
                >{{ row.scope === 'GLOBAL' ? '全局' : '项目级' }}</el-tag
              >
            </template>
          </el-table-column>
          <el-table-column
            label="项目名称"
            min-width="120"
            show-overflow-tooltip
          >
            <template v-slot="{ row }">{{
              getProjectName(row.projectId) ||
              (row.scope === 'GLOBAL' ? '—' : '—')
            }}</template>
          </el-table-column>
          <el-table-column
            prop="varCode"
            label="常量编码"
            min-width="130"
            show-overflow-tooltip
          />
          <el-table-column
            prop="varLabel"
            label="常量名称"
            min-width="120"
            show-overflow-tooltip
          />
          <el-table-column label="脚本名称" min-width="130">
            <template v-slot="{ row }"
              ><code>{{ row.scriptName || row.varCode }}</code></template
            >
          </el-table-column>
          <el-table-column
            prop="varType"
            label="类型"
            min-width="80"
            align="center"
          >
            <template v-slot="{ row }"
              ><el-tag size="small" :type="typeTagColor(row.varType)">{{
                typeLabel(row.varType)
              }}</el-tag></template
            >
          </el-table-column>
          <el-table-column label="常量值（默认）" min-width="160">
            <template v-slot="{ row }"
              ><code>{{
                formatConstantValue(row.defaultValue, row.varType)
              }}</code></template
            >
          </el-table-column>
          <el-table-column label="更新时间" width="165" align="center" fixed="right">
            <template v-slot="{ row }">{{
              formatUpdateTime(row.updateTime)
            }}</template>
          </el-table-column>
          <el-table-column
            prop="status"
            label="状态"
            min-width="160"
            align="center"
          >
            <template v-slot="{ row }"
              ><governance-resource-status resource-type="VARIABLE" :resource-id="row.id" :status="row.status"><el-tag
                :type="row.status === 1 ? 'success' : 'info'"
                size="small"
                >{{ row.status === 1 ? '启用' : '停用' }}</el-tag
              ></governance-resource-status></template
            >
          </el-table-column>
          <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['编辑', '版本', '发布', '删除'])" align="center" fixed="right">
            <template v-slot="{ row }">
              <el-tag v-if="row.systemConstant" size="small" type="info">{{ row.varSource === 'ENGINE' ? '引擎内部字段' : '系统常量' }} · 只读</el-tag>
              <template v-else>
              <el-button
                v-permission="resourcePermission('variable', row, 'edit')"
                link
                data-action="edit"
                size="small"
                type="warning"
                @click="editWorkspace('VARIABLE', row, handleEdit, loadCurrentVariable)"
                >编辑</el-button
              >
              <governance-publish-action resource-type="VARIABLE" :resource-id="row.id" :owner="row" />
              <el-button
                v-permission="resourcePermission('variable', row, 'delete')"
                link
                data-action="delete"
                size="small"
                type="danger"
                class="btn-delete"
                @click="handleDelete(row)"
                >删除</el-button
              >
              </template>
            </template>
          </el-table-column>
        </lazy-field-table>
        <el-pagination
          style="margin-top: 12px; text-align: right"
          :current-page="constQp.pageNum"
          :page-size="constQp.pageSize"
          :total="constantTotal"
          layout="total,sizes,prev,pager,next"
          :page-sizes="[10, 20, 30, 50, 100]"
          @current-change="
            (p) => {
              constQp.pageNum = p
              loadConstants()
            }
          "
          @size-change="
            (s) => {
              constQp.pageSize = s
              constQp.pageNum = 1
              loadConstants()
            }
          "
        />
      </el-tab-pane>

      <el-tab-pane label="字段校验" v-if="canViewFieldTab('validations')" lazy name="validations" class="management-table-region">
        <div class="tab-filter-row" @keyup.enter="handleFieldValidationQuery">
          <div class="tab-filter-fields">
          <el-select
            v-model="validationQp.scope"
            clearable
            placeholder="作用范围"
            size="small"
            style="width: 100px"
            @change="handleFieldValidationQuery"
          >
            <el-option label="全局" value="GLOBAL" />
            <el-option label="项目级" value="PROJECT" />
          </el-select>
          <project-resource-select
            v-model="validationQp.projectId"
            clearable
            filterable
            placeholder="所属项目"
            size="small"
            style="width: 150px"
            @change="handleFieldValidationQuery"
           :projects="projects" />
          <el-select
            popper-class="filter-select-options"
            v-model="validationQp.validationType"
            clearable
            placeholder="校验类型"
            size="small"
            style="width: 130px"
            @change="handleFieldValidationQuery"
          >
            <el-option
              v-for="item in fieldValidationTypes"
              :key="item.value"
              :label="item.label"
              :title="item.label"
              :value="item.value"
            />
          </el-select>
          <remote-filter-select
            v-model:value="validationQp.keyword"
            :fetch-options="fetchValidationOptions"
            :option-fields="['validationCode', 'validationName']"
            allow-free-input
            placeholder="编码或名称"
            size="small"
            style="width: 180px"
          />
          <el-button type="primary" @click="handleFieldValidationQuery"
            >查询</el-button
          >
          <el-button @click="resetFieldValidationQuery">重置</el-button>
          </div>
          <variable-toolbar-actions
            :primary-create-label="primaryCreateLabel"
            :create-permission="fieldTabs[activeTab] + ':create'"
            :show-batch-actions="false"
            :column-settings-columns="validationColumns"
            :column-settings-model-value="validationColumnOrder"
            @create="handlePrimaryCreate"
            @update:column-settings-model-value="validationColumnOrder = $event"
          />
        </div>
        <lazy-field-table row-key="id" class="management-table" show-overflow-tooltip
          :aria-busy="validationLoading"
          :data="validationRows"
          border
          size="small"
          style="width: 100%"
          empty-text="暂无字段校验规则"
        >
          <el-table-column label="作用范围" width="90" align="center">
            <template v-slot="{ row }"
              ><el-tag
                :class="
                  row.scope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'
                "
                size="small"
                >{{ scopeTagLabel(row.scope) }}</el-tag
              ></template
            >
          </el-table-column>
          <el-table-column
            label="项目名称"
            min-width="120"
            show-overflow-tooltip
          >
            <template v-slot="{ row }">{{
              row.projectName || getProjectName(row.projectId) || '—'
            }}</template>
          </el-table-column>
          <el-table-column
            prop="validationCode"
            label="校验编码"
            min-width="130"
            show-overflow-tooltip
          />
          <el-table-column
            prop="validationName"
            label="校验名称"
            min-width="130"
            show-overflow-tooltip
          />
          <el-table-column label="属性" width="95" align="center">
            <template v-slot="{ row }">
              <el-tag v-if="row.builtIn" size="small" type="info"
                >系统内置</el-tag
              >
              <span v-else class="text-muted">自定义</span>
            </template>
          </el-table-column>
          <el-table-column label="校验类型" width="110" align="center">
            <template v-slot="{ row }"
              ><el-tag size="small" type="info">{{
                fieldValidationTypeLabel(row.validationType)
              }}</el-tag></template
            >
          </el-table-column>
          <el-table-column label="校验值" min-width="150" show-overflow-tooltip>
            <template v-slot="{ row }">{{
              row.validationType === 'REQUIRED' ? '—' : row.validationValue
            }}</template>
          </el-table-column>
          <el-table-column
            prop="errorMessage"
            label="失败提示"
            min-width="180"
            show-overflow-tooltip
          />
          <el-table-column label="状态" width="160" align="center">
            <template v-slot="{ row }"
              ><governance-resource-status resource-type="FIELD_VALIDATION" :resource-id="row.id" :status="row.status"><el-tag
                :type="row.status === 1 ? 'success' : 'info'"
                size="small"
                >{{ row.status === 1 ? '启用' : '停用' }}</el-tag
              ></governance-resource-status></template
            >
          </el-table-column>
          <el-table-column label="更新时间" min-width="165" align="center">
            <template v-slot="{ row }">{{
              formatUpdateTime(row.updateTime)
            }}</template>
          </el-table-column>
          <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false"
            label="操作"
            :width="operationColumnWidth(['编辑', '版本', '发布', '删除'])"
            align="center"
            fixed="right"
          >
            <template v-slot="{ row }">
              <el-button
                v-if="!row.builtIn"
                v-permission="resourcePermission('validation', row, 'edit')"
                link
                data-action="edit"
                size="small"
                type="warning"
                @click="editWorkspace('FIELD_VALIDATION', row, editFieldValidation)"
                >编辑</el-button
              >
              <governance-publish-action v-if="!row.builtIn" resource-type="FIELD_VALIDATION" :resource-id="row.id" />
              <el-button
                v-if="!row.builtIn"
                v-permission="resourcePermission('validation', row, 'delete')"
                link
                data-action="delete"
                size="small"
                type="danger"
                class="btn-delete"
                @click="removeFieldValidation(row)"
                >删除</el-button
              >
            </template>
          </el-table-column>
        </lazy-field-table>
        <el-pagination
          style="margin-top: 12px; text-align: right"
          :current-page="validationQp.pageNum"
          :page-size="validationQp.pageSize"
          :total="validationTotal"
          layout="total,sizes,prev,pager,next"
          :page-sizes="[10, 20, 30, 50, 100]"
          @current-change="
            (p) => {
              validationQp.pageNum = p
              loadFieldValidations()
            }
          "
          @size-change="
            (s) => {
              validationQp.pageSize = s
              validationQp.pageNum = 1
              loadFieldValidations()
            }
          "
        />
      </el-tab-pane>
      <el-tab-pane label="MOCK 规则" v-if="canViewFieldTab('mock')" lazy name="mock" class="management-table-region">
        <mock-rules-panel v-if="activeTab === 'mock'" />
      </el-tab-pane>
    </el-tabs>

    <el-dialog
      :title="validationForm.id ? '编辑字段校验' : '新建字段校验'"
      v-model="validationDialogVisible"
      :close-on-press-escape="!validationSaving"
      :show-close="!validationSaving"
      :before-close="done => closeConfigurationDialog('validationDialogVisible', done)"
      width="600px"
      :close-on-click-modal="false"
    >
      <el-form class="configuration-form" :model="validationForm" label-width="110px" size="small" :disabled="validationSaving">
        <scope-project-fields
          v-model:scope="validationForm.scope"
          v-model:project-id="validationForm.projectId"
          :projects="projects"
          :scope-disabled="!!validationForm.id"
          :project-disabled="!!validationForm.id"
          project-label="所属项目"
          @scope-change="onFieldValidationScopeChange"
        />
        <el-form-item label="校验编码" required :error="reservedCodeError(validationForm.validationCode)"
          ><el-input
            v-model="validationForm.validationCode"
            placeholder="稳定标识，保存时原样保留"
            :disabled="!!validationForm.id && !repairValidationCode"
        /></el-form-item>
        <el-form-item label="校验名称" required
          ><el-input
            v-model="validationForm.validationName"
            placeholder="如：手机号格式"
        /></el-form-item>
        <el-form-item label="校验类型" required>
          <el-select
            v-model="validationForm.validationType"
            style="width: 100%"
          >
            <el-option
              v-for="item in fieldValidationTypes"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item
          v-if="validationForm.validationType === 'REGEX'"
          label="正则预置"
        >
          <el-select
            :model-value="selectedFieldValidationRegexPreset"
            clearable
            filterable
            placeholder="选择常用格式，或直接填写自定义正则"
            style="width: 100%"
            @change="applyFieldValidationRegexPreset"
          >
            <el-option
              v-for="item in fieldValidationRegexPresets"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item
          v-if="validationForm.validationType !== 'REQUIRED'"
          label="校验值"
          required
        >
          <el-input
            v-model="validationForm.validationValue"
            :placeholder="fieldValidationValueHint"
          />
        </el-form-item>
        <el-form-item label="失败提示" required
          ><el-input
            v-model="validationForm.errorMessage"
            placeholder="校验不通过时返回给调用方的提示"
        /></el-form-item>
        <el-form-item label="说明"
          ><el-input
            v-model="validationForm.description"
            type="textarea"
            :rows="2"
        /></el-form-item>
        <el-form-item v-if="validationForm.id" label="状态"
          ><el-switch
            v-model="validationForm.status"
            :active-value="1"
            :inactive-value="0"
            active-text="启用"
        /></el-form-item>
      </el-form>
      <template v-slot:footer>
        <managed-dialog-footer
          :loading="validationSaving"
          @cancel="closeConfigurationDialog('validationDialogVisible')"
          @submit="saveFieldValidation"
        />
      </template>
    </el-dialog>

    <!-- Create/Edit Variable Dialog -->
    <el-dialog
      :title="variableDialogTitle"
      class="resizable-config-dialog"
      custom-resize-handle
      v-model="dialogVisible"
      :close-on-press-escape="!variableSubmitting && !objectFieldSubmitting"
      :show-close="!variableSubmitting && !objectFieldSubmitting"
      :before-close="done => closeConfigurationDialog('dialogVisible', done)"
      width="920px"
      :close-on-click-modal="false"
    >
      <dialog-resize-handle :visible="dialogVisible" :min-width="720" :min-height="520" />
      <config-layer-guide
        guide-id="variable.field"
        v-if="!isObjectField"
        class="variable-config-guide"
        title="按业务取值方式完成字段配置"
        description="先确定字段归属和含义，再选择数据从哪里来。"
        aria-label="字段配置进度"
        :items="variableConfigurationChecklist"
        show-progress
      />
      <resource-preflight-panel
        v-if="!isObjectField"
        resource-type="VARIABLE"
        :resource-id="form.id"
        :config-signature="preflightConfigSignature"
      />
      <el-form
        ref="form"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="form"
        :disabled="variableSubmitting || objectFieldSubmitting"
        :rules="rules"
        label-width="120px"
        size="small"
      >
        <el-form-item
          v-if="!form.id && isObjectField && objectFieldParentId"
          label="所属数据对象"
        >
          <span class="text-muted">{{
            getObjectCode(objectFieldParentId)
          }}</span>
        </el-form-item>
        <scope-project-fields
          v-if="!isObjectField"
          class="configuration-pair"
          scope-prop="scope"
          project-prop="projectId"
          v-model:scope="form.scope"
          v-model:project-id="form.projectId"
          :projects="projects"
          project-label="项目名称"
          @scope-change="onVarScopeChange"
          @project-change="onVariableProjectChange"
        />
        <div class="configuration-pair">
          <el-form-item label="字段编码" prop="varCode">
            <el-input
              v-model="form.varCode"
              placeholder="英文标识，如 taxAmount"
              :disabled="!!form.id && !repairVarCode"
            />
          </el-form-item>
          <el-form-item label="字段名称" prop="varLabel">
            <el-input
              v-model="form.varLabel"
              placeholder="中文名称，如 应纳税额"
            />
          </el-form-item>
          <el-form-item label="脚本名称" prop="scriptName">
            <el-input
              v-model="form.scriptName"
              data-testid="variable-script-name-input"
              placeholder="QLExpress 引用名，如 taxAmount"
            />
          </el-form-item>
          <el-form-item label="数据类型" prop="varType">
            <el-select
              v-model="form.varType"
              style="width: 100%"
              @change="onObjectFieldTypeChange"
            >
              <el-option
                v-for="opt in varTypeFormOptions"
                :key="opt.value"
                :label="opt.label"
                :value="opt.value"
              />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="示例值">
          <example-value-editor
            v-model:mode="form.exampleMode"
            v-model:value="form.exampleValue"
            v-model:rule-id="form.mockRuleId"
            v-model:case-binding="form.exampleCaseBinding"
            :project-id="form.scope === 'GLOBAL' ? 0 : form.projectId"
            :field-type="form.varType"
          />
        </el-form-item>
        <el-form-item v-if="isObjectField && objectHasExternalSource && !objectFieldApiId" label="来源路径">
          <el-input
            v-model="form.sourcePath"
            placeholder="例如 data.customer.name；留空使用字段编码"
          />
          <div class="field-help">从对象来源返回结果中读取该字段；API 路径相对于对象结果路径，数据库默认使用查询结果列名。</div>
        </el-form-item>
        <el-form-item v-if="!isObjectField" label="默认值">
          <el-input
            v-model="form.defaultValue"
            :placeholder="form.varSource === 'CONSTANT' ? '常量必填' : '可选'"
          />
        </el-form-item>
        <el-form-item v-if="isObjectField && objectFieldApiId" class="api-source-form-item" label="覆盖 API 入参">
          <api-source-binding :api-id="objectFieldApiId" v-model:value="form.apiRequestOverrides" :result-path="form.sourcePath" :expected-type="form.varType" :vars="listReferenceOptions" :functions="listFunctionOptions" @select-path="form.sourcePath = $event" />
        </el-form-item>
        <el-form-item v-if="!isObjectField" label="取值方式">
          <variable-source-selector
            v-model="form.varSource"
            :disabled="isConstantCreate"
            :counts="sourceCatalogCounts"
            @change="onVarSourceChange"
          />
          <div class="field-help source-catalog-help">
            <span v-if="sourceCatalogLoading">正在加载当前范围可用来源…</span>
            <span v-else-if="!form.scope">请先选择作用范围。</span>
            <span v-else-if="form.scope === 'PROJECT' && !form.projectId">
              请先选择项目，系统只展示全局与该项目可用的来源。
            </span>
            <span v-else>已自动过滤停用及其他项目的来源。</span>
          </div>
        </el-form-item>
        <el-form-item label="记录字段结果">
          <el-switch v-model="form.recordResult" aria-label="记录字段结果" />
          <div class="field-help">开启后在根规则日志中按字段 ID 保存本次结果，供后续历史衍生统计；请求入参与三方调用结果默认可回溯。已发布规则需重新发布以更新快照，不回填旧日志。</div>
        </el-form-item>
        <el-form-item v-if="isObjectField && !objectHasExternalSource && !form.refObjectId" label="引用用途">
          <el-select v-model="form.referenceMode" style="width: 100%">
            <el-option label="引用取值：仅在当前子字段缺失时补取" value="VALUE" />
            <el-option label="仅复用结构：不执行被引用字段的来源" value="STRUCTURE" />
          </el-select>
          <div class="field-help">已有子字段优先，包括 0、false、空字符串和显式 null；引用不会覆盖这些值。</div>
        </el-form-item>
        <p v-if="isObjectField && form.refObjectId" class="field-help">引用数据对象只复用结构，不会从另一个同名对象自动复制值。</p>
        <derived-variable-editor
          v-if="!isObjectField && form.varSource === 'DERIVED'"
          v-model="form.derivedConfig"
          :project-id="form.scope === 'GLOBAL' ? 0 : form.projectId"
          :vars="listReferenceOptions"
          :functions="listFunctionOptions"
          :result-type="form.varType"
          @type-change="form.varType = $event"
        />
        <template v-if="!isObjectField && form.varSource === 'API'">
          <el-form-item label="接口配置">
            <resource-picker :value="form.apiConfigId" :resources="sourceCatalog.apiOptions" placeholder="选择接口" @update:value="changeVariableApi" />
            <source-version-fields v-model="form.sourceVersions" type="EXTERNAL_API" :ids="[form.apiConfigId]" />
            <div class="field-help">
              选择 API 后，可覆盖已开放的调用入参，并选择要提取的结果字段。
            </div>
          </el-form-item>
          <el-form-item class="api-source-form-item" label="API 取值配置"><api-source-binding :source-versions="form.sourceVersions" :api-id="form.apiConfigId" v-model:value="form.apiRequestOverrides" :result-path="form.apiResultPath" :expected-type="form.varType" :vars="listReferenceOptions" :functions="listFunctionOptions" @select-path="form.apiResultPath = $event" /></el-form-item>
          <el-form-item label="异常策略">
            <el-select v-model="form.apiExceptionStrategy" style="width: 180px">
              <el-option label="抛出异常" value="ERROR" />
              <el-option label="返回默认值" value="RETURN_DEFAULT" />
              <el-option label="跳过补值" value="SKIP" />
              <el-option label="异常跳出" value="BREAK" />
              <el-option label="异常等待（按 trace 恢复）" value="WAIT" />
              <el-option label="异常重试" value="RETRY" />
            </el-select>
            <span class="form-tip" style="margin-left: 12px">同一根规则（含子规则）复用首次外数结果；接口内部失败重试仍按外数配置执行。</span>
          </el-form-item>
          <el-form-item
            v-if="form.apiExceptionStrategy === 'RETURN_DEFAULT'"
            label="兜底值"
          >
            <el-input v-model="form.apiFallbackValue" placeholder="可为空" />
          </el-form-item>
        </template>
        <template v-if="!isObjectField && form.varSource === 'DB'">
          <el-form-item label="数据库源">
            <resource-picker v-model:value="form.dbDatasourceId" :resources="sourceCatalog.databaseOptions" category="database" placeholder="选择数据库" />
            <source-version-fields v-model="form.sourceVersions" type="DATABASE" :ids="[form.dbDatasourceId]" />
          </el-form-item>
          <el-form-item label="查询 SQL">
            <monaco-editor
              v-model:value="form.dbSql"
              language="sql"
              height="130px"
            />
          </el-form-item>
          <el-form-item label="SQL 参数">
            <sql-parameter-editor
              v-model:value="form.dbParams"
              :sql="form.dbSql"
              :variables="listReferenceOptions"
            />
          </el-form-item>
          <el-form-item label="结果路径">
            <protocol-path-picker v-model:value="form.dbResultPath" :paths="dbResultChoices.map(choice => ({ value: choice.path, label: choice.label, category: 'database' }))" context-label="数据库查询结果" placeholder="选择查询结果路径，如 0.score" />
            <div class="field-help">例如 0.score 表示第一行的 score；留空按返回行列数自动取值。可在预览后选择结果。</div>
          </el-form-item>
          <el-form-item label="最多返回行数">
            <el-input-number v-model="form.dbMaxRows" :min="0" :max="2147483647" :precision="0" />
            <span class="field-help">0 表示不限制；多行查询默认返回行集合。</span>
          </el-form-item>
          <el-form-item label="结果内容上限（字节）">
            <el-input-number v-model="form.dbMaxContentBytes" :min="0" :max="67108864" :precision="0" />
            <span class="field-help">0 表示不限制；超过上限时查询失败，避免一次规则读取过大的结果。</span>
          </el-form-item>
          <el-form-item label="查询超时（秒）">
            <el-input-number v-model="form.dbQueryTimeoutSeconds" :min="0" :max="2147483647" :precision="0" />
            <span class="field-help">默认不设置单独超时（0）；正式请求仍受项目总超时约束。</span>
          </el-form-item>
          <el-form-item label="查询失败时">
            <el-select
              v-model="form.dbExceptionStrategy"
              style="width: 180px; margin-left: 8px"
            >
              <el-option label="抛出异常" value="ERROR" />
              <el-option label="返回默认值" value="RETURN_DEFAULT" />
              <el-option label="跳过补值" value="SKIP" />
            </el-select>
            <span class="form-tip" style="margin-left: 12px">同一根规则（含子规则）只取值一次，后续引用复用结果。</span>
          </el-form-item>
          <el-form-item
            v-if="form.dbExceptionStrategy === 'RETURN_DEFAULT'"
            label="兜底值"
          >
            <el-input v-model="form.dbFallbackValue" placeholder="可为空" />
          </el-form-item>
        </template>
        <template v-if="!isObjectField && form.varSource === 'SFTP'">
          <el-form-item label="SFTP 数据源">
            <resource-picker v-model:value="form.sftpDatasourceId" :resources="engineSftpOptions" category="sftp" placeholder="选择 SFTP 数据源" />
            <source-version-fields v-model="form.sourceVersions" type="SFTP" :ids="[form.sftpDatasourceId]" />
          </el-form-item>
          <p v-if="form.sftpDatasourceId === 'ENGINE'" class="field-help">使用当前执行项目中的路径，例如 u42/contracts/report.pdf。第三方上传完成后可将此路径作为进件字段返回。</p>
          <el-form-item label="远端文件路径">
            <el-radio-group v-model="form.sftpPathMode" aria-label="远端路径来源">
              <el-radio-button value="TEMPLATE">路径模板</el-radio-button>
              <el-radio-button value="FIELD">引用字段</el-radio-button>
            </el-radio-group>
            <operand-picker v-if="form.sftpPathMode === 'FIELD'" :value="form.sftpPathOperand"
              :vars="listReferenceOptions" :allowed-kinds="['REFERENCE']" expected-type="STRING"
              placeholder="选择提供文件路径的字段" @input="form.sftpPathOperand = $event" />
            <template v-else>
              <el-input v-model="form.sftpRemotePath" placeholder="/contracts/${customerId}/contract.pdf">
                <template v-if="canPickSftp" #append><el-button @click="$refs.sftpDialog.open()">浏览文件</el-button></template>
              </el-input>
              <sftp-dialog v-if="canPickSftp" ref="sftpDialog" title="选择 SFTP 变量文件" :source="form.sftpDatasourceId"
                :require-project="form.sftpDatasourceId === 'ENGINE'"
                :project-id="form.sftpDatasourceId === 'ENGINE' && form.scope === 'PROJECT' ? form.projectId : null"
                @select="form.sftpRemotePath = $event" />
              <div class="field-help">支持 $.field 或 ${field} 引用请求参数；上游外数返回完整文件路径时请选择“引用字段”。</div>
            </template>
          </el-form-item>
          <el-form-item v-if="form.sftpDatasourceId !== 'ENGINE'" label="业务文件地址">
            <el-input v-model="form.sftpFileAddress" placeholder="$.contractFileUrl" />
            <div class="field-help">业务系统只需传入 HTTP(S) 文件地址；规则执行前会下载并上传到下面的 SFTP 目标路径，不需要把 SFTP 凭据交给业务系统。</div>
          </el-form-item>
          <el-form-item v-if="form.sftpDatasourceId !== 'ENGINE'" label="上传目标路径">
            <el-input v-model="form.sftpUploadRemotePath" placeholder="/contracts/${customerId}/contract.pdf" />
            <div class="field-help">填写业务文件地址时必填；上传完成后引擎从该路径读取。目标目录需提前在 SFTP 创建。</div>
          </el-form-item>
          <el-form-item v-if="form.sftpDatasourceId !== 'ENGINE'" label="上传超时(ms)"><el-input-number v-model="form.sftpUploadTimeoutMs" :min="100" :max="300000" controls-position="right" style="width: 180px" /></el-form-item>
          <el-form-item label="输出格式">
            <el-select v-model="form.sftpOutputFormat" style="width: 180px"><el-option label="文本（TEXT）" value="TEXT" /><el-option label="Base64（BASE64）" value="BASE64" /><el-option label="JSON 对象（JSON）" value="JSON" /></el-select>
            <span class="field-help">API 接口需要同一文件时，建议引用此变量并选择 BASE64；同一规则会复用已获取的文件字节。</span>
          </el-form-item>
          <el-form-item label="文本编码"><el-input v-model="form.sftpCharset" placeholder="UTF-8" style="width: 180px" /></el-form-item>
          <el-form-item label="读取失败时"><el-select v-model="form.sftpExceptionStrategy" style="width: 180px"><el-option label="抛出异常" value="ERROR" /><el-option label="返回默认值" value="RETURN_DEFAULT" /><el-option label="跳过补值" value="SKIP" /></el-select></el-form-item>
          <el-form-item v-if="form.sftpExceptionStrategy === 'RETURN_DEFAULT'" label="兜底值"><el-input v-model="form.sftpFallbackValue" /></el-form-item>
          <el-form-item label="跨规则缓存"><el-input-number v-model="form.sftpCacheSeconds" :min="0" :max="86400" controls-position="right" style="width: 180px" /><span class="field-help">秒；0 表示不缓存。缓存只保存成功读取的文件内容。</span></el-form-item>
          <el-form-item v-if="form.sftpDatasourceId !== 'ENGINE'" label="失败重试次数"><el-input-number v-model="form.sftpRetryCount" :min="0" :max="5" controls-position="right" style="width: 180px" /><span class="field-help">只对连接、Socket 和临时 SFTP 错误重试。</span></el-form-item>
          <el-form-item v-if="form.sftpDatasourceId !== 'ENGINE'" label="重试退避(ms)"><el-input-number v-model="form.sftpRetryBackoffMs" :min="0" :max="60000" controls-position="right" style="width: 180px" /><span class="field-help">每次失败后的初始等待时间。</span></el-form-item>
          <el-form-item v-if="form.sftpDatasourceId !== 'ENGINE'" label="退避倍数"><el-input-number v-model="form.sftpRetryBackoffMultiplier" :min="1" :max="5" :step="0.1" controls-position="right" style="width: 180px" /></el-form-item>
        </template>
        <template v-if="!isObjectField && form.varSource === 'LIST'">
          <el-form-item label="名单库（多选）">
            <resource-picker v-model:value="form.listIds" :resources="sourceCatalog.listOptions" category="list" multiple placeholder="选择一个或多个名单库" />
            <source-version-fields v-model="form.sourceVersions" type="LIST_LIBRARY" :ids="form.listIds" :resources="sourceCatalog.listOptions" />
          </el-form-item>
          <el-form-item label="待匹配内容">
            <div
              v-for="(operand, index) in form.listQueryOperands"
              :key="index"
              class="list-query-row"
            >
              <operand-picker
                :value="operand"
                :vars="listReferenceOptions"
                :functions="listFunctionOptions"
                :list-options="compatibleListOptions"
                :allowed-kinds="listQueryOperandKinds"
                context="LIST_QUERY_VALUE"
                :placeholder="'选择第 ' + (index + 1) + ' 项待匹配内容，如手机号字段'"
                editor-title="配置待匹配内容"
                @input="(value) => setListQueryOperand(index, value)"
              />
              <el-button
                link
                class="list-query-remove"
                :disabled="form.listQueryOperands.length <= 1"
                @click="removeListQueryOperand(index)"
                >删除</el-button
              >
            </div>
            <el-button
              link
              :icon="ElIconPlus"
              @click="addListQueryOperand"
              >添加待匹配内容</el-button
            >
            <div class="field-help list-query-help">
              选择要拿去匹配名单的字段，例如手机号、身份证号；也可在内容选择器中选择“fx 组合表达式”，使用计算结果匹配。多项内容按下方组合模式判断是否命中。
            </div>
          </el-form-item>
          <el-form-item label="组合模式">
            <el-select v-model="form.listCombinationMode" style="width: 100%">
              <el-option
                v-for="opt in listCombinationModeOptions"
                :key="opt.value"
                :label="opt.label"
                :value="opt.value"
              />
            </el-select>
            <div class="field-help">{{ listCombinationDescription }}</div>
          </el-form-item>
          <el-form-item label="名单匹配">
            <el-select v-model="form.listMatchMode" style="width: 100%">
              <el-option
                v-for="opt in listMatchModeOptions"
                :key="opt.value"
                :label="opt.label"
                :value="opt.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="内容类型">
            <el-select
              v-model="form.listItemTypes"
              class="list-multi-select"
              multiple
              clearable
              placeholder="不选表示任意类型"
              style="width: 100%"
            >
              <el-option
                v-for="opt in listItemTypeOptions"
                :key="opt.value"
                :label="opt.label"
                :value="opt.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="返回模式">
            <el-radio-group
              v-model="form.listReturnMode"
              @change="onListReturnModeChange"
            >
              <el-radio-button value="NUMBER"
                >命中 1 / 未命中 0</el-radio-button
              >
              <el-radio-button value="BOOLEAN">true / false</el-radio-button>
            </el-radio-group>
            <div class="field-help">
              返回模式会同步当前变量的数据类型，避免运行时类型不一致。
            </div>
          </el-form-item>
        </template>
        <el-form-item v-if="isObjectField && ['LIST', 'ARRAY', 'SET'].includes(form.varType)" label="元素类型">
          <el-select v-model="form.genericType" clearable placeholder="请选择列表元素类型" @change="onObjectFieldTypeChange">
            <el-option v-for="item in varTypeFormOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="isObjectField && !objectHasExternalSource" label="引用变量" :error="objectFieldReferenceError">
          <var-picker
            :value="objectFieldReferenceValue"
            :vars="objectFieldReferencePickerOptions"
            value-key="reference"
            :allow-custom="false"
            :loading="objectFieldReferenceLoading || objectFieldReferenceValidating"
            :placeholder="objectFieldReferenceValue ? objectFieldReferenceLabel(form) : '选择变量、常量或数据对象结构'"
            :disabled="objectFieldReferenceLoading || objectFieldReferenceValidating || objectFieldSubmitting"
            @update:value="changeObjectFieldReference"
          />
          <div class="field-help">
            <span v-if="objectFieldReferenceMessage" class="reference-validation-success">{{ objectFieldReferenceMessage }}</span>
            <span>使用统一内容选择器引用已启用资源，按稳定 ID 绑定。变量、常量在当前字段未传值时提供取值；数据对象用于复用字段结构。</span>
            <span v-if="objectFieldReferenceBlockedReason">{{ objectFieldReferenceBlockedReason }}</span>
          </div>
        </el-form-item>
        <section v-if="!isObjectField" class="variable-advanced-section" aria-label="更多说明与发布设置">
          <div class="variable-advanced-title">
            <strong>更多说明与发布设置</strong>
            <span>取值范围、排序、状态和备注</span>
          </div>
          <el-form-item label="取值范围">
            <el-input v-model="form.valueRange" placeholder="如：0~100、A/B/C" />
          </el-form-item>
          <el-form-item label="排序">
            <el-input-number v-model="form.sortOrder" :min="0" :max="9999" />
          </el-form-item>
          <el-form-item label="状态">
            <el-switch
              v-model="form.status"
              :active-value="1"
              :inactive-value="0"
              active-text="启用"
              inactive-text="停用"
            />
          </el-form-item>
          <el-form-item label="说明">
            <el-input v-model="form.description" type="textarea" :rows="2" />
          </el-form-item>
        </section>
        <template v-else>
          <el-form-item label="排序">
            <el-input-number v-model="form.sortOrder" :min="0" :max="9999" />
          </el-form-item>
          <el-form-item label="状态">
            <el-switch
              v-model="form.status"
              :active-value="1"
              :inactive-value="0"
              active-text="启用"
              inactive-text="停用"
            />
          </el-form-item>
        </template>
        <section
          v-if="!isObjectField && ['API', 'DB', 'SFTP', 'LIST', 'DERIVED'].includes(form.varSource)"
          class="draft-preview-panel"
        >
          <div class="draft-preview-panel__heading">
            <div>
              <strong>预览取值（可选）</strong>
              <span>输入一组业务样例，确认来源配置能得到预期结果。</span>
            </div>
            <el-button v-if="form.varSource === 'DERIVED'" @click="generateDerivedSample">生成上游入参</el-button>
            <el-button v-permission="resourcePermission('variable', form, form.id ? 'edit' : 'create')"
              type="primary"
              :loading="draftPreviewing"
              :disabled="form.varSource === 'DERIVED' && form.derivedConfig?.mode === 'HISTORY' && form.derivedConfig.scope === 'RULE'"
              @click="previewDraftVariable"
            >
              {{ form.varSource === 'API' ? '真实调用测试' : '预览取值' }}
            </el-button>
          </div>
          <el-alert
            v-if="form.varSource === 'API' || form.varSource === 'DB' || form.varSource === 'SFTP'"
            type="warning"
            :closable="false"
            show-icon
            title="预览会真实访问所选数据源，请使用安全的测试参数。"
          />
          <el-alert
            v-if="draftPreviewError"
            type="error"
            :closable="false"
            show-icon
            :title="draftPreviewError"
          />
          <div v-if="form.varSource === 'DB'" class="db-sample-fields">
            <label v-for="field in dbSampleFields" :key="field.key">
              {{ field.label }}
              <el-input :model-value="dbSampleValue(field)" :aria-label="'样例 ' + field.label" @update:model-value="setDbSampleValue(field, $event)" />
            </label>
            <p v-if="!dbSampleFields.length" class="field-help">固定值参数可直接预览；业务字段参数选择后可在这里填写样例。</p>
          </div>
          <div class="draft-preview-panel__body">
            <div class="draft-preview-column">
              <label>样例参数（JSON 对象）</label>
              <monaco-editor
                v-model:value="draftPreviewParamsText"
                language="json"
                height="120px"
              />
            </div>
            <div class="draft-preview-column">
              <label>预览结果</label>
              <pre v-if="draftPreviewResult !== null" class="draft-preview-result">{{
                formatJson(draftPreviewResult)
              }}</pre>
              <div v-else class="draft-preview-empty">尚未预览</div>
            </div>
          </div>
          <external-call-trace v-for="call in draftPreviewResult?.externalCalls || []" :key="call.callId" :steps="call.traceSteps || call.externalCall?.traceSteps || []" />
          <div v-if="form.varSource === 'DB' && draftDatabaseRows" class="db-preview-rows">
            <strong>查询返回 {{ draftDatabaseRows.length }} 行</strong>
            <el-select v-if="dbResultChoices.length" :model-value="form.dbResultPath" aria-label="选择查询结果" placeholder="选择一行或一个字段作为变量结果" @update:model-value="form.dbResultPath = $event">
              <el-option v-for="choice in dbResultChoices" :key="choice.path" :label="choice.label" :value="choice.path" />
            </el-select>
            <el-table :data="draftDatabaseRows" size="small" max-height="180" empty-text="查询成功，没有匹配记录">
              <el-table-column v-for="column in Object.keys(draftDatabaseRows[0] || {})" :key="column" :prop="column" :label="column" min-width="120" show-overflow-tooltip />
            </el-table>
          </div>
        </section>

      </el-form>
      <template v-slot:footer>
        <managed-dialog-footer
          :loading="variableSubmitting || isObjectField && (objectFieldReferenceValidating || objectFieldSubmitting)"
          :disabled="variableSubmitting || isObjectField && (objectFieldReferenceLoading || objectFieldReferenceValidating || objectFieldSubmitting)"
          :submit-text="isObjectField ? '确定' : '保存草稿'"
          @cancel="closeConfigurationDialog('dialogVisible')"
          @submit="handleSubmit"
        />
      </template>
    </el-dialog>

    <!-- Create/Edit Data Object Dialog -->
    <el-dialog
      :title="objectDialogTitle"
      class="resizable-config-dialog"
      custom-resize-handle
      v-model="objectDialogVisible"
      :close-on-press-escape="!objectSubmitting"
      :show-close="!objectSubmitting"
      :before-close="done => closeConfigurationDialog('objectDialogVisible', done)"
      width="820px"
      :close-on-click-modal="false"
    >
      <dialog-resize-handle :visible="objectDialogVisible" :min-width="720" :min-height="520" />
      <config-layer-guide
        guide-id="variable.object"
        class="variable-config-guide object-config-guide"
        title="按业务对象完成基础配置"
        description="先确定对象归属和定义，再设置来源与引用加载方式。"
        aria-label="对象配置进度"
        :items="objectConfigurationChecklist"
        show-progress
      />
      <el-form
        ref="objForm"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="objectForm"
        :disabled="objectSubmitting"
        :rules="objectRules"
        label-width="120px"
        size="small"
      >
        <scope-project-fields
          class="configuration-pair"
          scope-prop="scope"
          project-prop="projectId"
          v-model:scope="objectForm.scope"
          v-model:project-id="objectForm.projectId"
          :projects="projects"
          project-label="项目名称"
          @scope-change="onObjScopeChange"
        />
        <div class="configuration-pair">
          <el-form-item label="对象编码" prop="objectCode">
            <el-input
              v-model="objectForm.objectCode"
              placeholder="英文标识，如 TaxRequest"
              :disabled="!!objectForm.id && !repairObjectCode"
            />
          </el-form-item>
          <el-form-item label="对象名称" prop="objectLabel">
            <el-input
              v-model="objectForm.objectLabel"
              placeholder="中文名称，如 税务请求"
            />
          </el-form-item>
        </div>
        <el-form-item label="脚本名称" prop="scriptName">
          <el-input
            v-model="objectForm.scriptName"
            :placeholder="objectForm.objectCode || '留空时使用对象编码'"
          />
        </el-form-item>
        <el-form-item label="整体示例值">
          <example-value-editor :project-id="objectForm.scope === 'GLOBAL' ? 0 : objectForm.projectId" v-model:case-binding="objectForm.exampleCaseBinding" v-model:mode="objectForm.exampleMode" v-model:value="objectForm.exampleValue" v-model:rule-id="objectForm.mockRuleId" field-type="OBJECT" />
        </el-form-item>
        <el-form-item label="对象类型" prop="objectType">
          <el-radio-group v-model="objectForm.objectType">
            <el-radio value="INPUT">输入对象</el-radio>
            <el-radio value="OUTPUT">输出对象</el-radio>
            <el-radio value="INOUT">输入输出</el-radio>
          </el-radio-group>
        </el-form-item>
        <section class="variable-advanced-section" aria-label="来源与加载设置">
          <div class="variable-advanced-title">
            <strong>来源与加载设置</strong>
            <span>来源类型、懒加载和对象说明</span>
          </div>
          <el-form-item label="来源类型">
            <el-select v-model="objectForm.sourceType" style="width: 100%" @change="onObjectSourceTypeChange">
              <el-option label="Java 实体" value="JAVA" />
              <el-option label="JSON" value="JSON" />
              <el-option label="DDL" value="DDL" />
              <el-option label="API 外数" value="API" />
              <el-option label="数据库查询" value="DB" />
              <el-option label="手动" value="MANUAL" />
            </el-select>
          </el-form-item>
          <template v-if="objectForm.sourceType === 'API'">
            <el-form-item label="API 配置">
              <resource-picker :value="objectForm.apiConfigId" :resources="objectSourceCatalog?.apiOptions || []" placeholder="选择 API 配置" @update:value="changeObjectApi" />
              <source-version-fields v-model="objectForm.sourceVersions" type="EXTERNAL_API" :ids="[objectForm.apiConfigId]" />
            </el-form-item>
            <el-form-item label="绑定方式">
              <el-radio-group v-model="objectForm.bindingMode">
                <el-radio value="OBJECT">整体结果</el-radio>
                <el-radio value="FIELDS">按字段路径</el-radio>
              </el-radio-group>
            </el-form-item>
            <el-form-item class="api-source-form-item" label="API 取值配置">
              <api-source-binding :source-versions="objectForm.sourceVersions" :api-id="objectForm.apiConfigId" v-model:value="objectForm.apiRequestOverrides" :result-path="objectForm.resultPath" :vars="listReferenceOptions" :functions="listFunctionOptions" @select-path="objectForm.resultPath = $event" />
              <div class="field-help">整体结果模式从结果路径绑定对象；字段模式下各字段路径相对于此结果填写。</div>
            </el-form-item>
          </template>
          <template v-if="objectForm.sourceType === 'DB'">
            <el-form-item label="数据库源">
              <resource-picker v-model:value="objectForm.dbDatasourceId" :resources="objectSourceCatalog?.databaseOptions || []" category="database" placeholder="选择数据库源" />
              <source-version-fields v-model="objectForm.sourceVersions" type="DATABASE" :ids="[objectForm.dbDatasourceId]" />
            </el-form-item>
            <el-form-item label="查询 SQL">
              <monaco-editor
                v-model:value="objectForm.sql"
                language="sql"
                height="130px"
                :options="{ minimap: { enabled: false }, wordWrap: 'on' }"
              />
              <div class="field-help">仅支持只读查询，例如 SELECT * FROM customer WHERE id = ?</div>
            </el-form-item>
            <el-form-item label="SQL 参数">
              <sql-parameter-editor
                v-model:value="objectForm.params"
                :sql="objectForm.sql"
                :variables="listReferenceOptions"
              />
              <div class="field-help">按 SQL 中 ? 的顺序选择业务字段或填写固定值。</div>
            </el-form-item>
            <el-form-item label="绑定方式">
              <el-radio-group v-model="objectForm.bindingMode">
                <el-radio value="OBJECT">整行结果</el-radio>
                <el-radio value="FIELDS">按字段列名/路径</el-radio>
              </el-radio-group>
            </el-form-item>
          </template>
          <el-form-item label="懒加载引用字段">
            <el-switch v-model="objectForm.lazyLoadReferences" aria-label="懒加载引用字段" />
            <div class="field-help">默认关闭：对象参与取值时补齐所需的缺失引用字段。开启后仅在读取引用型叶子时补取；普通字段、仅复用结构和已有值不触发调用。发布规则需重新发布以更新此配置。</div>
          </el-form-item>
          <el-form-item label="说明">
            <el-input
              v-model="objectForm.description"
              type="textarea"
              :rows="2"
              placeholder="对象说明"
            />
          </el-form-item>
        </section>
      </el-form>
      <template v-slot:footer>
        <managed-dialog-footer
          :loading="objectSubmitting"
          @cancel="closeConfigurationDialog('objectDialogVisible')"
          @submit="handleObjectSubmit"
        />
      </template>
    </el-dialog>

    <!-- Enum Options Dialog -->
    <el-dialog
      title="枚举选项管理"
      v-model="optionDialogVisible"
      :close-on-press-escape="!optionSaving"
      :show-close="!optionSaving"
      :before-close="done => closeConfigurationDialog('optionDialogVisible', done)"
      width="600px"
      :close-on-click-modal="false"
    >
      <div style="margin-bottom: 12px">
        <span style="font-weight: bold">{{
          currentVar ? currentVar.varLabel : ''
        }}</span>
        <span style="color: var(--tianshu-text-tertiary); margin-left: 8px">{{
          currentVar ? currentVar.varCode : ''
        }}</span>
      </div>
      <el-table :data="optionList" :inert="optionSaving" border size="small" style="width: 100%">
        <el-table-column label="选项值" min-width="160">
          <template v-slot="{ row }"
            ><el-input
              v-model="row.optionValue"
              size="small"
              placeholder="选项值"
          /></template>
        </el-table-column>
        <el-table-column label="选项标签（中文）" min-width="180">
          <template v-slot="{ row }"
            ><el-input
              v-model="row.optionLabel"
              size="small"
              placeholder="中文标签"
          /></template>
        </el-table-column>
        <el-table-column fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['移除'])" align="center">
          <template v-slot="{ $index }"
            ><el-button
              link
              data-action="delete"
              size="small"
              type="danger"
              @click="optionList.splice($index, 1)"
              >移除</el-button
            ></template
          >
        </el-table-column>
      </el-table>
      <el-button
        link
        size="small"
        :icon="ElIconPlus"
        style="margin-top: 8px"
        @click="
          optionList.push({
            optionValue: '',
            optionLabel: '',
            sortOrder: optionList.length,
          })
        "
        >添加选项</el-button
      >
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="optionSaving" @click="closeConfigurationDialog('optionDialogVisible')"
            >取消</el-button
          >
          <el-button v-permission="resourcePermission(optionTargetIsField ? 'object' : 'variable', currentVar, 'edit')" size="small" type="primary" :loading="optionSaving" @click="handleSaveOptions"
            >保存选项</el-button
          >
        </div>
      </template>
    </el-dialog>

    <el-dialog
      title="变量取数测试"
      v-model="variableTestVisible"
      width="760px"
      :close-on-click-modal="false"
    >
      <div v-if="testTarget" class="test-target">
        <el-tag size="small" :type="sourceTagColor(testTarget.varSource)">{{
          sourceLabel(testTarget.varSource)
        }}</el-tag>
        <span>{{ testTarget.varLabel || testTarget.varCode }}</span>
        <code>{{ testTarget.scriptName || testTarget.varCode }}</code>
      </div>
      <resource-test-cases kind="VARIABLE" :owner="testTarget" v-if="variableTestVisible && testTarget" :endpoint="'/rule/variable/'+testTarget.id+'/test-cases'" :params="variableTestParamsText" :outcome="variableTestResult" @context="setVariableTestRoot" @apply="applyVariableTestInput" />
      <dismissible-guidance :guide-id="'variable.test.' + (testTarget?.varSource || 'input')" label="变量测试入参说明">
        {{ testDialogHint }}
      </dismissible-guidance>
      <monaco-editor
        data-testid="variable-online-input"
        v-model:value="variableTestParamsText"
        @input="onVariableTestEdit"
        language="json"
        height="220px"
      />
      <div v-if="variableTestResult" class="test-result-block">
        <div class="test-result-title">测试结果</div>
        <source-summary-card :title="sourceLabel(testTarget.varSource)" :rows="sourceSummaryRows(testTarget)" />
        <p role="status">{{ explainVariableValue(variableTestResult) }}</p>
        <el-descriptions :column="1" border>
          <el-descriptions-item label="本次请求"><preview-code-editor label="本次请求" :value="stringifyExactJson(variableTestResult.inputParams || {}, 2)" /></el-descriptions-item>
          <el-descriptions-item v-if="testInputMappings.length" label="输入映射">
            <div v-for="(item, index) in testInputMappings" :key="index">{{ item.field }} → {{ item.usage }}</div>
          </el-descriptions-item>
          <el-descriptions-item label="最终值"><preview-code-editor v-if="variableTestResult.hasOutput" label="最终值" :value="stringifyExactJson(variableTestResult.output, 2)" /><span v-else>未取得</span></el-descriptions-item>
          <el-descriptions-item v-for="item in sourceEvidenceRows(variableTestResult.sourceEvidence)" :key="item.label" :label="item.label">{{ item.value }}</el-descriptions-item>
        </el-descriptions>
        <details><summary>完整测试结果</summary><preview-code-editor :value="stringifyExactJson(variableTestResult, 2)" label="完整测试结果" /></details>
        <external-call-trace v-for="call in variableTestResult?.externalCalls || []" :key="call.callId" :steps="call.traceSteps || call.externalCall?.traceSteps || []" />
      </div>
      <template v-slot:footer>
        <div>
          <el-button size="small" @click="variableTestVisible = false"
            >关闭</el-button
          >
          <el-button v-permission="resourcePermission('variable', testTarget, 'edit')" size="small" @click="saveVariableDefault">保存默认输入</el-button>
          <el-button v-permission="resourcePermission('variable', testTarget, 'edit')"
            size="small"
            type="primary"
            :loading="variableTesting"
            @click="doTestVariable"
            >执行测试</el-button
          >
        </div>
      </template>
    </el-dialog>

    <el-dialog
      title="变量取数详情"
      v-model="sourceDetailVisible"
      width="800px"
      :close-on-click-modal="false"
    >
      <template v-if="sourceDetailTarget">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="变量编码">{{
            sourceDetailTarget.varCode
          }}</el-descriptions-item>
          <el-descriptions-item label="变量名称">{{
            sourceDetailTarget.varLabel
          }}</el-descriptions-item>
          <el-descriptions-item label="来源">{{
            sourceLabel(sourceDetailTarget.varSource)
          }}</el-descriptions-item>
          <el-descriptions-item label="脚本名">{{
            sourceDetailTarget.scriptName || sourceDetailTarget.varCode
          }}</el-descriptions-item>
        </el-descriptions>
        <source-summary-card
          :title="sourceBusinessTitle(sourceDetailTarget)"
          :description="sourceBusinessDesc(sourceDetailTarget)"
          :rows="sourceSummaryRows(sourceDetailTarget)"
        />
        <div class="source-detail-section">
          <div class="source-detail-title">依赖输入字段</div>
          <el-table show-overflow-tooltip
            :data="sourceInputFields(sourceDetailTarget)"
            border
            size="small"
            empty-text="未配置依赖输入字段"
          >
            <el-table-column
              prop="field"
              label="输入字段"
              min-width="160"
              show-overflow-tooltip
            />
            <el-table-column
              prop="usage"
              label="业务用途"
              min-width="150"
              show-overflow-tooltip
            />
            <el-table-column
              prop="expression"
              label="取值来源"
              min-width="220"
              show-overflow-tooltip
            />
          </el-table>
        </div>
        <el-collapse class="source-tech-collapse">
          <el-collapse-item title="技术配置（排查时查看）" name="raw">
            <monaco-editor
              :value="
                formatJson(parseJson(sourceDetailTarget.sourceConfig, {}))
              "
              language="json"
              height="220px"
              read-only
            />
          </el-collapse-item>
        </el-collapse>
      </template>
      <template v-slot:footer>
        <div>
          <el-button size="small" @click="sourceDetailVisible = false"
            >关闭</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- Java Entity Import Dialog -->
    <el-dialog
      title="导入 Java 实体类"
      v-model="importJavaEntityVisible"
      :before-close="done => closeConfigurationDialog('importJavaEntityVisible', done)"
      width="700px"
      :close-on-click-modal="false"
      :show-close="!importing"
      :close-on-press-escape="!importing"
    >
      <variable-import-help mode="java-entity" :disabled="importing || !!importForm.javaSource.trim()" @use-example="importForm.javaSource = $event" />
      <el-form :disabled="importing" size="small" label-width="100px">
        <el-form-item label="作用范围">
          <el-radio-group v-model="importForm.scope">
            <el-radio value="GLOBAL">全局（所有项目可用）</el-radio>
            <el-radio value="PROJECT">项目级</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item
          v-if="importForm.scope === 'PROJECT'"
          label="选择项目"
          required
        >
          <project-resource-select
            v-model="importForm.projectId"
            placeholder="请选择项目"
            style="width: 100%"
            filterable
           :projects="projects" />
        </el-form-item>
        <el-form-item label="对象类型">
          <el-radio-group v-model="importForm.objectType">
            <el-radio value="INPUT">输入对象</el-radio
            ><el-radio value="OUTPUT">输出对象</el-radio
            ><el-radio value="INOUT">输入输出</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="Java 源码">
          <monaco-editor
            v-model:value="importForm.javaSource"
            language="java"
            height="320px"
          />
        </el-form-item>
        <el-form-item label="或上传文件">
          <el-upload
            action=""
            :before-upload="handleJavaFileSelect"
            :show-file-list="false"
            accept=".java"
          >
            <el-button size="small" :icon="ElIconUpload"
              >选择 .java 文件</el-button
            >
          </el-upload>
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="importing" @click="closeConfigurationDialog('importJavaEntityVisible')"
            >取消</el-button
          >
          <el-button v-permission="'variable:upload'"
            size="small"
            type="primary"
            :loading="importing"
            @click="doImportJavaEntity"
            >导入</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- JSON Object Import Dialog -->
    <el-dialog
      title="导入 JSON 对象"
      v-model="importJsonObjectVisible"
      :before-close="done => closeConfigurationDialog('importJsonObjectVisible', done)"
      width="700px"
      :close-on-click-modal="false"
      :show-close="!importing"
      :close-on-press-escape="!importing"
    >
      <variable-import-help mode="json-object" :disabled="importing || !!importForm.jsonContent.trim()" @use-example="importForm.jsonContent = $event" />
      <el-form :disabled="importing" size="small" label-width="100px">
        <el-form-item label="作用范围">
          <el-radio-group v-model="importForm.scope">
            <el-radio value="GLOBAL">全局（所有项目可用）</el-radio>
            <el-radio value="PROJECT">项目级</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item
          v-if="importForm.scope === 'PROJECT'"
          label="选择项目"
          required
        >
          <project-resource-select
            v-model="importForm.projectId"
            placeholder="请选择项目"
            style="width: 100%"
            filterable
           :projects="projects" />
        </el-form-item>
        <el-form-item label="对象编码" :error="reservedCodeError(importForm.objectCode)"
          ><el-input
            v-model="importForm.objectCode"
            placeholder="如 TaxRequest"
        /></el-form-item>
        <el-form-item label="对象类型">
          <el-radio-group v-model="importForm.objectType">
            <el-radio value="INPUT">输入对象</el-radio
            ><el-radio value="OUTPUT">输出对象</el-radio
            ><el-radio value="INOUT">输入输出</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="JSON 样本">
          <monaco-editor
            v-model:value="importForm.jsonContent"
            language="json"
            height="320px"
          />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="importing" @click="closeConfigurationDialog('importJsonObjectVisible')"
            >取消</el-button
          >
          <el-button v-permission="'object:upload'"
            size="small"
            type="primary"
            :loading="importing"
            @click="doImportJsonObject"
            >导入</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- DDL Import Dialog -->
    <el-dialog
      title="导入 DDL 建表语句"
      v-model="importDdlVisible"
      :before-close="done => closeConfigurationDialog('importDdlVisible', done)"
      width="720px"
      :close-on-click-modal="false"
      :show-close="!importing"
      :close-on-press-escape="!importing"
    >
      <variable-import-help mode="ddl-table" :disabled="importing || !!importForm.ddlSource.trim()" @use-example="importForm.ddlSource = $event" />
      <el-form :disabled="importing" size="small" label-width="100px">
        <el-form-item label="作用范围">
          <el-radio-group v-model="importForm.scope">
            <el-radio value="GLOBAL">全局（所有项目可用）</el-radio>
            <el-radio value="PROJECT">项目级</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item
          v-if="importForm.scope === 'PROJECT'"
          label="选择项目"
          required
        >
          <project-resource-select
            v-model="importForm.projectId"
            placeholder="请选择项目"
            style="width: 100%"
            filterable
           :projects="projects" />
        </el-form-item>
        <el-form-item label="对象类型">
          <el-radio-group v-model="importForm.objectType">
            <el-radio value="INPUT">输入对象</el-radio
            ><el-radio value="OUTPUT">输出对象</el-radio
            ><el-radio value="INOUT">输入输出</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="建表 DDL">
          <monaco-editor
            v-model:value="importForm.ddlSource"
            language="sql"
            height="320px"
          />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="importing" @click="closeConfigurationDialog('importDdlVisible')"
            >取消</el-button
          >
          <el-button v-permission="'object:upload'"
            size="small"
            type="primary"
            :loading="importing"
            @click="doImportDdl"
            >导入</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- Java Constants Import Dialog -->
    <el-dialog
      title="导入 Java 常量类"
      v-model="importJavaConstVisible"
      :before-close="done => closeConfigurationDialog('importJavaConstVisible', done)"
      width="700px"
      :close-on-click-modal="false"
      :show-close="!importing"
      :close-on-press-escape="!importing"
    >
      <variable-import-help mode="java-const" :disabled="importing || !!importForm.javaSource.trim()" @use-example="importForm.javaSource = $event" />
      <el-form :disabled="importing" size="small" label-width="100px">
        <el-form-item label="作用范围">
          <el-radio-group v-model="importForm.scope">
            <el-radio value="GLOBAL">全局（所有项目可用）</el-radio>
            <el-radio value="PROJECT">项目级</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item
          v-if="importForm.scope === 'PROJECT'"
          label="选择项目"
          required
        >
          <project-resource-select
            v-model="importForm.projectId"
            placeholder="请选择项目"
            style="width: 100%"
            filterable
           :projects="projects" />
        </el-form-item>
        <el-form-item label="Java 源码">
          <monaco-editor
            v-model:value="importForm.javaSource"
            language="java"
            height="320px"
          />
        </el-form-item>
        <el-form-item label="或上传文件">
          <el-upload
            action=""
            :before-upload="handleJavaFileSelect"
            :show-file-list="false"
            accept=".java"
          >
            <el-button size="small" :icon="ElIconUpload"
              >选择 .java 文件</el-button
            >
          </el-upload>
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="importing" @click="closeConfigurationDialog('importJavaConstVisible')"
            >取消</el-button
          >
          <el-button v-permission="'constant:upload'"
            size="small"
            type="primary"
            :loading="importing"
            @click="doImportJavaConst"
            >导入</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- JSON Constants Import Dialog -->
    <el-dialog
      :title="importForm.mode === 'json-variable' ? '导入 JSON 输入变量' : '导入 JSON 常量'"
      v-model="importJsonConstVisible"
      :before-close="done => closeConfigurationDialog('importJsonConstVisible', done)"
      width="700px"
      :close-on-click-modal="false"
      :show-close="!importing"
      :close-on-press-escape="!importing"
    >
      <variable-import-help :mode="importForm.mode || 'json-const'" :disabled="importing || !!importForm.jsonContent.trim()" @use-example="importForm.jsonContent = $event" />
      <el-form :disabled="importing" size="small" label-width="100px">
        <el-form-item label="作用范围">
          <el-radio-group v-model="importForm.scope">
            <el-radio value="GLOBAL">全局（所有项目可用）</el-radio>
            <el-radio value="PROJECT">项目级</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item
          v-if="importForm.scope === 'PROJECT'"
          label="选择项目"
          required
        >
          <project-resource-select
            v-model="importForm.projectId"
            placeholder="请选择项目"
            style="width: 100%"
            filterable
           :projects="projects" />
        </el-form-item>
        <el-form-item label="JSON 数据">
          <monaco-editor
            v-model:value="importForm.jsonContent"
            language="json"
            height="320px"
          />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="importing" @click="closeConfigurationDialog('importJsonConstVisible')"
            >取消</el-button
          >
          <el-button v-permission="'constant:upload'"
            size="small"
            type="primary"
            :loading="importing"
            @click="doImportJsonConst"
            >导入</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- Import Result Dialog -->
    <el-dialog title="导入结果" v-model="importResultVisible" width="500px">
      <div class="import-result-body">
        <el-icon
          v-if="importResult.success"
          style="font-size: 48px; color: var(--tianshu-success-text)"
          ><el-icon-success
        /></el-icon>
        <el-icon v-else style="font-size: 48px; color: var(--tianshu-danger-text)"
          ><el-icon-info
        /></el-icon>
        <h3>{{ importResult.success ? '审批草稿已生成' : '导入内容存在冲突' }}</h3>
        <p v-if="importResult.success && importResult.objectCount != null">
          已生成 <b>{{ importResult.objectCount }}</b> 个数据对象审批草稿，涉及
          <b>{{
            importResult.variableCount
          }}</b>
          个字段
        </p>
        <p v-if="importResult.success && importResult.constantCount != null">
          已生成 <b>{{ importResult.constantCount }}</b> 个常量审批草稿
        </p>
        <p v-if="importResult.success && importResult.inputVariableCount != null">已生成 <b>{{ importResult.inputVariableCount }}</b> 个输入变量审批草稿</p>
        <p v-if="!importResult.success">{{ importResult.error }}</p>
        <p v-if="importResult.success">
          生效数据尚未改变，请前往审批管理完成血缘检查、提交与审批。
        </p>
      </div>
      <template v-slot:footer>
        <div>
          <route-button
            v-if="importResult.success"
            size="small"
            type="primary"
            :to="importApprovalLocation()" :navigate="goImportApprovals"
            >前往审批管理</route-button
          >
          <el-button size="small" @click="importResultVisible = false"
            >关闭</el-button
          >
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeRule, reservedCodeError } from '@/utils/reservedContentCode'
import ExampleValueEditor from '@/components/test/ExampleValueEditor.vue'
import SftpDialog from '@/components/sftp/SftpDialog.vue'
import MockRulesPanel from '@/components/test/MockRulesPanel.vue'
import ResourceTestCases from '@/components/common/ResourceTestCases.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
import PageHelp from '@/components/common/PageHelp.vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import GovernancePublishAction from '@/components/GovernancePublishAction.vue'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import governanceWorkspaceMixin from '@/mixins/governanceWorkspaceMixin'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import SqlParameterEditor from '@/components/common/SqlParameterEditor.vue'
import ExternalCallTrace from '@/components/common/ExternalCallTrace.vue'
import ApiSourceBinding from '@/components/common/ApiSourceBinding.vue'
import ProtocolPathPicker from '@/components/common/ProtocolPathPicker.vue'
import ResourcePicker from '@/components/common/ResourcePicker.vue'
import SourceVersionFields from '@/components/common/SourceVersionFields.vue'
import { withSourceVersions } from '@/utils/sourceVersions'
import DerivedVariableEditor from './components/DerivedVariableEditor.vue'
import { createDerivedConfig, validateDerivedConfig, derivedCurrentInputs } from '@/utils/derivedVariable'
import { validateReadOnlyQuery } from '@/utils/sqlQuery'
import { parseSqlParameters, validateSqlParameters } from '@/utils/sqlParameters'
import { markRaw } from 'vue'
import {
  InfoFilled as ElIconInfo,
  CircleCheckFilled as ElIconSuccess,
  Plus as ElIconPlus,
  Edit as ElIconEdit,
  Delete as ElIconDelete,
  Upload as ElIconUpload,
} from '@element-plus/icons-vue'
import {
  listVariables,
  getVariable,
  listVariablesByProject,
  createVariable,
  updateVariable,
  deleteVariable,
  testVariable,
  getVariableSourceOptions,
  previewVariableDraft,
  getVariableOptions,
  saveVariableOptions,
  importJavaConstants,
  importJsonConstants,
  importJsonVariables,
  listFieldValidations,
  createFieldValidationDraft,
  updateFieldValidationDraft,
  changeFieldValidationStatusDraft,
  deleteFieldValidationDraft,
} from '@/api/variable'
import { listProjectOptions as listProjects } from '@/api/project'
import { saveDefaultInput } from '@/api/testData'
import { stringifyExactJson } from '@/utils/exactJson'
import { parseCaseInput } from '@/utils/resourceTestCases'
import { getRuleTestSchema } from '@/api/definition'
import request from '@/api/request'
import {
  importJavaEntity,
  listDataObjects,
  getDataObject,
  validateDataObjectFieldReference,
  importJsonObject,
  importDdlTable,
  deleteDataObject,
  createDataObjectField,
  updateDataObjectField,
  deleteDataObjectField,
  getDataObjectFieldOptions,
  saveDataObjectFieldOptions,
  createOrUpdateDataObject,
} from '@/api/dataObject'
import { getApiConfig } from '@/api/datasource'
import { getDbDatasource } from '@/api/database'
import { getSftpDatasource } from '@/api/sftp'
import { getLibrary } from '@/api/ruleList'
import { loadApiReferenceCatalog } from '@/utils/apiReferenceCatalog'
import {
  VAR_TYPE_FILTER_OPTIONS,
  VAR_TYPE_FORM_OPTIONS,
  varTypeLabel,
  varTypeTagColor,
} from '@/constants/varTypes'
import {
  FIELD_VALIDATION_REGEX_PRESETS,
  findFieldValidationRegexPreset,
} from '@/constants/fieldValidationRegexPresets'
import {
  LIST_COMBINATION_MODES,
  LIST_ITEM_TYPES,
  LIST_MATCH_MODES,
  listCombinationMode,
} from '@/constants/listMatchModes'
import { getExpressionContext } from '@/constants/expressionContexts'
import { formatConstantValue, hasConstantValue } from '@/utils/constantValue'
import {
  clearPageState,
  restorePageState,
  savePageState,
} from '@/utils/pageStateCache'
import {
  collectReferencePaths,
  collectOperandInputPaths,
  collectReferencePathsFromText,
  sampleValueForVarType,
  setPathValue,
} from '@/utils/testParamTemplate'
import { normalizeTestSchema } from '@/utils/testSchema'
import { normalizeTestResult } from '@/utils/testResult'
import { normalizeProjectId, projectPageStateKey, routeProjectId } from '@/utils/projectContext'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import {
  cloneOperand,
  collectOperandReferences,
  operandDisplay,
  validateOperand,
} from '@/utils/operand'
import MonacoEditor from '@/components/MonacoEditor'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import OperandPicker from '@/components/common/OperandPicker.vue'
import VarPicker from '@/components/common/VarPicker.vue'
import DialogResizeHandle from '@/components/common/DialogResizeHandle.vue'
import ConfigLayerGuide from '@/components/common/ConfigLayerGuide.vue'
import ResourcePreflightPanel from '@/components/common/ResourcePreflightPanel.vue'
import ScopeProjectFields from '@/components/common/ScopeProjectFields.vue'
import ManagedDialogFooter from '@/components/common/ManagedDialogFooter.vue'
import configurationDialogsMixin from '@/mixins/configurationDialogsMixin'
import VariableSourceSelector from './components/VariableSourceSelector.vue'
import VariableToolbarActions from './components/VariableToolbarActions.vue'
import LazyFieldTable from './components/LazyFieldTable.vue'
import SourceSummaryCard from '@/components/common/SourceSummaryCard.vue'
import VariableImportHelp from './components/VariableImportHelp.vue'
import { fieldTabs, canViewFieldTab, resourcePermission } from '@/security/builtinPermissions'
import { hasPermission } from '@/security/permissionState'

function isVariableListTimeout(error) {
  return error?.code === 'ECONNABORTED' || error?.code === 'ETIMEDOUT'
}

function definitionReady(code, label, type, scriptName) {
  return !!(code?.trim() && label?.trim() && type && !reservedCodeError(code) && !reservedCodeError(scriptName))
}

function databaseSourceReady(datasourceId, sql, params) {
  if (!datasourceId || validateReadOnlyQuery(sql)) return false
  try {
    return !validateSqlParameters(sql, parseSqlParameters(params))
  } catch {
    return false
  }
}

function missingSftpUploadPath(form) {
  return form.sftpDatasourceId !== 'ENGINE' &&
    !!String(form.sftpFileAddress || '').trim() && !String(form.sftpUploadRemotePath || '').trim()
}

export default {
  mixins: [pageTabState('activeTab', ['list', 'objects', 'constants', 'validations', 'mock']), governanceWorkspaceMixin, configurationDialogsMixin([
    { visible: 'dialogVisible', draft: vm => vm.form, busy: vm => vm.variableSubmitting || vm.objectFieldSubmitting || vm.objectFieldReferenceValidating },
    { visible: 'objectDialogVisible', draft: vm => vm.objectForm, busy: vm => vm.objectSubmitting },
    { visible: 'validationDialogVisible', draft: vm => vm.validationForm, busy: vm => vm.validationSaving },
    { visible: 'optionDialogVisible', draft: vm => vm.optionList, busy: vm => vm.optionSaving },
    ...['importJavaEntityVisible', 'importJsonObjectVisible', 'importDdlVisible', 'importJavaConstVisible', 'importJsonConstVisible'].map(visible => ({ visible, draft: vm => vm.importForm, busy: vm => vm.importing })),
  ])],
  data() {
    return {
      repairValidationCode: false,
      repairObjectCode: false,
      repairVarCode: false,
      activeTab: 'list',
      currentProjectId: '',
      projects: [],
      loading: false,
      variableListError: '',
      variableListRetrying: false,
      lastVariableQuery: '',
      nextVariablePage: null,
      retryVariableAppend: false,
      tableData: [],
      total: 0,
      qp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        projectId: '',
        varType: '',
        varSource: '',
        keyword: '',
        scope: '',
        projectCode: '',
        projectName: '',
        varCode: '',
        varLabel: '',
      },
      projectList: [],
      projectListLoading: false,
      filteredProjectCodes: [],
      filteredProjectNames: [],
      // 变量编码/名称远程搜索
      varCodeLoading: false,
      varLabelLoading: false,
      allVarCodes: [],
      allVarLabels: [],
      filteredVarCodes: [],
      filteredVarLabels: [],
      // 常量编码/名称远程搜索
      constCodeLoading: false,
      constLabelLoading: false,
      allConstCodes: [],
      allConstLabels: [],
      filteredConstCodes: [],
      filteredConstLabels: [],
      // 数据对象名称远程搜索
      objectNameLoading: false,
      allObjectNames: [],
      filteredObjectNames: [],
      dialogVisible: false,
      variableColumns: [
        { key: 'scope', label: '作用范围', required: true },
        { key: 'projectName', label: '项目名称' },
        { key: 'varCode', label: '变量编码', required: true },
        { key: 'varLabel', label: '变量名称' },
        { key: 'scriptName', label: '脚本名称' },
        { key: 'varType', label: '类型' },
        { key: 'varSource', label: '来源' },
        { key: 'defaultValue', label: '默认值' },
        { key: 'valueRange', label: '取值范围' },
      ],
      variableColumnOrder: [
        'scope', 'projectName', 'varCode', 'varLabel', 'scriptName',
        'varType', 'varSource', 'defaultValue', 'valueRange',
      ],
      objectColumns: [
        { key: 'objectCode', label: '对象编码', minWidth: 252, required: true },
        { key: 'objectLabel', label: '对象名称', minWidth: 140 },
        { key: 'scriptName', label: '脚本名称', minWidth: 140 },
        { key: 'scope', label: '作用范围', width: 90, align: 'center' },
        { key: 'projectName', label: '项目名称', minWidth: 120 },
        { key: 'objectType', label: '类型', width: 100, align: 'center' },
        { key: 'source', label: '来源', minWidth: 100, align: 'center' },
        { key: 'fieldCount', label: '字段数', width: 68, align: 'center' },
        { key: 'updateTime', label: '更新时间', width: 165, align: 'center' },
        { key: 'status', label: '状态', width: 132, align: 'center' },
      ],
      objectColumnOrder: [
        'objectCode', 'objectLabel', 'scriptName', 'scope', 'projectName',
        'objectType', 'source', 'fieldCount', 'updateTime', 'status',
      ],
      constantColumns: [
        { key: 'scope', label: '作用范围' }, { key: 'projectName', label: '项目名称' },
        { key: 'varCode', label: '常量编码' }, { key: 'varLabel', label: '常量名称' },
        { key: 'scriptName', label: '脚本名称' }, { key: 'varType', label: '类型' },
        { key: 'defaultValue', label: '常量值（默认）' }, { key: 'updateTime', label: '更新时间' }, { key: 'status', label: '状态' },
      ],
      constantColumnOrder: [
        'scope', 'projectName', 'varCode', 'varLabel', 'scriptName',
        'varType', 'defaultValue', 'updateTime', 'status',
      ],
      validationColumns: [
        { key: 'scope', label: '作用范围' }, { key: 'projectName', label: '项目名称' },
        { key: 'validationCode', label: '校验编码' }, { key: 'validationName', label: '校验名称' },
        { key: 'property', label: '属性' }, { key: 'validationType', label: '校验类型' },
        { key: 'validationValue', label: '校验值' }, { key: 'errorMessage', label: '失败提示' },
        { key: 'status', label: '状态' }, { key: 'updateTime', label: '更新时间' },
      ],
      validationColumnOrder: [
        'scope', 'projectName', 'validationCode', 'validationName', 'property',
        'validationType', 'validationValue', 'errorMessage', 'status', 'updateTime',
      ],
      form: this.initForm(),
      apiConfigOptions: [],
      dbDatasourceOptions: [],
      sftpDatasourceOptions: [],
      listLibraryOptions: [],
      listReferenceOptions: [],
      listReferenceLoadSequence: 0,
      listFunctionOptions: [],
      listReferenceProjectId: null,
      sourceOptionsRequestId: 0,
      objectSourceRequestId: 0,
      objectSourceCatalog: null,
      sourceCatalogLoading: false,
      sourceCatalogKey: '',
      sourceCatalogRequestId: 0,
      sourceCatalog: {
        apiOptions: [],
        databaseOptions: [],
        listOptions: [],
        sftpOptions: [],
      },
      draftPreviewParamsText: '{}',
      draftPreviewResult: null,
      draftPreviewError: '',
      draftPreviewing: false,
      draftPreviewRequestId: 0,

      listItemTypeOptions: LIST_ITEM_TYPES,
      listCombinationModeOptions: LIST_COMBINATION_MODES,
      listMatchModeOptions: LIST_MATCH_MODES,
      listQueryOperandKinds:
        getExpressionContext('LIST_QUERY_VALUE').allowedKinds,
      rules: {
        scope: [
          { required: true, message: '请选择作用范围', trigger: 'change' },
        ],
        projectId: [{ required: true, message: '请选择所属项目', trigger: 'change' }],
        scriptName: [reservedCodeRule],
        varCode: [
          reservedCodeRule,
          { required: true, message: '请输入字段编码', trigger: 'blur' },
        ],
        varLabel: [
          { required: true, message: '请输入字段名称', trigger: 'blur' },
        ],
        varType: [
          { required: true, message: '请选择数据类型', trigger: 'change' },
        ],
      },
      optionDialogVisible: false,
      currentVar: null,
      optionList: [],
      variableTestVisible: false,
      variableTesting: false,
      testTarget: null,
      variableTestRequestId: 0,
      variableTestParamsText: '{}',
      variableTestResult: null,
      variableTestRoot: null,
      sourceDetailVisible: false,
      sourceDetailTarget: null,
      // Data objects
      objLoading: false,
      objectTree: [],
      objectTreeRequestId: 0,
      objectMap: {},
      objectFieldOwner: null,
      objectFieldNode: null,
      objectFieldReferenceVariables: [],
      objectFieldReferenceObjects: [],
      objectReferenceObjectMap: {},
      objectFieldReferenceRequestId: 0,
      objectFieldValidationRequestId: 0,
      objectFieldReferenceValidating: false,
      objectFieldSubmitting: false,
      variableSubmitting: false,
      optionSaving: false,
      optionRequestId: 0,
      objectFieldReferenceMessage: '',
      objectFieldReferenceError: '',
      objectFieldExpandMap: {},
      objectFieldReferenceLoading: false,
      objectReferenceVariableMap: {},
      // 常量列表（分页，与变量接口相同）
      constLoading: false,
      constQp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        keyword: '',
        varType: '',
        scope: '',
        projectCode: '',
        projectName: '',
        varCode: '',
        varLabel: '',
      },
      constantRows: [],
      constantTotal: 0,
      /** 弹窗：编辑数据对象字段（非 rule_variable） */
      isObjectField: false,
      objectFieldParentId: null,
      /** 从常量 Tab 打开新建，锁定来源为 CONSTANT */
      isConstantCreate: false,
      /** 枚举选项弹窗：当前为对象字段上的 ENUM */
      optionTargetIsField: false,
      // Data Object Dialog
      objectDialogVisible: false,
      objectSubmitting: false,

      objectForm: {
        apiRequestOverrides: {},

        lazyLoadReferences: false,
        id: null,
        objectCode: '',
        objectLabel: '',
        scriptName: '',
        scope: '',
        projectId: '',
        objectType: 'INPUT',
        sourceType: 'MANUAL',
        sourceContent: null,
        apiConfigId: '',
        dbDatasourceId: '',
        bindingMode: 'OBJECT',
        resultPath: 'body',
        sql: '',
        params: '[]',
        description: '',
      },
      objectRules: {
        scope: [
          { required: true, message: '请选择作用范围', trigger: 'change' },
        ],
        scriptName: [reservedCodeRule],
        objectCode: [
          reservedCodeRule,
          { required: true, message: '请输入对象编码', trigger: 'blur' },
        ],
        objectLabel: [
          { required: true, message: '请输入对象名称', trigger: 'blur' },
        ],
        projectId: [
          { required: true, message: '请选择所属项目', trigger: 'change' },
        ],
      },
      refreshOnReturn: false,
      // Import
      importing: false,
      importForm: {
        objectType: 'INPUT',
        javaSource: '',
        jsonContent: '',
        ddlSource: '',
        objectCode: '',
        scope: '',
        projectId: '',
      },
      importJavaEntityVisible: false,
      importJsonObjectVisible: false,
      importDdlVisible: false,
      importJavaConstVisible: false,
      importJsonConstVisible: false,
      importResultVisible: false,
      importResult: {},
      // 字段校验规则库
      validationLoading: false,
      validationRows: [],
      validationTotal: 0,
      validationQp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        scope: '',
        projectId: '',
        validationType: '',
        keyword: '',
      },
      validationDialogVisible: false,
      validationOriginalStatus: null,
      validationSaving: false,
      validationForm: this.initFieldValidationForm(),
      fieldValidationRegexPresets: FIELD_VALIDATION_REGEX_PRESETS,
      fieldValidationTypes: [
        { value: 'REQUIRED', label: '必填' },
        { value: 'REGEX', label: '正则表达式' },
        { value: 'MIN_VALUE', label: '最小值' },
        { value: 'MAX_VALUE', label: '最大值' },
        { value: 'MIN_LENGTH', label: '最小长度' },
        { value: 'MAX_LENGTH', label: '最大长度' },
        { value: 'IN', label: '允许值集合' },
        { value: 'NOT_IN', label: '禁用值集合' },
      ],
      varTypeFilterOptions: VAR_TYPE_FILTER_OPTIONS,
      varTypeFormOptions: VAR_TYPE_FORM_OPTIONS,
      // 数据对象 tab 分页与展开
      objPageNum: 1,
      objPageSize: DEFAULT_TABLE_PAGE_SIZE,
      hoveredObjectGuides: [],
      objExpanded: {},
      objectFieldPageMap: {},
      objectFieldPageSize: DEFAULT_TABLE_PAGE_SIZE,
      objQp: {
        scope: '',
        projectCode: '',
        projectName: '',
        sourceType: '',
        objectCode: '',
      },
      /** 铁律四：id → objectCode 映射，供 refObjectId 展示引用对象名 */
      objectIdMap: {},
      ElIconPlus: markRaw(ElIconPlus),
      ElIconEdit: markRaw(ElIconEdit),
      ElIconDelete: markRaw(ElIconDelete),
      ElIconUpload: markRaw(ElIconUpload),
      fieldTabs,
    }
  },
  components: { SftpDialog, ExampleValueEditor, MockRulesPanel, ResourceTestCases, PreviewCodeEditor, DismissibleGuidance,
    SourceSummaryCard, ProjectResourceSelect, GovernancePublishAction,
    GovernanceResourceStatus,
    ApiSourceBinding,
    ProtocolPathPicker,
    ResourcePicker, SourceVersionFields,
    ExternalCallTrace,
    DerivedVariableEditor,
    SqlParameterEditor,
    MonacoEditor,
    OperandPicker,
    VarPicker,
    RemoteFilterSelect,
    ProjectFilterSelect,
    VariableSourceSelector,
    VariableToolbarActions,
    LazyFieldTable,
    VariableImportHelp,
    DialogResizeHandle,
    ConfigLayerGuide,
    GuidanceGroup,
    PageHelp,
    ResourcePreflightPanel,
    ScopeProjectFields,
    ManagedDialogFooter,
    ElIconInfo,
    ElIconSuccess,
  },
  name: 'VariableList',
  beforeUnmount() { this.variableListController?.abort(); this.objectTreeRequestId++; this.sourceOptionsRequestId++; this.objectSourceRequestId++; this.optionRequestId++ },
  deactivated() { this.optionRequestId++; this.refreshOnReturn = true },
  activated() {
    if (!this.refreshOnReturn) return
    this.refreshOnReturn = false
    if (this.activeTab === 'objects') this.loadObjectTree()
    else if (this.activeTab === 'constants') this.loadConstants()
    else if (this.activeTab === 'validations') this.loadFieldValidations()
    else if (this.activeTab === 'list') this.loadData()
  },
  created() {
    this.currentProjectId =
      routeProjectId(
        this.$route,
        this.$store && this.$store.state.currentProject
      ) || ''
    this.restoreCachedState()
    if (!canViewFieldTab(this.activeTab)) this.activeTab = Object.keys(fieldTabs).find(canViewFieldTab) || 'list'
    if (this.currentProjectId) {
      this.qp.projectId = this.currentProjectId
      this.validationQp.projectId = this.currentProjectId
    }
  },
  mounted() {
    if (this.activeTab === 'list') this.loadData()
    this.loadProjects()
    if (this.activeTab === 'objects') this.loadObjectTree()
    if (this.activeTab === 'constants') this.loadConstants()
    if (this.activeTab === 'validations') this.loadFieldValidations()
  },
  watch: {
    'objectForm.scope'() { if (this.objectDialogVisible) this.loadObjectSourceOptions() },
    'objectForm.projectId'() { if (this.objectDialogVisible) { this.loadObjectSourceOptions(); this.loadListExpressionOptions(true, this.objectForm) } },
    form: {
      deep: true,
      handler() {
        if (this.dialogVisible) {
          this.invalidateDraftPreviewFeedback()
        }
      },
    },
    draftPreviewParamsText() {
      if (this.dialogVisible) {
        this.invalidateDraftPreviewFeedback()
      }
    },
  },
  computed: {
    canPickSftp() {
      const id = this.form.sftpDatasourceId
      if (!id) return false
      if (id !== 'ENGINE') return hasPermission('sftp:download')
      return this.form.scope === 'PROJECT'
        ? Boolean(this.form.projectId && hasPermission('builtin-sftp:download', this.form))
        : hasPermission('builtin-sftp:download')
    },
    engineSftpOptions() {
      return [...(hasPermission('builtin-sftp:view', { scope: 'GLOBAL' }) ? [{ id: 'ENGINE', name: '引擎内置 SFTP' }] : []), ...this.sourceCatalog.sftpOptions]
    },
    preflightConfigSignature() {
      if (!this.form || !this.form.id || this.isObjectField) return ''
      return JSON.stringify({
        id: this.form.id,
        status: this.form.status,
        varSource: this.form.varSource,
        sourceConfig: this.form.sourceConfig,
        updateTime: this.form.updateTime,
      })
    },
    dbSampleFields() {
      let params
      try { params = parseSqlParameters(this.form.dbParams) } catch (e) { return [] }
      const seen = new Set()
      return params.filter(value => value && value.kind === 'REFERENCE' && value.refType === 'VARIABLE').flatMap(value => {
        const key = `${value.refType}:${value.refId}`
        const option = this.listReferenceOptions.find(item => `${item._refType}:${item._varId}` === key)
        if (!option || seen.has(key)) return []
        seen.add(key)
        return [{ key, code: option.varCode, label: option.varLabelText || option.varLabel || option.varCode, type: option.varType }]
      })
    },
    draftDatabaseRows() {
      const rows = this.draftPreviewResult && this.draftPreviewResult.databaseRows
      return Array.isArray(rows) ? rows : null
    },
    dbResultChoices() {
      return (this.draftDatabaseRows || []).slice(0, 5).flatMap((row, index) => [
        { path: String(index), label: `第 ${index + 1} 行（对象）` },
        ...Object.keys(row || {}).filter(key => !key.includes('.')).map(key => ({ path: `${index}.${key}`, label: `第 ${index + 1} 行 · ${key}` })),
      ])
    },
    standaloneVars() {
      return this.tableData || []
    },
    standaloneTotal() {
      return this.total
    },
    visibleObjectColumns() {
      return this.objectColumnOrder.map(key => this.objectColumns.find(column => column.key === key))
    },
    objectTableRows() {
      const start = (this.objPageNum - 1) * this.objPageSize
      const rows = []
      for (const node of this.filteredObjectTree.slice(start, start + this.objPageSize)) {
        const { id, objectCode } = node.object
        const expanded = this.objExpanded[id] === true
        const objectKey = `object:${id}`
        rows.push(markRaw({ key: objectKey, guides: [objectKey], node, code: objectCode, scriptName: node.object.scriptName?.trim() ? node.object.scriptName : objectCode,
          depth: 0, expandable: !!node.variables?.length, expanded }))
        if (!expanded) continue
        const expandedKeys = new Set(this.objectFieldExpandedKeys(node).map(String))
        // 同一组兄弟字段共享一条竖线，祖先线随子树延续。
        const fieldGuides = [objectKey, `children:${objectKey}`]
        const stack = this.paginatedObjectFields(node).map(field => ({ field, guides: fieldGuides })).reverse()
        while (stack.length) {
          const { field, guides } = stack.pop()
          const children = field.children || []
          const fieldExpanded = expandedKeys.has(String(field.id))
          const key = `field:${id}:${field.id}`
          rows.push(markRaw({ key, node, field, guides, depth: guides.length - 1, index: rows.length, code: field.varCode,
            scriptName: Object.hasOwn(field, 'originalScriptName') ? field.originalScriptName : field.scriptName,
            expandable: children.length > 0, expanded: fieldExpanded }))
          if (fieldExpanded && children.length) {
            const childGuides = [...guides, key]
            for (let i = children.length - 1; i >= 0; i--) stack.push({ field: children[i], guides: childGuides })
          }
        }
        if (this.objectFieldNeedsPaging(node)) rows.push(markRaw({ key: `pager:${id}`, node, depth: 1, pager: true }))
      }
      return rows
    },
    filteredObjectTree() {
      const { scope, projectCode, projectName, sourceType, objectCode } =
        this.objQp
      return (this.objectTree || []).filter((node) => {
        const obj = node.object
        if (scope && obj.scope !== scope) return false
        if (
          projectCode &&
          obj.projectCode &&
          !obj.projectCode.toLowerCase().includes(projectCode.toLowerCase())
        )
          return false
        if (
          projectName &&
          obj.projectName &&
          !obj.projectName.toLowerCase().includes(projectName.toLowerCase())
        )
          return false
        if (sourceType && obj.sourceType !== sourceType) return false
        if (
          objectCode &&
          obj.objectCode &&
          !obj.objectCode.toLowerCase().includes(objectCode.toLowerCase())
        )
          return false
        return true
      })
    },
    primaryCreateLabel() {
      if (this.activeTab === 'validations') return '新建校验规则'
      if (this.activeTab === 'constants') return '新建常量'
      if (this.activeTab === 'objects') return '新建对象'
      return '新建字段'
    },
    /** 变量/对象字段/常量 弹窗标题 */
    variableDialogTitle() {
      if (this.isObjectField)
        return this.form.id ? '编辑对象字段' : '添加对象字段'
      if (this.form.id) return '编辑字段'
      if (this.isConstantCreate) return '新建常量'
      return '新建字段'
    },
    objectSourceIssue() {
      const { sourceType, apiConfigId, dbDatasourceId } = this.objectForm
      const api = sourceType === 'API'
      if (!api && sourceType !== 'DB') return ''
      const id = api ? apiConfigId : dbDatasourceId
      if (!id || !this.objectSourceCatalog) return ''
      const options = api ? this.objectSourceCatalog.apiOptions : this.objectSourceCatalog.databaseOptions
      return options.some(item => String(item.id) === String(id))
        ? '' : '当前范围内原来源不可用，请重新选择或切回原范围'
    },
    objectConfigurationChecklist() {
      const form = this.objectForm
      const scoped = form.scope === 'GLOBAL' || (form.scope === 'PROJECT' && !!form.projectId)
      const defined = scoped && definitionReady(form.objectCode, form.objectLabel, form.objectType, form.scriptName)
      let sourced = !!form.sourceType
      let help = '配置来源类型和懒加载策略'
      if (form.sourceType === 'API') {
        sourced = !!form.apiConfigId && !!this.objectSourceCatalog
        help = '选择接口并确认绑定方式'
      } else if (form.sourceType === 'DB') {
        sourced = !!this.objectSourceCatalog && databaseSourceReady(form.dbDatasourceId, form.sql, form.params)
        help = '选择数据库并配置查询 SQL 和参数'
      }
      return [
        { key: 'scope', label: '确定归属', help: '选择全局或具体项目', ready: scoped },
        { key: 'definition', label: '填写定义', help: '补充编码、名称和类型，脚本名可选', ready: defined },
        { key: 'capability', label: '设置能力', help: this.objectSourceIssue || help, ready: defined && sourced && !this.objectSourceIssue },
      ]
    },
    objectConfigurationReadyCount() {
      return this.objectConfigurationChecklist.filter((item) => item.ready).length
    },
    objectHasExternalSource() {
      return ['API', 'DB'].includes(String(this.objectFieldOwner?.sourceType || '').toUpperCase())
    },
    objectFieldApiId() {
      if (this.objectFieldOwner?.sourceType !== 'API') return null
      return this.parseJsonSafe(this.objectFieldOwner.sourceContent, {}).apiConfigId
    },
    sourceCatalogCounts() {
      return {
        API: this.sourceCatalog.apiOptions.length,
        DB: this.sourceCatalog.databaseOptions.length,
        LIST: this.sourceCatalog.listOptions.length,
        SFTP: this.engineSftpOptions.length,
      }
    },
    compatibleListOptions() {
      return this.sourceCatalog.listOptions.map((item) => ({
        ...item,
        listName: item.name,
        listCode: item.code,
      }))
    },
    objectFieldReferenceValue() {
      if (this.form.refVariableId) return `VARIABLE:${this.form.refVariableId}`
      if (this.form.refObjectId) return `OBJECT:${this.form.refObjectId}`
      return ''
    },
    objectFieldReferenceGroups() {
      return [
        { label: '变量', options: this.objectFieldReferenceOptions.filter(item => item._referenceType === 'VARIABLE') },
        { label: '常量', options: this.objectFieldReferenceOptions.filter(item => item._referenceType === 'CONSTANT') },
        { label: '数据对象', options: this.objectFieldReferenceOptions.filter(item => item._referenceType === 'OBJECT') },
      ].filter(group => group.options.length)
    },
    objectFieldReferenceOptions() {
      const owner = this.objectFieldOwner
      const fieldType = this.form && this.form.varType
      if (!owner || !fieldType) return []
      const available = item => {
        if (!item || item.status !== 1) return false
        if (item.scope === 'GLOBAL') return true
        return owner.scope === 'PROJECT' && item.scope === 'PROJECT' && String(item.projectId) === String(owner.projectId)
      }
      const variables = this.objectFieldReferenceBlockedReason ? [] : this.objectFieldReferenceVariables
        .filter(item => available(item) && this.objectFieldReferenceTypeCompatible(fieldType, item.varType))
        .map(item => ({ ...item, _referenceType: item.varSource === 'CONSTANT' ? 'CONSTANT' : 'VARIABLE' }))
      const objects = this.canReferenceObjectType(this.form) ? this.objectFieldReferenceObjects
        .filter(item => available(item) && String(item.id) !== String(owner.id))
        .map(item => ({ ...item, _referenceType: 'OBJECT' })) : []
      return [...variables, ...objects]
    },
    objectFieldReferencePickerOptions() {
      return this.objectFieldReferenceOptions.map(item => {
        const isObject = item._referenceType === 'OBJECT'
        const code = item.objectCode || item.scriptName || item.varCode || ''
        const label = item.objectLabel || item.varLabel || code
        return {
          ...item,
          _varId: item.id,
          _refType: isObject ? 'OBJECT' : 'VARIABLE',
          varCode: code,
          varLabel: label,
          varLabelText: label,
          _ref: {
            category: isObject ? 'object' : item._referenceType === 'CONSTANT' ? 'constant' : 'standalone',
            objectCode: item.objectCode,
            objectLabel: item.objectLabel,
          },
        }
      })
    },
    objectFieldReferenceBlockedReason() {
      if (this.form.referenceMode === 'STRUCTURE') return ''
      if (!this.isObjectField || !this.objectFieldNode) return ''
      const parentId = this.form && this.form.parentFieldId
      let current = parentId
      const fields = this.flattenObjectFields(this.objectFieldNode.variables)
      const byId = Object.fromEntries(fields.map((field) => [field.id, field]))
      const visited = new Set()
      while (current && !visited.has(current)) {
        visited.add(current)
        const parent = byId[current]
        if (!parent) return ''
        if (['LIST', 'ARRAY', 'SET'].includes(String(parent.varType).toUpperCase())) {
          return '列表元素内部字段不能直接取变量或常量值，请在列表字段上整体引用；内部对象仍可关联数据对象结构。'
        }
        current = parent.parentFieldId
      }
      return ''
    },
    variableConfigurationChecklist() {
      const scoped =
        this.form.scope === 'GLOBAL' ||
        (this.form.scope === 'PROJECT' && !!this.form.projectId)
      const defined = scoped && definitionReady(this.form.varCode, this.form.varLabel, this.form.varType, this.form.scriptName)
      let sourced = ['INPUT', 'COMPUTED'].includes(this.form.varSource)
      if (this.form.varSource === 'CONSTANT') {
        sourced = hasConstantValue(this.form.defaultValue, this.form.varType)
      } else if (this.form.varSource === 'API') {
        sourced = !!this.form.apiConfigId
      } else if (this.form.varSource === 'DB') {
        sourced = databaseSourceReady(this.form.dbDatasourceId, this.form.dbSql, this.form.dbParams)
      } else if (this.form.varSource === 'SFTP') {
        sourced = !!this.form.sftpDatasourceId && !missingSftpUploadPath(this.form) && (this.form.sftpPathMode === 'FIELD'
          ? !!this.form.sftpPathOperand?.refId : !!String(this.form.sftpRemotePath || '').trim())
      } else if (this.form.varSource === 'LIST') {
        sourced =
          this.form.listIds.length > 0 &&
          this.form.listQueryOperands.length > 0 &&
          this.form.listQueryOperands.every(
            (operand) =>
              validateOperand(operand, {
                allowedKinds: this.listQueryOperandKinds,
              }).length === 0
          )
      } else if (this.form.varSource === 'DERIVED') {
        sourced = !validateDerivedConfig(this.form.derivedConfig)
      }
      const requiresPreview = ['API', 'DB', 'SFTP', 'LIST', 'DERIVED'].includes(
        this.form.varSource
      )
      const sourceReady = defined && sourced
      return [
        { key: 'scope', label: '确定归属', help: '选择全局或具体项目', ready: scoped },
        { key: 'definition', label: '填写定义', help: '补充编码、名称和类型', ready: defined },
        {
          key: 'source',
          label: '配置取值',
          help: '选择来源并完成必填项',
          ready: sourceReady,
        },
        {
          key: 'validation',
          label: '验证结果', optional: true,
          help: requiresPreview ? '用样例参数预览一次取值' : '该来源无需在线预览',
          ready:
            sourceReady &&
            (requiresPreview ? this.draftPreviewResult !== null : true),
        },
      ]
    },
    variableConfigurationReadyCount() {
      return this.variableConfigurationChecklist.filter((item) => !item.optional && item.ready)
        .length
    },
    /** 数据对象弹窗标题 */
    objectDialogTitle() {
      return this.objectForm.id ? '编辑数据对象' : '新建数据对象'
    },
    testInputMappings() { return this.testTarget ? this.sourceInputFields(this.testTarget) : [] },
    testDialogHint() {
      if (this.testTarget && this.testTarget.varSource === 'API') {
        return '已优先加载外数 API 中保存的测试样例；没有样例时会根据接口请求参数生成完整入参 JSON。'
      }
      if (this.testTarget && this.testTarget.varSource === 'DB') {
        return '请输入数据库查询变量依赖的上下文字段，系统会按 SQL 参数顺序取值。'
      }
      if (this.testTarget && this.testTarget.varSource === 'LIST') {
        return '请输入名单查询字段对应的上下文值，系统会按名单匹配方式返回命中结果。'
      }
      return '请输入该变量取数所需的上下文字段。'
    },
    listCombinationDescription() {
      return listCombinationMode(this.form.listCombinationMode).description
    },
    selectedFieldValidationRegexPreset() {
      const preset = findFieldValidationRegexPreset(
        this.validationForm.validationValue
      )
      return preset ? preset.value : ''
    },
    fieldValidationValueHint() {
      return (
        {
          REGEX: '如：^1\\d{10}$',
          MIN_VALUE: '请输入最小数值',
          MAX_VALUE: '请输入最大数值',
          MIN_LENGTH: '请输入最小长度（整数）',
          MAX_LENGTH: '请输入最大长度（整数）',
          IN: '多个值用英文逗号分隔',
          NOT_IN: '多个值用英文逗号分隔',
        }[this.validationForm.validationType] || '请输入校验值'
      )
    },
  },
  methods: {
    canViewFieldTab,
    resourcePermission,
    reservedCodeError,
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    changeVariableApi(id) {
      if (String(id || '') === String(this.form.apiConfigId || '')) return
      Object.assign(this.form, { apiConfigId: id || '', apiRequestOverrides: {}, apiResultPath: 'body' })
      this.resetDraftPreview()
    },
    changeObjectApi(id) {
      if (String(id || '') === String(this.objectForm.apiConfigId || '')) return
      Object.assign(this.objectForm, { apiConfigId: id || '', apiRequestOverrides: {}, resultPath: 'body' })
    },
    isVariableColumnVisible(key) {
      return this.variableColumnOrder.includes(key)
    },
    handleVariableRowCommand(command, row) {
      if (!hasPermission(resourcePermission('variable', row, command === 'delete' ? 'delete' : 'edit'))) { this.$message.warning('当前账号没有字段编辑权限'); return }
      if (command === 'options') return this.handleOptions(row)
      if (command === 'delete') return this.handleDelete(row)
    },
    dbSampleValue(field) { const params = this.parseJsonSafe(this.draftPreviewParamsText, {}); const value = params[field.code]; return value == null ? '' : String(value) },
    setDbSampleValue(field, value) {
      let params
      try {
        params = JSON.parse(this.draftPreviewParamsText || '{}')
        if (!params || Array.isArray(params) || typeof params !== 'object') throw new Error('invalid')
      } catch (e) { this.$message.warning('样例参数 JSON 无效，请先修正；原内容已保留'); return }
      if (value === '') delete params[field.code]
      else {
        let typed = value
        if (['INTEGER', 'LONG', 'NUMBER', 'DOUBLE', 'FLOAT', 'DECIMAL'].includes(field.type) && Number.isFinite(Number(value))) typed = Number(value)
        else if (field.type === 'BOOLEAN' && ['true', 'false'].includes(value)) typed = value === 'true'
        params = { ...params, [field.code]: typed }
      }
      this.draftPreviewParamsText = JSON.stringify(params, null, 2)
    },
    onTabClick(tab) {
      const rawName = tab && (tab.paneName ?? tab.name ?? tab.props?.name)
      const name = rawName && typeof rawName === 'object'
        ? rawName.value
        : rawName
      if (name) this.activeTab = name
      this.saveCachedState()
      if (name === 'objects') this.loadObjectTree()
      if (name === 'constants') this.loadConstants()
      if (name === 'validations') return this.loadFieldValidations()
    },
    restoreCachedState() {
      const state = restorePageState(projectPageStateKey('VariableList', this.currentProjectId))
      if (state.activeTab) this.activeTab = state.activeTab
      if (state.qp) this.qp = { ...this.qp, ...state.qp }
      if (state.constQp) this.constQp = { ...this.constQp, ...state.constQp }
      if (state.objQp) this.objQp = { ...this.objQp, ...state.objQp }
      if (state.objPageNum) this.objPageNum = state.objPageNum
      if (state.objPageSize) this.objPageSize = state.objPageSize
      if (state.objectFieldPageMap)
        this.objectFieldPageMap = state.objectFieldPageMap
      if (state.objExpanded) this.objExpanded = state.objExpanded
      if (state.objectFieldExpandMap) this.objectFieldExpandMap = state.objectFieldExpandMap
    },
    saveCachedState() {
      savePageState(projectPageStateKey('VariableList', this.currentProjectId), {
        activeTab: this.activeTab,
        qp: this.qp,
        constQp: this.constQp,
        objQp: this.objQp,
        objPageNum: this.objPageNum,
        objPageSize: this.objPageSize,
        objectFieldPageMap: this.objectFieldPageMap,
        objExpanded: this.objExpanded,
        objectFieldExpandMap: this.objectFieldExpandMap,
      })
    },
    initForm() {
      return {
        id: null,
        scope: '',
        projectId: '',
        varCode: '',
        varLabel: '',
        varType: 'STRING',
        varSource: 'INPUT',
        sourceConfig: '',
        recordResult: false,
        derivedConfig: createDerivedConfig(),
        apiConfigId: '',
        apiRequestOverrides: {},
        apiResultPath: 'body',
        apiForceRefresh: false,
        apiExceptionStrategy: 'ERROR',
        apiFallbackValue: '',
        dbDatasourceId: '',
        dbSql: '',
        dbParams: '[]',
        dbResultPath: '',
        dbMaxRows: 1000,
        dbMaxContentBytes: 0,
        dbQueryTimeoutSeconds: 0,
        dbForceRefresh: false,
        dbExceptionStrategy: 'ERROR',
        dbFallbackValue: '',
        sftpDatasourceId: '',
        sftpRemotePath: '',
        sftpPathMode: 'TEMPLATE',
        sftpPathOperand: null,
        sftpFileAddress: '',
        sftpUploadRemotePath: '',
        sftpUploadTimeoutMs: 30000,
        sftpOutputFormat: 'TEXT',
        sftpCharset: 'UTF-8',
        sftpExceptionStrategy: 'ERROR',
        sftpFallbackValue: '',
        sftpCacheSeconds: 0,
        sftpRetryCount: 2,
        sftpRetryBackoffMs: 200,
        sftpRetryBackoffMultiplier: 2,
        listIds: [],
        listQueryOperands: [null],
        listCombinationMode: 'ANY_FIELD_ANY_LIST',
        listMatchMode: 'IN_LIST',
        listItemTypes: [],
        listReturnMode: 'NUMBER',
        refObjectCode: '',
        refVariableId: null,
        defaultValue: '',
        valueRange: '',
        exampleValue: '',
        sortOrder: 0,
        status: 1,
        description: '',
      }
    },
    initFieldValidationForm() {
      return {
        id: null,
        scope: '',
        projectId: '',
        validationCode: '',
        validationName: '',
        validationType: 'REQUIRED',
        validationValue: '',
        errorMessage: '',
        description: '',
        status: 1,
      }
    },
    async onVarSourceChange(source) {
      if (source === 'API') await this.loadListExpressionOptions(true)
      this.resetDraftPreview()
      if (source === 'LIST')
        this.onListReturnModeChange(this.form.listReturnMode)
      await this.loadVariableSourceCatalog(true)
      if (['LIST', 'DB', 'SFTP', 'DERIVED'].includes(source)) await this.loadListExpressionOptions()
    },
    async onVariableProjectChange() {
      if (this.form.varSource === 'API') await this.loadListExpressionOptions(true)
      this.listReferenceProjectId = null
      this.resetDraftPreview()
      await this.loadVariableSourceCatalog(true)
      if (['LIST', 'DB', 'SFTP', 'DERIVED'].includes(this.form.varSource)) await this.loadListExpressionOptions()
    },
    resetDraftPreview() {
      this.draftPreviewParamsText = '{}'
      this.invalidateDraftPreviewFeedback()
    },
    invalidateDraftPreviewFeedback() {
      this.draftPreviewRequestId++
      this.draftPreviewResult = null
      this.draftPreviewError = ''
      this.draftPreviewing = false
    },
    async loadVariableSourceCatalog(clearInvalid = false) {
      const requestId = ++this.sourceCatalogRequestId
      const scope = this.form.scope
      const projectId = scope === 'GLOBAL' ? 0 : this.form.projectId
      if (!scope || (scope === 'PROJECT' && !projectId)) {
        this.sourceCatalogLoading = false
        this.sourceCatalogKey = ''
        this.sourceCatalog = {
          apiOptions: [],
          databaseOptions: [],
          listOptions: [],
          sftpOptions: [],
        }
        if (clearInvalid) this.clearIncompatibleSourceSelection()
        return
      }
      const key = scope + ':' + projectId
      if (key === this.sourceCatalogKey) {
        this.sourceCatalogLoading = false
        if (clearInvalid) this.clearIncompatibleSourceSelection()
        return
      }
      this.sourceCatalogLoading = true
      try {
        const response = await getVariableSourceOptions({ scope, projectId })
        if (requestId !== this.sourceCatalogRequestId) return
        const data = (response && response.data) || response || {}
        this.sourceCatalog = {
          apiOptions: Array.isArray(data.apiOptions) ? data.apiOptions : [],
          databaseOptions: Array.isArray(data.databaseOptions)
            ? data.databaseOptions
            : [],
          listOptions: Array.isArray(data.listOptions) ? data.listOptions : [],
          sftpOptions: Array.isArray(data.sftpOptions) ? data.sftpOptions : [],
        }
        this.sourceCatalogKey = key
        if (clearInvalid) this.clearIncompatibleSourceSelection()
      } catch (e) {
        if (requestId !== this.sourceCatalogRequestId) return
        this.sourceCatalogKey = ''
        this.sourceCatalog = {
          apiOptions: [],
          databaseOptions: [],
          listOptions: [],
          sftpOptions: [],
        }
        this.$message.warning('可用取值来源加载失败，请稍后重试')
      } finally {
        if (requestId === this.sourceCatalogRequestId) {
          this.sourceCatalogLoading = false
        }
      }
    },
    clearIncompatibleSourceSelection() {
      let cleared = false
      if (
        this.form.varSource === 'API' &&
        this.form.apiConfigId &&
        !this.sourceCatalog.apiOptions.some(
          (item) => String(item.id) === String(this.form.apiConfigId)
        )
      ) {
        this.form.apiConfigId = ''
        cleared = true
      }
      if (
        this.form.varSource === 'DB' &&
        this.form.dbDatasourceId &&
        !this.sourceCatalog.databaseOptions.some(
          (item) => String(item.id) === String(this.form.dbDatasourceId)
        )
      ) {
        this.form.dbDatasourceId = ''
        cleared = true
      }
      if (
        this.form.varSource === 'SFTP' &&
        this.form.sftpDatasourceId &&
        !this.engineSftpOptions.some(
          (item) => String(item.id) === String(this.form.sftpDatasourceId)
        )
      ) {
        this.form.sftpDatasourceId = ''
        cleared = true
      }
      const compatibleListIds = (this.form.listIds || []).filter((id) =>
        this.sourceCatalog.listOptions.some(
          (item) => String(item.id) === String(id)
        )
      )
      if (
        this.form.varSource === 'LIST' &&
        compatibleListIds.length !== this.form.listIds.length
      ) {
        this.form.listIds = compatibleListIds
        cleared = true
      }
      if (cleared) {
        this.$message.warning('原取值来源不属于当前范围，请重新选择')
      }
    },
    async previewDraftVariable() {
      const payload = this.buildVariablePayload()
      if (!payload) return
      const params = this.parseSourceJson(
        this.draftPreviewParamsText,
        '样例参数',
        {}
      )
      if (params == null) return
      if (Array.isArray(params) || typeof params !== 'object') {
        this.$message.warning('样例参数必须是 JSON 对象')
        return
      }
      const requestId = ++this.draftPreviewRequestId
      this.draftPreviewResult = null
      this.draftPreviewError = ''
      this.draftPreviewing = true
      try {
        const response = await previewVariableDraft(payload, params)
        if (requestId !== this.draftPreviewRequestId) return
        this.draftPreviewResult = (response && response.data) || response
        this.draftPreviewError = ''
        this.$message.success('取值预览成功')
      } catch (error) {
        if (requestId !== this.draftPreviewRequestId) return
        this.draftPreviewResult = null
        this.draftPreviewError =
          (error && String(error.message || '').trim()) ||
          '取值预览失败，请检查来源配置'
        if (!error || !error.requestErrorNotified) {
          this.$message.error(this.draftPreviewError)
        }
      } finally {
        if (requestId === this.draftPreviewRequestId) {
          this.draftPreviewing = false
        }
      }
    },
    async generateDerivedSample() {
      const payload = this.buildVariablePayload()
      if (!payload) return
      try {
        const response = await request.post('/rule/variable/derived-schema', payload)
        const schema = normalizeTestSchema(response)
        this.draftPreviewParamsText = this.formatJson(schema.sampleParams)
      } catch (error) {
        if (!error.requestErrorNotified) this.$message.error(error.message || '上游入参生成失败')
      }
    },
    async loadVariableSourceOptions(source, owner) {
      const requestId = ++this.sourceOptionsRequestId
      const config = this.parseJson(owner && owner.sourceConfig, {})
      const sources = {
        API: { permission: 'datasource:view', loader: getApiConfig, ids: [config.apiConfigId], target: 'apiConfigOptions' },
        DB: { permission: 'database:view', loader: getDbDatasource, ids: [config.datasourceId], target: 'dbDatasourceOptions' },
        SFTP: { permission: 'sftp:view', loader: getSftpDatasource, ids: [config.sftpDatasourceId], target: 'sftpDatasourceOptions' },
        LIST: { permission: 'list:view', loader: getLibrary, ids: config.listIds || [], target: 'listLibraryOptions' },
      }
      const selected = sources[source]
      if (selected && hasPermission(selected.permission)) {
        const ids = [...new Set(selected.ids.filter(id => id != null && id !== ''))]
        try {
          const records = await Promise.all(ids.map(async id => {
            const response = await selected.loader(id)
            if (response?.data?.id == null || String(response.data.id) !== String(id)) throw new Error('来源详情响应缺少对应资源 ID')
            return response.data
          }))
          if (requestId !== this.sourceOptionsRequestId) return false
          const keys = new Set(ids.map(String))
          this[selected.target] = [...this[selected.target].filter(item => !keys.has(String(item.id))), ...records]
        } catch (error) {
          if (requestId === this.sourceOptionsRequestId) this.$message.warning('来源详情加载失败，请重试：' + error.message)
          return false
        }
      }
      if (['LIST', 'DB', 'SFTP', 'DERIVED'].includes(source)) await this.loadListExpressionOptions(false, owner || this.form)
      return requestId === this.sourceOptionsRequestId
    },
    async loadListExpressionOptions(force = false, owner = this.form) {
      const sequence = ++this.listReferenceLoadSequence
      const projectId = owner.scope === 'GLOBAL' ? 0 : owner.projectId
      if (projectId === '' || projectId == null) {
        this.listReferenceOptions = []
        this.listFunctionOptions = []
        return
      }
      if (
        !force && String(this.listReferenceProjectId) === String(projectId) &&
        this.listReferenceOptions.length
      )
        return
      try {
        const catalog = await loadApiReferenceCatalog(projectId)
        if (sequence !== this.listReferenceLoadSequence) return
        this.listReferenceOptions = catalog.vars.filter(
          (option) => {
            return !(
              owner.id != null &&
              option._refType === 'VARIABLE' &&
              String(option._varId) === String(owner.id)
            )
          }
        )
        this.listFunctionOptions = catalog.functions
        if (catalog.errors.length) this.$message.warning(catalog.errors.join('；'))
        this.listReferenceProjectId = projectId
      } catch (e) {
        if (sequence !== this.listReferenceLoadSequence) return
        this.listReferenceOptions = []
        this.listFunctionOptions = []
        this.$message.warning('查询字段加载失败，请检查项目后重试')
      }
    },
    applySourceConfigToForm() {
      const config = this.parseJsonSafe(this.form.sourceConfig, {})
      this.form.sourceVersions = config.sourceVersions || []
      if (this.form.varSource === 'DERIVED') {
        this.form.derivedConfig = { ...createDerivedConfig(), ...config }
      } else if (this.form.varSource === 'API') {
        this.form.apiRequestOverrides = config.requestOverrides || {}
        this.form.apiConfigId = config.apiConfigId || ''
        this.form.apiResultPath = config.resultPath || 'body'
        this.form.apiForceRefresh = config.forceRefresh === true
        this.form.apiExceptionStrategy = config.exceptionStrategy || 'ERROR'
        this.form.apiFallbackValue =
          config.fallbackValue != null ? String(config.fallbackValue) : ''
      } else if (this.form.varSource === 'DB') {
        this.form.dbDatasourceId =
          config.dbDatasourceId || config.datasourceId || ''
        this.form.dbSql = config.sql || ''
        this.form.dbParams = this.stringifyConfig(config.params || [])
        this.form.dbResultPath = config.resultPath || ''
        this.form.dbMaxRows = config.maxRows ?? 1000
        this.form.dbMaxContentBytes = config.maxContentBytes ?? 0
        this.form.dbQueryTimeoutSeconds = config.queryTimeoutSeconds ?? 0
        this.form.dbForceRefresh = config.forceRefresh === true
        this.form.dbExceptionStrategy = config.exceptionStrategy || 'ERROR'
        this.form.dbFallbackValue =
          config.fallbackValue != null ? String(config.fallbackValue) : ''
      } else if (this.form.varSource === 'SFTP') {
        this.form.sftpDatasourceId = config.engineSftp ? 'ENGINE' : config.sftpDatasourceId || ''
        this.form.sftpPathMode = config.remotePath?.kind === 'REFERENCE' ? 'FIELD' : 'TEMPLATE'
        this.form.sftpPathOperand = this.form.sftpPathMode === 'FIELD' ? config.remotePath : null
        this.form.sftpRemotePath = typeof config.remotePath === 'string' ? config.remotePath : ''
        this.form.sftpOutputFormat = config.outputFormat || 'TEXT'
        this.form.sftpCharset = config.charset || 'UTF-8'
        this.form.sftpExceptionStrategy = config.exceptionStrategy || 'ERROR'
        this.form.sftpFallbackValue = config.fallbackValue != null ? String(config.fallbackValue) : ''
        this.form.sftpFileAddress = config.fileAddress || ''
        this.form.sftpUploadRemotePath = config.uploadRemotePath || ''
        this.form.sftpUploadTimeoutMs = config.uploadTimeoutMs ?? 30000
        this.form.sftpCacheSeconds = config.cacheSeconds ?? 0
        this.form.sftpRetryCount = config.retryCount ?? 2
        this.form.sftpRetryBackoffMs = config.retryBackoffMs ?? 200
        this.form.sftpRetryBackoffMultiplier = config.retryBackoffMultiplier ?? 2
      } else if (this.form.varSource === 'LIST') {
        this.form.listIds = Array.isArray(config.listIds)
          ? config.listIds.slice()
          : []
        this.form.listQueryOperands =
          Array.isArray(config.queryOperands) && config.queryOperands.length
            ? config.queryOperands.map(cloneOperand)
            : [null]
        this.form.listCombinationMode =
          config.combinationMode || 'ANY_FIELD_ANY_LIST'
        this.form.listMatchMode = config.matchMode || 'IN_LIST'
        this.form.listItemTypes = Array.isArray(config.itemTypes)
          ? config.itemTypes.slice()
          : []
        this.form.listReturnMode = config.returnMode || 'NUMBER'
        this.onListReturnModeChange(this.form.listReturnMode)
      }
    },
    parseJsonSafe(text, fallback) {
      if (!text || !String(text).trim()) return fallback
      try {
        return JSON.parse(text)
      } catch (e) {
        return fallback
      }
    },
    stringifyConfig(value) {
      return JSON.stringify(value == null ? {} : value, null, 2)
    },
    buildVariablePayload() {
      const payload = { ...this.form }
      if (payload.varSource === 'DERIVED') {
        const error = validateDerivedConfig(payload.derivedConfig)
        if (error) { this.$message.warning(error); return null }
        payload.sourceConfig = JSON.stringify(payload.derivedConfig)
      } else if (payload.varSource === 'API') {
        if (!payload.apiConfigId) {
          this.$message.warning('请选择接口配置')
          return null
        }
        payload.sourceConfig = JSON.stringify({
          apiConfigId: payload.apiConfigId,
          ...withSourceVersions(payload.sourceVersions, 'EXTERNAL_API', [payload.apiConfigId]),
          requestOverrides: payload.apiRequestOverrides || {},
          resultPath: payload.apiResultPath || 'body',
          forceRefresh: payload.apiForceRefresh === true,
          exceptionStrategy: payload.apiExceptionStrategy || 'ERROR',
          fallbackValue: payload.apiFallbackValue || null,
        })
      } else if (payload.varSource === 'DB') {
        if (!payload.dbDatasourceId) {
          this.$message.warning('请选择数据库源')
          return null
        }
        if (!payload.dbSql || !payload.dbSql.trim()) {
          this.$message.warning('请输入查询 SQL')
          return null
        }
        const params = this.parseSourceJson(payload.dbParams, 'SQL 参数', [])
        if (params == null) return null
        if (!Array.isArray(params)) {
          this.$message.warning('SQL 参数必须是 JSON 数组')
          return null
        }
        const sqlError = validateReadOnlyQuery(payload.dbSql) || validateSqlParameters(payload.dbSql, params)
        if (sqlError) { this.$message.warning(sqlError); return null }
        payload.sourceConfig = JSON.stringify({
          dbDatasourceId: payload.dbDatasourceId,
          ...withSourceVersions(payload.sourceVersions, 'DATABASE', [payload.dbDatasourceId]),
          sql: payload.dbSql,
          params,
          resultPath: payload.dbResultPath || '',
          maxRows: payload.dbMaxRows ?? 1000,
          maxContentBytes: payload.dbMaxContentBytes ?? 0,
          queryTimeoutSeconds: payload.dbQueryTimeoutSeconds ?? 0,
          forceRefresh: payload.dbForceRefresh === true,
          exceptionStrategy: payload.dbExceptionStrategy || 'ERROR',
          fallbackValue: payload.dbFallbackValue || null,
        })
      } else if (payload.varSource === 'SFTP') {
        if (!payload.sftpDatasourceId) {
          this.$message.warning('请选择 SFTP 数据源')
          return null
        }
        const selectedPath = payload.sftpPathMode === 'FIELD' ? payload.sftpPathOperand : payload.sftpRemotePath
        if (payload.sftpPathMode === 'FIELD' ? !selectedPath?.refId : !String(selectedPath || '').trim()) {
          this.$message.warning('请配置远端文件路径')
          return null
        }
        if (missingSftpUploadPath(payload)) {
          this.$message.warning('填写业务文件地址后，请配置上传目标路径')
          return null
        }
        payload.sourceConfig = JSON.stringify({
          ...(payload.sftpDatasourceId === 'ENGINE' ? { engineSftp: true } : { sftpDatasourceId: payload.sftpDatasourceId }),
          ...withSourceVersions(payload.sourceVersions, 'SFTP', [payload.sftpDatasourceId]),
          remotePath: selectedPath,
          outputFormat: payload.sftpOutputFormat || 'TEXT',
          charset: payload.sftpCharset || 'UTF-8',
          exceptionStrategy: payload.sftpExceptionStrategy || 'ERROR',
          fallbackValue: payload.sftpFallbackValue || null,
          fileAddress: payload.sftpDatasourceId === 'ENGINE' ? null : payload.sftpFileAddress || null,
          uploadRemotePath: payload.sftpDatasourceId === 'ENGINE' ? null : payload.sftpUploadRemotePath || null,
          uploadTimeoutMs: payload.sftpUploadTimeoutMs ?? 30000,
          cacheSeconds: payload.sftpCacheSeconds ?? 0,
          retryCount: payload.sftpRetryCount ?? 2,
          retryBackoffMs: payload.sftpRetryBackoffMs ?? 200,
          retryBackoffMultiplier: payload.sftpRetryBackoffMultiplier ?? 2,
        })
      } else if (payload.varSource === 'LIST') {
        if (!Array.isArray(payload.listIds) || !payload.listIds.length) {
          this.$message.warning('请至少选择一个名单库')
          return null
        }
        if (
          !Array.isArray(payload.listQueryOperands) ||
          !payload.listQueryOperands.length
        ) {
          this.$message.warning('请至少配置一项待匹配内容')
          return null
        }
        for (let index = 0; index < payload.listQueryOperands.length; index++) {
          const errors = validateOperand(payload.listQueryOperands[index], {
            allowedKinds: this.listQueryOperandKinds,
          })
          if (errors.length) {
            this.$message.warning(
              '第 ' + (index + 1) + ' 项待匹配内容：' + errors[0].message
            )
            return null
          }
        }
        payload.sourceConfig = JSON.stringify({
          listIds: payload.listIds.slice(),
          ...withSourceVersions(payload.sourceVersions, 'LIST_LIBRARY', payload.listIds),
          queryOperands: payload.listQueryOperands.map(cloneOperand),
          combinationMode: payload.listCombinationMode || 'ANY_FIELD_ANY_LIST',
          matchMode: payload.listMatchMode || 'IN_LIST',
          itemTypes: payload.listItemTypes || [],
          returnMode: payload.listReturnMode || 'NUMBER',
        })
        payload.varType =
          payload.listReturnMode === 'BOOLEAN' ? 'BOOLEAN' : 'NUMBER'
      } else {
        payload.sourceConfig = null
      }
      this.removeSourceFormFields(payload)
      return payload
    },
    parseSourceJson(text, label, fallback = {}) {
      if (!text || !String(text).trim()) return fallback
      try {
        return JSON.parse(text)
      } catch (e) {
        this.$message.warning(label + '必须是合法 JSON')
        return null
      }
    },
    removeSourceFormFields(payload) {
      const sourceFormFields = [
        'sourceVersions',
        'derivedConfig',
        'apiConfigId',
        'apiRequestOverrides',
        'apiResultPath',
        'apiForceRefresh',
        'apiExceptionStrategy',
        'apiFallbackValue',
        'dbDatasourceId',
        'dbSql',
        'dbParams',
        'dbResultPath',
        'dbMaxRows',
        'dbMaxContentBytes',
        'dbQueryTimeoutSeconds',
        'dbForceRefresh',
        'dbExceptionStrategy',
        'dbFallbackValue',
        'sftpDatasourceId',
        'sftpRemotePath',
        'sftpPathMode',
        'sftpPathOperand',
        'sftpOutputFormat',
        'sftpCharset',
        'sftpExceptionStrategy',
        'sftpFallbackValue',
        'sftpFileAddress',
        'sftpUploadRemotePath',
        'sftpUploadTimeoutMs',
        'sftpCacheSeconds',
        'sftpRetryCount',
        'sftpRetryBackoffMs',
        'sftpRetryBackoffMultiplier',
        'listIds',
        'listQueryOperands',
        'listCombinationMode',
        'listMatchMode',
        'listItemTypes',
        'listReturnMode',
      ]
      sourceFormFields.forEach((key) => {
        delete payload[key]
      })
    },
    setListQueryOperand(index, operand) {
      this.form.listQueryOperands[index] = cloneOperand(operand)
    },
    addListQueryOperand() {
      this.form.listQueryOperands.push(null)
    },
    removeListQueryOperand(index) {
      if (this.form.listQueryOperands.length <= 1) return
      this.form.listQueryOperands.splice(index, 1)
    },
    onListReturnModeChange(mode) {
      this.form.varType = mode === 'BOOLEAN' ? 'BOOLEAN' : 'NUMBER'
    },
    async loadProjects() {
      try {
        const res = await listProjects({ pageNum: 1, pageSize: 1000, status: 1 })
        const list = res.data && res.data.records ? res.data.records : []
        this.projects = list
        this.projectList = list
        this.filteredProjectCodes = list.slice(0, 20)
        this.filteredProjectNames = list.slice(0, 20)
      } catch (e) {
        this.projects = []
        this.projectList = []
      }
    },
    getProjectName(pid) {
      if (!pid) return ''
      const p = this.projectList.find((x) => String(x.id) === String(pid))
      return p ? p.projectName : ''
    },
    normalizeProjectId(pid) {
      if (pid === '' || pid == null || Number(pid) === 0) return ''
      const project = this.projectList.find((item) => String(item.id) === String(pid))
      return project ? project.id : pid
    },
    fetchVarCodeOptions({ query, pageNum, pageSize }) {
      return listVariables({
        ...this.qp,
        pageNum,
        pageSize,
        standaloneOnly: true,
        varCode: query || '',
      })
    },
    fetchVarLabelOptions({ query, pageNum, pageSize }) {
      return listVariables({
        ...this.qp,
        pageNum,
        pageSize,
        standaloneOnly: true,
        varLabel: query || '',
      })
    },
    fetchConstCodeOptions({ query, pageNum, pageSize }) {
      return listVariables({
        ...this.constQp,
        pageNum,
        pageSize,
        varSource: 'CONSTANT',
        varCode: query || '',
      })
    },
    fetchConstLabelOptions({ query, pageNum, pageSize }) {
      return listVariables({
        ...this.constQp,
        pageNum,
        pageSize,
        varSource: 'CONSTANT',
        varLabel: query || '',
      })
    },
    fetchObjectCodeOptions({ query, pageNum, pageSize }) {
      return request.get('/rule/dataobject/page', {
        params: {
          ...this.objQp,
          pageNum,
          pageSize,
          objectCode: query || '',
        },
      })
    },
    queryProjectCode(query) {
      if (!query) {
        this.filteredProjectCodes = this.projectList.slice(0, 20)
        return
      }
      this.filteredProjectCodes = this.projectList
        .filter(
          (p) =>
            p.projectCode &&
            p.projectCode.toLowerCase().includes(query.toLowerCase())
        )
        .slice(0, 20)
    },
    queryProjectName(query) {
      if (!query) {
        this.filteredProjectNames = this.projectList.slice(0, 20)
        return
      }
      this.filteredProjectNames = this.projectList
        .filter(
          (p) =>
            p.projectName &&
            p.projectName.toLowerCase().includes(query.toLowerCase())
        )
        .slice(0, 20)
    },
    queryVarCode(query) {
      this.varCodeLoading = true
      if (!query) {
        this.filteredVarCodes = this.allVarCodes.slice(0, 20)
        this.varCodeLoading = false
        return
      }
      this.filteredVarCodes = this.allVarCodes
        .filter((v) => v && v.toLowerCase().includes(query.toLowerCase()))
        .slice(0, 20)
      this.varCodeLoading = false
    },
    queryVarLabel(query) {
      this.varLabelLoading = true
      if (!query) {
        this.filteredVarLabels = this.allVarLabels.slice(0, 20)
        this.varLabelLoading = false
        return
      }
      this.filteredVarLabels = this.allVarLabels
        .filter((v) => v && v.toLowerCase().includes(query.toLowerCase()))
        .slice(0, 20)
      this.varLabelLoading = false
    },
    queryConstCode(query) {
      this.constCodeLoading = true
      if (!query) {
        this.filteredConstCodes = this.allConstCodes.slice(0, 20)
        this.constCodeLoading = false
        return
      }
      this.filteredConstCodes = this.allConstCodes
        .filter((v) => v && v.toLowerCase().includes(query.toLowerCase()))
        .slice(0, 20)
      this.constCodeLoading = false
    },
    queryConstLabel(query) {
      this.constLabelLoading = true
      if (!query) {
        this.filteredConstLabels = this.allConstLabels.slice(0, 20)
        this.constLabelLoading = false
        return
      }
      this.filteredConstLabels = this.allConstLabels
        .filter((v) => v && v.toLowerCase().includes(query.toLowerCase()))
        .slice(0, 20)
      this.constLabelLoading = false
    },
    queryObjectName(query) {
      this.objectNameLoading = true
      if (!query) {
        this.filteredObjectNames = this.allObjectNames.slice(0, 20)
        this.objectNameLoading = false
        return
      }
      this.filteredObjectNames = this.allObjectNames
        .filter((o) => o && o.toLowerCase().includes(query.toLowerCase()))
        .slice(0, 20)
      this.objectNameLoading = false
    },
    toggleObjectExpand(node) {
      this.objExpanded[node.object.id] = !this.objExpanded[node.object.id]
      this.saveCachedState()
    },
    objectTableSpan({ row, columnIndex }) {
      if (!row.pager) return
      const count = this.visibleObjectColumns.length
      if (columnIndex === 0) return [1, count]
      if (columnIndex < count) return [0, 0]
    },
    toggleObjectTableRow(item) {
      if (!item.expandable) return
      if (item.expanded) this.$refs.objectTable?.restorePinnedPosition(item)
      if (item.field) this.handleObjectFieldExpandChange(item.node, item.field, !item.expanded)
      else this.toggleObjectExpand(item.node)
    },
    handleObjectRowClick(item, column, event) {
      if (event.target.closest('button, a, input, select, textarea, .el-select, [role="combobox"]')) return
      this.toggleObjectTableRow(item)
    },
    objectFieldExpandedKeys(node) {
      return this.objectFieldExpandMap[node.object.id] || []
    },
    handleObjectFieldExpandChange(node, field, expanded) {
      const keys = this.objectFieldExpandedKeys(node).filter(id => String(id) !== String(field.id))
      if (expanded) keys.push(field.id)
      this.objectFieldExpandMap[node.object.id] = keys
      this.saveCachedState()
    },
    handleObjPageChange(p) {
      this.objPageNum = p
      this.saveCachedState()
    },
    objectFieldTotal(node) {
      return node?.fieldCount ?? this.countObjectFields(node?.variables)
    },
    objectFieldRootTotal(node) {
      return (node && node.variables || []).length
    },
    objectFieldNeedsPaging(node) {
      return this.objectFieldRootTotal(node) > this.objectFieldPageSize
    },
    objectFieldPage(node) {
      const id = node && node.object ? node.object.id : null
      return (id && this.objectFieldPageMap[id]) || 1
    },
    paginatedObjectFields(node) {
      const rows = node && Array.isArray(node.variables) ? node.variables : []
      if (!this.objectFieldNeedsPaging(node)) return rows
      const page = this.objectFieldPage(node)
      const start = (page - 1) * this.objectFieldPageSize
      return rows.slice(start, start + this.objectFieldPageSize)
    },
    handleObjectFieldPageChange(node, page) {
      const id = node && node.object ? node.object.id : null
      if (!id) return
      this.objectFieldPageMap[id] = page
      this.saveCachedState()
    },
    normalizeObjectFieldPages() {
      const next = {}
      const tree = this.objectTree || []
      tree.forEach((node) => {
        const id = node && node.object ? node.object.id : null
        if (!id) return
        const total = this.objectFieldRootTotal(node)
        const max = Math.max(1, Math.ceil(total / this.objectFieldPageSize))
        const page = this.objectFieldPageMap[id] || 1
        next[id] = Math.min(Math.max(page, 1), max)
      })
      this.objectFieldPageMap = next
    },
    countObjectFields(rows) {
      const lists = [rows || []]
      let count = 0
      while (lists.length) {
        const fields = lists.pop()
        count += fields.length
        for (const field of fields) if (field.children?.length) lists.push(field.children)
      }
      return count
    },
    flattenObjectFields(rows) {
      const result = []
      const stack = [...(rows || [])].reverse()
      while (stack.length) {
        const field = stack.pop()
        result.push(field)
        const children = field.children || []
        for (let i = children.length - 1; i >= 0; i--) stack.push(children[i])
      }
      return result
    },
    objectFieldReferenceTypeCompatible(fieldType, variableType) {
      const normalize = (value) => String(value || '').trim().toUpperCase()
      const left = normalize(fieldType)
      const right = normalize(variableType)
      if (!left || !right) return false
      if (left === right) return true
      if (['LIST', 'ARRAY', 'SET'].includes(left) && ['LIST', 'ARRAY', 'SET'].includes(right)) return true
      if (['OBJECT', 'MAP'].includes(left) && ['OBJECT', 'MAP'].includes(right)) return true
      const numeric = new Set([
        'NUMBER',
        'INTEGER',
        'INT',
        'LONG',
        'DOUBLE',
        'FLOAT',
        'DECIMAL',
        'PROBABILITY',
      ])
      return numeric.has(left) && numeric.has(right)
    },
    canReferenceObjectType(field) {
      if (['OBJECT', 'MAP'].includes(field.varType)) return true
      return ['LIST', 'ARRAY', 'SET'].includes(field.varType) && (!field.genericType || ['OBJECT', 'MAP'].includes(field.genericType))
    },
    referenceOptionKey(item) {
      return `${item._referenceType === 'OBJECT' ? 'OBJECT' : 'VARIABLE'}:${item.id}`
    },
    referenceVariableOptionLabel(item) {
      const label = item.objectLabel || item.varLabel || item.objectCode || item.varCode || item.scriptName
      const code = item.objectCode || item.varCode || item.scriptName
      const type = item._referenceType === 'OBJECT' ? '对象结构' : this.typeLabel(item.varType)
      return `${label === code ? label : `${label} / ${code}`} · ${type}`
    },
    objectFieldReferenceLabel(field) {
      if (field.refVariableId) {
        const variable = this.objectReferenceVariableMap[field.refVariableId]
        return `${variable && variable.varSource === 'CONSTANT' ? '常量' : '变量'} · ${this.referenceVariableLabel(field.refVariableId)}`
      }
      if (field.refObjectId) {
        const object = this.objectReferenceObjectMap[field.refObjectId]
        return `数据对象 · ${object ? object.objectLabel || object.objectCode : this.objectIdMap[field.refObjectId] || `#${field.refObjectId}`}`
      }
      return '旧对象编码未绑定，请重新选择引用'
    },
    objectFieldReferenceScriptName(field) {
      if (field.refVariableId) return this.referenceVariableScriptName(field.refVariableId)
      const object = this.objectReferenceObjectMap[field.refObjectId]
      return object ? object.objectCode : this.objectIdMap[field.refObjectId] || field.refObjectCode || ''
    },
    async changeObjectFieldReference(value) {
      const requestId = ++this.objectFieldValidationRequestId
      this.objectFieldReferenceError = ''
      this.objectFieldReferenceMessage = ''
      if (!value) {
        this.form.refVariableId = null
        this.form.refObjectId = null
        this.form.refObjectCode = null
        this.objectFieldReferenceValidating = false
        return
      }
      const option = this.objectFieldReferenceOptions.find(item => this.referenceOptionKey(item) === value)
      if (!option) {
        this.objectFieldReferenceError = '该资源类型或项目范围不匹配，不能绑定'
        return
      }
      const objectReference = option._referenceType === 'OBJECT'
      const fieldForm = this.form
      const payload = {
        ...this.form,
        refVariableId: objectReference ? null : option.id,
        refObjectId: objectReference ? option.id : null,
        refObjectCode: null,
        genericType: objectReference && ['LIST', 'ARRAY', 'SET'].includes(this.form.varType) ? 'OBJECT' : this.form.genericType,
      }
      this.objectFieldReferenceValidating = true
      try {
        const response = await validateDataObjectFieldReference(this.objectFieldParentId, payload)
        if (requestId !== this.objectFieldValidationRequestId || this.form !== fieldForm) return
        const issues = response.data || []
        if (issues.length) {
          this.objectFieldReferenceError = issues.map(item => item.message).join('；')
          return
        }
        Object.assign(this.form, { refVariableId: payload.refVariableId, refObjectId: payload.refObjectId, refObjectCode: null, genericType: payload.genericType })
        this.objectFieldReferenceMessage = '类型和项目范围校验通过，已绑定引用。'
      } catch (error) {
        if (requestId === this.objectFieldValidationRequestId) this.objectFieldReferenceError = error.message || '引用校验失败，请重试'
      } finally {
        if (requestId === this.objectFieldValidationRequestId) this.objectFieldReferenceValidating = false
      }
    },
    referenceVariableLabel(variableId) {
      const variable = this.objectReferenceVariableMap[variableId]
      return variable
        ? variable.varLabel || variable.varCode || variable.scriptName
        : `变量 #${variableId}`
    },
    referenceVariableScriptName(variableId) {
      const variable = this.objectReferenceVariableMap[variableId]
      return variable ? variable.scriptName || variable.varCode || '' : ''
    },
    mergeObjectReferenceVariables(variables) {
      const map = { ...this.objectReferenceVariableMap }
      ;(variables || []).forEach((variable) => {
        if (variable && variable.id != null) map[variable.id] = variable
      })
      this.objectReferenceVariableMap = map
    },
    variableRows(response) {
      const data = (response && response.data) || response || []
      return Array.isArray(data) ? data : data.records || []
    },
    async loadObjectFieldReferenceVariables(object) {
      const requestId = ++this.objectFieldReferenceRequestId
      ++this.objectFieldValidationRequestId
      this.objectFieldReferenceValidating = false
      this.objectFieldReferenceError = ''
      this.objectFieldReferenceMessage = ''
      this.objectFieldReferenceVariables = []
      this.objectFieldReferenceObjects = []
      this.objectFieldReferenceLoading = true
      try {
        const projectId = object && object.scope === 'PROJECT' ? object.projectId : 0
        const [variableResponse, objectResponse] = await Promise.all([
          listVariablesByProject(projectId || 0),
          listDataObjects(projectId || 0),
        ])
        if (requestId !== this.objectFieldReferenceRequestId) return
        const variables = this.variableRows(variableResponse)
        const objects = this.variableRows(objectResponse)
        this.objectFieldReferenceVariables = variables
        this.objectFieldReferenceObjects = objects
        this.mergeObjectReferenceVariables(variables)
        objects.forEach(item => { this.objectReferenceObjectMap[item.id] = item })
      } catch (error) {
        if (requestId === this.objectFieldReferenceRequestId) this.objectFieldReferenceError = '加载可引用资源失败，请关闭后重试'
      } finally {
        if (requestId === this.objectFieldReferenceRequestId) this.objectFieldReferenceLoading = false
      }
    },
    async loadObjectReferenceVariablesForTree(tree, requestId) {
      ;(tree || []).forEach(node => { this.objectReferenceObjectMap[node.object.id] = node.object })
      const projectIds = new Set()
      ;(tree || []).forEach((node) => {
        const object = node && node.object
        if (!this.flattenObjectFields(node.variables).some(field => field.refVariableId)) return
        projectIds.add(
          String(object && object.scope).toUpperCase() === 'GLOBAL'
            ? 0
            : normalizeProjectId(object && object.projectId) || 0
        )
      })
      try {
        const responses = await Promise.all(
          Array.from(projectIds).map((projectId) =>
            listVariablesByProject(projectId)
          )
        )
        if (requestId !== this.objectTreeRequestId) return
        responses.forEach((response) =>
          this.mergeObjectReferenceVariables(this.variableRows(response))
        )
      } catch (error) {
        if (requestId === this.objectTreeRequestId) this.objectReferenceVariableMap = {}
      }
    },
    onObjectFieldTypeChange() {
      if (!this.isObjectField) return
      ++this.objectFieldValidationRequestId
      this.objectFieldReferenceValidating = false
      this.objectFieldReferenceError = ''
      if (this.form.refVariableId || this.form.refObjectId) {
        this.form.refVariableId = null
        this.form.refObjectId = null
        this.form.refObjectCode = null
        this.objectFieldReferenceMessage = '类型已变化，请重新选择并校验引用。'
      }
      if (!['LIST', 'ARRAY', 'SET'].includes(this.form.varType)) this.form.genericType = null
    },
    async loadData(append = false) {
      if (append === true && (this.loading || !this.nextVariablePage)) return
      this.variableListController?.abort()
      const controller = new AbortController()
      this.variableListController = controller
      const options = { signal: controller.signal, inlineError: true }
      this.loading = true
      this.variableListRetrying = false
      this.variableListError = ''
      this.retryVariableAppend = false
      try {
        if (!append) this.saveCachedState()
        const params = append ? JSON.parse(this.lastVariableQuery) : {
          ...Object.fromEntries(Object.entries(this.qp).filter(([, value]) => Boolean(value))),
          standaloneOnly: true,
        }
        const queryKey = JSON.stringify(params)
        if (this.lastVariableQuery !== queryKey) {
          this.lastVariableQuery = ''
          this.nextVariablePage = null
          this.tableData = []
          this.total = 0
        }
        // 大页按现有分页接口拆成 50 条，后续批次沿用已提交的筛选条件。
        const size = Number(params.pageSize)
        const batch = size > 50 && size % 50 === 0 ? 50 : size
        const firstPage = (Number(params.pageNum) - 1) * (size / batch) + 1
        const page = append === true ? this.nextVariablePage : firstPage
        const batchParams = { ...params, pageNum: page, pageSize: batch }
        let res
        try {
          res = await listVariables(batchParams, options)
        } catch (error) {
          if (controller.signal.aborted || !isVariableListTimeout(error)) throw error
          this.variableListRetrying = true
          res = await listVariables(batchParams, options)
        }
        if (controller.signal.aborted) return
        const data = res.data
        if (!Array.isArray(data?.records) || data.total == null) throw new Error('变量列表分页数据不完整，请重新加载')
        if (append === true) {
          const byId = new Map(this.tableData.map(row => [row.id, row]))
          data.records.forEach(row => byId.set(row.id, row))
          this.tableData = [...byId.values()]
        } else {
          this.tableData = data.records
        }
        this.total = data.total
        this.nextVariablePage = data.records.length === batch && page * batch < Math.min(params.pageNum * size, this.total) ? page + 1 : null
        this.lastVariableQuery = queryKey
        // 加载变量编码/名称列表供筛选下拉
        const codeSet = new Set(),
          labelSet = new Set()
        this.tableData.forEach((r) => {
          if (r.varCode) codeSet.add(r.varCode)
          if (r.varLabel) labelSet.add(r.varLabel)
        })
        this.allVarCodes = Array.from(codeSet)
        this.allVarLabels = Array.from(labelSet)
        this.filteredVarCodes = this.allVarCodes.slice(0, 20)
        this.filteredVarLabels = this.allVarLabels.slice(0, 20)
      } catch (err) {
        if (controller.signal.aborted) return
        if (isVariableListTimeout(err)) {
          this.retryVariableAppend = append === true
          this.variableListError = this.lastVariableQuery
            ? '变量列表查询超时，仍显示上次查询结果'
            : '变量列表查询超时，请重新加载'
        } else {
          this.lastVariableQuery = ''
          this.nextVariablePage = null
          this.tableData = []
          this.total = 0
          this.variableListError = err?.message || '变量列表加载失败'
        }
      } finally {
        if (!controller.signal.aborted) {
          this.loading = false
          this.variableListRetrying = false
        }
      }
    },
    handleQuery() {
      this.qp.pageNum = 1
      this.loadData()
    },
    resetQuery() {
      this.qp = {
        pageNum: 1,
        pageSize: this.qp.pageSize,
        projectId: this.currentProjectId || '',
        varType: '',
        varSource: '',
        keyword: '',
        scope: '',
        projectCode: '',
        projectName: '',
        varCode: '',
        varLabel: '',
      }
      clearPageState(projectPageStateKey('VariableList', this.currentProjectId))
      this.loadData()
    },

    // ── Objects ──
    loadObjectTree() {
      this.pendingObjectTree = this.readObjectTree()
      return this.pendingObjectTree
    },
    prepareSampleTree(row) {
      if (!['API', 'DB', 'SFTP', 'LIST'].includes(row.varSource)) return null
      return this.pendingObjectTree || this.loadObjectTree()
    },
    async readObjectTree() {
      const requestId = ++this.objectTreeRequestId
      this.objLoading = true
      try {
        this.saveCachedState()
        const buildParams = () => {
          const p = {}
          const { scope, projectCode, projectName, sourceType, objectCode } =
            this.objQp
          if (scope) p.scope = scope
          if (projectCode) p.projectCode = projectCode
          if (projectName) p.projectName = projectName
          if (sourceType) p.sourceType = sourceType
          if (objectCode) p.objectCode = objectCode
          if (this.currentProjectId) p.projectId = this.currentProjectId
          return p
        }
        let res = await request.get('/rule/dataobject/tree', {
          params: buildParams(),
        })
        if (requestId !== this.objectTreeRequestId) return
        // 铁律四：API 返回 { tree, objectIdMap } 结构
        let rawData = res.data || {}
        let tree = rawData.tree || []
        // 铁律四：构建 id→objectCode 映射，供前端展示 refObjectId 对应的对象名
        this.objectIdMap = rawData.objectIdMap || {}
        this.objectTree = tree.map(node => ({
          ...node,
          // 字段草稿单独编辑；服务器刷新时整体替换，表格无需深度侦听所有子字段。
          variables: markRaw(node.variables || []),
          fieldCount: this.countObjectFields(node.variables),
        }))
        // 对象树也用于生成测试样例，只有对象页签会展示引用变量的标签。
        if (this.activeTab === 'objects') await this.loadObjectReferenceVariablesForTree(tree, requestId)
        if (requestId !== this.objectTreeRequestId) return
        this.normalizeObjectFieldPages()
        this.objectMap = {}
        this.objectTree.forEach((n) => {
          this.objectMap[n.object.id] = n.object
        })
        // 加载对象名称列表供筛选下拉
        const nameSet = new Set()
        tree.forEach((n) => {
          if (n.object.objectCode) nameSet.add(n.object.objectCode)
        })
        this.allObjectNames = Array.from(nameSet)
        this.filteredObjectNames = this.allObjectNames.slice(0, 20)
      } catch (e) {
        if (requestId !== this.objectTreeRequestId) return
        this.pendingObjectTree = null
        this.objectTree = []
        this.objectIdMap = {}
      } finally {
        if (requestId === this.objectTreeRequestId) this.objLoading = false
      }
    },
    async handleDeleteObject(obj) {
      await this.$confirm(
        `确定删除对象「${obj.objectCode}」及其字段？如有外部引用，请先删除下游内容。`,
        '确认删除',
        { type: 'warning' }
      )
      const response = await deleteDataObject(obj.id)
      this.openApproval(response, '数据对象删除已送审')
    },
    /** 新建数据对象（从工具栏按钮） */
    handleCreateObject() {
      this.objectForm = {
        apiRequestOverrides: {},

        lazyLoadReferences: false,
        id: null,
        objectCode: '',
        objectLabel: '',
        scriptName: '',
        scope: this.currentProjectId ? 'PROJECT' : '',
        projectId: this.currentProjectId || '',
        objectType: 'INPUT',
        sourceType: 'MANUAL',
        apiConfigId: '',
        dbDatasourceId: '',
        bindingMode: 'OBJECT',
        resultPath: 'body',
        sql: '',
        params: '[]',
        description: '',
      }
      this.loadObjectSourceOptions()

      this.objectDialogVisible = true
      this.$nextTick(() => {
        if (this.$refs.objForm) this.$refs.objForm.clearValidate()
      })
    },
    /** 编辑数据对象（从行内操作） */
    handleEditObject(obj) {
      this.repairObjectCode = Boolean(reservedCodeError(obj.objectCode))
      const sourceConfig = this.parseJsonSafe(obj.sourceContent, {})
      this.objectForm = {
        apiRequestOverrides: sourceConfig.requestOverrides || {},
        lazyLoadReferences: obj.lazyLoadReferences === true,
        exampleMode: obj.exampleMode || null,
        exampleCaseBinding: obj.exampleCaseBinding ?? null,
        exampleValue: obj.exampleValue ?? null,
        mockRuleId: obj.mockRuleId ?? null,
        id: obj.id,
        objectCode: obj.objectCode,
        objectLabel: obj.objectLabel || '',
        scriptName: obj.scriptName || '',
        scope: obj.scope || 'PROJECT',
        projectId: obj.scope === 'GLOBAL' ? '' : this.normalizeProjectId(obj.projectId),
        objectType: obj.objectType || 'INPUT',
        sourceType: obj.sourceType || 'MANUAL',
        sourceContent: obj.sourceContent || null,
        sourceVersions: sourceConfig.sourceVersions || [],
        apiConfigId: sourceConfig.apiConfigId || '',
        dbDatasourceId: sourceConfig.dbDatasourceId || sourceConfig.datasourceId || '',
        bindingMode: sourceConfig.bindingMode || 'OBJECT',
        resultPath: sourceConfig.resultPath || 'body',
        sql: sourceConfig.sql || '',
        params: this.stringifyConfig(sourceConfig.params || []),
        description: obj.description || '',
      }
      this.loadObjectSourceOptions()
      if (obj.sourceType === 'API') this.loadListExpressionOptions(true, this.objectForm)

      this.objectDialogVisible = true
      this.$nextTick(() => {
        if (this.$refs.objForm) this.$refs.objForm.clearValidate()
      })
    },
    /** 切换数据对象作用范围时保留项目归属，提交全局时统一归一化为 0 */
    onObjScopeChange() {
      if (this.objectForm.sourceType === 'API') this.loadListExpressionOptions(true, this.objectForm)
      this.$nextTick(() => {
        if (this.$refs.objForm) this.$refs.objForm.clearValidate('projectId')
      })
    },
    async loadObjectSourceOptions() {
      // 对象可选目录不能混入字段测试缓存的来源详情，跨项目切换时只采用最后一次响应。
      const requestId = ++this.objectSourceRequestId
      this.objectSourceCatalog = null
      const scope = this.objectForm.scope
      const projectId = scope === 'GLOBAL' ? 0 : this.objectForm.projectId
      if (!scope || (scope === 'PROJECT' && !projectId)) return
      try {
        const { data } = await getVariableSourceOptions({ scope, projectId })
        if (requestId !== this.objectSourceRequestId || scope !== this.objectForm.scope ||
          (scope === 'PROJECT' && String(projectId) !== String(this.objectForm.projectId))) return
        this.objectSourceCatalog = {
          apiOptions: (data?.apiOptions || []).map(item => ({ ...item, apiName: item.name, apiCode: item.code })),
          databaseOptions: (data?.databaseOptions || []).map(item => ({ ...item, datasourceName: item.name, datasourceCode: item.code })),
        }
      } catch (error) {
        if (requestId === this.objectSourceRequestId) this.$message.error(error.message || '对象来源加载失败')
      }
    },
    onObjectSourceTypeChange(source) {
      this.loadListExpressionOptions(true, this.objectForm)
      if (['API', 'DB'].includes(source)) this.loadObjectSourceOptions()
    },
    /** 提交数据对象表单 */
    async handleObjectSubmit() {
      if (this.objectSubmitting) return
      if (this.finishUnchangedEdit('objectDialogVisible', this.objectForm.id)) return
      this.objectSubmitting = true
      try {
        const valid = await new Promise(resolve => this.$refs.objForm.validate(resolve))
        if (!valid) return
        if (!this.objectForm.scope) {
          this.$message.warning('请选择作用范围')
          return
        }
        if (this.objectForm.scope === 'PROJECT' && !this.objectForm.projectId) {
          this.$message.warning('请选择所属项目')
          return
        }
        if (this.objectSourceIssue) {
          this.$message.warning(this.objectSourceIssue)
          return
        }
        const sourceType = String(this.objectForm.sourceType || 'MANUAL').toUpperCase()
        let sourceContent = null
        if (sourceType === 'API') {
          if (!this.objectForm.apiConfigId) {
            this.$message.warning('请选择 API 配置')
            return
          }
          sourceContent = JSON.stringify({
            apiConfigId: this.objectForm.apiConfigId,
          ...withSourceVersions(this.objectForm.sourceVersions, 'EXTERNAL_API', [this.objectForm.apiConfigId]),
            requestOverrides: this.objectForm.apiRequestOverrides || {},
            bindingMode: this.objectForm.bindingMode || 'OBJECT',
            resultPath: this.objectForm.resultPath || 'body',
          })
        } else if (sourceType === 'DB') {
          if (!this.objectForm.dbDatasourceId) {
            this.$message.warning('请选择数据库源')
            return
          }
          if (!this.objectForm.sql || !this.objectForm.sql.trim()) {
            this.$message.warning('请输入查询 SQL')
            return
          }
          const params = this.parseSourceJson(this.objectForm.params, 'SQL 参数', [])
          if (params == null || !Array.isArray(params)) {
            if (params != null) this.$message.warning('SQL 参数必须是 JSON 数组')
            return
          }
          const parameterError = validateReadOnlyQuery(this.objectForm.sql) || validateSqlParameters(this.objectForm.sql, params)
          if (parameterError) { this.$message.warning(parameterError); return }
          sourceContent = JSON.stringify({
            dbDatasourceId: this.objectForm.dbDatasourceId,
          ...withSourceVersions(this.objectForm.sourceVersions, 'DATABASE', [this.objectForm.dbDatasourceId]),
            sql: this.objectForm.sql,
            params,
            bindingMode: this.objectForm.bindingMode || 'OBJECT',
            maxRows: 1000,
            maxContentBytes: 0,
            queryTimeoutSeconds: 0,
          })
        }
          const payload = {
            ...this.objectForm,
            scriptName: this.objectForm.scriptName?.trim() ? this.objectForm.scriptName : this.objectForm.objectCode,
            sourceType,
            sourceContent: sourceType === 'API' || sourceType === 'DB'
              ? sourceContent
              : this.objectForm.sourceContent,
            projectId: this.objectForm.scope === 'GLOBAL'
              ? 0
              : this.objectForm.projectId,
          }
          delete payload.sourceVersions
          const response = await createOrUpdateDataObject(payload)
          this.openApproval(response, '数据对象变更已送审')
          this.objectDialogVisible = false
        } catch (e) {
          this.$message.error('保存失败: ' + (e.message || ''))
        } finally {
          this.objectSubmitting = false
        }
    },
    /**
     * 在指定数据对象下新建字段（写入 rule_data_object_field）。
     */
    handleAddObjectField(node) {
      const obj = node.object
      const nextOrder =
        node.variables && node.variables.length ? node.variables.length : 0
      this.isObjectField = true
      this.isConstantCreate = false
      this.objectFieldParentId = obj.id
      this.objectFieldOwner = obj
      this.objectFieldNode = node
      this.form = {
        apiRequestOverrides: {},

        id: null,
        projectId: obj.projectId,
        varCode: '',
        varLabel: '',
        scriptName: '',
        varType: 'STRING',
        sourcePath: '',
        refVariableId: null,
        referenceMode: 'VALUE',
        recordResult: false,
        refObjectCode: '',
        sortOrder: nextOrder,
        status: 1,
      }
      this.loadObjectFieldReferenceVariables(obj)
      if (obj.sourceType === 'API') this.loadListExpressionOptions(true, obj)
      this.dialogVisible = true
      this.$nextTick(() => {
        if (this.$refs.form) this.$refs.form.clearValidate()
      })
    },
    /**
     * 编辑数据对象下的字段行。
     */
    async loadCurrentVariable(id) {
      const { data } = await getVariable(id)
      if (!data) throw new Error('变量已移除')
      return data
    },
    async loadCurrentObject(id) {
      const { data } = await getDataObject(id)
      return { ...data.object, fields: data.variables }
    },
    editObjectFieldWorkspace(row, node) {
      return this.editWorkspace('DATA_OBJECT', node.object, draft => {
        const field = draft.fields.find(item => String(item.id) === String(row.id))
        if (!field) return this.$message.warning('该字段已从对象草稿中移除')
        this.handleEditObjectField({ ...field, projectId: draft.projectId }, { ...node, object: draft })
      }, this.loadCurrentObject)
    },
    handleEditObjectField(row, node) {
      this.repairVarCode = Boolean(reservedCodeError(row.varCode))
      this.isObjectField = true
      this.isConstantCreate = false
      this.objectFieldParentId = node.object.id
      this.objectFieldOwner = node.object
      this.objectFieldNode = node
      this.form = {
        apiRequestOverrides: this.parseJsonSafe(row.sourceConfig, {}).requestOverrides || {},
        id: row.id,
        projectId: row.projectId,
        varCode: row.varCode,
        varLabel: row.varLabel,
        scriptName: Object.prototype.hasOwnProperty.call(row, 'originalScriptName') ? row.originalScriptName : row.scriptName,
        exampleMode: row.exampleMode || null,
        exampleCaseBinding: row.exampleCaseBinding ?? null,
        exampleValue: row.exampleValue ?? null,
        mockRuleId: row.mockRuleId ?? null,
        varType: row.varType || 'STRING',
        sourcePath: row.sourcePath || '',
        refVariableId: row.refVariableId || null,
        referenceMode: row.referenceMode || 'VALUE',
        recordResult: row.recordResult === true,
        refObjectCode: row.refObjectCode || '',
        refObjectId: row.refObjectId || null,
        genericType: row.genericType || '',
        parentFieldId: row.parentFieldId || null,
        sortOrder: row.sortOrder != null ? row.sortOrder : 0,
        status: row.status != null ? row.status : 1,
      }
      this.loadObjectFieldReferenceVariables(node.object)
      if (node.object.sourceType === 'API') this.loadListExpressionOptions(true, node.object)
      this.dialogVisible = true
      this.$nextTick(() => {
        if (this.$refs.form) this.$refs.form.clearValidate()
      })
    },
    /**
     * 删除数据对象字段。
     */
    async handleDeleteObjectField(row) {
      try {
        await this.$confirm(
          `确定删除字段「${row.varLabel || row.varCode}」？`,
          '确认删除',
          { type: 'warning' }
        )
      } catch (error) {
        if (error === 'cancel' || error === 'close') return
        throw error
      }
      const response = await deleteDataObjectField(row.id, row.objectId)
      this.openApproval(response, '对象字段删除已送审')
    },
    getObjectCode(objectId) {
      const obj = this.objectMap[objectId]
      return obj ? obj.objectCode : objectId
    },

    // ── 常量列表（分页） ──
    async loadConstants() {
      this.constLoading = true
      try {
        this.saveCachedState()
        const buildParams = (extra) => {
          const p = {
            pageNum: this.constQp.pageNum,
            pageSize: this.constQp.pageSize,
            varSource: 'CONSTANT',
            ...extra,
          }
          const {
            scope,
            projectCode,
            projectName,
            keyword,
            varType,
            varCode,
            varLabel,
          } = this.constQp
          if (scope) p.scope = scope
          if (keyword) p.keyword = keyword
          if (varType) p.varType = varType
          if (varCode) p.varCode = varCode
          if (varLabel) p.varLabel = varLabel
          if (projectCode) p.projectCode = projectCode
          if (projectName) p.projectName = projectName
          return p
        }
        let res
        if (this.currentProjectId) {
          res = await listVariables(
            buildParams({ projectId: this.currentProjectId })
          )
        } else {
          res = await request.get('/rule/variable/list', {
            params: buildParams(),
          })
        }
        const data = res.data || {}
        this.constantRows = data.records || []
        this.constantTotal = data.total != null ? data.total : 0
        // 加载常量编码/名称列表供筛选下拉
        const codeSet = new Set(),
          labelSet = new Set()
        ;(data.records || []).forEach((r) => {
          if (r.varCode) codeSet.add(r.varCode)
          if (r.varLabel) labelSet.add(r.varLabel)
        })
        this.allConstCodes = Array.from(codeSet)
        this.allConstLabels = Array.from(labelSet)
        this.filteredConstCodes = this.allConstCodes.slice(0, 20)
        this.filteredConstLabels = this.allConstLabels.slice(0, 20)
      } catch (e) {
        this.constantRows = []
        this.constantTotal = 0
      } finally {
        this.constLoading = false
      }
    },
    handleConstQuery() {
      this.constQp.pageNum = 1
      this.loadConstants()
    },
    resetConstQuery() {
      this.constQp = {
        pageNum: 1,
        pageSize: this.constQp.pageSize,
        keyword: '',
        varType: '',
        scope: '',
        projectCode: '',
        projectName: '',
        varCode: '',
        varLabel: '',
      }
      this.saveCachedState()
      this.loadConstants()
    },
    onObjFilterChange() {
      this.objPageNum = 1
      this.saveCachedState()
      this.loadObjectTree()
    },
    resetObjQuery() {
      this.objQp = {
        scope: '',
        projectCode: '',
        projectName: '',
        sourceType: '',
        objectCode: '',
      }
      this.objPageNum = 1
      this.saveCachedState()
      this.loadObjectTree()
    },

    // ── CRUD ──
    /**
     * 顶部「新建」：字段列表新建字段；常量列表新建常量；数据对象列表新建对象。
     */
    handlePrimaryCreate() {
      if (this.activeTab === 'validations') {
        this.validationForm = this.initFieldValidationForm()
        if (this.currentProjectId) {
          this.validationForm.scope = 'PROJECT'
          this.validationForm.projectId = this.currentProjectId
        }
        this.validationOriginalStatus = null
        this.validationDialogVisible = true
        return
      }
      if (this.activeTab === 'constants') {
        this.isConstantCreate = true
        this.isObjectField = false
        this.objectFieldParentId = null
        this.form = { ...this.initForm(), varSource: 'CONSTANT', status: 1 }
        // 项目上下文中默认归属当前项目；全局入口由用户明确选择范围。
        if (this.currentProjectId) {
          this.form.scope = 'PROJECT'
          this.form.projectId = this.currentProjectId
        } else {
          this.form.scope = ''
          this.form.projectId = ''
        }
        this.dialogVisible = true
        this.$nextTick(() => {
          if (this.$refs.form) this.$refs.form.clearValidate()
        })
        return
      }
      if (this.activeTab === 'objects') {
        this.handleCreateObject()
        return
      }
      this.handleCreate()
    },
    async loadFieldValidations() {
      this.validationLoading = true
      try {
        const res = await listFieldValidations(this.validationQp)
        const data = res && res.data !== undefined ? res.data : res
        this.validationRows = (data && data.records) || []
        this.validationTotal = (data && data.total) || 0
      } catch (e) {
        this.$message.error('加载字段校验失败: ' + (e.message || e))
      } finally {
        this.validationLoading = false
      }
    },
    fetchValidationOptions({ query, pageNum, pageSize }) {
      return listFieldValidations({ ...this.validationQp, keyword: query, pageNum, pageSize })
    },
    handleFieldValidationQuery() {
      this.validationQp.pageNum = 1
      return this.loadFieldValidations()
    },
    resetFieldValidationQuery() {
      this.validationQp = {
        pageNum: 1,
        pageSize: this.validationQp.pageSize,
        scope: '',
        projectId: this.currentProjectId || '',
        validationType: '',
        keyword: '',
      }
      return this.loadFieldValidations()
    },
    editFieldValidation(row) {
      this.repairValidationCode = !row.builtIn && Boolean(reservedCodeError(row.validationCode))
      if (row.builtIn) {
        this.$message.warning('系统内置校验规则不可编辑')
        return
      }
      this.validationForm = { ...this.initFieldValidationForm(), ...row }
      this.validationOriginalStatus = row.status
      this.validationDialogVisible = true
    },
    onFieldValidationScopeChange(scope) {
      if (scope === 'GLOBAL') this.validationForm.projectId = 0
    },
    applyFieldValidationRegexPreset(presetValue) {
      if (!presetValue) {
        this.validationForm.validationValue = ''
        return
      }
      const preset = this.fieldValidationRegexPresets.find(
        (item) => item.value === presetValue
      )
      if (preset) this.validationForm.validationValue = preset.pattern
    },
    async saveFieldValidation() {
      if (this.validationSaving) return
      if (this.finishUnchangedEdit('validationDialogVisible', this.validationForm.id)) return
      const form = this.validationForm
      const codeError = reservedCodeError(form.validationCode)
      if (codeError) { this.$message.warning(codeError); return }
      if (!form.scope) {
        this.$message.warning('请选择作用范围')
        return
      }
      if (
        !form.validationCode ||
        !form.validationName ||
        !form.validationType ||
        !form.errorMessage
      ) {
        this.$message.warning('请完整填写校验编码、名称、类型和失败提示')
        return
      }
      if (form.scope === 'PROJECT' && !form.projectId) {
        this.$message.warning('请选择所属项目')
        return
      }
      if (
        form.validationType !== 'REQUIRED' &&
        (form.validationValue === null ||
          form.validationValue === undefined ||
          String(form.validationValue).trim() === '')
      ) {
        this.$message.warning('请输入校验值')
        return
      }
      const payload = {
        ...form,
        projectId: form.scope === 'GLOBAL' ? 0 : form.projectId,
        validationValue:
          form.validationType === 'REQUIRED' ? null : form.validationValue,
      }
      this.validationSaving = true
      try {
        let response
        if (!payload.id) {
          response = await createFieldValidationDraft(payload)
        } else if (payload.status !== this.validationOriginalStatus) {
          response = await changeFieldValidationStatusDraft(
            payload,
            payload.status
          )
        } else {
          response = await updateFieldValidationDraft(payload)
        }
        this.validationDialogVisible = false
        await completeResourceChange(this, response, () => this.loadFieldValidations())
      } catch (e) {
        this.$message.error('保存草稿失败: ' + (e.message || e))
      } finally {
        this.validationSaving = false
      }
    },
    removeFieldValidation(row) {
      if (row.builtIn) {
        this.$message.warning('系统内置校验规则不可删除')
        return
      }
      this.$confirm(
        `确定删除字段校验「${row.validationName}」？待审批的新增草稿须先驳回；已生效内容需要删除审批。`,
        '确认删除',
        { type: 'warning' }
      )
        .then(async () => {
          const response = await deleteFieldValidationDraft(row)
          await completeResourceChange(this, response, () => this.loadFieldValidations())
        })
        .catch(() => {})
    },
    fieldValidationTypeLabel(type) {
      const item = this.fieldValidationTypes.find(
        (option) => option.value === type
      )
      return item ? item.label : type
    },
    handleCreate() {
      this.isConstantCreate = false
      this.isObjectField = false
      this.objectFieldParentId = null
      this.form = this.initForm()

      if (this.currentProjectId) {
        this.form.scope = 'PROJECT'
        this.form.projectId = this.currentProjectId
      }
      this.resetDraftPreview()
      this.dialogVisible = true
      this.loadVariableSourceCatalog()
      this.$nextTick(() => {
        if (this.$refs.form) this.$refs.form.clearValidate()
      })
    },
    handleEdit(row) {
      this.repairVarCode = Boolean(reservedCodeError(row.varCode))
      if (row.systemConstant) { this.$message.warning('系统常量只读，不能编辑'); return }
      this.isObjectField = false
      this.isConstantCreate = false
      this.objectFieldParentId = null
      this.form = {
        ...this.initForm(),
        ...row,
        projectId: row.scope === 'GLOBAL' ? '' : this.normalizeProjectId(row.projectId),
      }

      this.form.scope = this.form.scope || 'PROJECT'
      this.applySourceConfigToForm()
      this.resetDraftPreview()
      this.draftPreviewParamsText = this.buildTestParamTemplate(row)
      const editing = this.form
      const initialSample = this.draftPreviewParamsText
      this.prepareSampleTree(row)?.then(() => {
        if (!this.$.isUnmounted && this.dialogVisible && this.form === editing && this.draftPreviewParamsText === initialSample) {
          this.draftPreviewParamsText = this.buildTestParamTemplate(row)
        }
      })
      this.loadVariableSourceCatalog(true)
      if (this.form.varSource === 'API') this.loadListExpressionOptions(true)
      if (['LIST', 'DB', 'SFTP', 'DERIVED'].includes(this.form.varSource)) this.loadListExpressionOptions(true)
      this.dialogVisible = true
      this.$nextTick(() => {
        if (this.$refs.form) this.$refs.form.clearValidate()
      })
    },
    onVarScopeChange() {
      this.onVariableProjectChange()
    },
    async handleSubmit() {
      if (this.variableSubmitting) return
      if (this.finishUnchangedEdit('dialogVisible', this.form.id)) return
      this.variableSubmitting = true
      try {
      const valid = await new Promise(resolve => this.$refs.form.validate(resolve))
        if (!valid) return
        if (this.isObjectField) {
          if (this.objectFieldReferenceLoading || this.objectFieldReferenceValidating || this.objectFieldSubmitting) return
          const fieldForm = this.form
          const payload = {
            id: this.form.id,
            projectId: this.form.projectId,
            objectId: this.objectFieldParentId,
            varCode: this.form.varCode,
            varLabel: this.form.varLabel,
            scriptName: this.form.scriptName,
            exampleMode: this.form.exampleMode || null,
            exampleCaseBinding: this.form.exampleCaseBinding ?? null,
            exampleValue: this.form.exampleValue ?? null,
            mockRuleId: this.form.mockRuleId || null,
            varType: this.form.varType,
            sourcePath: this.form.sourcePath || null,
            sourceConfig: Object.keys(this.form.apiRequestOverrides || {}).length
              ? JSON.stringify({ requestOverrides: this.form.apiRequestOverrides || {} }) : null,
            refObjectCode: this.form.refObjectCode || null,
            refObjectId: this.form.refObjectId || null,
            refVariableId: this.form.refVariableId || null,
            referenceMode: this.form.referenceMode || 'VALUE',
            recordResult: this.form.recordResult === true,
            genericType: this.form.genericType || null,
            parentFieldId: this.form.parentFieldId || null,
            sortOrder: this.form.sortOrder,
            status: this.form.status,
          }
          this.objectFieldSubmitting = true
          try {
            const validation = await validateDataObjectFieldReference(this.objectFieldParentId, payload)
            if (this.form !== fieldForm || !this.isObjectField) return
            const issues = validation.data || []
            if (issues.length) {
              this.objectFieldReferenceError = issues.map(item => item.message).join('；')
              return
            }
            const response = payload.id
              ? await updateDataObjectField(payload)
              : await createDataObjectField(payload.objectId, payload)
            this.openApproval(response, '对象字段变更已送审')
            this.dialogVisible = false
            this.isObjectField = false
          } catch (error) {
            if (!error.requestErrorNotified) this.$message.error(error.message || '保存对象字段失败')
          } finally {
            this.objectFieldSubmitting = false
          }
          return
        }
        if (!this.form.scope) {
          this.$message.warning('请选择作用范围')
          return
        }
        if (!this.form.projectId) this.form.projectId = this.currentProjectId
        // 处理 scope 逻辑：全局函数 projectId 设为 0
        if (this.form.scope === 'GLOBAL') {
          this.form.projectId = 0
        }
        if (this.form.scope === 'PROJECT' && !this.form.projectId) {
          this.$message.warning('请选择所属项目')
          return
        }
        if (this.form.varSource === 'CONSTANT') {
          if (!hasConstantValue(this.form.defaultValue, this.form.varType)) {
            this.$message.warning('常量必须填写默认值')
            return
          }
        }
        const payload = this.buildVariablePayload()
        if (!payload) return
        const wasConstant =
          payload.varSource === 'CONSTANT' || this.isConstantCreate
        const response = payload.id
          ? await updateVariable(payload)
          : await createVariable(payload)
        this.openApproval(response, '字段变更审批草稿已生成')
        this.dialogVisible = false
        this.isConstantCreate = false
        if (wasConstant) this.activeTab = 'constants'
      } catch (error) { if (!error.requestErrorNotified) this.$message.error(error.message || '保存失败') }
      finally { this.variableSubmitting = false }
    },
    handleDelete(row) {
      if (row.systemConstant) { this.$message.warning('系统常量只读，不能删除'); return }
      this.$confirm(`确定删除「${row.varLabel}」？`, '确认删除', {
        type: 'warning',
      })
        .then(async () => {
          const response = await deleteVariable(row.id)
          this.openApproval(response, '字段删除已送审')
        })
        .catch(() => {})
    },
    isTestableSource(row) {
      return row && ['INPUT', 'API', 'DB', 'SFTP', 'LIST', 'DERIVED'].includes(row.varSource)
    },
    async handleViewSourceDetail(row) {
      this.sourceDetailTarget = null
      this.sourceDetailVisible = false
      if (!(await this.loadVariableSourceOptions(row && row.varSource, row))) return
      this.sourceDetailTarget = row
      this.sourceDetailVisible = true
    },
    sourceInputFields(row) {
      const config = this.parseJson(row && row.sourceConfig, {})
      const rows = []
      if (row && row.varSource === 'DERIVED') {
        derivedCurrentInputs(config).forEach((operand, index) => {
          const refs = collectOperandReferences(operand)
          rows.push({ field: refs.map(ref => ref.code || ref.path).join(', ') || '无外部字段依赖',
            usage: '衍生上游 #' + (index + 1), expression: operandDisplay(operand) })
        })
      } else if (row && row.varSource === 'API') {
        const mapping =
          this.apiInputConfig(config.apiConfigId, config.requestOverrides)
        Object.keys(mapping).forEach((key) => {
          const expression = mapping[key]
          const paths = collectOperandInputPaths(expression)
          rows.push({
            field: paths.length ? paths.join(', ') : key,
            usage: 'API入参 ' + key,
            expression: operandDisplay(expression),
          })
        })
        if (rows.length === 0 && config.apiConfigId) {
          rows.push({
            field: '由API配置决定',
            usage: 'API入参',
            expression: '外数 API 未声明业务字段依赖',
          })
        }
      } else if (row && row.varSource === 'DB') {
        const params = Array.isArray(config.params) ? config.params : []
        params.forEach((item, index) => {
          const paths = collectReferencePaths(item, { allowBarePath: true })
          rows.push({
            field: paths.length ? paths.join(', ') : '参数' + (index + 1),
            usage: 'SQL占位参数 #' + (index + 1),
            expression: String(item || ''),
          })
        })
      } else if (row && row.varSource === 'SFTP') {
        rows.push({ field: '远端文件路径', usage: 'SFTP 文件读取', expression: config.remotePath || '未配置' })
      } else if (row && row.varSource === 'LIST') {
        (config.queryOperands || []).forEach((operand, index) => {
          const refs = collectOperandReferences(operand)
          rows.push({
            field: refs.length
              ? refs.map((ref) => ref.code || ref.path).join(', ')
              : '无字段依赖',
            usage: '待匹配内容 #' + (index + 1),
            expression: operandDisplay(operand),
          })
        })
      }
      return rows
    },
    async saveVariableDefault() {
      await saveDefaultInput('VARIABLE',this.testTarget.id,this.variableTestParamsText)
      this.$message.success('变量默认测试输入已保存')
    },
    async handleTestVariable(row) {
      this.variableTestVisible = false
      if (!(await this.loadVariableSourceOptions(row && row.varSource, row))) return
      const requestId = this.sourceOptionsRequestId
      let schema = null
      try {
        schema = normalizeTestSchema(
          await getRuleTestSchema({ targetType: 'VARIABLE', targetId: row.id })
        )
      } catch (e) {
        if (requestId === this.sourceOptionsRequestId) this.$message.warning('测试字段结构加载失败，请核对当前配置生成的样例')
      }
      if (requestId !== this.sourceOptionsRequestId) return
      const hasSchema = schema && (schema.generatedExamples || schema.inputs.length || Object.keys(schema.sampleParams).length)
      if (!hasSchema) await this.prepareSampleTree(row)
      if (requestId !== this.sourceOptionsRequestId) return
      this.variableTestRoot = null
      this.variableTestRequestId++
      this.variableTesting = false
      this.testTarget = row
      this.variableTestParamsText = hasSchema ? (schema.sampleParamsJson || this.formatJson(schema.sampleParams)) : this.buildTestParamTemplate(row)
      this.variableTestResult = null
      this.variableTestVisible = true
    },
    buildTestParamTemplate(row) {
      const config = this.parseJson(row && row.sourceConfig, {})
      const sample = {}
      if (row && row.varSource === 'API') {
        const savedSample = this.apiSavedSample(config.apiConfigId)
        if (savedSample) return this.formatJson(savedSample)
        const mapping = this.apiInputConfig(config.apiConfigId, config.requestOverrides)
        Object.keys(mapping).forEach((key) => {
          const paths = collectOperandInputPaths(mapping[key])
          if (paths.length)
            paths.forEach((path) =>
              setPathValue(sample, path, this.sampleValueForPath(path))
            )
        })
      } else if (row && row.varSource === 'DB') {
        const params = Array.isArray(config.params) ? config.params : []
        params.forEach((item) => {
          collectReferencePaths(item, { allowBarePath: true }).forEach((path) =>
            setPathValue(sample, path, this.sampleValueForPath(path))
          )
        })
      } else if (row && row.varSource === 'SFTP') {
        collectReferencePaths(config.remotePath || '', { allowBarePath: true }).forEach((path) =>
          setPathValue(sample, path, this.sampleValueForPath(path))
        )
      } else if (row && row.varSource === 'LIST') {
        (config.queryOperands || []).forEach((operand) => {
          collectOperandReferences(operand).forEach((ref) => {
            const path = ref.code || ref.path
            if (path) setPathValue(sample, path, this.sampleValueForPath(path))
          })
        })
      }
      return this.formatJson(sample)
    },
    sampleValueForPath(path) {
      const ref = this.findRefForPath(path)
      if (
        ref &&
        ref.exampleValue !== undefined &&
        ref.exampleValue !== null &&
        ref.exampleValue !== ''
      ) {
        return ref.exampleValue
      }
      if (
        ref &&
        ref.defaultValue !== undefined &&
        ref.defaultValue !== null &&
        ref.defaultValue !== ''
      ) {
        return ref.defaultValue
      }
      return sampleValueForVarType(ref && (ref.varType || ref.fieldType))
    },
    findRefForPath(path) {
      const text = String(path || '').replace(/^\$\./, '')
      if (!text) return null
      const parts = text.split('.').filter(Boolean)
      const candidates = [text, parts[parts.length - 1]]
      const vars = this.tableData || []
      for (let i = 0; i < vars.length; i++) {
        const v = vars[i]
        if (
          candidates.indexOf(v.scriptName) >= 0 ||
          candidates.indexOf(v.varCode) >= 0
        )
          return v
      }
      return this.findObjectFieldForPath(this.objectTree || [], candidates)
    },
    findObjectFieldForPath(rows, candidates) {
      for (let i = 0; i < rows.length; i++) {
        const row = rows[i]
        if (
          candidates.indexOf(row.scriptName) >= 0 ||
          candidates.indexOf(row.varCode) >= 0 ||
          candidates.indexOf(row.fieldName) >= 0
        ) {
          return row
        }
        const child = this.findObjectFieldForPath(
          row.children || [],
          candidates
        )
        if (child) return child
      }
      return null
    },
    apiOption(apiConfigId) {
      return (
        (this.apiConfigOptions || []).find(
          (item) => String(item.id) === String(apiConfigId)
        ) || null
      )
    },
    apiSavedSample(apiConfigId) { return this.parseJsonSafe(this.apiOption(apiConfigId)?.executionConfig, {}).samples?.[0]?.params || null },
    apiInputConfig(apiConfigId, overrides = {}) {
      const spec = this.parseJsonSafe(this.apiOption(apiConfigId)?.executionConfig, {})
      const fields = [...(spec.requestFields || []), ...(spec.requestBranches || []).flatMap(branch => branch.requestFields || []), ...(spec.steps || []).flatMap(step => step.requestFields || [])]
      return Object.fromEntries(fields.map(field => [field.id, Object.hasOwn(overrides, field.id) ? overrides[field.id] : field.value]))
    },
    sourceBusinessTitle(row) {
      if (!row) return '取数配置'
      return (
        { API: '接口取数', DB: '数据库查询', SFTP: 'SFTP 文件读取', LIST: '名单匹配', DERIVED: '衍生变量' }[
          row.varSource
        ] || '取数配置'
      )
    },
    sourceBusinessDesc(row) {
      const config = this.parseJson(row && row.sourceConfig, {})
      if (row && row.varSource === 'DERIVED') {
        return config.mode === 'HISTORY' ? '基于引擎内部正式进件，按时间窗口、关联路径、筛选条件计算统计值。' : '递归解析上游字段并执行配置好的表达式，调用方无需提供衍生结果。'
      }
      if (row && row.varSource === 'API') {
        const api = this.apiOption(config.apiConfigId)
        return (
          '执行规则时调用「' +
          (api ? api.apiName || api.apiCode : '已选接口') +
          '」，并从返回结果中读取变量值。'
        )
      }
      if (row && row.varSource === 'DB') {
        return '执行规则时按配置的查询条件读取数据库结果，再将结果写入当前变量。'
      }
      if (row && row.varSource === 'SFTP') {
        return '执行规则时从选定的 SFTP 数据源读取文件，并按指定格式写入当前变量。'
      }
      if (row && row.varSource === 'LIST') {
        return '执行规则时获取待匹配内容的字段值或表达式结果，再按所选组合模式到名单库中匹配。'
      }
      return '当前变量使用普通输入或计算方式。'
    },
    sourceSummaryRows(row) {
      const config = this.parseJson(row && row.sourceConfig, {})
      if (row?.varSource === 'INPUT') return [{ label: '请求字段', value: row.scriptName || row.varCode }]
      if (row?.varSource === 'DERIVED') return [{ label: '计算方式', value: config.mode === 'HISTORY' ? '历史进件统计' : '上游字段计算' },
        { label: '聚合或表达式', value: config.aggregate || operandDisplay(config.expression) || '—' }]
      if (row && row.varSource === 'API') {
        const api = this.apiOption(config.apiConfigId)
        return [
          {
            label: '调用接口',
            value: api
              ? api.apiName || api.apiCode
              : config.apiConfigId
              ? '接口ID ' + config.apiConfigId
              : '未配置',
          },
          { label: '取值位置', value: config.resultPath || 'body' },
          {
            label: '失败处理',
            value: this.exceptionStrategyLabel(config.exceptionStrategy),
          },
          {
            label: '测试样例',
            value: this.apiSavedSample(config.apiConfigId)
              ? '已保存，可直接加载测试'
              : '未保存，按请求参数生成',
          },
        ]
      }
      if (row && row.varSource === 'DB') {
        const datasourceId = config.dbDatasourceId || config.datasourceId
        const db = (this.dbDatasourceOptions || []).find(
          (item) => String(item.id) === String(datasourceId)
        )
        return [
          {
            label: '数据库源',
            value: db
              ? db.datasourceName || db.datasourceCode
              : datasourceId
              ? '数据库ID ' + datasourceId
              : '未配置',
          },
          { label: '返回位置', value: config.resultPath || '单行单列取值，单行多列取对象，多行取列表' },
          { label: '最多返回', value: (config.maxRows ?? 1000) + ' 行' },
          {
            label: '失败处理',
            value: this.exceptionStrategyLabel(config.exceptionStrategy),
          },
        ]
      }
      if (row && row.varSource === 'SFTP') {
        const sftp = [...(this.sourceCatalog.sftpOptions || []), ...(this.sftpDatasourceOptions || [])].find(item => String(item.id) === String(config.sftpDatasourceId))
        return [
          { label: 'SFTP 数据源', value: config.engineSftp ? '引擎内置 SFTP' : sftp ? (sftp.name || sftp.datasourceName || sftp.code || sftp.datasourceCode) : (config.sftpDatasourceId ? '数据源ID ' + config.sftpDatasourceId : '未配置') },
          { label: '远端路径', value: config.remotePath || '未配置' },
          { label: '输出格式', value: config.outputFormat || 'TEXT' },
          { label: '失败处理', value: this.exceptionStrategyLabel(config.exceptionStrategy) },
        ]
      }
      if (row && row.varSource === 'LIST') {
        const listNames = (config.listIds || []).map((listId) => {
          const library = (this.listLibraryOptions || []).find(
            (item) => String(item.id) === String(listId)
          )
          return library
            ? library.listName || library.listCode
            : '名单ID ' + listId
        })
        return [
          {
            label: '名单库',
            value: listNames.length ? listNames.join('、') : '未配置',
          },
          {
            label: '待匹配内容',
            value:
              (config.queryOperands || []).map(operandDisplay).join('；') ||
              '未配置',
          },
          {
            label: '组合模式',
            value: listCombinationMode(config.combinationMode).label,
          },
          {
            label: '匹配方式',
            value: this.listMatchModeLabel(config.matchMode),
          },
          {
            label: '返回结果',
            value:
              config.returnMode === 'BOOLEAN'
                ? 'true / false'
                : '命中 1 / 未命中 0',
          },
        ]
      }
      return []
    },
    exceptionStrategyLabel(value) {
      return (
        {
          ERROR: '失败时报错',
          RETURN_DEFAULT: '失败时返回默认值',
          RETURN_NULL: '失败时返回空值',
          SKIP: '异常跳过（继续规则）',
          BREAK: '异常跳出（结束规则）',
          WAIT: '异常等待（按 trace 恢复）',
          RETRY: '异常重试',
        }[value || 'ERROR'] ||
        value ||
        '失败时报错'
      )
    },
    listMatchModeLabel(value) {
      const found = this.listMatchModeOptions.find(
        (item) => item.value === value
      )
      return found ? found.label : value || '在名单内（精确匹配）'
    },
    listOptionLabel(item) {
      if (!item) return ''
      const scope = item.scope === 'GLOBAL' ? '全局' : `项目${item.projectId || ''}`
      const type = item.listType ? ` · ${this.listTypeLabel(item.listType)}` : ''
      return `${item.name || item.code} / ${item.code || ''} · ${scope}${type}`
    },
    listTypeLabel(value) {
      return { BLACK: '黑名单', GREY: '灰名单', WHITE: '白名单', OTHER: '其他' }[value] || value || ''
    },
    stringifyExactJson,
    setVariableTestRoot(root) {
      this.variableTestRoot = root
      this.variableTestRequestId++
      this.variableTesting = false
      this.variableTestResult = null
    },
    onVariableTestEdit(value) {
      if (value !== this.variableTestParamsText) this.setVariableTestRoot(this.variableTestRoot)
    },
    applyVariableTestInput(value) {
      this.setVariableTestRoot(this.variableTestRoot)
      this.variableTestParamsText = value
    },
    explainVariableValue(result) {
      const state = result.sourceEvidence || {}
      if (result.errorMessage) return result.errorMessage
      if (state.FILE_STATE === 'NOT_FOUND') return '远端未找到配置的文件，请核对到达时间与路径'
      if (state.FALLBACK_USED === 'TRUE') return '来源调用异常，最终值按失败策略处理'
      if (state.DATA_STATE === 'NO_DATA') return '查询完成，返回零行'
      if (state.MATCH_STATE === 'MISS') return '名单匹配完成，本次未命中'
      if (state.SOURCE_VALUE === 'ABSENT') return '请求中缺少此字段'
      if (state.SOURCE_VALUE === 'EMPTY') return result.output != null
        ? '来源取值为空，已使用字段默认值' : '取值位置为空，或返回内容中缺少映射字段'
      if (state.OUTCOME === 'ERROR' || state.OUTCOME === 'TIMEOUT') return '来源执行失败，请核对调用状态和失败处理策略'
      return result.output == null ? '本次未取得值，请核对来源状态和取值配置' : '已取得最终值'
    },
    sourceEvidenceRows(state = {}) {
      const labels = { OUTCOME: '调用状态', CACHE_STATE: '缓存状态', ROW_COUNT: '查询行数', MATCH_STATE: '名单匹配', FILE_SIZE: '文件字节数', SCOPE: '历史范围', FROM: '窗口开始', BEFORE: '窗口截止', INCLUDECURRENT: '包含本单', CANDIDATECOUNT: '候选样本数' }
      return Object.entries(labels).filter(([key]) => state && state[key] != null).map(([key, label]) => ({ label, value: String(state[key]) }))
    },
    async doTestVariable() {
      if (!this.testTarget) return
      let params
      try {
        params = parseCaseInput(this.variableTestParamsText || '{}')
      } catch (e) {
        this.$message.error('测试入参不是合法 JSON')
        return
      }
      const target = this.testTarget
      const requestId = ++this.variableTestRequestId
      this.variableTesting = true
      this.variableTestResult = null
      try {
        const res = this.variableTestRoot
          ? await testVariable(this.testTarget.id, params, this.variableTestRoot)
          : await testVariable(this.testTarget.id, params)
        if (requestId === this.variableTestRequestId && this.testTarget === target) this.variableTestResult = normalizeTestResult(res)
      } catch (e) {
        if (requestId !== this.variableTestRequestId || this.testTarget !== target) return
        this.variableTestResult = {
          inputParams: params, success: false,
          errorMessage: e.message || '测试失败',
        }
      } finally {
        if (requestId === this.variableTestRequestId) this.variableTesting = false
      }
    },
    parseJson(text, fallback) {
      if (!text) return fallback
      try {
        return JSON.parse(text)
      } catch (e) {
        return fallback
      }
    },
    pathFromMapping(value) {
      return (
        collectReferencePathsFromText(value, { allowBarePath: true })[0] || ''
      )
    },
    setPathValue(target, path, value) {
      setPathValue(target, path, value)
    },
    formatJson(value) {
      if (value == null || value === '') return ''
      try {
        if (typeof value === 'string')
          return JSON.stringify(JSON.parse(value), null, 2)
        return JSON.stringify(value, null, 2)
      } catch (e) {
        return String(value)
      }
    },
    /**
     * @param {boolean} isField - 是否为数据对象字段上的枚举
     */
    async handleOptions(row, isField) {
      if (this.optionSaving) return
      const requestId = ++this.optionRequestId
      this.currentVar = row
      this.optionTargetIsField = !!isField
      try {
        const res = isField
          ? await getDataObjectFieldOptions(row.id)
          : await getVariableOptions(row.id)
        if (requestId !== this.optionRequestId) return
        this.optionList = res.data || []
      } catch (e) {
        if (requestId !== this.optionRequestId) return
        this.optionList = []
      }
      this.optionDialogVisible = true
    },
    async handleSaveOptions() {
      if (this.optionSaving) return
      if (this.finishUnchangedEdit('optionDialogVisible', this.currentVar?.id)) return
      this.optionSaving = true
      try {
      const invalid = this.optionList.some(
        (o) => !o.optionValue || !o.optionLabel
      )
      if (invalid) {
        this.$message.warning('请填写完整的选项值和标签')
        return
      }
      let response
      if (this.optionTargetIsField) {
        response = await saveDataObjectFieldOptions(
          this.currentVar.id,
          this.optionList,
          this.currentVar.objectId
        )
      } else {
        response = await saveVariableOptions(
          this.currentVar.id,
          this.optionList
        )
      }
      this.openApproval(response, '字段选项变更已送审')
      this.optionDialogVisible = false
      } catch (error) { if (!error.requestErrorNotified) this.$message.error(error.message || '保存选项失败') }
      finally { this.optionSaving = false }
    },
    openApproval(response) {
      return completeResourceChange(this, response, () => Promise.all([
        this.loadData(),
        this.activeTab === 'objects' || this.pendingObjectTree ? this.loadObjectTree() : null,
        this.loadFieldValidations(),
      ]))
    },

    // ── Import ──
    handleImportCmd(cmd) {
      this.importForm = {
        mode: cmd,
        objectType: 'INPUT',
        javaSource: '',
        jsonContent: '',
        ddlSource: '',
        objectCode: '',
        scope: this.currentProjectId ? 'PROJECT' : '',
        projectId: this.currentProjectId || '',
      }
      if (cmd === 'java-entity') this.importJavaEntityVisible = true
      else if (cmd === 'json-object') this.importJsonObjectVisible = true
      else if (cmd === 'ddl-table') this.importDdlVisible = true
      else if (cmd === 'java-const') this.importJavaConstVisible = true
      else if (cmd === 'json-const' || cmd === 'json-variable') this.importJsonConstVisible = true
    },
    handleJavaFileSelect(file) {
      const reader = new FileReader()
      reader.onload = (e) => {
        this.importForm.javaSource = e.target.result
      }
      reader.readAsText(file)
      return false
    },
    ensureImportScope() {
      if (!this.importForm.scope) {
        this.$message.warning('请选择作用范围')
        return false
      }
      if (
        this.importForm.scope === 'PROJECT' &&
        !this.importForm.projectId
      ) {
        this.$message.warning(
          '导入为「项目级」时请选择项目，或将作用范围改为「全局」'
        )
        return false
      }
      return true
    },
    async doImportJavaEntity() {
      if (this.importing) return
      if (!this.ensureImportScope()) return
      if (!this.importForm.javaSource.trim()) {
        this.$message.warning('请输入或上传 Java 源码')
        return
      }
      this.importing = true
      try {
        const projectId =
          this.importForm.scope === 'GLOBAL' ? null : this.importForm.projectId
        const res = await importJavaEntity(
          projectId,
          this.importForm.objectType,
          this.importForm.javaSource,
          this.importForm.scope
        )
        this.importResult = res.data || {}
        if (this.importResult.success) this.importJavaEntityVisible = false
        this.importResultVisible = true
      } catch (e) {
        this.$message.error('导入失败: ' + (e.message || ''))
      } finally {
        this.importing = false
      }
    },
    async doImportJsonObject() {
      if (this.importing) return
      if (!this.ensureImportScope()) return
      const codeError = reservedCodeError(this.importForm.objectCode)
      if (codeError) { this.$message.warning(codeError); return }
      if (!this.importForm.objectCode.trim()) {
        this.$message.warning('请输入对象编码')
        return
      }
      if (!this.importForm.jsonContent.trim()) {
        this.$message.warning('请输入 JSON 内容')
        return
      }
      this.importing = true
      try {
        const projectId =
          this.importForm.scope === 'GLOBAL' ? null : this.importForm.projectId
        const res = await importJsonObject(
          projectId,
          this.importForm.objectType,
          this.importForm.objectCode,
          this.importForm.jsonContent,
          this.importForm.scope
        )
        this.importResult = res.data || {}
        if (this.importResult.success) this.importJsonObjectVisible = false
        this.importResultVisible = true
      } catch (e) {
        this.$message.error('导入失败: ' + (e.message || ''))
      } finally {
        this.importing = false
      }
    },
    /** 从 CREATE TABLE DDL 导入数据对象（COMMENT → 变量名称） */
    async doImportDdl() {
      if (this.importing) return
      if (!this.ensureImportScope()) return
      if (!this.importForm.ddlSource || !this.importForm.ddlSource.trim()) {
        this.$message.warning('请输入建表 DDL')
        return
      }
      this.importing = true
      try {
        const projectId =
          this.importForm.scope === 'GLOBAL' ? null : this.importForm.projectId
        const res = await importDdlTable(
          projectId,
          this.importForm.objectType,
          this.importForm.ddlSource,
          this.importForm.scope
        )
        this.importResult = res.data || {}
        if (this.importResult.success) this.importDdlVisible = false
        this.importResultVisible = true
      } catch (e) {
        this.$message.error('导入失败: ' + (e.message || ''))
      } finally {
        this.importing = false
      }
    },
    async doImportJavaConst() {
      if (this.importing) return
      if (!this.ensureImportScope()) return
      if (!this.importForm.javaSource.trim()) {
        this.$message.warning('请输入或上传 Java 源码')
        return
      }
      this.importing = true
      try {
        const projectId =
          this.importForm.scope === 'GLOBAL' ? null : this.importForm.projectId
        const res = await importJavaConstants(
          this.importForm.javaSource,
          this.importForm.scope,
          projectId
        )
        this.importResult = res.data || {}
        if (this.importResult.success) this.importJavaConstVisible = false
        this.importResultVisible = true
      } catch (e) {
        this.$message.error('导入失败: ' + (e.message || ''))
      } finally {
        this.importing = false
      }
    },
    async doImportJsonConst() {
      if (this.importing) return
      if (!this.ensureImportScope()) return
      if (!this.importForm.jsonContent.trim()) {
        this.$message.warning('请输入 JSON 内容')
        return
      }
      this.importing = true
      try {
        const projectId =
          this.importForm.scope === 'GLOBAL' ? null : this.importForm.projectId
        const importValues = this.importForm.mode === 'json-variable' ? importJsonVariables : importJsonConstants
        const res = await importValues(
          this.importForm.jsonContent,
          this.importForm.scope,
          projectId
        )
        this.importResult = res.data || {}
        if (this.importResult.success) this.importJsonConstVisible = false
        this.importResultVisible = true
      } catch (e) {
        this.$message.error('导入失败: ' + (e.message || ''))
      } finally {
        this.importing = false
      }
    },

    importApprovalLocation() {
      const ids = this.importResult.requestIds || []
      return ids.length === 1 ? '/approval/' + ids[0] : '/approval'
    },
    goImportApprovals() {
      this.importResultVisible = false
      this.$router.push(this.importApprovalLocation())
    },
    // ── Helpers ──
    typeLabel: varTypeLabel,
    typeTagColor: varTypeTagColor,
    formatConstantValue,
    formatUpdateTime(value) {
      if (!value) return '—'
      return String(value).replace('T', ' ').slice(0, 19)
    },
    scopeTagLabel(scope) {
      return { GLOBAL: '全局', PROJECT: '项目级' }[scope] || '项目级'
    },
    sourceLabel(s) {
      return (
        {
          ENGINE: '引擎内部字段',
          INPUT: '输入',
          COMPUTED: '计算',
          DERIVED: '衍生',
          CONSTANT: '常量',
          DB: '数据库',
          API: '接口',
          LIST: '名单',
        }[s] || s
      )
    },
    sourceTagColor(s) {
      return {
        COMPUTED: 'warning',
        DERIVED: 'warning',
        CONSTANT: 'success',
        DB: 'info',
        API: 'info',
        LIST: 'danger',
      }[s]
    },
    objTypeLabel(t) {
      return (
        { INPUT: '输入对象', OUTPUT: '输出对象', INOUT: '输入输出' }[t] || t
      )
    },
    objTypeColor(t) {
      return { OUTPUT: 'success', INOUT: 'warning' }[t]
    },
  },
}
</script>

<style scoped>
.variable-column-options { display: flex; justify-content: flex-end; margin-bottom: 8px; }
.db-sample-fields label { display: grid; gap: 4px; margin-bottom: 8px; }
.db-preview-rows { display: grid; gap: 8px; margin-top: 12px; min-width: 0; }
.variable-intro a {
  color: var(--el-color-primary);
  text-decoration: none;
}
.variable-intro a:hover {
  text-decoration: underline;
}
.var-tabs {
  container: variable-tabs / inline-size;
  margin-bottom: 16px;
}
.tab-filter-row {
  display: flex;
  width: 100%;
  gap: 16px;
  align-items: flex-start;
  margin-bottom: 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.tab-filter-fields {
  display: flex;
  flex: 1 1 auto;
  min-width: 0;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}
.tab-filter-row :deep(.variable-toolbar-actions) {
  flex: 0 0 auto;
  margin-left: auto;
}
/* 至少留出变量编码列的 130px。空间不足时先解除状态列（160px），再解除操作列（376px）的固定。 */
@container variable-tabs (width < 666px) {
  .var-list-section :deep(.el-table-fixed-column--right:not(.table-operation-column)) {
    position: static !important;
  }
  .var-list-section :deep(.el-table-fixed-column--right:not(.table-operation-column)::before) {
    display: none;
  }
}
@container variable-tabs (width < 506px) {
  .var-list-section :deep(.table-operation-column) {
    position: static !important;
  }
}
@container variable-tabs (max-width: 768px) {
  .tab-filter-row {
    flex-wrap: wrap;
  }
  .tab-filter-row :deep(.variable-toolbar-actions) {
    width: 100%;
  }
}
.tab-empty {
  text-align: center;
  padding: 48px 0;
  color: var(--tianshu-text-tertiary);
  font-size: 14px;
}
.text-muted {
  color: var(--tianshu-text-tertiary);
  font-size: 13px;
}
.field-help {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.6;
  margin-top: 4px;
}
.field-help code {
  color: var(--tianshu-info-text);
  background: var(--tianshu-info-bg);
  border-radius: 3px;
  padding: 0 4px;
}
.list-query-row {
  display: flex;
  width: 100%;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
.list-query-row .operand-picker {
  flex: 1;
  min-width: 0;
}
.list-query-remove {
  flex: none;
  color: var(--tianshu-danger-text) !important;
}
.list-query-help {
  width: 100%;
}
.list-multi-select :deep(.el-tag) {
  height: auto;
  max-width: 100%;
}
.list-multi-select :deep(.el-select__tags-text) {
  white-space: normal;
  overflow-wrap: anywhere;
}
.var-list-section {
  margin-bottom: 24px;
}
.var-list-section .section-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--tianshu-text-primary);
  margin-bottom: 10px;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.reference-validation-success {
  display: block;
  color: var(--el-color-success);
}
.data-object-table :deep(.el-table__body .el-table__row > td.el-table__cell) {
  background: var(--tianshu-bg-surface) !important;
}
.object-tree-cell {
  --tree-step: 16px;
  display: flex;
  align-items: center;
  gap: 6px;
  padding-inline-start: min(calc(var(--tree-depth) * var(--tree-step)), 50%);

  .script-name-code {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  &.is-object .script-name-code {
    font-weight: 600;
  }
}
.object-field-toggle, .object-tree-leaf {
  display: inline-grid;
  place-items: center;
  flex: 0 0 22px;
  height: 22px;
}
.object-field-toggle {
  padding: 0;
  border: 0;
  border-radius: 4px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-secondary);
  cursor: pointer;
  &::before {
    content: '';
    width: 6px;
    height: 6px;
    border: solid currentColor;
    border-width: 0 1.5px 1.5px 0;
    transform: rotate(-45deg);
  }
  &[aria-expanded="true"]::before {
    transform: translateY(-1px) rotate(45deg);
  }
  &:hover, &:focus-visible {
    background: var(--tianshu-bg-active);
    color: var(--el-color-primary);
  }
}
.object-tree-leaf::before {
  content: '';
  width: 8px;
  border-top: 1px solid var(--tianshu-border);
}
.object-tree-guides {
  position: absolute;
  inset-block: 0 -1px;
  inset-inline-start: 4px;
  display: flex;
  max-width: 50%;
  overflow: hidden;
  column-gap: calc(var(--tree-step) - 1px);
  pointer-events: none;
}
.object-tree-guide {
  flex: 0 0 1px;
  background-color: var(--tianshu-designer-accent-border);
}
.object-tree-guide.is-active {
  background-color: var(--el-color-primary);
}
.reference-variable-cell {
  display: inline-flex;
  min-width: 0;
  flex-direction: column;
  line-height: 16px;
  vertical-align: middle;
  gap: 2px;
}
.reference-variable-cell strong {
  overflow: hidden;
  color: var(--tianshu-text-primary);
  font-size: 12px;
  font-weight: 600;
  text-overflow: ellipsis;
}
.reference-variable-cell code {
  overflow: hidden;
  color: var(--tianshu-text-tertiary);
  font-family: Consolas, monospace;
  font-size: 11px;
  text-overflow: ellipsis;
}
.script-name-code {
  color: var(--tianshu-text-primary);
  font-family: Consolas, monospace;
  font-size: 12px;
}
.obj-card {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  margin-bottom: 12px;
  overflow: hidden;
}
.obj-card-header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  background: var(--tianshu-bg-muted);
  border-bottom: 1px solid var(--tianshu-border-subtle);
  flex-wrap: wrap;
}
.obj-code {
  font-weight: bold;
  font-size: 14px;
  color: var(--tianshu-text-primary);
  font-family: Consolas, monospace;
}
.obj-label {
  color: var(--tianshu-text-tertiary);
  font-size: 13px;
}
.obj-var-count {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
}
.const-toolbar {
  margin-bottom: 12px;
}
.const-group-card {
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  margin-bottom: 10px;
  overflow: hidden;
}
.const-group-header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  background: var(--tianshu-bg-muted);
  border-bottom: 1px solid var(--tianshu-border-subtle);
  cursor: pointer;
  flex-wrap: wrap;
}
.const-group-header:hover {
  background: var(--tianshu-bg-muted);
}
.const-group-code {
  font-weight: bold;
  font-size: 14px;
  color: var(--tianshu-text-primary);
  font-family: Consolas, monospace;
}
.const-group-label {
  color: var(--tianshu-text-tertiary);
  font-size: 13px;
}
.const-count {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
}
.const-group-body {
  padding: 8px;
}
.badge {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 3px;
  font-size: 11px;
  font-family: Consolas, monospace;
}
.badge-obj {
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
  border: 1px solid var(--tianshu-info-border);
}
.badge-const {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
  border: 1px solid var(--tianshu-success-border);
}
.test-target {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  color: var(--tianshu-text-primary);
}
.test-target code {
  color: var(--tianshu-text-tertiary);
  background: var(--tianshu-bg-soft);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 3px;
  padding: 1px 6px;
}
.json-input :deep(textarea) {
  font-family: Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  line-height: 1.5;
}
.test-result-block {
  margin-top: 12px;
}
.test-result-title {
  font-weight: 700;
  color: var(--tianshu-text-secondary);
  margin-bottom: 6px;
}
.source-detail-section {
  margin-top: 14px;
}
.source-detail-title {
  font-weight: 700;
  color: var(--tianshu-text-secondary);
  margin-bottom: 8px;
}
.source-tech-collapse {
  margin-top: 14px;
}
.draft-preview-panel__heading {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}
.draft-preview-panel__heading strong {
  display: block;
  color: var(--tianshu-text-primary);
  font-size: 14px;
}
.draft-preview-panel__heading span {
  display: block;
  margin-top: 3px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.source-catalog-help {
  margin-top: 7px;
}
.variable-advanced-section {
  padding: 12px;
  background: var(--tianshu-info-bg);
  width: 100%;
  margin: 2px 0 16px;
  box-sizing: border-box;
  border: 1px solid var(--tianshu-info-border);
  border-radius: 7px;
}
.api-source-form-item :deep(.el-form-item__content) {
  min-width: 0;
}
.variable-advanced-title { margin-bottom: 12px; }
.variable-advanced-title strong,
.variable-advanced-title span {
  display: block;
  line-height: 1.4;
}
.variable-advanced-title strong {
  color: var(--tianshu-info-text);
  font-size: 12px;
}
.variable-advanced-title span {
  color: var(--tianshu-text-tertiary);
  font-size: 10px;
}
.draft-preview-panel {
  margin: 4px 0 18px;
  padding: 15px 16px;
  border: 1px solid var(--tianshu-info-border);
  border-radius: 9px;
  background: var(--tianshu-info-bg);
}
.draft-preview-panel :deep(.el-alert) {
  margin-top: 12px;
}
.draft-preview-panel__body {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 12px;
  margin-top: 12px;
}
.draft-preview-panel__body label {
  display: block;
  margin-bottom: 6px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 600;
}
.draft-preview-column {
  display: flex;
  min-width: 0;
  flex-direction: column;
}
.draft-preview-column > label {
  flex: none;
}
.draft-preview-column :deep(.monaco-editor-container) {
  box-sizing: border-box;
  height: 120px;
}
.draft-preview-panel .db-sample-fields {
  margin-top: 12px;
}
.draft-preview-result,
.draft-preview-empty {
  box-sizing: border-box;
  height: 120px;
  margin: 0;
  padding: 10px;
  border: 1px solid var(--tianshu-border);
  border-radius: 5px;
  background: var(--tianshu-bg-surface);
}
.draft-preview-result {
  overflow: auto;
  color: var(--tianshu-text-primary);
  font-size: 12px;
  line-height: 1.5;
}
.draft-preview-empty {
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--tianshu-text-disabled);
  font-size: 12px;
}
@media (max-width: 900px) {
  .draft-preview-panel__body {
    grid-template-columns: 1fr;
  }
}
.import-result-body {
  text-align: center;
  padding: 20px 0;
}
.import-result-body h3 {
  margin: 12px 0 8px;
}
.import-result-body p {
  color: var(--tianshu-text-secondary);
  font-size: 14px;
  margin: 4px 0;
}
.tab-filter-row .el-button:not(.el-button--primary):focus,
.tab-filter-row .el-button:not(.el-button--primary):focus-visible,
.tab-filter-row .el-button:not(.el-button--primary):active,
.tab-filter-row .el-button:not(.el-button--primary).is-plain:focus,
.tab-filter-row .el-button:not(.el-button--primary).is-plain:active {
  outline: none !important;
  box-shadow: none !important;
  background-color: transparent !important;
  border-color: var(--tianshu-border) !important;
}
</style>
