<template>
  <div class="uiue-list-page experiment-detail-page uiue-compact-workbench">
    <div class="detail-header uiue-detail-header">
      <div class="uiue-detail-header__title">
        <route-button size="small" class="uiue-detail-back" aria-label="返回" title="返回实验列表" to="/experiment"><app-icon name="Back" /></route-button>
        <div>
          <div class="detail-heading">
            <div class="detail-title">{{ form.id ? '分流实验详情' : '新建分流实验' }}</div>
            <page-help>
              <guidance-group guide-id="experiment-detail.steps" label="实验配置引导" :items="experimentGuideCards" />
            </page-help>
          </div>
          <div class="detail-meta">
            {{ form.experimentName || '未命名实验' }} /
            {{ form.experimentCode || '待填写编码' }}
          </div>
        </div>
      </div>
      <div class="detail-actions uiue-detail-header__actions">
        <detail-version-select ref="versionSelect" v-if="form.id" resource-type="EXPERIMENT" :resource-id="form.id"
          :selected="detailVersion" :draft-id="workspaceDraft?.id" :dirty="detailVersion ? versionChanged : configurationHasUnsavedChanges"
          :disabled="actionBusy" @change="selectDetailVersion" />
        <rule-designer-action-bar v-if="!versionLocked" label="分流实验操作" :permissions="actionPermissions"
          :titles="actionTitles" :busy="actionBusy" can-edit :can-publish="!!form.id && (detailVersion ? !!detailVersion.editable : !submitted)"
          can-test
          @check="handleCheck" @compile="handleCompile" @save="handleSave" @publish="handlePublish" @test="handleTest" />
        <el-button v-else-if="detailVersion?.testable" v-permission="actionPermissions.test" size="small"
          @click="handleTest">测试</el-button>
      </div>
    </div>

    <designer-test-dialog v-model:visible="previewVisible" target-type="EXPERIMENT"
      :definition-id="form.id" :project-id="form.projectId" :model-json="previewConfig" />
    <div :inert="refreshing">
    <el-dialog v-model="compileVisible" title="分流编译结果" width="min(800px, 96vw)" destroy-on-close>
      <p>当前配置已通过编译。下表显示各组的分流条件和规则版本，未执行规则或调用外数。</p>
      <el-table :data="compiledGroups" size="small" border>
        <el-table-column label="组类型" width="90"><template #default="{ row }">{{ groupTypeLabel(row.groupType) }}</template></el-table-column>
        <el-table-column prop="groupCode" label="组编码" min-width="120" />
        <el-table-column label="分流条件" min-width="200">
          <template #default="{ row }">{{ row.ratio != null ? row.ratio + '%' : row.fallback ? '兜底' : row.expression || '条件规则' }}</template>
        </el-table-column>
        <el-table-column label="执行规则" min-width="150">
          <template #default="{ row }">{{ ruleName(row.ruleId) }} · v{{ row.ruleVersion }}</template>
        </el-table-column>
      </el-table>
      <template #footer><el-button @click="compileVisible = false">关闭</el-button></template>
    </el-dialog>

    <el-form
      ref="form"
      :key="detailVersion?.value || 'workspace'"
      :disabled="versionLocked"
      :model="form"
      :rules="rules"
      label-width="96px"
      size="small"
      class="base-form configuration-form"
      scroll-to-error
      :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
    >
      <el-row :gutter="12">
        <el-col :span="4">
          <el-form-item label="作用范围">
            <el-select v-model="form.scope" :disabled="!!contextProjectId || !!form.id" aria-label="实验作用范围" @change="onScopeChange">
              <el-option label="项目级" value="PROJECT" />
              <el-option v-if="form.scope === 'GLOBAL' || canCreateGlobal" label="全局" value="GLOBAL" />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col v-if="form.scope === 'PROJECT'" :span="4">
          <el-form-item label="项目" prop="projectId">
            <el-input v-if="detailVersion" :model-value="form.projectName || form.projectCode || form.projectId" disabled />
            <project-resource-select v-else
              v-model="form.projectId"
              :disabled="!!contextProjectId"
              style="width: 100%"
              @change="onProjectChange"
              @select="onProjectSelected"
            />
          </el-form-item>
        </el-col>
        <el-col :span="4">
          <el-form-item label="实验编码" prop="experimentCode">
            <el-input
              v-model="form.experimentCode"
              placeholder="EXP_RISK_CHAMPION"
            />
          </el-form-item>
        </el-col>
        <el-col :span="4">
          <el-form-item label="实验名称" prop="experimentName">
            <el-input
              v-model="form.experimentName"
              placeholder="冠军挑战实验"
            />
          </el-form-item>
        </el-col>
        <el-col :span="5">
          <el-form-item label="请求键">
            <operand-value-display v-if="versionLocked" :operand="form.requestKeyOperand" empty-text="自动识别请求号" />
            <operand-picker v-else
              :value="form.requestKeyOperand"
              :vars="varPickerOptions"
              :functions="projectFunctions"
              :list-options="projectLists"
              :allowed-kinds="requestKeyKinds"
              context="READ_EXPRESSION"
              expected-type="STRING"
              placeholder="选择字段或配置表达式"
              editor-title="配置分流请求键"
              @input="onRequestKeyInput"
            />
            <div class="request-key-help">
              可组合字段、方法、阈值和运算；为空时按常用请求号自动识别。
            </div>
          </el-form-item>
        </el-col>
        <el-col :span="3">
          <el-form-item label="状态">
            <el-switch
              v-model="form.status"
              :active-value="1"
              :inactive-value="0"
              active-text="启用"
              inactive-text="停用"
            />
          </el-form-item>
        </el-col>
      </el-row>
      <el-form-item label="说明">
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="2"
          placeholder="说明实验目的、冠军策略和挑战策略差异"
        />
      </el-form-item>
    </el-form>

    <el-tabs v-model="activeTab" class="detail-tabs">
      <el-tab-pane label="冠军挑战" name="champion">
        <details class="traffic-preview" data-testid="traffic-preview">
          <summary>预演分流分布与执行范围</summary>
          <label>预计请求量 <el-input-number v-model="previewCount" size="small" :min="1" :max="1000000" :precision="0" /></label>
          <p>仅按比例估算，不调用规则或外数，不写名单。实际随机分布可能波动，条件分流需用真实字段试算。</p>
          <template v-for="section in previewSections" :key="section.label">
            <strong>{{ section.label }} · {{ section.hint }}</strong>
            <div v-for="(row, index) in section.rows" :key="index" class="traffic-row">
              <span>{{ row.name }} · {{ row.rule }}</span>
              <span>{{ row.count == null ? row.condition : row.ratio + '% · 约 ' + row.count + ' 笔' }}</span>
            </div>
            <p v-if="!section.rows.length">请核对各组比例和请求量，比例合计应为 100%。</p>
          </template>
          <p v-if="testFormGroups.length">测试组空跑不改变生产结论。若允许名单写入或开启外数，请核对实际写入和费用。</p>
        </details>
        <div class="tab-toolbar">
          <div>
            <div class="tab-title">冠军组和挑战组配置</div>
            <div class="tab-subtitle">
              必须且只能有一个冠军组；挑战组可多个。随机分流和条件分流独立配置。
            </div>
          </div>
          <el-radio-group
            v-model="form.routingMode" :disabled="versionLocked"
            size="small"
            @change="onRoutingModeChange"
          >
            <el-radio-button value="RATIO">随机分流</el-radio-button>
            <el-radio-button value="CONDITION">条件分流</el-radio-button>
          </el-radio-group>
        </div>

        <el-form-item v-if="form.routingMode === 'CONDITION'" label="分流条件异常">
          <el-select v-model="form.routingErrorPolicy" :disabled="versionLocked" aria-label="分流条件异常" style="width: 240px">
            <el-option label="暂停订单，修复后继续" value="PAUSE" />
            <el-option label="执行兜底组" value="FALLBACK" />
          </el-select>
          <span class="field-help">条件求值失败时生效。兜底使用已配置的兜底组，独立路由未指定兜底组时使用冠军组。</span>
        </el-form-item>

        <el-alert
          v-if="form.routingMode === 'RATIO' && ratioTotal !== 100"
          type="warning"
          :closable="false"
          show-icon
          :title="'当前随机分流比例合计 ' + ratioTotal + '%，必须等于 100%'"
        />
        <div v-if="form.routingMode === 'RATIO'" class="ratio-config-panel">
          <div class="ratio-config-head">
            <div class="ratio-config-title">随机分流比例</div>
            <el-tag
              size="small"
              :type="ratioTotal === 100 ? 'success' : 'warning'"
              >合计 {{ ratioTotal }}%</el-tag
            >
          </div>
          <div class="ratio-config-grid">
            <div
              v-for="row in productionFormGroups"
              :key="'ratio-' + row._uid"
              class="ratio-config-item"
            >
              <div class="ratio-group-meta">
                <el-tag
                  size="small"
                  :type="row.groupType === 'CHAMPION' ? 'success' : 'info'"
                  >{{ groupTypeLabel(row.groupType) }}</el-tag
                >
                <span class="ratio-group-name">{{
                  row.groupName || row.groupCode
                }}</span>
                <span class="ratio-group-code">{{ row.groupCode }}</span>
              </div>
              <el-input-number
                v-model="row.trafficRatio" :disabled="versionLocked"
                :min="0"
                :max="100"
                :precision="2"
                size="small"
                class="ratio-input"
              ><template #suffix>%</template></el-input-number>
            </div>
          </div>
        </div>
        <div v-if="form.routingMode === 'RATIO'" class="ratio-list">
          <div
            v-for="row in productionFormGroups"
            :key="row._uid"
            class="action-card"
          >
            <group-action-form :read-only="versionLocked"
              :row="row"
              :rules-for-project="rulesForProject"
              :rule-catalog-state="ruleCatalogState"
              @reload-rules="loadRules(form.projectId)"
              @version-fields="onGroupVersionFields"
              :show-type="true"
              :show-ratio="false"
              :show-invoke="false"
              @remove="removeGroup(row)"
            />
          </div>
        </div>
        <div v-else class="condition-route-list">
          <div
            v-for="row in productionFormGroups"
            :key="row._uid"
            class="route-row"
          >
            <div class="route-condition">
              <div class="route-panel-title">
                {{ isFallbackGroup(row) ? '兜底条件' : '命中条件' }}
              </div>
              <div v-if="isFallbackGroup(row)" class="fallback-cell">
                以上条件均未命中时执行右侧动作
              </div>
              <condition-group-editor
                v-else-if="row.conditionConfig"
                :group="row.conditionConfig"
                :read-only="versionLocked" :compact="versionLocked"
                :vars="varPickerOptions"
                :functions="projectFunctions"
                :list-options="projectLists"
                :get-var-options-fn="getVarOptions"
                :selected-vars="selectedVarPickerOptions"
              />
              <monaco-editor
                v-else
                v-model:value="row.conditionExpression"
                :read-only="versionLocked"
                language="ql"
                height="70px"
                :references="editorReferences"
                :functions="editorFunctions"
              />
            </div>
            <div class="route-action">
              <div class="route-panel-title">命中动作</div>
              <group-action-form :read-only="versionLocked"
                :row="row"
                :rules-for-project="rulesForProject"
                :rule-catalog-state="ruleCatalogState"
                @reload-rules="loadRules(form.projectId)"
                @version-fields="onGroupVersionFields"
                :show-type="true"
                :show-ratio="false"
                :show-invoke="false"
                @remove="removeGroup(row)"
              />
            </div>
          </div>
        </div>
        <div v-if="!versionLocked" class="table-actions">
          <el-button size="small" :icon="ElIconPlus" @click="addChallenger"
            >添加挑战组</el-button
          >
          <el-button
            v-if="form.routingMode === 'CONDITION'"
            size="small"
            @click="addProductionFallback"
            >添加兜底动作</el-button
          >
        </div>
      </el-tab-pane>

      <el-tab-pane label="空跑测试" name="test">
        <div class="tab-toolbar">
          <div>
            <div class="tab-title">测试组配置</div>
            <div class="tab-subtitle">
              测试组在生产组执行后空跑，可独立选择随机分流或条件分流。
              默认空跑不改写名单，显式开启测试组写入的名单动作会实际修改名单；是否访问外数取决于调用请求的外数开关，开启后仍可能产生供应商调用费用。
            </div>
          </div>
          <div class="test-mode">
            <el-radio-group
              v-model="form.testRoutingMode" :disabled="versionLocked"
              size="small"
              @change="onTestRoutingModeChange"
            >
              <el-radio-button value="RATIO">随机分流</el-radio-button>
              <el-radio-button value="CONDITION">条件分流</el-radio-button>
            </el-radio-group>
            <el-switch
              v-if="form.testRoutingMode === 'CONDITION'"
              v-model="form.testExclusive" :disabled="versionLocked"
              :active-value="1"
              :inactive-value="0"
              active-text="互斥"
              inactive-text="非互斥"
            />
          </div>
        </div>

        <el-alert
          v-if="
            form.testRoutingMode === 'RATIO' &&
            testFormGroups.length > 0 &&
            testRatioTotal !== 100
          "
          type="warning"
          :closable="false"
          show-icon
          :title="
            '当前测试组随机比例合计 ' + testRatioTotal + '%，必须等于 100%'
          "
        />
        <div
          v-if="form.testRoutingMode === 'RATIO' && testFormGroups.length > 0"
          class="ratio-config-panel"
        >
          <div class="ratio-config-head">
            <div class="ratio-config-title">测试组随机比例</div>
            <el-tag
              size="small"
              :type="testRatioTotal === 100 ? 'success' : 'warning'"
              >合计 {{ testRatioTotal }}%</el-tag
            >
          </div>
          <div class="ratio-config-grid">
            <div
              v-for="row in testFormGroups"
              :key="'test-ratio-' + row._uid"
              class="ratio-config-item"
            >
              <div class="ratio-group-meta">
                <el-tag size="small" type="info">{{
                  groupTypeLabel(row.groupType)
                }}</el-tag>
                <span class="ratio-group-name">{{
                  row.groupName || row.groupCode
                }}</span>
                <span class="ratio-group-code">{{ row.groupCode }}</span>
              </div>
              <el-input-number
                v-model="row.trafficRatio" :disabled="versionLocked"
                :min="0"
                :max="100"
                :precision="2"
                size="small"
                class="ratio-input"
              ><template #suffix>%</template></el-input-number>
            </div>
          </div>
        </div>
        <div v-if="form.testRoutingMode === 'RATIO'" class="ratio-list">
          <div
            v-for="row in testFormGroups"
            :key="row._uid"
            class="action-card"
          >
            <group-action-form :read-only="versionLocked"
              :row="row"
              :rules-for-project="rulesForProject"
              :rule-catalog-state="ruleCatalogState"
              @reload-rules="loadRules(form.projectId)"
              @version-fields="onGroupVersionFields"
              :show-type="false"
              :show-ratio="false"
              :show-invoke="true"
              @remove="removeGroup(row)"
            />
          </div>
        </div>
        <div v-else class="condition-route-list">
          <div v-for="row in testFormGroups" :key="row._uid" class="route-row">
            <div class="route-condition">
              <div class="route-panel-title">
                {{ isFallbackGroup(row) ? '兜底条件' : '命中条件' }}
              </div>
              <div v-if="isFallbackGroup(row)" class="fallback-cell">
                测试组条件未命中时执行右侧动作
              </div>
              <condition-group-editor
                v-else-if="row.conditionConfig"
                :group="row.conditionConfig"
                :read-only="versionLocked" :compact="versionLocked"
                :vars="varPickerOptions"
                :functions="projectFunctions"
                :list-options="projectLists"
                :get-var-options-fn="getVarOptions"
                :selected-vars="selectedVarPickerOptions"
              />
              <monaco-editor
                v-else
                v-model:value="row.conditionExpression"
                :read-only="versionLocked"
                language="ql"
                height="70px"
                :references="editorReferences"
                :functions="editorFunctions"
              />
            </div>
            <div class="route-action">
              <div class="route-panel-title">空跑动作</div>
              <group-action-form :read-only="versionLocked"
                :row="row"
                :rules-for-project="rulesForProject"
                :rule-catalog-state="ruleCatalogState"
                @reload-rules="loadRules(form.projectId)"
                @version-fields="onGroupVersionFields"
                :show-type="false"
                :show-ratio="false"
                :show-invoke="true"
                @remove="removeGroup(row)"
              />
            </div>
          </div>
        </div>
        <div v-if="!versionLocked" class="table-actions">
          <el-button size="small" :icon="ElIconPlus" @click="addTestGroup"
            >添加测试组</el-button
          >
          <el-button
            v-if="form.testRoutingMode === 'CONDITION'"
            size="small"
            @click="addTestFallback"
            >添加兜底动作</el-button
          >
        </div>
      </el-tab-pane>

      <el-tab-pane label="输入字段" name="inputFields">
        <div class="field-tab-summary">
          共
          {{ experimentInputFields.length }}
          个输入字段，包含条件分流字段和实验组执行规则入参。
        </div>
        <el-table show-overflow-tooltip
          :data="experimentInputFields"
          border
          size="small"
          style="width: 100%"
        >
          <el-table-column prop="source" label="来源" width="110" />
          <el-table-column
            prop="groupName"
            label="实验组"
            min-width="120"
            show-overflow-tooltip
          />
          <el-table-column
            prop="ruleCode"
            label="规则编码"
            min-width="140"
            show-overflow-tooltip
          />
          <el-table-column
            prop="fieldName"
            label="字段编码"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column
            prop="fieldLabel"
            label="字段名称"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column
            prop="fieldType"
            label="类型"
            width="100"
            align="center"
          />
          <el-table-column label="字段校验" min-width="240" class-name="field-validation-cell" :show-overflow-tooltip="false">
            <template #default="{ row }">
              <el-select
                :model-value="inputValidationIds(row)" :disabled="versionLocked"
                multiple
                clearable
                filterable
                placeholder="可选"
                style="width: 100%"
                @update:model-value="setInputValidationIds(row, $event)"
              >
                <el-option
                  v-for="item in fieldValidationOptions"
                  :key="item.id"
                  :label="fieldValidationLabel(item)"
                  :value="item.id"
                />
              </el-select>
              <source-version-fields :model-value="inputValidationVersions(row)" type="FIELD_VALIDATION"
                :ids="inputValidationIds(row)" :resources="fieldValidationOptions" :disabled="versionLocked"
                @update:model-value="setInputValidationIds(row, inputValidationIds(row), $event)" />
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="输出字段" name="outputFields">
        <div class="field-tab-summary">
          共
          {{ experimentOutputFields.length }}
          个输出字段，来自实验组执行规则出参。
        </div>
        <el-table show-overflow-tooltip
          :data="experimentOutputFields"
          border
          size="small"
          style="width: 100%"
        >
          <el-table-column prop="source" label="来源" width="110" />
          <el-table-column
            prop="groupName"
            label="实验组"
            min-width="120"
            show-overflow-tooltip
          />
          <el-table-column
            prop="ruleCode"
            label="规则编码"
            min-width="140"
            show-overflow-tooltip
          />
          <el-table-column
            prop="fieldName"
            label="字段编码"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column
            prop="fieldLabel"
            label="字段名称"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column
            prop="fieldType"
            label="类型"
            width="100"
            align="center"
          />
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="分流日志" name="logs">
        <div class="log-filter">
          <el-form :inline="true" size="small">
            <el-form-item label="阶段">
              <el-select
                v-model="logQuery.stage"
                clearable
                placeholder="全部"
                style="width: 120px"
              >
                <el-option label="生产分流" value="PRODUCTION" />
                <el-option label="空跑测试" value="TEST" />
              </el-select>
            </el-form-item>
            <el-form-item label="请求键">
              <el-input
                v-model="logQuery.requestKey"
                clearable
                placeholder="请求唯一键"
                style="width: 160px"
              />
            </el-form-item>
            <el-form-item label="Trace ID">
              <el-input
                v-model="logQuery.traceId"
                clearable
                placeholder="实验或子规则 trace_id"
                style="width: 250px"
              />
            </el-form-item>
            <el-form-item label="组编码">
              <el-input
                v-model="logQuery.groupCode"
                clearable
                placeholder="组编码"
                style="width: 140px"
              />
            </el-form-item>
            <el-form-item label="结果">
              <el-select
                v-model="logQuery.success"
                clearable
                placeholder="全部"
                style="width: 100px"
              >
                <el-option label="成功" :value="1" />
                <el-option label="失败" :value="0" />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" @click="handleLogQuery">查询</el-button>
              <el-button @click="resetLogQuery">重置</el-button>
            </el-form-item>
          </el-form>
        </div>
        <el-table show-overflow-tooltip
          :data="logs"
          border
          size="small"
          :aria-busy="logLoading"
          style="width: 100%"
        >
          <el-table-column
            prop="requestKey"
            label="请求键"
            min-width="150"
            show-overflow-tooltip
          />
          <el-table-column label="阶段" width="90" align="center">
            <template v-slot="{ row }">{{
              row.stage === 'TEST' ? '空跑测试' : '生产分流'
            }}</template>
          </el-table-column>
          <el-table-column
            prop="groupCode"
            label="组编码"
            min-width="120"
            show-overflow-tooltip
          />
          <el-table-column
            prop="groupName"
            label="组名称"
            min-width="120"
            show-overflow-tooltip
          />
          <el-table-column label="组类型" width="90">
            <template v-slot="{ row }">{{
              groupTypeLabel(row.groupType)
            }}</template>
          </el-table-column>
          <el-table-column
            prop="ruleCode"
            label="执行规则"
            min-width="150"
            show-overflow-tooltip
          />
          <el-table-column
            prop="experimentTraceId"
            label="实验 trace"
            min-width="190"
            show-overflow-tooltip
          />
          <el-table-column
            prop="routeReason"
            label="分流原因"
            min-width="220"
            show-overflow-tooltip
          />
          <el-table-column label="结果" width="70" align="center">
            <template v-slot="{ row }"
              ><el-tag
                :type="row.success === 1 ? 'success' : 'danger'"
                size="small"
                >{{ row.success === 1 ? '成功' : '失败' }}</el-tag
              ></template
            >
          </el-table-column>
          <el-table-column
            prop="executeTimeMs"
            label="耗时(ms)"
            width="90"
            align="center"
          />
          <el-table-column prop="createTime" label="时间" width="160">
            <template v-slot="{ row }">{{
              formatTime(row.createTime)
            }}</template>
          </el-table-column>
          <el-table-column fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情'])" align="center">
            <template v-slot="{ row }"
              ><el-button
                link
                size="small"
                type="primary"
                @click="openLogDetail(row)"
                >详情</el-button
              ></template
            >
          </el-table-column>
        </el-table>
        <el-pagination
          class="log-pager"
          :current-page="logQuery.pageNum"
          :page-size="logQuery.pageSize"
          :total="logTotal"
          layout="total,sizes,prev,pager,next"
          :page-sizes="[10, 20, 30, 50, 100]"
          @current-change="
            (p) => {
              logQuery.pageNum = p
              loadLogs()
            }
          "
          @size-change="
            (s) => {
              logQuery.pageSize = s
              logQuery.pageNum = 1
              loadLogs()
            }
          "
        />
      </el-tab-pane>
    </el-tabs>

    <el-drawer
      title="分流日志详情"
      v-model="logDetailVisible"
      size="70%"
      resizable
    >
      <div v-if="logDetail" class="log-detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="实验">{{
            logDetail.experimentCode
          }}</el-descriptions-item>
          <el-descriptions-item label="请求键">{{
            logDetail.requestKey || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="阶段">{{
            logDetail.stage === 'TEST' ? '空跑测试' : '生产分流'
          }}</el-descriptions-item>
          <el-descriptions-item label="分流组">{{
            logDetail.groupName || logDetail.groupCode || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="执行规则">{{
            logDetail.ruleCode || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="结果">{{
            logDetail.success === 1 ? '成功' : '失败'
          }}</el-descriptions-item>
          <el-descriptions-item label="实验 trace_id" :span="2">{{
            logDetail.experimentTraceId || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="子规则 trace_id" :span="2">{{
            logDetail.childTraceId || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="分流原因" :span="2">{{
            logDetail.routeReason || '-'
          }}</el-descriptions-item>
          <el-descriptions-item label="错误信息" :span="2">{{
            logDetail.errorMessage || '-'
          }}</el-descriptions-item>
        </el-descriptions>
        <div class="detail-block">
          <div class="detail-block-title">执行入参</div>
          <pre class="log-pre">{{ pretty(logDetail.inputParams) }}</pre>
        </div>
        <div class="detail-block">
          <div class="detail-block-title">输出结果</div>
          <pre class="log-pre">{{ pretty(logDetail.outputResult) }}</pre>
        </div>
        <div class="detail-block">
          <div class="detail-block-title">执行轨迹</div>
          <trace-tree
            :trace-info="logDetail.traceInfo"
            :input-params="logDetail.inputParams"
            :output-result="logDetail.outputResult"
          />
        </div>
      </div>
    </el-drawer>
    </div>

  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeRule, reservedCodeError } from '@/utils/reservedContentCode'
import SourceVersionFields from '@/components/common/SourceVersionFields.vue'
import { validationIds, validationSelections, packValidations } from '@/utils/sourceVersions'
import PageHelp from '@/components/common/PageHelp.vue'
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
import DetailVersionSelect from '@/components/common/DetailVersionSelect.vue'
import OperandValueDisplay from '@/components/common/OperandValueDisplay.vue'
import DesignerTestDialog from '@/components/common/DesignerTestDialog.vue'
import RuleDesignerActionBar from '@/components/rule/RuleDesignerActionBar.vue'
import { experimentTestLocation } from './experimentTestLocation'
import { hasPermission } from '@/security/permissionState'
import { getWorkspaceDraft, preflightGovernanceRequest, submitGovernanceRequest } from '@/api/governance'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { canChoosePublishTarget, saveDetailVersion, savedDetailVersion } from '@/utils/detailVersionDraft'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import workspaceTabTitleMixin from '@/mixins/workspaceTabTitleMixin'
import configurationDraftMixin from '@/mixins/configurationDraftMixin'
import { markRaw } from 'vue'
import { Plus as ElIconPlus } from '@element-plus/icons-vue'
import { listProjectDefinitions } from '@/api/definition'
import {
  getExperiment,
  compileExperiment,
  listExperimentLogs,
  saveExperiment,
} from '@/api/experiment'
import varPickerMixin from '@/mixins/varPickerMixin'
import ConditionGroupEditor from '@/components/decision/ConditionGroupEditor.vue'
import OperandPicker from '@/components/common/OperandPicker.vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import MonacoEditor from '@/components/MonacoEditor'
import GroupActionForm from './GroupActionForm.vue'
import TraceTree from '@/components/common/TraceTree.vue'
import {
  createEmptyGroup,
  createEmptyLeaf,
  walkConditionLeaves,
  requiredConditionError,
  normalizeConditionTreeOperands,
} from '@/utils/decisionConditionTree'
import {
  collectOperandReferences,
  syncOperandReference,
  validateOperand,
} from '@/utils/operand'
import { getExpressionContext } from '@/constants/expressionContexts'
import { normalizeRuleOptions } from '@/utils/ruleCallConfig'
import { loadPagedCatalog } from '@/utils/pagedCatalog'
import { normalizeProjectId, routeProjectId } from '@/utils/projectContext'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import { listAvailableFieldValidations } from '@/api/variable'

export default {
  data() {
    return {
      experimentGuideCards: [
        {
          key: 'champion',
          label: '冠军组',
          detail: '当前生产主策略，必须且只能有一个；随机分流时冠军组和挑战组比例合计必须为 100%。',
        },
        {
          key: 'challenger',
          label: '挑战组',
          detail: '用于承接新策略流量，可配置多个；建议用描述记录和冠军组的规则差异、观察指标。',
        },
        {
          key: 'test',
          label: '空跑测试',
          detail: 'TEST 组只记录试算结果，不影响生产结果；适合验证新规则输出、耗时和异常情况。',
        },
      ],
      activeTab: 'champion',
      detailVersion: null,
      workspaceDraft: null,
      productionProjectId: null,
      compiling: false,
      compileVisible: false,
      previewVisible: false,
      previewConfig: null,
      compiledGroups: [],
      publishing: false,
      submitted: false,
      refreshing: false,
      saving: false,
      contentLoaded: true,
      contextProjectId: null,
      previewCount: 1000,
      rulesForProject: [],
      ruleCatalogState: 'ready',
      ruleFieldMap: {},
      ruleVersionFields: {},
      fieldValidationOptions: [],
      inputValidationConfigMap: {},
      workspaceForm: this.emptyForm(),
      rules: {
        projectId: [
          { required: true, message: '请选择项目', trigger: 'change' },
        ],
        experimentCode: [
          reservedCodeRule,
          { required: true, message: '请输入实验编码', trigger: 'blur' },
        ],
        experimentName: [
          { required: true, message: '请输入实验名称', trigger: 'blur' },
        ],
      },
      logLoading: false,
      logs: [],
      logTotal: 0,
      logQuery: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        requestKey: '',
        traceId: '',
        stage: '',
        groupCode: '',
        success: '',
      },
      logDetailVisible: false,
      logDetail: null,
      nextUid: 1,
      rulesRequestId: 0,
      refsRequestId: 0,
      requestKeyKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
  name: 'ExperimentDetail',
  components: { PageHelp, GuidanceGroup, SourceVersionFields,
    DetailVersionSelect, OperandValueDisplay, RuleDesignerActionBar, DesignerTestDialog,
    ConditionGroupEditor,
    OperandPicker,
    ProjectResourceSelect,
    MonacoEditor,
    GroupActionForm,
    TraceTree,
  },
  mixins: [pageTabState('activeTab', ['champion', 'test', 'inputFields', 'outputFields', 'logs']), configurationDraftMixin(vm => ({ form: vm.workspaceForm, inputValidationConfigMap: vm.inputValidationConfigMap, versionChanged: vm.versionChanged })), varPickerMixin, workspaceTabTitleMixin(vm => vm.form.experimentName)],
  computed: {
    form: {
      get() { return this.detailVersion?.snapshot || this.workspaceForm },
      set(value) { this.workspaceForm = value },
    },
    versionLocked() { return !!this.detailVersion && this.detailVersion.group !== 'VERSION' && !this.detailVersion.editable },
    versionChanged() {
      return !!this.detailVersion && this.versionFingerprint() !== this.detailVersion.baseline
    },
    actionBusy() { return this.configurationBaseline === null || this.previewVisible || this.refreshing || this.saving || this.compiling || this.publishing },
    actionPermissions() {
      const action = this.form.id ? 'experiment:edit' : 'experiment:create'
      const scope = this.form.scope === 'GLOBAL' || this.form.projectId
        ? { projectId: this.form.projectId, scope: this.form.scope } : {}
      const edit = { code: action, ...scope }
      return {
        check: edit, save: edit, compile: { allOf: [action, 'rule:view'], ...scope },
        publish: { allOf: [action, 'experiment:submit', 'approval:submit'], ...scope },
        test: { allOf: [action, 'rule:view'], ...scope },
      }
    },
    actionTitles() {
      return {
        check: '检查当前实验配置', compile: '编译当前分流条件并核对执行规则', save: '保存工作区草稿',
        publish: this.submitted && !this.detailVersion ? '已提交发布审批' : '提交已保存的草稿进行发布审批',
        test: this.needsPreview ? '离线试算当前配置（可选）' : '离线测试所选版本（可选）',
      }
    },
    needsPreview() {
      if (this.detailVersion) return !this.versionLocked && (!this.detailVersion.testable || this.versionChanged)
      return !this.form.id || !!this.workspaceDraft || this.configurationHasUnsavedChanges
    },
    canCreateGlobal() { return hasPermission('experiment:create', { scope: 'GLOBAL' }) },
    editorFunctions() {
      return this.$data.projectFunctions || []
    },
    editorReferences() {
      const options = this.$options.computed?.varPickerOptions
        ? this.$options.computed.varPickerOptions.call(this)
        : []
      return options.map(item => ({
        ...item,
        refCode: item.refCode || item.varCode || item.scriptName,
        varLabel: item.varLabel || item.varLabelText || item.label,
        varType: item.varType || 'OBJECT',
        _varId: item._varId != null ? item._varId : item.id,
        _refType: item._refType || item.refType || 'VARIABLE',
      })).filter(item => item.refCode)
    },
    experimentId() {
      return this.$route.params.experimentId
    },
    isCreateMode() {
      return !this.experimentId || this.experimentId === 'new'
    },
    productionFormGroups() {
      return this.form.groups.filter(
        (g) => g.groupType === 'CHAMPION' || g.groupType === 'CHALLENGER'
      )
    },
    testFormGroups() {
      return this.form.groups.filter((g) => g.groupType === 'TEST')
    },
    previewSections() {
      const normal = this.form.routingMode
      const test = this.form.testRoutingMode
      const result = [{ label: '生产组', rows: this.previewGroups(this.productionFormGroups, normal),
        hint: normal === 'RATIO' ? '按比例分配' : this.form.routingErrorPolicy === 'PAUSE' ? '条件异常暂停订单' : '条件异常执行兜底' }]
      if (this.testFormGroups.length) result.push({ label: '测试组', rows: this.previewGroups(this.testFormGroups, test),
        hint: test === 'RATIO' ? '独立按比例分配' : Number(this.form.testExclusive) === 1 ? '互斥匹配' : '可同时命中多组' })
      return result
    },
    ratioTotal() {
      return Number(
        this.productionFormGroups
          .reduce((sum, g) => sum + Number(g.trafficRatio || 0), 0)
          .toFixed(2)
      )
    },
    testRatioTotal() {
      return Number(
        this.testFormGroups
          .reduce((sum, g) => sum + Number(g.trafficRatio || 0), 0)
          .toFixed(2)
      )
    },
    experimentInputFields() {
      const rows = []
      const seen = {}
      const push = (field) => {
        const key = [
          field.source,
          field.groupName,
          field.ruleCode,
          field.fieldName,
          field.fieldLabel,
          field.fieldType,
        ].join('|')
        if (seen[key]) return
        seen[key] = true
        rows.push(field)
      }
      collectOperandReferences(this.form.requestKeyOperand).forEach(
        (reference) => {
          push(
            this.normalizeExperimentField({
              source: '分流请求键',
              groupName: '',
              ruleCode: '',
              fieldName: reference.code || reference.path,
              fieldLabel: reference.label,
              fieldType: reference.valueType,
                refType: reference.refType,
                refId: reference.refId,
            })
          )
        }
      )
      ;(this.form.groups || []).forEach((group) => {
        if (group.conditionConfig && !this.isFallbackGroup(group)) {
          walkConditionLeaves(group.conditionConfig, (leaf) => {
            [leaf.leftOperand, leaf.rightOperand].forEach((operand) => {
              collectOperandReferences(operand).forEach((reference) => {
                push(
                  this.normalizeExperimentField({
                    source: '分流条件',
                    groupName: group.groupName || group.groupCode,
                    ruleCode: '',
                    fieldName: reference.code || reference.path,
                    fieldLabel: reference.label,
                    fieldType: reference.valueType,
                    refType: reference.refType,
                    refId: reference.refId,
                  })
                )
              })
            })
          })
        }
        this.ruleFieldsForGroup(group, 'input').forEach(push)
      })
      return rows
    },
    experimentOutputFields() {
      const rows = []
      const seen = {}
      ;(this.form.groups || []).forEach((group) => {
        this.ruleFieldsForGroup(group, 'output').forEach((field) => {
          const key = [
            field.groupName,
            field.ruleCode,
            field.fieldName,
            field.fieldLabel,
            field.fieldType,
          ].join('|')
          if (seen[key]) return
          seen[key] = true
          rows.push(field)
        })
      })
      return rows
    },
  },
  async created() {
    if (this.isCreateMode) {
      await this.initializeNewExperiment()
      return
    }
    await this.loadDetail()
    await this.loadLogs()
  },
  async activated() {
    if (this.isCreateMode && this.form.id) return this.initializeNewExperiment()
    // 从审批页切回缓存的详情时，已生效的 CREATE 草稿不能继续禁用测试。
    if (!this.submitted || this.actionBusy || this.configurationHasUnsavedChanges || this.detailVersion) return
    this.refreshing = true
    try {
      await this.loadDetail()
      this.submitted = false
    } finally { this.refreshing = false }
  },
  methods: {
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    async initializeNewExperiment() {
      this.detailVersion = null
      this.workspaceDraft = null
      this.productionProjectId = null
      this.submitted = false
      this.form = this.emptyForm()
      this.ruleVersionFields = {}
      this.inputValidationConfigMap = {}
      this.activeTab = 'champion'
      this.contextProjectId = routeProjectId(this.$route, this.$store && this.$store.state.currentProject)
      await this.applyProjectContext(this.contextProjectId)
      this.markConfigurationSaved()
    },
    async applyProjectContext(projectId) {
      const id = normalizeProjectId(projectId)
      const project = (this.projects || []).find(item => normalizeProjectId(item.id) === id)
      this.form.projectId = id
      this.form.projectCode = project ? project.projectCode || '' : ''
      await this.loadRules(id)
      await this.loadExperimentRefs(id)
    },
    emptyForm() {
      return {
        id: null,
        scope: 'PROJECT',
        projectId: null,
        projectCode: '',
        experimentCode: '',
        experimentName: '',
        description: '',
        routingMode: 'RATIO',
        routingErrorPolicy: 'PAUSE',
        testRoutingMode: 'CONDITION',
        conditionRuleCode: '',
        requestKeyPath: '',
        requestKeyOperand: null,
        inputValidationConfig: '{}',
        testExclusive: 1,
        status: 1,
        groups: [
          this.withUid(this.newGroup('CHAMPION', 'champion', '冠军组', 100)),
        ],
      }
    },
    withUid(group) {
      if (!group._uid) group['_uid'] = 'g_' + this.nextUid++
      return group
    },
    newGroup(type, code, name, ratio) {
      return {
        groupType: type,
        groupCode: code,
        groupName: name,
        ruleId: null,
        ruleCode: '',
        trafficRatio: ratio || 0,
        conditionValue: code,
        conditionExpression: '',
        conditionConfig: this.createConditionRoot(),
        invokeExternalSource: type === 'TEST' ? 0 : 1,
        status: 1,
        sortOrder: 0,
      }
    },
    createConditionRoot() {
      const root = createEmptyGroup('AND')
      root.children.push(createEmptyLeaf())
      return root
    },
    createFallbackConfig() {
      return { fallback: true }
    },
    normalizeGroupForEdit(group) {
      const copy = this.withUid({ ...group })
      if (copy.ruleId === undefined) copy.ruleId = null
      copy.conditionConfig = this.parseConditionConfig(copy.conditionConfig)
      if (!copy.conditionConfig && !copy.conditionExpression) {
        copy.conditionConfig = this.createConditionRoot()
      }
      if (
        copy.invokeExternalSource === null ||
        copy.invokeExternalSource === undefined
      ) {
        copy.invokeExternalSource = copy.groupType === 'TEST' ? 0 : 1
      }
      if (copy.trafficRatio === null || copy.trafficRatio === undefined) {
        copy.trafficRatio = 0
      }
      return copy
    },
    parseConditionConfig(config) {
      if (!config) return null
      if (typeof config === 'object')
        return normalizeConditionTreeOperands(
          JSON.parse(JSON.stringify(config))
        )
      try {
        return normalizeConditionTreeOperands(parseMetadataResponse(config))
      } catch (e) {
        return null
      }
    },
    async loadDetail() {
      const res = await getExperiment(this.experimentId)
      this.productionProjectId = res.data?.projectId
      this.workspaceDraft = res.data?.id && hasPermission('experiment:edit', res.data)
        ? (await getWorkspaceDraft('EXPERIMENT', res.data.id))?.data : null
      const snapshot = this.workspaceDraft?.draftSnapshotJson
      const data = snapshot ? parseMetadataResponse(snapshot) : res.data || {}
      this.form = this.experimentForm(data, res.data.id)
      this.inputValidationConfigMap = this.parseInputValidationConfig(data.inputValidationConfig)
      await Promise.all([this.loadRules(this.form.projectId), this.loadExperimentRefs(this.form.projectId)])
      this.markConfigurationSaved()
    },
    experimentForm(data, id) {
      return {
        ...this.emptyForm(),
        ...JSON.parse(JSON.stringify(data)),
        id,
        scope: normalizeProjectId(data.projectId) ? 'PROJECT' : 'GLOBAL',
        routingErrorPolicy: data.routingErrorPolicy || 'FALLBACK',
        requestKeyOperand: this.parseRequestKeyOperand(data.requestKeyPath),
        groups: (data.groups || []).map((g) => this.normalizeGroupForEdit(g)),
      }
    },
    selectDetailVersion(item) {
      if (this.actionBusy) return
      if (!item) {
        this.detailVersion = null
        return
      }
      if (!Array.isArray(item.snapshot.groups) || item.snapshot.groups.some(group => !group || typeof group !== 'object')) {
        this.$message.error('所选版本缺少可读取的实验分组')
        return
      }
      this.detailVersion = {
        ...item,
        snapshot: this.experimentForm(item.snapshot, this.workspaceForm.id),
        validations: this.parseInputValidationConfig(item.snapshot.inputValidationConfig),
      }
      this.detailVersion.baseline = this.versionFingerprint()
    },
    versionFingerprint() {
      return JSON.stringify([this.form, this.detailVersion.validations])
    },
    async loadRules(projectId) {
      if (this.detailVersion) return
      const requestId = ++this.rulesRequestId
      const global = this.form.scope === 'GLOBAL'
      this.rulesForProject = []
      this.ruleFieldMap = {}
      this.ruleVersionFields = {}
      this.ruleCatalogState = 'ready'
      if (!projectId && !global) return
      this.ruleCatalogState = 'loading'
      const boundIds = new Set(this.form.groups.filter(group => group.ruleId != null).map(group => String(group.ruleId)))
      // 新迁移的实验可以绑定同次导入的规则草稿，目录必须能按目标 ID 回显它。
      const filters = global ? { scope: 'GLOBAL', status: 1 } : boundIds.size ? {} : { status: 1 }
      const loadCatalog = async params => {
        const res = await loadPagedCatalog(page => listProjectDefinitions(global ? 0 : projectId, page), params)
        return Array.isArray(res.data) ? res.data : res.data.records
      }
      try {
        let rows = await loadCatalog(filters)
        if (requestId !== this.rulesRequestId) return
        if (global && [...boundIds].some(id => !rows.some(rule => String(rule.id) === id))) {
          rows = await loadCatalog({ scope: 'GLOBAL' })
          if (requestId !== this.rulesRequestId) return
        }
        const scoped = global ? rows.filter(rule => rule.scope === 'GLOBAL' && !normalizeProjectId(rule.projectId)) : rows
        this.rulesForProject = normalizeRuleOptions(scoped).map(rule => ({
          ...rule,
          disabled: (rule.status != null && Number(rule.status) !== 1)
            || ((global || rule.publishedVersion !== undefined) && !(Number(rule.publishedVersion) > 0)),
        })).filter(rule => !rule.disabled || boundIds.has(String(rule.id)))
        this.loadRuleFieldMap()
        this.syncGroupRuleCodes()
        this.ruleCatalogState = 'ready'
      } catch {
        if (requestId === this.rulesRequestId) this.ruleCatalogState = 'error'
      }
    },
    loadRuleFieldMap() {
      const map = {}
      ;(this.rulesForProject || []).forEach((rule) => {
        if (!rule.id) return
        map[rule.id] = {
          input: rule.inputFields || [],
          output: rule.outputFields || [],
        }
      })
      this.ruleFieldMap = map
    },
    syncGroupRuleCodes() {
      if (this.detailVersion) return
      (this.form.groups || []).forEach((group) => {
        if (group.ruleId == null) return
        const rule = this.rulesForProject.find(item => String(item.id) === String(group.ruleId))
        if (!rule) return
        group['ruleId'] = rule.id
        group['ruleCode'] = rule.ruleCode
      })
    },
    parseRequestKeyOperand(value) {
      if (!value) return null
      if (typeof value === 'object') return JSON.parse(JSON.stringify(value))
      try {
        return parseMetadataResponse(value)
      } catch (e) {
        return null
      }
    },
    onRequestKeyInput(operand) {
      if (this.versionLocked) return
      this.form['requestKeyOperand'] = operand || null
    },
    ruleFieldsForGroup(group, direction) {
      if (!group || group.ruleId == null) return []
      const version = group.versionMode === 'FIXED' ? (this.ruleVersionFields[group.ruleId] || []).find(item => String(item.bindingId) === String(group.versionBindingId)) : null
      const entry = group.versionMode === 'FIXED' ? { input: version?.inputFields || [], output: version?.outputFields || [] } : this.ruleFieldMap[group.ruleId] || {}
      return ((entry && entry[direction]) || []).map((field) =>
        this.normalizeExperimentField({
          source: direction === 'input' ? '执行规则' : '执行规则',
          groupName: group.groupName || group.groupCode,
          ruleCode: group.ruleCode,
          fieldName: field.scriptName || field.fieldName || field.varCode,
          fieldLabel: field.fieldLabel || field.varLabel || field.fieldName,
          fieldType: field.fieldType || field.varType,
          refType: field.refType,
          refId: field.varId,
        })
      )
    },
    onGroupVersionFields({ ruleId, versions }) { this.ruleVersionFields[ruleId] = versions || [] },
    normalizeExperimentField(field) {
      return {
        source: field.source || '-',
        groupName: field.groupName || '-',
        ruleCode: field.ruleCode || '-',
        fieldName: field.fieldName || '-',
        fieldLabel: field.fieldLabel || '-',
        fieldType: field.fieldType || '-',
        refType: field.refType || '',
        refId: field.refId == null ? null : field.refId,
      }
    },
    parseInputValidationConfig(value) {
      if (!value) return {}
      if (typeof value === 'object' && !Array.isArray(value)) return JSON.parse(JSON.stringify(value))
      try {
        const parsed = JSON.parse(value)
        return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {}
      } catch (e) {
        return {}
      }
    },
    inputValidationKey(field) {
      if (field?.refType && field?.refId != null) return `${String(field.refType).toUpperCase()}:${field.refId}`
      return `PATH:${field?.fieldName || ''}`
    },
    inputValidationIds(field) {
      const value = (this.detailVersion?.validations || this.inputValidationConfigMap)[this.inputValidationKey(field)]
      return validationIds(value)
    },
    inputValidationVersions(field) {
      return validationSelections((this.detailVersion?.validations || this.inputValidationConfigMap)[this.inputValidationKey(field)])
    },
    setInputValidationIds(field, ids, selections = this.inputValidationVersions(field)) {
      if (this.versionLocked) return
      const key = this.inputValidationKey(field)
      const values = Array.isArray(ids) ? ids : []
      const validations = this.detailVersion?.validations || this.inputValidationConfigMap
      if (values.length) validations[key] = packValidations(values, selections)
      else delete validations[key]
    },
    fieldValidationLabel(item) {
      return `${item.builtIn ? '【系统内置】' : ''}${item.validationName}（${item.validationType}）`
    },
    prepareInputValidationConfig() {
      const result = {}
      this.experimentInputFields.forEach(field => {
        const ids = this.inputValidationIds(field)
        if (ids.length) result[this.inputValidationKey(field)] = packValidations(ids, this.inputValidationVersions(field))
      })
      return result
    },
    onScopeChange() {
      this.onProjectChange(null)
    },
    onProjectSelected(project) { if (!this.detailVersion) this.form.projectCode = project?.projectCode || '' },
    onProjectChange(projectId) {
      this.form.projectId = normalizeProjectId(projectId)
      this.form.projectCode = ''
      this.form.groups.forEach((g) => {
        g.ruleId = null
        g.ruleCode = ''
        g.versionMode = 'LATEST'
        g.versionBindingId = null
      })
      this.ruleVersionFields = {}
      this.loadRules(projectId)
      this.loadExperimentRefs(projectId)
    },
    async loadExperimentRefs(projectId) {
      const requestId = ++this.refsRequestId
      if (!projectId && this.form.scope !== 'GLOBAL') {
        this.clearReferenceCatalog()
        this.fieldValidationOptions = []
        return
      }
      const refsProjectId = projectId || 0
      this.projectIdForRefs = refsProjectId
      await this.refreshProjectRefs()
      if (requestId !== this.refsRequestId) return
      const response = await listAvailableFieldValidations(refsProjectId)
      if (requestId !== this.refsRequestId) return
      this.fieldValidationOptions = response?.data || []
    },
    onRoutingModeChange(mode) {
      if (mode === 'RATIO') {
        this.removeFallbackGroups('PRODUCTION')
      }
      if (mode === 'RATIO' && this.ratioTotal === 0) {
        this.form.groups.forEach((g) => {
          if (g.groupType === 'CHAMPION') g.trafficRatio = 100
        })
      } else if (mode === 'CONDITION') {
        this.ensureFallbackGroup('PRODUCTION')
      }
    },
    onTestRoutingModeChange(mode) {
      if (mode === 'RATIO') {
        this.removeFallbackGroups('TEST')
      }
      if (
        mode === 'RATIO' &&
        this.testRatioTotal === 0 &&
        this.testFormGroups.length === 1
      ) {
        this.testFormGroups[0].trafficRatio = 100
      } else if (mode === 'CONDITION' && this.testFormGroups.length > 0) {
        this.ensureFallbackGroup('TEST')
      }
    },
    addChallenger() {
      const index = this.productionFormGroups.filter(
        (g) => !this.isFallbackGroup(g)
      ).length
      this.insertBeforeFallback(
        this.withUid(
          this.newGroup(
            'CHALLENGER',
            'challenger_' + index,
            '挑战组' + index,
            0
          )
        ),
        'PRODUCTION'
      )
    },
    addTestGroup() {
      const index =
        this.testFormGroups.filter((g) => !this.isFallbackGroup(g)).length + 1
      this.insertBeforeFallback(
        this.withUid(
          this.newGroup('TEST', 'test_' + index, '测试组' + index, 0)
        ),
        'TEST'
      )
      if (this.form.testRoutingMode === 'CONDITION')
        this.ensureFallbackGroup('TEST')
    },
    addProductionFallback() {
      if (this.productionFormGroups.some((g) => this.isFallbackGroup(g))) return
      const index = this.productionFormGroups.length
      const group = this.withUid(
        this.newGroup('CHALLENGER', 'fallback_' + index, '兜底组', 0)
      )
      group.conditionExpression = ''
      group.conditionConfig = this.createFallbackConfig()
      this.form.groups.push(group)
    },
    addTestFallback() {
      if (this.testFormGroups.some((g) => this.isFallbackGroup(g))) return
      const index = this.testFormGroups.length + 1
      const group = this.withUid(
        this.newGroup('TEST', 'test_fallback_' + index, '测试兜底组', 0)
      )
      group.conditionExpression = ''
      group.conditionConfig = this.createFallbackConfig()
      this.form.groups.push(group)
    },
    ensureFallbackGroup(scope) {
      const groups =
        scope === 'TEST' ? this.testFormGroups : this.productionFormGroups
      if (groups.some((g) => this.isFallbackGroup(g))) return
      if (scope === 'TEST') this.addTestFallback()
      else this.addProductionFallback()
    },
    insertBeforeFallback(group, scope) {
      const targetGroups =
        scope === 'TEST' ? this.testFormGroups : this.productionFormGroups
      const fallback = targetGroups.find((g) => this.isFallbackGroup(g))
      const index = fallback ? this.form.groups.indexOf(fallback) : -1
      if (index >= 0) this.form.groups.splice(index, 0, group)
      else this.form.groups.push(group)
    },
    removeGroup(row) {
      const index = this.form.groups.indexOf(row)
      if (index >= 0) this.form.groups.splice(index, 1)
    },
    removeFallbackGroups(scope) {
      const isTarget = (group) => {
        if (!this.isFallbackGroup(group)) return false
        if (scope === 'TEST') return group.groupType === 'TEST'
        return (
          group.groupType === 'CHAMPION' || group.groupType === 'CHALLENGER'
        )
      }
      this.form.groups = this.form.groups.filter((group) => !isTarget(group))
    },
    ruleName(id) {
      const rule = this.rulesForProject.find(item => String(item.id) === String(id))
      return rule?.ruleName || rule?.ruleCode || '#' + id
    },
    // 保存允许暂存尚未配齐的组。检查、编译和发布要求可执行的完整配置。
    async validateEditor(strict) {
      if (this.versionLocked || this.actionBusy) return false
      const valid = await new Promise(resolve => this.$refs.form.validate(resolve))
      if (!valid) return false
      let error = ''
      if (this.ruleCatalogState !== 'ready') error = '请等执行规则目录加载成功后再操作'
      if (!error && strict) error = this.validateGroups()
      if (!error && (strict || this.form.scope === 'GLOBAL')) {
        const available = new Set(this.rulesForProject.filter(rule => !rule.disabled).map(rule => String(rule.id)))
        const missing = this.form.groups.find(group => group.ruleId != null && !available.has(String(group.ruleId)))
        if (missing) error = '分组 ' + missing.groupCode + ' 的执行规则不可用，请重新选择已发布的规则'
      }
      if (!error && !strict) {
        for (const group of this.form.groups) {
          if (!this.isConditionModeForGroup(group) || this.isFallbackGroup(group) || !group.conditionConfig) continue
          const issue = this.conditionError(group)
          if (issue) { error = '分组 ' + group.groupCode + '：' + issue; break }
        }
      }
      if (!error && this.form.requestKeyOperand) {
        const issues = validateOperand(this.form.requestKeyOperand, { allowedKinds: this.requestKeyKinds })
        if (issues.length) error = '请求键：' + issues[0].message
      }
      if (error) this.$message.error(error)
      return !error && !this.versionLocked && !this.actionBusy
    },
    experimentPayload() {
      const data = { ...this.form, groups: this.prepareGroupsForSave() }
      delete data.scope
      if (this.form.scope === 'GLOBAL') {
        data.projectId = null
        data.projectCode = ''
      }
      data.inputValidationConfig = JSON.stringify(this.prepareInputValidationConfig())
      data.requestKeyPath = data.requestKeyOperand ? JSON.stringify(data.requestKeyOperand) : ''
      delete data.requestKeyOperand
      return data
    },
    async handleCheck() {
      if (await this.validateEditor(true)) this.$message.success('实验配置检查通过')
    },
    async handleCompile() {
      if (!await this.validateEditor(true)) return
      const fingerprint = this.configurationFingerprint
      this.compiling = true
      try {
        const { data } = await compileExperiment(this.experimentPayload())
        if (fingerprint !== this.configurationFingerprint) throw new Error('实验配置已变化，请重新编译')
        if (!Array.isArray(data) || !data.length) throw new Error('未返回分组编译结果')
        this.compiledGroups = data
        this.compileVisible = true
      } catch (error) {
        if (!error.requestErrorNotified) this.$message.error(error.message || '实验编译失败')
      } finally { this.compiling = false }
    },
    async handleSave() {
      if (!await this.validateEditor(false)) return false
      if (this.detailVersion) {
        if (!this.versionChanged) { this.$message.info('配置未修改，无需保存'); return true }
        this.saving = true
        const baseline = this.versionFingerprint()
        try {
          const choice = await this.$refs.versionSelect.chooseSave()
          if (!choice) return false
          const { data } = await saveDetailVersion('EXPERIMENT', this.form.id, this.detailVersion, this.experimentPayload(), '修改分流实验版本', choice)
          this.detailVersion = { ...savedDetailVersion(this.detailVersion, data, choice), baseline }
          if (String(data.id) === String(this.workspaceDraft?.id)) {
            this.workspaceDraft = data
            const snapshot = parseMetadataResponse(data.draftSnapshotJson)
            this.workspaceForm = this.experimentForm(snapshot, this.form.id)
            this.inputValidationConfigMap = this.parseInputValidationConfig(snapshot.inputValidationConfig)
            this.markConfigurationSaved()
          }
          this.$message.success('分流实验已保存到草稿')
          return true
        } catch (error) {
          if (!error.requestErrorNotified) this.$message.error(error.message || '实验草稿保存失败')
          return false
        } finally { this.saving = false }
      }
      if (this.skipUnchangedConfiguration(this.form.id)) return true
      this.saving = true
      const submittedFingerprint = this.configurationFingerprint
      try {
        const res = await saveExperiment(this.experimentPayload())
        this.workspaceDraft = res.data
        this.submitted = false
        await completeResourceChange(this, res)
        this.markConfigurationSaved(submittedFingerprint)
        if (!this.form.id && res.data?.resourceId) {
          this.form.id = res.data.resourceId
          await this.$router.replace('/experiment/detail/' + this.form.id)
        }
        return true
      } catch (error) {
        if (!error.requestErrorNotified) this.$message.error(error.message || '实验草稿保存失败')
        return false
      } finally { this.saving = false }
    },
    async handlePublish() {
      if ((!this.detailVersion && this.submitted) || !this.form.id || !await this.validateEditor(true)) return
      const current = () => this.detailVersion ? this.detailVersion.row : this.workspaceDraft
      const changed = () => this.detailVersion ? this.versionChanged : this.configurationHasUnsavedChanges
      const draft = current()
      if (changed() || !draft?.id || !draft.snapshotDigest || draft.status !== 'EDITING'
        || !['CREATE', 'UPDATE', 'RESTORE', 'ENABLE'].includes(draft.action)) {
        this.$message.warning('请先保存当前修改，再提交发布审批')
        return
      }
      this.publishing = true
      try {
        const { data } = await preflightGovernanceRequest(draft.id)
        if (data?.valid !== true) throw new Error(data?.errors?.map(issue => issue.message).join('；') || '实验发布前检查未通过')
        if (changed()) throw new Error('配置已变化，请保存后重新发布')
        const selectable = canChoosePublishTarget(draft, this.detailVersion)
        const choice = selectable ? await this.$refs.versionSelect.choosePublish(draft, data.warnings) : {}
        if (!choice) return
        if (!selectable) await this.$confirm('提交实验“' + this.form.experimentName + '”的已保存草稿？审批通过后才会生效。', '提交发布审批', {
          confirmButtonText: '提交审批', cancelButtonText: '取消',
        })
        if (changed() || current() !== draft) throw new Error('草稿已变化，请重新检查后发布')
        if (selectable) await submitGovernanceRequest(draft.id, choice.comment || '提交分流实验发布审批', draft.snapshotDigest, choice.options)
        else await submitGovernanceRequest(draft.id, '提交分流实验发布审批', draft.snapshotDigest)
        if (!this.detailVersion || String(this.workspaceDraft?.id) === String(draft.id)) this.submitted = true
        this.detailVersion = null
        this.$message.success('分流实验已提交发布审批')
      } catch (error) {
        if (error !== 'cancel' && error !== 'close' && !error.requestErrorNotified) this.$message.error(error.message || '提交发布审批失败')
      } finally { this.publishing = false }
    },
    async handleTest() {
      if (this.actionBusy || this.versionLocked) return
      if (this.needsPreview) {
        if (!await this.validateEditor(true)) return
        this.previewConfig = JSON.parse(JSON.stringify(this.experimentPayload()))
        this.previewVisible = true
        return
      }
      return this.$router.push(experimentTestLocation({ id: this.form.id, projectId: this.productionProjectId }, this.detailVersion?.row.id))
    },
    validateGroups() {
      for (const group of this.form.groups) {
        const error = reservedCodeError(group.groupCode)
        if (error) return error
      }
      const champions = this.productionFormGroups.filter(
        (g) => g.groupType === 'CHAMPION'
      )
      if (champions.length !== 1) return '必须且只能配置一组冠军组'
      if (this.form.routingMode === 'RATIO' && this.ratioTotal !== 100)
        return '冠军组和挑战组随机分流比例之和必须为100%'
      if (
        this.form.testRoutingMode === 'RATIO' &&
        this.testFormGroups.length > 0 &&
        this.testRatioTotal !== 100
      )
        return '测试组随机分流比例之和必须为100%'
      const missing = this.form.groups.find(
        (g) => !g.groupCode || g.ruleId == null
      )
      if (missing) return '每个实验组都必须配置组编码和执行规则'
      const duplicateCode = this.findDuplicateGroupCode()
      if (duplicateCode) return '实验组编码不能重复: ' + duplicateCode
      if (this.form.routingMode === 'CONDITION') {
        const error = this.validateConditionGroups(
          this.productionFormGroups,
          '冠军挑战'
        )
        if (error) return error
      }
      if (
        this.form.testRoutingMode === 'CONDITION' &&
        this.testFormGroups.length > 0
      ) {
        const error = this.validateConditionGroups(
          this.testFormGroups,
          '测试组'
        )
        if (error) return error
      }
      return ''
    },
    validateConditionGroups(groups, label) {
      if (!groups.some((g) => this.isFallbackGroup(g)))
        return label + '条件分流必须配置兜底动作'
      for (const group of groups) {
        if (this.isFallbackGroup(group)) continue
        const error = this.conditionError(group)
        if (error) return label + '分组 ' + group.groupCode + '：' + error
      }
      return ''
    },
    findDuplicateGroupCode() {
      const seen = new Set()
      for (const group of this.form.groups) {
        const code = group.groupCode
        if (!code) continue
        if (seen.has(code)) return code
        seen.add(code)
      }
      return ''
    },
    conditionError(group) {
      if (group.conditionConfig) return requiredConditionError(group.conditionConfig)
      return group.conditionExpression?.trim() ? '' : '非兜底规则必须配置条件'
    },
    previewGroups(groups, mode) {
      const rows = groups.map(group => ({
        name: group.groupName || group.groupCode || '未命名组',
        rule: group.ruleId ? group.ruleCode || `规则 #${group.ruleId}` : '未选择执行规则',
        condition: this.isFallbackGroup(group) ? '兜底' : '按条件匹配',
        ratio: Number(group.trafficRatio ?? 0),
      }))
      if (mode === 'CONDITION') return rows
      const count = this.previewCount
      const units = rows.map(row => Math.round(row.ratio * 100))
      if (!Number.isInteger(count) || count < 1 || units.some(value => value < 0) ||
          units.reduce((sum, n) => sum + n, 0) !== 10000) return []
      // 先向下取整，余下名额按小数部分从大到小分配。相同时保留页面顺序。
      rows.forEach((row, i) => { row.count = Math.floor(count * units[i] / 10000) })
      const left = count - rows.reduce((sum, row) => sum + row.count, 0)
      const order = units.map((value, i) => ({ i, remainder: count * value % 10000 }))
      order.sort((a, b) => b.remainder - a.remainder).slice(0, left).forEach(({ i }) => rows[i].count++)
      return rows
    },
    isFallbackGroup(group) {
      return !!(
        group &&
        group.conditionConfig &&
        group.conditionConfig.fallback === true
      )
    },
    prepareGroupsForSave() {
      return this.form.groups.map((g, i) => {
        const copy = { ...g, sortOrder: i }
        delete copy._uid
        if (this.isFallbackGroup(copy)) {
          copy.conditionExpression = ''
          copy.conditionConfig = this.isConditionModeForGroup(copy)
            ? JSON.stringify(this.createFallbackConfig())
            : ''
          return copy
        }
        if (this.isConditionModeForGroup(copy)) {
          if (copy.conditionConfig) {
            copy.conditionExpression = ''
            copy.conditionConfig = JSON.stringify(copy.conditionConfig)
          }
        } else {
          copy.conditionExpression = ''
          copy.conditionConfig = ''
        }
        return copy
      })
    },
    isConditionModeForGroup(group) {
      if (group.groupType === 'TEST')
        return this.form.testRoutingMode === 'CONDITION'
      return this.form.routingMode === 'CONDITION'
    },
    collectSelectedVarItems() {
      const result = []
      collectOperandReferences(this.form.requestKeyOperand).forEach(
        (reference) =>
          result.push({
            varCode: reference.code,
            _varId: reference.refId,
            _refType: reference.refType,
            varType: reference.valueType,
          })
      )
      ;(this.form.groups || []).forEach((group) => {
        if (!group.conditionConfig || this.isFallbackGroup(group)) return
        walkConditionLeaves(group.conditionConfig, (leaf) => {
          [leaf.leftOperand, leaf.rightOperand].forEach((operand) => {
            collectOperandReferences(operand).forEach((reference) =>
              result.push({
                varCode: reference.code,
                _varId: reference.refId,
                _refType: reference.refType,
                varType: reference.valueType,
              })
            )
          })
        })
      })
      return result
    },
    _syncModelVarRefs() {
      if (this.detailVersion) return
      let changed = false
      const requestKey = syncOperandReference(
        this.form.requestKeyOperand,
        this.varPickerOptions
      )
      if (requestKey.changed) {
        this.form['requestKeyOperand'] = requestKey.operand
        changed = true
      }
      const sync = (leaf, field) => {
        const result = syncOperandReference(leaf[field], this.varPickerOptions)
        if (!result.changed) return
        leaf[field] = result.operand
        changed = true
      }
      ;(this.form.groups || []).forEach((group) => {
        if (!group.conditionConfig || this.isFallbackGroup(group)) return
        walkConditionLeaves(group.conditionConfig, (leaf) => {
          sync(leaf, 'leftOperand')
          sync(leaf, 'rightOperand')
        })
      })
      if (changed) this.$forceUpdate()
    },
    async loadLogs() {
      if (!this.form.id) {
        this.logs = []
        this.logTotal = 0
        return
      }
      this.logLoading = true
      try {
        const params = this.cleanParams({
          ...this.logQuery,
          experimentId: this.form.id,
        })
        const res = await listExperimentLogs(params)
        this.logs = (res.data && res.data.records) || []
        this.logTotal = (res.data && res.data.total) || 0
      } finally {
        this.logLoading = false
      }
    },
    handleLogQuery() {
      this.logQuery.pageNum = 1
      this.loadLogs()
    },
    resetLogQuery() {
      this.logQuery = {
        pageNum: 1,
        pageSize: this.logQuery.pageSize,
        requestKey: '',
        traceId: '',
        stage: '',
        groupCode: '',
        success: '',
      }
      this.loadLogs()
    },
    openLogDetail(row) {
      this.logDetail = row
      this.logDetailVisible = true
    },
    groupTypeLabel(type) {
      return (
        { CHAMPION: '冠军组', CHALLENGER: '挑战组', TEST: '测试组' }[type] ||
        type ||
        '-'
      )
    },
    formatTime(time) {
      if (!time) return '-'
      const d = new Date(time)
      if (Number.isNaN(d.getTime())) return time
      const pad = (n) => String(n).padStart(2, '0')
      return (
        d.getFullYear() +
        '-' +
        pad(d.getMonth() + 1) +
        '-' +
        pad(d.getDate()) +
        ' ' +
        pad(d.getHours()) +
        ':' +
        pad(d.getMinutes()) +
        ':' +
        pad(d.getSeconds())
      )
    },
    pretty(value) {
      if (value == null || value === '') return '-'
      try {
        return JSON.stringify(JSON.parse(value), null, 2)
      } catch (e) {
        return String(value)
      }
    },
    cleanParams(params) {
      Object.keys(params).forEach((k) => {
        if (params[k] === '' || params[k] === null || params[k] === undefined)
          delete params[k]
      })
      return params
    },
  },
}
</script>

<style lang="scss" scoped>
.traffic-preview {
  padding: 10px 14px;
  margin-bottom: 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.8;
  overflow-wrap: anywhere;
  summary { cursor: pointer; color: var(--el-color-primary); }
  label, strong { display: block; margin-top: 10px; }
  p { margin: 6px 0; color: var(--tianshu-text-secondary); }
  .traffic-row { display: flex; justify-content: space-between; gap: 4px 12px; flex-wrap: wrap; }
}
.experiment-release-map { display: flex; align-items: center; justify-content: space-between; gap: 16px; margin-bottom: 12px; padding: 12px 14px; background: var(--tianshu-bg-surface); border: 1px solid var(--tianshu-border-subtle); border-radius: 6px; }
.experiment-release-map > div:first-child { display: grid; gap: 4px; }
.experiment-release-map strong { color: var(--tianshu-text-primary); }
.experiment-release-map small { color: var(--tianshu-text-secondary); }
.experiment-release-map__stats { display: flex; gap: 16px; color: var(--tianshu-text-secondary); font-size: 12px; }
.experiment-release-map__stats b { color: var(--el-color-primary); font-size: 15px; }
@media (max-width: 900px) { .experiment-release-map { align-items: flex-start; flex-direction: column; } .experiment-release-map__stats { flex-wrap: wrap; } }
.experiment-detail-page {
  .detail-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 14px;
  }

  .uiue-detail-header__title { min-width: min(100%, 260px); }
  .detail-heading { display: flex; align-items: center; gap: 8px; }

  .detail-title {
    font-size: 20px;
    font-weight: 700;
    color: var(--tianshu-text-primary);
  }

  .detail-meta {
    overflow-wrap: anywhere;
    color: var(--tianshu-text-tertiary);
    font-size: 13px;
    margin-top: 4px;
  }

  .detail-actions,
  .table-actions,
  .test-mode {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .base-form,
  .detail-tabs {
    background: var(--tianshu-bg-surface);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    padding: 14px;
    margin-bottom: 12px;
  }

  .request-key-help {
    margin-top: 4px;
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
    line-height: 1.45;
  }

  .tab-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 12px;
  }

  .tab-toolbar > div:first-child {
    flex: 1 1 260px;
    min-width: 0;
  }

  .test-mode {
    flex: 0 0 auto;
    flex-wrap: wrap;
    max-width: 100%;

    :deep(.el-radio-group),
    :deep(.el-switch) {
      flex-shrink: 0;
    }

    :deep(.el-radio-group) { flex-wrap: nowrap; }
  }

  .tab-title {
    color: var(--tianshu-text-primary);
    font-weight: 700;
  }

  .tab-subtitle {
    margin-top: 3px;
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
  }

  .ratio-config-panel {
    container: ratio-panel / inline-size;
    margin-top: 12px;
    border: 1px solid var(--tianshu-info-border);
    border-radius: 4px;
    background: var(--tianshu-info-bg);
    padding: 12px;
  }

  .ratio-config-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 10px;
  }

  .ratio-config-title {
    color: var(--tianshu-text-primary);
    font-size: 13px;
    font-weight: 700;
  }

  .ratio-config-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(100%, 300px), 1fr));
    gap: 10px;
  }

  .ratio-config-item {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(80px, 122px);
    min-width: 0;
    align-items: center;
    gap: 10px;
    padding: 8px 10px;
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    background: var(--tianshu-bg-surface);
  }

  .base-form :deep(.el-row) {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
    row-gap: 8px;
  }

  .base-form :deep(.el-row > [class*='el-col-']) {
    min-width: 0;
    width: 100%;
    max-width: none;
  }

  @media (max-width: 1600px) {
    .base-form :deep(.el-row) { row-gap: 4px; }
  }

  // 六项无法同排时保持两行对齐，避免把状态开关单独挤到下一行。
  @container configuration-form (900px <= width < 1800px) {
    .base-form :deep(.el-row) { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  }
  @container configuration-form (width < 300px) {
    .base-form :deep(.el-row) { grid-template-columns: minmax(0, 1fr); }
  }

  @container ratio-panel (max-width: 260px) {
    .ratio-config-item { grid-template-columns: minmax(0, 1fr); }
    .ratio-config-head, .ratio-group-meta { flex-wrap: wrap; }
  }

  .ratio-group-meta {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
  }

  .ratio-group-name {
    color: var(--tianshu-text-secondary);
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .ratio-group-code {
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .ratio-input {
    width: 100%;
    min-width: 0;
    max-width: 100%;
  }

  .ratio-input :deep(.el-input__inner) {
    color: var(--tianshu-text-primary);
    font-weight: 600;
    text-align: center;
  }

  .ratio-list {
    display: flex;
    flex-direction: column;
    gap: 12px;
    margin-top: 12px;
  }

  .action-card,
  .route-condition,
  .route-action {
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    padding: 12px;
    background: var(--tianshu-bg-surface);
  }

  .condition-route-list {
    display: flex;
    flex-direction: column;
    gap: 12px;
    margin-top: 12px;
  }

  .route-row {
    display: grid;
    grid-template-columns: minmax(0, 1.4fr) minmax(320px, 0.8fr);
    gap: 12px;
    align-items: start;
  }

  .route-panel-title,
  .field-label,
  .detail-block-title {
    color: var(--tianshu-text-primary);
    font-weight: 700;
    font-size: 12px;
    margin-bottom: 6px;
  }

  .fallback-cell {
    min-height: 40px;
    display: flex;
    align-items: center;
    padding: 0 10px;
    color: var(--tianshu-text-secondary);
    background: var(--tianshu-bg-soft);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
  }

  .table-actions {
    margin-top: 12px;
  }

  :deep(.group-action-form .action-row) {
    margin-top: 8px;
  }

  :deep(.group-action-form .action-footer) {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 8px;
    margin-top: 10px;
  }

  :deep(.group-action-form .btn-delete) {
    color: var(--tianshu-danger-text);
    margin-left: auto;
  }

  :deep(.route-condition .cg) {
    padding: 8px;
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    background: var(--tianshu-bg-surface);
  }

  .log-filter {
    margin-bottom: 10px;
  }

  .field-tab-summary {
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
    margin-bottom: 10px;
  }

  .log-pager {
    margin-top: 12px;
    text-align: right;
  }

  .log-detail {
    padding: 16px;
  }

  .detail-block {
    margin-top: 12px;
  }

  .log-pre {
    margin: 0;
    padding: 10px;
    max-height: 260px;
    overflow: auto;
    background: var(--tianshu-bg-soft);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    font-size: 12px;
    line-height: 1.5;
    font-family: Menlo, Monaco, Consolas, monospace;
  }

  .version-compare {
    margin-top: 10px;
    display: flex;
    align-items: center;
    gap: 10px;
  }

  .version-compare-title {
    font-weight: 600;
    color: var(--tianshu-text-primary);
  }

  .version-preview {
    margin-top: 10px;
    padding: 10px;
    max-height: 320px;
    overflow: auto;
    background: var(--tianshu-bg-soft);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    font-size: 12px;
    line-height: 1.5;
    font-family: Menlo, Monaco, Consolas, monospace;
  }
}
@media (max-width: 1100px) {
  .experiment-detail-page {
    .route-row {
      grid-template-columns: 1fr;
    }
  }
}
</style>
