<template>
  <div class="uiue-list-page rule-test-page" :class="{ 'management-list-page': activeTestTab === 'cases' }">
    <page-help v-if="activeTestTab === 'test'" tabs :inert="restoringRun">
      <guidance-group
        guide-id="rule-test.steps"
        label="规则测试步骤"
        data-testid="rule-test-layers"
        :items="[
          { key: 'scope', label: '选择范围和规则', detail: '确定项目与规则版本' },
          { key: 'input', label: '准备输入样例', detail: '加载字段或手工填写参数' },
          { key: 'trace', label: '执行并查看追踪', detail: '核对结果、耗时和命中路径' },
        ]"
      />
    </page-help>
    <el-tabs v-model="activeTestTab" class="test-page-tabs" :class="{ 'management-table-region': activeTestTab === 'cases' }" aria-label="规则测试工作区" @tab-change="onWorkspaceTabChange">
      <el-tab-pane label="单笔测试" name="test" :aria-owns="activeTestTab === 'test' ? 'rule-test-workspace' : undefined" />
      <el-tab-pane label="批量测试" name="batch" :aria-owns="activeTestTab === 'batch' ? 'rule-test-workspace' : undefined" />
      <section v-show="activeTestTab !== 'cases'" id="rule-test-workspace" class="test-workspace" :inert="restoringRun">
    <div class="run-heading">
      <el-radio-group :model-value="runMode" size="small" aria-label="执行模式" @change="changeRunMode">
        <el-radio-button value="OFFLINE">离线测试</el-radio-button>
        <el-radio-button value="PRODUCTION">生产调用</el-radio-button>
      </el-radio-group>
      <span v-if="isProduction" class="production-note">真实调用、写入、留痕并按配置计费。{{ isBatchRun ? '整批' : '单笔' }}审批仅可执行一次，修改输入须重新申请。中断后可在测试记录中按追踪号恢复。</span>
      <span v-else>使用本次输入和进件时间，缺失的模型输出可在本地补算，其余缺失来源按空值处理。不调用生产服务，不计费。</span>
      <el-button size="small" @click="recordsVisible = true">测试记录</el-button>
    </div>
    <execution-impact-panel v-if="isProduction && selectedRuleId" :key="runContext" :runtime-nodes="testRuntimeNodes" :model="definitionModel" :model-type="inputExecutionIdentity?.modelType || selectedRule?.modelType || ''" :loaded="!!inputExecutionIdentity && !!definitionModel" />
    <div class="test-layout">
      <!-- 左侧：选择规则 + 参数输入 -->
      <div class="test-left">
        <div class="uiue-card">
          <div class="uiue-card-title">{{ isExperiment ? '选择分流实验' : '选择规则' }}</div>
          <el-form size="small" label-width="80px">
            <el-form-item label="测试目标">
              <el-radio-group :model-value="targetType" aria-label="测试目标" @change="changeTargetType">
                <el-radio-button value="RULE">规则</el-radio-button>
                <el-radio-button value="EXPERIMENT">分流实验</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="筛选范围">
              <el-radio-group
                v-model="ruleScope"
                size="small"
                style="width: 100%"
                @change="onScopeChange"
              >
                <el-radio-button value="ALL">全部</el-radio-button>
                <el-radio-button value="PROJECT">项目级</el-radio-button>
                <el-radio-button v-if="!isExperiment" value="GLOBAL">全局</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="项目" v-if="ruleScope === 'PROJECT'">
              <project-resource-select
                v-model="selectedProjectId"
                placeholder="请选择项目"
                clearable
                :loading="projectsLoading"
                :disabled="!!contextProjectId"
                style="width: 100%"
                @change="onProjectChange"
               :projects="projects" />
            </el-form-item>
            <el-form-item :label="isExperiment ? '分流实验' : '规则'">
              <remote-filter-select
                :key="`${targetType}:${ruleScope}:${selectedProjectId}:${contextProjectId}`"
                v-model:value="selectedRuleId"
                :fetch-options="fetchRuleChoicePage"
                :selected-option="selectedRule ? { ...selectedRule, displayName: ruleOptionLabel(selectedRule) } : null"
                option-value-key="id"
                option-label-key="displayName"
                :placeholder="
                  ruleScope === 'PROJECT' && !selectedProjectId
                    ? '请先选择项目'
                    : isExperiment ? '请选择分流实验' : '请选择规则'
                "
                :disabled="ruleScope === 'PROJECT' && !selectedProjectId"
                :loading="ruleListLoading"
                style="width: 100%"
                @change="onRuleChange"
              />
            </el-form-item>
            <el-form-item v-if="selectedRuleId" label="版本来源">
              <resource-version-select v-if="isExperiment" v-model="experimentVersion" resource-type="EXPERIMENT"
                :resource-id="selectedRuleId" @change="onTestSourceChange" />
              <el-select v-else v-model="selectedTestSourceValue" :loading="testSourcesLoading" :disabled="testSourcesLoading" style="width: 100%" data-testid="rule-test-source" @change="onTestSourceChange">
                <el-option v-for="item in visibleTestSources" :key="item.value" :label="item.label" :value="item.value" :disabled="item.replayOnly" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="!isExperiment && !isBatchRun && (testCases.length || loadedTestCase || testCasesError)" label="固定用例">
              <el-select :model-value="loadedTestCase?.id" filterable clearable aria-label="固定用例"
                placeholder="选择用例，载入输入和预期" :loading="testCasesLoading"
                :disabled="!testContextReady || testCaseLoading || testCaseSaving || executing || generatingMock"
                @change="selectFixedCase">
                <el-option v-for="item in testCases" :key="item.id" :value="item.id"
                  :label="item.scenarioName + (String(item.status) === '0' ? '（停用）' : '')" />
              </el-select>
              <div class="case-binding-note">
                <template v-if="testCasesError">{{ testCasesError }} <el-button link type="primary" @click="loadTestCases">重试</el-button></template>
                <template v-else-if="loadedTestCase">
                  {{ caseBindingLabel }}。清除选择会保留输入和预期。
                </template>
                <template v-else>载入后使用离线测试，按所选版本执行。</template>
              </div>
            </el-form-item>
          </el-form>
          <div v-if="isExperiment && selectedRule" class="execution-identity">
            <strong>分流上下文 · {{ selectedRule.experimentName }}</strong>
            <span v-if="isProduction">生产组及测试组按审批版本执行，以系统生成的追踪号和进件时间为准。</span>
            <span v-else>填写进件时间和追踪号。随机分流可指定 0 至 100 之间的随机值，不含 100，最多两位小数。</span>
          </div>
          <el-alert v-if="testSourcesError" :title="testSourcesError" type="error" :closable="false" show-icon>
            <el-button link @click="reloadTestSources">重新加载测试版本</el-button>
          </el-alert>
          <dismissible-guidance v-else-if="selectedExecutionSource" :key="selectedRuleId + '/' + selectedTestSourceValue" label="测试版本说明">
            {{ executionSourceLabel(selectedExecutionSource, selectedTestSourceLabel || inputExecutionIdentity) }}
          </dismissible-guidance>
          <div
            v-if="ruleScope === 'PROJECT' && projectsError"
            class="test-setup-state is-error"
          >
            <div>
              <strong>项目列表加载失败</strong>
              <span>{{ projectsError }}</span>
            </div>
            <el-button link size="small" @click="loadProjects">重试</el-button>
          </div>
          <div v-if="ruleListError" class="test-setup-state is-error">
            <div>
              <strong>{{ isExperiment ? '分流实验' : '规则' }}列表加载失败</strong>
              <span>{{ ruleListError }}</span>
            </div>
            <el-button link size="small" @click="retryRuleOptions"
              >重试</el-button
            >
          </div>
          <div
            v-else-if="
              !ruleListLoading &&
              ((ruleScope !== 'PROJECT' || selectedProjectId) &&
                rules.length === 0)
            "
            class="test-setup-state is-empty"
          >
            <div>
              <strong>当前范围没有可测试{{ isExperiment ? '分流实验' : '规则' }}</strong>
              <span v-if="!isExperiment">请先创建规则，或确认全局规则已绑定到当前项目。</span>
            </div>
            <el-button link size="small" @click="retryRuleOptions"
              >重新检查</el-button
            >
          </div>
          <details v-if="selectedRule && !isExperiment" class="rule-info">
            <summary>规则与版本详情</summary>
            <el-descriptions :column="2" size="small" border>
              <el-descriptions-item label="规则编码">{{
                selectedRule.ruleCode
              }}</el-descriptions-item>
              <el-descriptions-item label="模型类型">
                <el-tag size="small">{{ mtl(selectedRule.modelType) }}</el-tag>
              </el-descriptions-item>
              <el-descriptions-item label="测试版本"
                >{{ selectedTestSourceLabel || '尚未选择' }}</el-descriptions-item
              >
              <el-descriptions-item label="规则上线状态">
                <el-tag
                  :type="
                    { 0: 'info', 1: 'success', 2: 'warning' }[
                      selectedRule.status
                    ]
                  "
                  size="small"
                >
                  {{ ['未发布', '已发布', '已下线'][selectedRule.status] }}
                </el-tag>
              </el-descriptions-item>
            </el-descriptions>
          </details>
          <ul v-if="contextWarnings.length" class="context-load-warnings">
            <li v-for="warning in contextWarnings" :key="warning">
              {{ warning }}
            </li>
          </ul>
        </div>

        <div
          v-if="!isBatchRun"
          class="uiue-card input-parameters-card"
          style="margin-top: 12px"
          :inert="testCaseLoading || generatingMock"
        >
          <div class="uiue-card-title input-parameters-title">
            <span>输入参数</span>
            <div class="input-actions">
              <el-button size="small" :loading="inputLoadState === 'LOADING'" :disabled="!selectedRule || generatingMock || testSourcesLoading" @click="loadVariables">重新加载字段</el-button>
              <el-button v-if="!isExperiment" size="small" :loading="generatingMock" :disabled="!testContextReady || !selectedExecutionSource || inputLoadState !== 'READY' || executing || batchExecuting" @click="generateMock">加载MOCK数据</el-button>
            </div>
          </div>
          <div class="input-mode-toolbar">
            <el-radio-group :model-value="inputMode" size="small" aria-label="输入方式" @update:model-value="switchInputMode">
              <el-radio-button value="form">表单填写</el-radio-button>
              <el-radio-button value="json">JSON 编辑</el-radio-button>
            </el-radio-group>
            <div class="input-actions">
              <el-button v-if="!isProduction" link size="small" :disabled="!testContextReady || executing" @click="sampleDialog = true">选择历史</el-button>
              <el-button v-if="!isExperiment" link size="small" :loading="testCasesLoading" :disabled="!testContextReady || executing" @click="loadRequestSample">载入样例</el-button>
              <el-button v-if="inputMode === 'form' && !isProduction" link size="small" @click="addParam"><el-icon><el-icon-plus /></el-icon> 添加参数</el-button>
            </div>
          </div>
          <dismissible-guidance
            v-if="selectedRule && inputLoadState !== 'IDLE'"
            :key="inputLoadRequestId + '/' + inputLoadState"
            class="input-load-state"
            :class="'is-' + inputLoadState.toLowerCase()"
            label="输入状态提示"
            :heading="inputLoadStateTitle"
          >
            {{ inputLoadStateDescription }}
          </dismissible-guidance>
          <ul v-if="inputLoadWarnings.length" class="input-load-warnings">
            <li v-for="warning in inputLoadWarnings" :key="warning">
              {{ warning }}
            </li>
          </ul>
          <div v-if="inputLoadState === 'LOADING' && !params.length && inputMode === 'form'" class="input-panel-loading" role="status" aria-label="正在读取输入字段">
            <el-icon-loading size="48px" />
          </div>
          <div v-else-if="inputMode === 'json'" class="input-json-editor" data-testid="rule-test-input-json">
            <code-input :key="inputEditorKey" v-model="paramsJson" label="单笔输入 JSON" :height="300" />
            <div v-if="inputJsonError" class="input-json-error" role="alert">{{ inputJsonError }}</div>
          </div>
          <div
            v-else-if="params.length === 0 && (selectedRule ? inputLoadState === 'EMPTY' : inputLoadState === 'IDLE')"
            style="color: var(--tianshu-text-tertiary); padding: 12px 0; text-align: center"
          >
            {{
              isProduction
                ? selectedRule ? '当前版本无业务入参，提交审批后方可执行。' : '请选择测试目标和版本。'
                : selectedRule ? '该规则暂无结构化输入，可直接执行或手动添加参数' : '请选择规则后加载字段，或手动添加参数'
            }}
          </div>
          <el-form v-else size="small" label-width="0">
            <div v-for="(p, idx) in params" :key="idx" class="param-row" :class="{ 'complex-row': complexType(p.type) && !p.options?.length }">
              <el-input
                v-model="p.key"
                placeholder="参数名"
                class="param-key"
                :disabled="p.fromVar"
              />
              <span class="param-label" v-if="p.label">({{ p.label }})</span>
              <template v-if="p.options?.length">
                <el-select v-model="p.value" class="param-value" placeholder="选择枚举值" clearable filterable>
                  <el-option v-for="opt in p.options" :key="String(opt.optionValue)"
                    :label="opt.optionLabel" :value="opt.optionValue" />
                </el-select>
              </template>
              <template v-else-if="p.type === 'BOOLEAN' || p.type === 'BOOL'">
                <el-select
                  v-model="p.value"
                  class="param-value"
                  clearable placeholder="选择"
                >
                  <el-option label="true" :value="true" />
                  <el-option label="false" :value="false" />
                </el-select>
              </template>
              <el-date-picker v-else-if="p.type === 'DATE'" type="date" value-format="YYYY-MM-DD"
                v-model="p.value" class="param-value" />
              <div v-else-if="complexType(p.type)" class="param-value">
                <code-input :key="inputEditorKey + '/' + p.key" v-model="p.value" :height="116" :label="(p.key || '参数 ' + (idx + 1)) + ' JSON'"
                  :placeholder="['MAP', 'OBJECT'].includes(p.type) ? '填写 JSON 对象' : '填写 JSON 数组'" />
                <span v-if="complexFieldError(p)" class="input-json-error" role="alert">{{ complexFieldError(p) }}</span>
              </div>
              <template v-else>
                <el-input
                  v-model="p.value"
                  :placeholder="p.sourceType === 'MODEL' && p.value === undefined ? '未提供，可离线补算' : p.example || (p.fromVar && !isProduction ? '空值' : '参数值')"
                  class="param-value"
                />
              </template>
              <el-button
                link
                size="small"
                v-if="p.refType !== 'SYSTEM'"
                class="btn-delete"
                :aria-label="'删除参数 ' + (p.key || idx + 1)"
                @click="params.splice(idx, 1)"
              >
                <el-icon><el-icon-delete /></el-icon>
              </el-button>
            </div>
          </el-form>
        </div>

        <div v-if="selectedRule && !isExperiment && !isBatchRun" class="uiue-card">
          <expected-output-editor
            ref="expectationEditor"
            v-model="expectationJson"
            v-model:snapshot-json="expectedSnapshotJson"
            :outputs="testOutputFields"
            :actual-response-json="lastRawResponseJson"
          />
        </div>

        <div v-if="isBatchRun" class="uiue-card">
          <div class="uiue-card-title">准备批量数据</div>
          <p v-if="!selectedRuleId" class="fixed-case-empty">请先选择目标和版本，再下载对应模板。</p>
          <template v-else>
            <el-alert v-if="inputLoadState === 'ERROR'" :title="inputLoadStateDescription" type="error" :closable="false">
              <el-button link @click="loadVariables">重新加载字段</el-button>
            </el-alert>
            <template v-else-if="testContextReady">
              <p class="fixed-case-empty">按模板第 4 行起填写，每批最多 500 笔，文件不超过 10 MiB。{{ isProduction ? '只填业务入参，追踪号和进件时间由系统生成。' : '追踪号须在本批内唯一。' }}</p>
              <div class="input-actions">
                <el-button size="small" @click="$refs.batchInput.download(false)">下载模板</el-button>
                <el-button size="small" type="primary" plain @click="$refs.batchInput.chooseFile()">上传文件</el-button>
                <el-button v-if="!isProduction" size="small" @click="sampleDialog = true">选择历史</el-button>
              </div>
              <details class="rule-info">
                <summary>{{ runFields.length }} 个输入字段 · {{ testOutputFields.length }} 个输出字段</summary>
                <div v-for="field in runFields" :key="field.scriptName" class="run-field">{{ field.scriptName }} · {{ field.label }} · {{ field.valueType }}</div>
              </details>
              <ul v-if="inputLoadWarnings.length" class="input-load-warnings"><li v-for="warning in inputLoadWarnings" :key="warning">{{ warning }}</li></ul>
            </template>
            <span v-else>正在加载输入字段…</span>
          </template>
        </div>
        <div v-if="runRecord?.id" class="run-status" role="status">
          <el-tag size="small" :type="runStatusType(runDisplayStatus)">{{ runStatusLabel(runDisplayStatus) }}</el-tag>
          <span>{{ runRecord.id }}</span>
          <el-button v-if="['PENDING', 'APPROVED', 'RUNNING', 'UNKNOWN', 'INTERRUPTED'].includes(runRecord.status)" size="small" link type="primary"
            :loading="runBusy === 'refresh'" @click="refreshRun">刷新状态</el-button>
          <el-button v-if="isBatchRun && runRecord.status === 'RUNNING'" size="small" link type="danger" @click="stopRun">停止后续</el-button>
          <span v-if="runRecord.hasUnknown">存在受理状态未知的订单，请在测试记录中按 trace_id 核实回执，勿重复提交。</span>
          <span v-else-if="isProduction && ['INTERRUPTED', 'UNKNOWN'].includes(runRecord.status)">请在测试记录中核对原订单状态，按 trace_id 恢复可继续的订单。</span>
          <span v-if="runRecord.comment">审批意见 · {{ runRecord.comment }}</span>
          <span v-if="runRecord.error">{{ runRecord.error }}</span>
        </div>
        <el-alert v-if="runError" type="error" :title="runError" :closable="false" show-icon />
        <div class="test-actions">
          <label class="test-timeout-label">请求超时
            <el-input-number
              v-model="requestTimeoutMs"
              :min="1000"
              :max="1800000"
              :step="1000"
              size="small"
              class="test-timeout-input"
            />
            <span class="test-timeout-unit">毫秒</span>
          </label>
          <el-button v-if="!isBatchRun && acceptanceExamples" size="small" :disabled="!testContextReady || executing || batchExecuting || testCaseLoading" @click="exampleIndex = 0; examplesVisible = true">业务验收样例</el-button>
          <el-button v-if="isProduction" type="warning" plain :disabled="!canSubmitRun" :loading="runBusy === 'submit'" @click="submitRun">提交审批</el-button>
          <el-button
            type="primary"
            :loading="executing"
            :disabled="!canExecuteRun"
            @click="handleExecute"
          >
            <el-icon><el-icon-video-play /></el-icon> 执行测试
          </el-button>
          <el-button link :disabled="testCaseLoading || executing || runBusy === 'row'" @click="isBatchRun ? setRunRows({ rows: [] }) : handleClear()">清空输入</el-button>
        </div>
      </div>

      <!-- 右侧：执行结果 -->
      <div class="test-right">
        <batch-test-input v-if="isBatchRun" ref="batchInput" :key="runContext" :target="runTarget"
          :blank-row="blankRunRow" :file-digest="runFileDigest" @uploading="onRunUpload"
          :fields="runFields" :rows="runRows" :record="runRecord" :ready="testContextReady && !runBusy && !executing"
          :change-row="changeBatchRow" :var-map="varMap" :function-name-map="functionNameMap"
          @replace="setRunRows" />
        <div v-else class="uiue-card test-result-card">
          <div class="uiue-card-title">执行结果</div>
          <div v-if="!result && !executing" class="result-empty">
            <el-icon
              style="font-size: 48px; color: var(--tianshu-text-disabled)"
              ><el-icon-video-play
            /></el-icon>
            <p style="color: var(--tianshu-text-tertiary); margin-top: 12px">
              点击「执行测试」查看结果
            </p>
          </div>
          <div
            v-else-if="executing"
            class="result-loading" role="status" aria-label="规则执行中"
          >
            <el-icon style="font-size: 52px"
              ><el-icon-loading
            /></el-icon>

          </div>
          <div v-else class="test-result-content">
            <el-alert
              :title="resultThrottled ? executionStatusLabel(result.executionStatus) : result.success ? '执行成功' : '执行失败'"
              :type="resultThrottled ? 'warning' : result.success ? 'success' : 'error'"
              :closable="false"
              show-icon
              style="margin-bottom: 16px"
            >
              <span v-if="resultThrottled">{{ executionStatusHint(result.executionStatus) }} </span>
              <span>耗时 {{ result.executeTimeMs }} ms</span>
              <span v-if="result.traceId"> · 追踪号 {{ result.traceId }}</span>
            </el-alert>

            <experiment-run-result v-if="isExperiment && runRecord?.experimentResult" :test-result="runRecord.experimentResult" />
            <div v-if="!isExperiment" class="test-validation-result" data-testid="test-validation-result">
              <el-tag :type="validationStale ? 'info' : validationTagType(testValidation.status)">{{ validationStale ? '待重新校验' : validationLabel(testValidation.status) }}</el-tag>
              <p v-if="testValidation.status === 'FAILED' && !validationStale && (exampleHint || loadedTestCase?.description)">{{ exampleHint ? '排查位置' : '用例说明' }} · {{ exampleHint || loadedTestCase.description }}</p>
              <route-button v-if="testValidation.status === 'FAILED' && !validationStale && testedDesigner" link type="primary" :to="testedDesigner">查看本次测试的设计版本</route-button>
              <span>{{ validationStale ? '输入或预期已修改，请重新执行后查看校验结果' : testValidation.message }}</span>
              <template v-if="!validationStale">
                <div v-for="(check, index) in testValidation.checks || []" :key="index">{{ check.label }}：{{ check.message }}<span v-if="check.status === 'FAILED'">；预期 {{ check.expectedJson }}，实际 {{ check.actualMissing ? '字段不存在' : check.actualJson }}</span></div>
                <div v-for="(diff, index) in testValidation.diffs || []" :key="index"><code>{{ diff.path }}</code>：{{ diff.expectedMissing ? '字段不存在' : diff.expectedJson }} → {{ diff.actualMissing ? '字段不存在' : diff.actualJson }}</div>
              </template>
            </div>

            <div v-if="result.errorMessage" style="margin-bottom: 16px">
              <div class="result-section-title" :class="resultThrottled ? 'is-throttled' : 'is-error'">{{ resultThrottled ? '容量提示' : '错误信息' }}</div>
              <pre class="result-pre" :class="resultThrottled ? 'is-throttled' : 'is-error'">{{ result.errorMessage }}</pre>
              <rule-validation-report v-if="result.executionIssues?.length" :report="{ scope: 'EXECUTION', valid: false, errors: result.executionIssues, warnings: [] }" />
              <details v-if="result.executionErrorDetail"><summary>技术详情</summary><pre class="result-pre">{{ result.executionErrorDetail }}</pre></details>
            </div>

            <div style="margin-bottom: 16px">
              <div class="result-section-title">返回结果</div>
              <pre class="result-pre">{{ exactOutputDisplay }}</pre>
            </div>

            <div
              v-if="result.traces && result.traces.length > 0"
              class="trace-section"
            >
              <div class="trace-filter-bar">
                <span>追踪树筛选</span>
                <el-select
                  popper-class="filter-select-options"
                  v-model="traceStatusFilter"
                  size="small"
                  style="width: 110px"
                >
                  <el-option label="全部状态" value="ALL" />
                  <el-option label="成功" value="SUCCESS" />
                  <el-option label="失败" value="FAILED" />
                  <el-option :label="executionStatusLabel('THROTTLED')" :title="executionStatusLabel('THROTTLED')" value="THROTTLED" />
                  <el-option label="命中" value="HIT" />
                  <el-option label="未命中" value="MISS" />
                </el-select>
                <el-input
                  v-model="traceKeyword"
                  size="small"
                  clearable
                  placeholder="规则、节点、表达式关键字"
                  style="width: 220px"
                />
              </div>
              <el-tabs v-model="traceTab" class="trace-tabs">
                <el-tab-pane
                  label="执行追踪（JSON）"
                  name="json"
                  class="trace-pane trace-json-pane"
                >
                  <el-collapse>
                    <el-collapse-item
                      v-for="(trace, idx) in result.traces"
                      :key="idx"
                      :title="'步骤 ' + (idx + 1)"
                    >
                      <preview-code-editor :value="formatJson(trace)" :label="'步骤 ' + (idx + 1) + ' 追踪 JSON'" />
                    </el-collapse-item>
                  </el-collapse>
                </el-tab-pane>
                <el-tab-pane
                  label="表达式追踪树"
                  name="tree"
                  class="trace-pane trace-tree-pane"
                >
                  <div class="trace-tree-wrap">
                    <p v-if="!traceDesignMatches" role="status">执行时生效的版本已变化，以下展示本次执行返回的追踪记录。重新加载测试输入可查看当前版本的设计。</p>
                    <trace-tree
                      :trace-info="traceInfoJson"
                      :var-map="varMap"
                      :function-name-map="functionNameMap"
                      :model-type="result.executionIdentity?.modelType || selectedRule?.modelType || ''"
                      :input-params="inputParamsJson"
                      :output-result="outputResultJson"
                      :rule-name="selectedRule ? selectedRule.ruleName : ''"
                      :rule-version="result.executionIdentity?.versionNo"
                      :rule-revision-no="result.executionIdentity?.revisionNo"
                      :execute-time-ms="result.executeTimeMs"
                      :model-data="traceDesignMatches ? modelData : null"
                      :definition-model="traceDesignMatches ? definitionModel : null"
                    />
                  </div>
                </el-tab-pane>
              </el-tabs>
            </div>
          </div>
        </div>
      </div>
    </div>
      </section>
      <el-tab-pane label="测试用例" name="cases" class="test-management management-table-region" lazy>
        <test-cases-panel ref="caseDirectory" v-if="activeTestTab === 'cases'" @apply="openCatalogCase" @default-saved="syncCatalogDefault">
          <template #toolbar-actions>
            <el-button v-if="selectedRule && !isExperiment" size="small" @click="openCaseTools">当前规则用例</el-button>
          </template>
        </test-cases-panel>
        <el-dialog v-if="selectedRule && !isExperiment && activeTestTab === 'cases'" v-model="caseToolsVisible" :title="selectedRule.ruleName + ' · ' + selectedTestSourceLabel" width="min(760px, 94vw)" append-to-body>
          <el-alert v-if="!isProduction" type="warning" :closable="false" show-icon class="case-offline-warning"
            title="离线输入包含进件时间、追踪号或来源替代值，仅适用于离线校验。如需记录生产回归结果，可切换到生产调用，单独保存业务输入和预期，再提交审批并执行。" />
          <p v-if="loadedTestCase" class="case-binding-note">当前用例 · {{ loadedTestCase.scenarioName }} · {{ caseBindingLabel }}</p>
          <p class="case-binding-note">保存时关联规则的当前设计版本。单笔和批量测试使用上方所选版本。</p>
          <div class="case-actions">
              <el-button v-permission="'rule:edit'" link size="small" :disabled="!testContextReady || testCaseLoading || savingCaseMode === 'UPDATE'" :loading="savingCaseMode === 'NEW'" @click="saveCurrentTestCase()"
                ><el-icon><el-icon-star-off /></el-icon>
                保存为新用例</el-button
              >
              <el-button v-if="loadedTestCase" v-permission="'rule:edit'" link size="small" :disabled="!testContextReady || testCasesLoading || !!testCasesError || testCaseLoading || savingCaseMode === 'NEW'" :loading="savingCaseMode === 'UPDATE'" @click="saveCurrentTestCase('UPDATE')">保存当前用例</el-button>
          </div>
          <p v-if="batchTotal" role="status">
            已完成 {{ batchResults.length }} / {{ batchTotal }} 个用例。
            通过 {{ batchSummary.passed }} · 失败 {{ batchSummary.failed }} · 未校验 {{ batchSummary.unchecked }} · 剩余 {{ batchSummary.remaining }}。
            本次统计仅对应所选用例。测试可选，发布仍需通过配置预检和审批。
            {{ batchStopRequested ? '已停止后续用例；已提交的请求会继续完成并保留结果。' : batchExecuting ? '正在执行当前用例。' : '批量执行结束。' }}
          </p>
          <p v-if="testCases.length" class="fixed-case-empty">批量执行用例仅做离线校验，不产生生产回归记录。生产调用请先载入单笔测试并提交审批。</p>
          <div
            v-if="
              !testCasesLoading && !testCasesError && testCases.length === 0
            "
            class="fixed-case-empty"
          >
            暂无固定用例。保存当前输入和预期后，可在这里重复测试。
          </div>
          <async-state
            v-else
            :loading="testCasesLoading"
            :error="testCasesError"
            :empty="false"
            compact
            @retry="loadTestCases"
          >
            <el-checkbox-group
              v-model="selectedTestCaseIds"
              class="fixed-case-list"
            >
              <div
                v-for="testCase in testCases"
                :key="testCase.id"
                class="fixed-case-row"
              >
                <el-checkbox :value="testCase.id">{{
                  testCase.scenarioName
                }}</el-checkbox>
                <el-button
                  link
                  size="small"
                  :disabled="testCaseLoading || testCaseSaving || batchExecuting || !testContextReady"
                  @click="applyTestCase(testCase)"
                  >载入</el-button
                >
              </div>
            </el-checkbox-group>
          </async-state>
          <div v-if="testCases.length || batchExecuting" class="case-actions batch-actions">
            <span>已选 {{ selectedTestCaseIds.length }} 个用例</span>
            <el-button v-permission="'rule:edit'" link size="small" :disabled="!enabledCaseIds.length || batchExecuting" @click="selectedTestCaseIds = [...enabledCaseIds]">选中全部启用用例（{{ enabledCaseIds.length }}）</el-button>
            <el-button v-if="batchResults.some(row => row.validationStatus !== 'PASSED' || !row.success)" v-permission="'rule:edit'" link size="small" :disabled="batchExecuting"
              @click="selectedTestCaseIds = batchResults.filter(row => row.validationStatus !== 'PASSED' || !row.success).map(row => row.scenarioId)">选中失败及未校验项</el-button>
              <el-button
                link
                size="small"
                :loading="batchExecuting"
                :disabled="!testContextReady || selectedTestCaseIds.length === 0"
                @click="executeSelectedTestCases"
                v-permission="'rule:edit'"
                ><el-icon><el-icon-video-play /></el-icon> 批量执行</el-button
              >
              <el-button v-if="batchExecuting" link size="small" :disabled="batchStopRequested" @click="stopBatchExecution">停止后续</el-button>
          </div>
          <el-table show-overflow-tooltip
            v-if="batchResults.length"
            :data="batchResults"
            border
            size="small"
            class="batch-result-table"
          >
            <el-table-column prop="scenarioName" label="用例" min-width="130" />
            <el-table-column label="执行结果" min-width="90">
              <template v-slot="{ row }"
                ><el-tag
                  :type="row.executionStatus === 'THROTTLED' ? 'warning' : row.success ? 'success' : 'danger'"
                  size="small"
                  >{{ row.executionStatus === 'THROTTLED' ? executionStatusLabel(row.executionStatus) : row.success ? '成功' : '失败' }}</el-tag
                ></template
              >
            </el-table-column>
            <el-table-column label="预期校验" min-width="110">
              <template #default="{ row }"><el-tag :type="validationTagType(row.validationStatus)">{{ validationLabel(row.validationStatus) }}</el-tag></template>
            </el-table-column>
            <el-table-column label="校验详情" min-width="220">
              <template v-slot="{ row }">
                <span>{{ row.validationMessage }}</span>
                <div v-if="row.diffs.length" class="diff-lines">
                  <div v-for="(diff, index) in row.diffs" :key="index">
                    <code>{{ diff.path }}</code
                    >：{{ diff.expectedMissing ? '字段不存在' : diff.expectedJson }} →
                    {{ diff.actualMissing ? '字段不存在' : diff.actualJson }}
                  </div>
                </div>
                <div v-for="(check, index) in row.checks" :key="index">{{ check.label }}：{{ check.message }}<span v-if="check.status === 'FAILED'">；预期 {{ check.expectedJson }}，实际 {{ check.actualMissing ? '字段不存在' : check.actualJson }}</span></div>
              </template>
            </el-table-column>
          </el-table>
          <template #footer><el-button @click="reportsVisible = true">查看回归结果</el-button><el-button @click="caseToolsVisible = false">关闭</el-button></template>
        </el-dialog>
      </el-tab-pane>
    </el-tabs>
    <test-history-picker v-if="sampleDialog" :target="runTarget" :fields="runFields" @apply="applyHistory" @close="sampleDialog = false" />
    <el-dialog v-model="recordsVisible" title="测试记录" width="min(1080px, 96vw)" append-to-body destroy-on-close>
      <test-run-records v-if="recordsVisible" :project-id="contextProjectId" @restore="restoreRun" @resumed="onRunResumed" />
    </el-dialog>
    <el-dialog v-if="acceptanceExamples" v-model="examplesVisible" title="业务验收样例" width="min(640px, 94vw)" append-to-body>
      <p>这些样例适用于下列规则配置。请先核对当前修订的输入、输出与业务条件。</p>
      <p>{{ acceptanceExamples[0] }}</p>
      <el-select v-model="exampleIndex" aria-label="选择验收场景">
        <el-option v-for="(item, index) in acceptanceExamples[2]" :key="item[0]" :label="item[0]" :value="index" />
      </el-select>
      <h4>输入</h4><preview-code-editor :value="JSON.stringify(acceptanceExamples[2][exampleIndex][1], null, 2)" label="验收样例输入" />
      <h4>预期结果</h4><preview-code-editor :value="JSON.stringify(acceptanceExamples[2][exampleIndex][2], null, 2)" label="验收样例预期" />
      <p>结果不符时，{{ acceptanceExamples[1] }}。</p>
      <template #footer><el-button @click="examplesVisible = false">取消</el-button><el-button type="primary" @click="loadAcceptanceExample">替换当前输入与预期</el-button></template>
    </el-dialog>
    <regression-report-drawer v-if="reportsVisible && selectedRuleId" :definition-id="selectedRuleId" :revision-id="inputExecutionIdentity?.revisionId || null" @close="reportsVisible = false" />
  </div>
</template>

<script>
import ExperimentRunResult from './ExperimentRunResult.vue'
import { getTestRunSchema, executeTestRun } from '@/api/testRuns'
import { listExperiments } from '@/api/experiment'
import ResourceVersionSelect from '@/components/common/ResourceVersionSelect.vue'
import TestRunRecords from './TestRunRecords.vue'
import BatchTestInput from './BatchTestInput.vue'
import TestHistoryPicker from './TestHistoryPicker.vue'
import testRunWorkspace from './testRunWorkspace'
import { offlineDefaults } from './testRunTools'
import { pageTabState } from '@/mixins/pageTabState'
import TestCasesPanel from '@/components/test/TestCasesPanel.vue'
import { readCatalogSample } from '@/components/test/catalogSample'
import { generateTestInput } from '@/api/testData'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import ElIconLoading from '@/components/common/AppLoadingIcon.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import RegressionReportDrawer from '@/components/rule/RegressionReportDrawer.vue'
import ExecutionImpactPanel from '@/components/test/ExecutionImpactPanel.vue'
import { validationLabel, validationTagType } from '@/utils/testValidationStatus'
import {
  Star as ElIconStarOff,
  VideoPlay as ElIconVideoPlay,
  Plus as ElIconPlus,
  Delete as ElIconDelete,
} from '@element-plus/icons-vue'
import { listProjects } from '@/api/project'
import {
  listDefinitions,
  getDefinition,
  listProjectDefinitions,
  listRuleRevisions,
  listPublishedVersions,
  listInputFields,
  listApiScenarios,
  createApiScenario,
  updateApiScenario,
} from '@/api/definition'
import { getVariableOptions } from '@/api/variable'
import { getDataObjectFieldOptions } from '@/api/dataObject'
import { listAllFunctionsByProject } from '@/api/function'
import { getModel } from '@/api/model'
import TraceTree from '@/components/common/TraceTree.vue'
import RuleValidationReport from '@/components/rule/RuleValidationReport.vue'
import AsyncState from '@/components/common/AsyncState.vue'
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
import PageHelp from '@/components/common/PageHelp.vue'
import ExpectedOutputEditor from '@/components/test/ExpectedOutputEditor.vue'
import CodeInput from '@/components/common/CodeInput.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import { cloneExactJson, createExactNumber, exactNumberText, isExactNumber, parseExactJson, parseExecutionSnapshotJson, stringifyExactJson } from '@/utils/exactJson'
import { sampleValueForVarType } from '@/utils/testParamTemplate'
import designerExamples from '@/constants/designerAcceptanceExamples'
import { normalizeRuleModelType, ruleDesignerLocation } from '@/utils/ruleDesignerNavigation'
import { normalizeTestResult } from '@/utils/testResult'
import { parseDesignerModelJson } from '@/utils/designerModelJson'
import { executionStatusLabel, executionStatusHint } from '@/utils/executionStatus'
import { revisionTestSource, executionSourceLabel, requireExecutionIdentity } from '@/utils/ruleTestExecutionSource'
import { normalizeProjectId, routeProjectId } from '@/utils/projectContext'
import {
  normalizeTestSchema,
  schemaFieldsToTestFields,
  readParamPath,
  flattenSchemaSample,
} from '@/utils/testSchema'
import {
  filterTraceTree,
  scenarioParams,
} from '@/utils/testCaseTools'

export default {
  mixins: [testRunWorkspace, pageTabState('activeTestTab', ['test', 'batch', 'cases'])],
  components: { ExperimentRunResult, ResourceVersionSelect, TestRunRecords, BatchTestInput, TestHistoryPicker, TestCasesPanel, DismissibleGuidance, ExecutionImpactPanel, ProjectResourceSelect, RemoteFilterSelect, RegressionReportDrawer, RuleValidationReport,
    TraceTree,
    AsyncState,
    GuidanceGroup,
    PageHelp,
    ExpectedOutputEditor,
    CodeInput,
    PreviewCodeEditor,
    ElIconStarOff,
    ElIconVideoPlay,
    ElIconPlus,
    ElIconDelete,
    ElIconLoading,
  },
  name: 'RuleTest',
  data() {
    return {
      activeTestTab: 'test',
      generatingMock: false,
      examplesVisible: false,
      exampleIndex: 0,
      exampleHint: '',
      reportsVisible: false,
      projects: [],
      projectsLoading: false,
      projectsError: '',
      projectsRequestId: 0,
      rules: [],
      ruleListLoading: false,
      ruleListError: '',
      ruleListRequestId: 0,
      ruleScope: 'ALL',
      contextProjectId: null,
      selectedProjectId: null,
      selectedRuleId: null,
      selectedRule: null,
      testSourceOptions: [],
      selectedTestSourceValue: '',
      testSourcesLoading: false,
      testSourcesError: '',
      testSourcesRequestId: 0,
      params: [],
      inputMode: 'form',
      paramsJson: '{}',
      inputEditorKey: 0,
      inputLoadState: 'IDLE',
      inputLoadError: '',
      inputLoadSource: '',
      inputLoadWarnings: [],
      inputLoadRequestId: 0,
      inputExecutionIdentity: null,
      testRuntimeNodes: [],
      ruleContextRequestId: 0,
      contextWarnings: [],
      executing: false,
      result: null,
      lastRawResponse: null,
      lastRawResponseJson: '',
      expectationJson: '{"version":1,"mode":"NONE","checks":[]}',
      expectedSnapshotJson: '',
      executedExpectationJson: null,
      executedExpectedSnapshotJson: '',
      testOutputFields: [],
      testValidation: { status: 'NOT_EVALUATED', message: '执行后查看预期校验', checks: [], diffs: [] },
      loadedTestCase: null,
      loadedRequestJson: '',
      loadedInputParamsJson: '',
      testCaseEditSession: 0,
      savingCaseMode: null,
      caseToolsVisible: false,
      testCaseLoading: false,
      executedInputParamsJson: '',
      traceTab: 'tree',
      traceStatusFilter: 'ALL',
      traceKeyword: '',
      testCases: [],
      selectedTestCaseIds: [],
      testCasesLoading: false,
      testCasesError: '',
      testCasesRequestId: 0,
      batchExecuting: false,
      batchTotal: 0,
      batchStopRequested: false,
      batchResults: [],
      batchExecutionRequestId: 0,
      varMap: {},
      functionNameMap: {},
      modelData: null,
      definitionModel: null,
      requestTimeoutMs: 180000,
    }
  },
  created() {
    this.loadProjects()
    const projectId = routeProjectId(
      this.$route,
      this.$store && this.$store.state.currentProject
    )
    this.contextProjectId = projectId
    if (this.$route?.query?.targetType === 'EXPERIMENT') {
      this.openExperimentLink(this.$route.query)
      return
    }
    if (projectId) this.applyProjectContext(projectId)
    else this.loadRulesByScope()
    this.loadVarMap()
    this.loadFunctionNameMap()
  },
  beforeUnmount() {
    this.testSourcesRequestId++
    this.ruleContextRequestId++
    this.inputLoadRequestId++
    this.batchExecutionRequestId++
    this.testCasesRequestId++
    this.testCaseEditSession++
    this.projectsRequestId++
    this.ruleListRequestId++
  },
  computed: {
    caseBindingLabel() {
      const saved = this.loadedTestCase
      if (saved?.revisionId && String(saved.revisionId) !== String(this.inputExecutionIdentity?.revisionId)) {
        return this.inputExecutionIdentity?.revisionId ? '测试版本与用例保存时的修订不同，请核对输入和预期' : '暂时无法核对用例保存时的修订'
      }
      return saved?.ruleVersion ? '用例保存于设计版本 v' + saved.ruleVersion : '已关联固定用例'
    },
    enabledCaseIds() {
      return this.testCases.filter(item => Number(item.status) === 1).map(item => item.id)
    },
    batchSummary() {
      const summary = { passed: 0, failed: 0, unchecked: 0, remaining: this.batchTotal - this.batchResults.length }
      for (const row of this.batchResults) {
        if (!row.success || ['FAILED', 'INVALID'].includes(row.validationStatus)) summary.failed++
        else if (row.validationStatus === 'PASSED') summary.passed++
        else summary.unchecked++
      }
      return summary
    },
    testedDesigner() {
      const id = this.lastRawResponse?.data?.executionIdentity
      if (!id || String(id.definitionId) !== String(this.selectedRuleId)) return null
      const route = ruleDesignerLocation({ id: id.definitionId, modelType: id.modelType || this.selectedRule?.modelType })
      const version = id.sourceType === 'VERSION'
      const target = version ? id.sourceId : id.revisionId
      if (!route || !target) return null
      return { ...route, query: { sourceType: version ? 'VERSION' : 'REVISION', sourceId: String(target),
        ...(this.selectedProjectId ? { projectId: String(this.selectedProjectId) } : {}) } }
    },
    acceptanceExamples() {
      if (this.isExperiment) return null
      return designerExamples[normalizeRuleModelType(this.inputExecutionIdentity?.modelType || this.selectedRule?.modelType)]
    },
    testCaseSaving() { return this.savingCaseMode !== null },
    testContextReady() {
      return !!this.selectedRuleId && !this.testSourcesLoading && !this.testSourcesError
        && this.inputLoadState !== 'LOADING' && this.inputLoadState !== 'ERROR'
    },
    traceDesignMatches() {
      const digest = this.result?.executionIdentity?.modelDigest
      return !digest || digest === this.inputExecutionIdentity?.modelDigest
    },
    inputJsonError() {
      if (this.inputMode !== 'json') return ''
      try { this.parseInputJson(); return '' } catch (error) { return error.message }
    },
    visibleTestSources() {
      // 测试记录仍可精确载入当时的修订，正常选版不重复列出同一业务版本的发布快照。
      return this.testSourceOptions.filter(item => !item.replayOnly || item.value === this.selectedTestSourceValue)
    },
    selectedExecutionSource() {
      return this.testSourceOptions.find(item => item.value === this.selectedTestSourceValue)?.source || null
    },
    selectedTestSourceLabel() {
      if (this.isExperiment) return this.experimentVersion.versionId
        ? (this.experimentVersion.version ? '指定业务版本 v' + this.experimentVersion.version : '指定业务版本')
        : '最新版（当前生产）'
      return this.testSourceOptions.find(item => item.value === this.selectedTestSourceValue)?.label || ''
    },
    resultThrottled() {
      return Boolean(this.result && this.result.executionStatus === 'THROTTLED')
    },
    traceInfoJson: function () {
      if (
        !this.result ||
        !this.result.traces ||
        this.result.traces.length === 0
      )
        return ''
      var filtered = filterTraceTree(this.result.traces[0], {
        status: this.traceStatusFilter,
        keyword: this.traceKeyword,
      })
      return filtered ? JSON.stringify(filtered) : ''
    },
    inputParamsJson: function () {
      // 执行结果必须绑定执行时快照；用户在结果页编辑输入不应改写历史追踪。
      if (this.executedInputParamsJson) return this.executedInputParamsJson
      try { return stringifyExactJson(this.buildParamMap()) } catch { return '' }
    },
    outputResultJson: function () {
      if (!this.result || !this.result.hasOutput) return ''
      return this.rawOutputJson() || JSON.stringify(this.result.output)
    },
    exactOutputDisplay() { return this.rawOutputJson(2) || this.formatJson(this.result && this.result.output) },
    validationStale() {
      if (!this.result) return false
      try {
        return stringifyExactJson(this.buildParamMap()) !== this.executedInputParamsJson ||
          this.expectationJson !== this.executedExpectationJson || this.expectedSnapshotJson !== this.executedExpectedSnapshotJson
      } catch { return true }
    },
    inputLoadStateTitle: function () {
      return {
        LOADING: '正在准备测试输入',
        READY: '测试输入已就绪',
        EMPTY: '未识别到结构化输入',
        ERROR: '测试输入加载失败',
      }[this.inputLoadState] || '尚未加载测试输入'
    },
    inputLoadStateDescription: function () {
      if (this.inputLoadState === 'LOADING') {
        return '正在读取规则引用和测试样例，请稍候。'
      }
      if (this.inputLoadState === 'READY') {
        const source = this.inputLoadSource === 'FALLBACK'
          ? '规则引用字段'
          : '统一测试结构'
        return `已从${source}加载 ${this.params.length} 个参数；重新加载会保留已填写值。`
      }
      if (this.inputLoadState === 'EMPTY') {
        return this.isProduction ? '生产调用仅接受所选版本声明的业务入参，无入参时请保持空对象。'
          : '该规则可能无需入参，也可以手动添加脚本所需参数。'
      }
      if (this.inputLoadState === 'ERROR') {
        return this.inputLoadError || '无法确认当前版本需要哪些输入，请重新加载字段。'
      }
      return ''
    },
  },
  methods: {
    executionSourceLabel,
    resetTestSources() {
      this.testSourcesRequestId++
      this.testSourceOptions = []
      this.selectedTestSourceValue = ''
      this.testSourcesLoading = false
      this.testSourcesError = ''
    },
    async loadExecutionSources() {
      const ruleId = this.selectedRuleId, requestId = ++this.testSourcesRequestId
      this.resetExecutionState()
      this.resetInputLoadState()
      this.resetBatchResults()
      this.testSourcesLoading = true
      this.testSourcesError = ''
      this.testSourceOptions = []
      this.selectedTestSourceValue = ''
      if (!ruleId) { this.testSourcesLoading = false; return false }
      try {
        const [revisionResponse, versionResponse] = await Promise.all([listRuleRevisions(ruleId), listPublishedVersions(ruleId)])
        if (requestId !== this.testSourcesRequestId || String(ruleId) !== String(this.selectedRuleId)) return false
        const revisions = this.unwrapResponse(revisionResponse), versions = this.unwrapResponse(versionResponse)
        if (!Array.isArray(revisions) || !Array.isArray(versions)) throw new Error('测试版本列表响应不完整，请重新加载')
        const ordered = (Array.isArray(revisions) ? [...revisions] : []).filter(item => item.state !== 'DELETED')
          .sort((left, right) => (right.revisionNo || 0) - (left.revisionNo || 0))
        const hasBusinessVersions = versions.some(item => item.bindingId && item.available !== false)
        const revisionOptions = ordered.map(item => ({
          replayOnly: hasBusinessVersions && ['PUBLISHED', 'OFFLINE'].includes(item.state),
          value: `REVISION:${item.id}`, source: revisionTestSource(item),
          label: `${item.state === 'DRAFT' ? '草稿' : '修订'} ${item.revisionNo || item.id} · ${{ DRAFT: '未发布', REVIEW: '评审中', APPROVED: '已批准', PUBLISHED: '已发布', OFFLINE: '已下线', REJECTED: '已驳回' }[item.state] || item.state}`,
        })).filter(item => item.source)
        const versionOptions = (Array.isArray(versions) ? versions : []).map(item => ({
          replayOnly: hasBusinessVersions,
          value: `VERSION:${item.id}`, source: { sourceType: 'VERSION', sourceId: String(item.id) },
          label: `发布版本 v${item.version}${item.generation > 1 ? ` · 第 ${item.generation} 次发布` : ''}${item.available === false ? ' · 缺少可验证制品' : ''}`,
        }))
        const businessOptions = versions.filter(item => item.bindingId != null && item.available !== false).map(item => ({
          value: `BUSINESS_VERSION:${item.bindingId}`, source: { sourceType: 'BUSINESS_VERSION', sourceId: String(item.bindingId) }, label: `指定业务版本 v${item.version}（跟随覆盖发布）`,
        }))
        this.testSourceOptions = [...revisionOptions.filter(item => item.source.lockVersion != null),
          ...(businessOptions.length ? [{ value: 'LATEST', source: { sourceType: 'LATEST' }, label: '最新版（当前生产）' }] : []),
          ...businessOptions, ...versionOptions,
          ...revisionOptions.filter(item => item.source.lockVersion == null)]
        if (!this.testSourceOptions.length) this.testSourceOptions = [{ value: 'WORKSPACE', source: { sourceType: 'WORKSPACE' }, label: '旧版工作区（没有修订记录）' }]
        this.selectedTestSourceValue = this.testSourceOptions[0].value
        return true
      } catch (error) {
        if (requestId === this.testSourcesRequestId) this.testSourcesError = this.requestErrorMessage(error, '测试版本读取失败，请重试')
        return false
      } finally {
        if (requestId === this.testSourcesRequestId) this.testSourcesLoading = false
      }
    },
    async reloadTestSources() {
      if (await this.loadExecutionSources()) await this.onTestSourceChange()
    },
    async onTestSourceChange() {
      const contextRequestId = ++this.ruleContextRequestId
      this.resetRunInputs()
      this.resetBatchResults()
      await Promise.all([this.loadFunctionNameMap(contextRequestId), this.loadVarMap(contextRequestId), this.loadVariables()])
    },
    executionStatusLabel,
    executionStatusHint,
    validationLabel, validationTagType,
    resetExpectationContext() {
      this.exampleHint = ''
      this.examplesVisible = false
      this.exampleIndex = 0
      this.testCaseEditSession++
      this.savingCaseMode = null
      this.testCaseLoading = false
      this.expectationJson = '{"version":1,"mode":"NONE","checks":[]}'
      this.expectedSnapshotJson = ''
      this.testOutputFields = []
      this.loadedTestCase = null
      this.loadedRequestJson = ''
      this.loadedInputParamsJson = ''
    },
    unwrapValidatedResponse(response) {
      const run = this.unwrapResponse(response)
      const payload = { ...run, execution: run?.results?.[0] }
      if (!payload.execution || typeof payload.responseJson !== 'string') throw new Error(payload.error || '测试服务未返回有效的执行结果')
      parseExecutionSnapshotJson(payload.responseJson)
      const allowed = ['PASSED', 'FAILED', 'NOT_CONFIGURED', 'INVALID', 'NOT_EVALUATED']
      const validation = payload.validation && allowed.includes(payload.validation.status)
        ? { ...payload.validation, checks: payload.validation.checks || [], diffs: payload.validation.diffs || [] }
        : { status: 'NOT_EVALUATED', message: '服务端未返回可识别的预期校验结果', checks: [], diffs: [] }
      return { ...payload, validation }
    },
    rawOutputJson(space = 0) {
      if (!this.lastRawResponseJson) return ''
      try {
        const root = parseExecutionSnapshotJson(this.lastRawResponseJson)
        const value = root && root.data && typeof root.data === 'object' ? root.data : root
        for (const key of ['result', 'outputs', 'value', 'resolvedValue']) if (value && Object.hasOwn(value, key)) return stringifyExactJson(value[key], space)
      } catch { /* 原始快照由执行响应校验；无可用快照时沿用原展示。 */ }
      return ''
    },
    buildRequestJson() {
      const params = this.buildParamMap()
      const paramsJson = stringifyExactJson(params)
      if (this.loadedRequestJson && paramsJson === this.loadedInputParamsJson) return this.loadedRequestJson
      const request = this.loadedRequestJson ? parseExactJson(this.loadedRequestJson) : { clientAppName: 'rule-test' }
      Object.defineProperty(request, 'params', { value: params, writable: true, configurable: true, enumerable: true })
      return stringifyExactJson(request)
    },
    async applyProjectContext(projectId) {
      this.contextProjectId = normalizeProjectId(projectId)
      this.ruleScope = 'PROJECT'
      this.selectedProjectId = normalizeProjectId(projectId)
      await this.onProjectChange()
    },
    async loadRulesByScope() {
      if (this.isExperiment && this.ruleScope === 'ALL') return this.loadRuleOptions(() => listExperiments({ pageNum: 1, pageSize: 20 }))
      if (this.ruleScope === 'ALL') {
        await this.loadRuleOptions(() =>
          listDefinitions({ pageNum: 1, pageSize: 20 })
        )
      } else if (this.ruleScope === 'GLOBAL') {
        await this.loadGlobalRules()
      } else if (this.selectedProjectId) {
        await this.loadProjectRules(this.selectedProjectId)
      } else {
        ++this.ruleListRequestId
        this.rules = []
        this.ruleListError = ''
        this.ruleListLoading = false
      }
    },
    async loadProjects() {
      const requestId = ++this.projectsRequestId
      this.projectsLoading = true
      this.projectsError = ''
      try {
        const res = await listProjects({ pageNum: 1, pageSize: 20 })
        if (requestId !== this.projectsRequestId) return
        this.projects = res.data.records || []
      } catch (e) {
        if (requestId !== this.projectsRequestId) return
        this.projects = []
        this.projectsError = this.requestErrorMessage(
          e,
          '请检查网络或权限后重试'
        )
      } finally {
        if (requestId === this.projectsRequestId) {
          this.projectsLoading = false
        }
      }
    },
    async loadVarMap(contextRequestId) {
      this.varMap = {}
      if (this.isExperiment || this.selectedExecutionSource && this.selectedExecutionSource.sourceType !== 'WORKSPACE') return
      if (!this.selectedRuleId) return
      const ruleId = this.selectedRuleId
      try {
        var response = await listInputFields(ruleId)
        if (!this.isActiveRuleContext(contextRequestId, ruleId)) return
        var fields = this.unwrapResponse(response)
        fields = Array.isArray(fields) ? fields : []
        var map = {}
        fields.forEach(function (field) {
          if (!field || field.varId == null || !field.refType) return
          var path = field.scriptName || field.fieldName
          if (path) map[path] = field.fieldLabel || field.fieldName || path
        })
        this.varMap = map
      } catch (e) {
        if (this.isActiveRuleContext(contextRequestId, ruleId)) {
          this.addContextWarning(
            '字段中文名称加载失败，追踪树将暂时显示字段编码'
          )
        }
      }
    },
    async loadFunctionNameMap(contextRequestId) {
      this.functionNameMap = {}
      if (this.isExperiment || this.selectedExecutionSource && this.selectedExecutionSource.sourceType !== 'WORKSPACE') return
      if (!this.selectedRule) return
      const ruleId = this.selectedRuleId
      var pid = this.selectedRule.projectId
      if (!pid) return
      try {
        var r = await listAllFunctionsByProject(pid)
        if (!this.isActiveRuleContext(contextRequestId, ruleId)) return
        var funcData = r && r.data ? r.data : r
        var list = Array.isArray(funcData)
          ? funcData
          : funcData && Array.isArray(funcData.records)
          ? funcData.records
          : []
        var map = {}
        for (var j = 0; j < list.length; j++) {
          var f = list[j]
          if (f && f.funcCode && f.funcName) map[f.funcCode] = f.funcName
        }
        this.functionNameMap = map
      } catch (e) {
        if (this.isActiveRuleContext(contextRequestId, ruleId)) {
          this.addContextWarning(
            '函数中文名称加载失败，追踪树仍可使用函数编码查看'
          )
        }
      }
    },
    applyTestDesign(modelJson) {
      this.modelData = null
      this.definitionModel = null
      if (!modelJson) return
      try {
        const model = parseDesignerModelJson(modelJson)
        this.definitionModel = model
        if (model?.nodes && model.edges) this.modelData = { nodes: model.nodes, edges: model.edges }
      } catch {
        this.addContextWarning('所选版本的设计内容无法解析，图形化追踪暂不可用')
      }
    },
    async onScopeChange() {
      this.resetTestSources()
      ++this.ruleContextRequestId
      this.selectedRuleId = null
      this.selectedRule = null
      this.rules = []
      this.params = []
      this.updateInputJson('{}')
      this.resetExecutionState()
      this.resetExpectationContext()
      this.contextWarnings = []
      this.resetInputLoadState()
      this.resetTestCases()
      this.selectedProjectId = this.contextProjectId

      await this.loadRulesByScope()
    },
    async loadGlobalRules() {
      const params = {
        pageNum: 1,
        pageSize: 20,
        scope: 'GLOBAL',
      }
      return this.loadRuleOptions(() =>
        this.contextProjectId
          ? listProjectDefinitions(this.contextProjectId, params)
          : listDefinitions(params)
      )
    },
    async onProjectChange() {
      this.resetTestSources()
      ++this.ruleContextRequestId
      this.selectedRuleId = null
      this.selectedRule = null
      this.rules = []
      this.params = []
      this.updateInputJson('{}')
      this.resetExecutionState()
      this.resetExpectationContext()
      this.contextWarnings = []
      this.resetInputLoadState()
      this.resetTestCases()
      if (!this.selectedProjectId) {
        ++this.ruleListRequestId
        this.ruleListLoading = false
        this.ruleListError = ''
        return
      }
      await this.loadProjectRules(this.selectedProjectId)
    },
    async onRuleChange(version, catalog) {
      const contextRequestId = ++this.ruleContextRequestId
      this.selectedRule =
        this.rules.find((r) => String(r.id) === String(this.selectedRuleId)) || null
      this.params = []
      this.updateInputJson('{}')
      this.resetExecutionState()
      this.resetExpectationContext()
      this.contextWarnings = []
      this.resetInputLoadState()
      this.resetTestCases()
      if (this.isExperiment) {
        this.resetTestSources()
        this.experimentVersion = version?.versionMode === 'FIXED' ? version : { versionId: null, versionMode: 'LATEST' }
        if (this.selectedRule) await this.loadVariables()
        return
      }
      if (!await this.loadExecutionSources() || !this.isActiveRuleContext(contextRequestId, this.selectedRuleId)) return
      if (catalog?.preferredSource && this.testSourceOptions.some(item => item.value === catalog.preferredSource)) {
        this.selectedTestSourceValue = catalog.preferredSource
      }
      await Promise.all([
        this.loadFunctionNameMap(contextRequestId),
        this.loadVarMap(contextRequestId),
        this.loadVariables(),
        this.loadTestCases({ cases: catalog?.cases }),
      ])
    },
    async loadProjectRules(projectId) {
      if (this.isExperiment) return this.loadRuleOptions(() => listExperiments({ projectId, pageNum: 1, pageSize: 20 }))
      const targetProjectId = projectId
      return this.loadRuleOptions(() =>
        listProjectDefinitions(targetProjectId, {
          pageNum: 1,
          pageSize: 20,
        })
      )
    },
    async loadRuleOptions(loader) {
      const requestId = ++this.ruleListRequestId
      this.ruleListLoading = true
      this.ruleListError = ''
      this.rules = []
      try {
        const res = await loader()
        if (requestId !== this.ruleListRequestId) return
        this.rules = (res.data && res.data.records) || []
      } catch (e) {
        if (requestId !== this.ruleListRequestId) return
        this.ruleListError = this.requestErrorMessage(
          e,
          '请检查网络或权限后重试'
        )
      } finally {
        if (requestId === this.ruleListRequestId) {
          this.ruleListLoading = false
        }
      }
    },
    async fetchRuleChoicePage({ query, pageNum, pageSize }) {
      const requestId = ++this.ruleListRequestId
      this.ruleListError = ''
      const params = { pageNum, pageSize, keyword: query || '', ...(this.ruleScope === 'GLOBAL' ? { scope: 'GLOBAL' } : {}) }
      const projectId = this.ruleScope === 'PROJECT' ? this.selectedProjectId : this.ruleScope === 'GLOBAL' ? this.contextProjectId : null
      try {
        const response = this.isExperiment ? await listExperiments({ ...params, projectId })
          : projectId ? await listProjectDefinitions(projectId, params) : await listDefinitions(params)
        if (requestId !== this.ruleListRequestId) return { data: { records: [], total: 0 } }
        const data = response.data || {}
        const records = data.records || []
        const known = new Map(this.rules.map(item => [String(item.id), item]))
        records.forEach(item => known.set(String(item.id), item))
        this.rules = [...known.values()]
        return { data: { ...data, records: records.map(item => ({ ...item, displayName: this.ruleOptionLabel(item) })) } }
      } catch (error) {
        if (requestId === this.ruleListRequestId) this.ruleListError = this.requestErrorMessage(error, '规则读取失败，请重试')
        throw error
      } finally {
        if (requestId === this.ruleListRequestId) this.ruleListLoading = false
      }
    },
    retryRuleOptions() {
      return this.loadRulesByScope()
    },
    resetBatchResults() {
      ++this.batchExecutionRequestId
      this.batchResults = []
      this.batchTotal = 0
      this.batchStopRequested = false
      this.batchExecuting = false
    },
    resetTestCases() {
      this.reportsVisible = false
      ++this.testCasesRequestId
      this.resetBatchResults()
      this.testCases = []
      this.selectedTestCaseIds = []
      this.testCasesError = ''
      this.testCasesLoading = false
    },
    async loadTestCases({ preserveSelection = false, cases } = {}) {
      const selected = new Set(preserveSelection ? this.selectedTestCaseIds.map(String) : [])
      this.resetTestCases()
      if (!this.selectedRuleId || this.isExperiment) return
      const ruleId = this.selectedRuleId
      const requestId = ++this.testCasesRequestId
      this.testCasesLoading = true
      try {
        const data = cases ?? this.unwrapResponse(await listApiScenarios(ruleId))
        if (!this.isActiveTestCaseRequest(requestId, ruleId)) return
        if (!Array.isArray(data) || data.some(item => !this.belongsToRule(item, ruleId))) {
          throw new Error('固定用例与所选规则不符，请重新加载')
        }
        this.testCases = data
        this.selectedTestCaseIds = this.testCases.filter(item => selected.has(String(item.id))).map(item => item.id)
        const bound = this.loadedTestCase
        if (bound?.id && !this.testCaseLoading) {
          const current = this.testCases.find(item => String(item.id) === String(bound.id))
          if (!current || ['requestJson', 'responseJson', 'expectationJson'].some(key => current[key] !== bound[key])) {
            this.releaseTestCase()
            this.notifyWarning('原用例已修改或删除，已解除关联并保留当前输入和预期。可重新选择用例载入最新内容。')
          } else this.loadedTestCase = { ...current }
        }
      } catch (e) {
        if (!this.isActiveTestCaseRequest(requestId, ruleId)) return
        this.testCasesError = this.requestErrorMessage(
          e,
          '规则样例请求加载失败，请重试'
        )
      } finally {
        if (this.isActiveTestCaseRequest(requestId, ruleId)) {
          this.testCasesLoading = false
        }
      }
    },
    loadAcceptanceExample() {
      if (!this.testContextReady || !this.acceptanceExamples) return
      const [, input, expected] = this.acceptanceExamples[2][this.exampleIndex]
      this.fillSample(input)
      this.expectationJson = '{"version":1,"mode":"SNAPSHOT"}'
      this.expectedSnapshotJson = stringifyExactJson({ success: true, result: expected }, 2)
      this.exampleHint = this.acceptanceExamples[1]
      this.examplesVisible = false
    },
    async saveCurrentTestCase(mode = 'NEW') {
      if (!this.testContextReady || this.isExperiment || this.testCaseSaving || this.testCaseLoading) return
      if (mode === 'UPDATE' && (!this.loadedTestCase?.id || !this.belongsToRule(this.loadedTestCase, this.selectedRuleId)
        || this.testCasesLoading || this.testCasesError)) return
      const ruleId = this.selectedRuleId
      const contextRequestId = this.ruleContextRequestId
      const session = this.testCaseEditSession
      const editorCheck = this.$refs.expectationEditor?.validate?.()
      if (editorCheck && !editorCheck.valid) { this.notifyWarning(editorCheck.errors[0]); return }
      let paramsJson, requestJson, expectationMode
      const config = this.expectationJson
      try {
        paramsJson = stringifyExactJson(this.buildParamMap()); requestJson = this.buildRequestJson()
        expectationMode = config == null ? 'SNAPSHOT' : parseExactJson(config).mode
      }
      catch (error) { this.notifyWarning(error.message); return }
      const executedResponse = this.lastRawResponse
      if (executedResponse && paramsJson !== this.executedInputParamsJson) {
        this.notifyWarning('输入参数已修改，请重新执行后再收藏输入与结果')
        return
      }
      const responseJson = expectationMode === 'SNAPSHOT' ? this.expectedSnapshotJson || '{}'
        : this.lastRawResponseJson || (this.loadedInputParamsJson === paramsJson ? this.loadedTestCase?.responseJson : null) || '{}'
      const existing = mode === 'UPDATE' ? this.loadedTestCase : null
      const saveRequest = {
        scenarioName: existing?.scenarioName || '',
        description: existing?.description || this.exampleHint || '规则测试页保存的固定测试用例',
        requestJson, responseJson, expectationJson: config,
        responseSource: executedResponse && responseJson === this.lastRawResponseJson ? 'EXECUTED' : 'MANUAL',
        businessCodePath: existing?.businessCodePath || '', includeInDoc: existing?.includeInDoc || 0,
        sortOrder: existing?.sortOrder, status: existing?.status ?? 1,
      }
      this.savingCaseMode = existing ? 'UPDATE' : 'NEW'
      try {
        if (!existing) {
          const promptResult = await this.$prompt('请输入固定用例名称', '收藏测试用例', {
            inputValidator: (value) => Boolean(value && value.trim()), inputErrorMessage: '用例名称不能为空',
          })
          saveRequest.scenarioName = promptResult.value.trim()
        }
        if (!this.isActiveRuleContext(contextRequestId, ruleId) || session !== this.testCaseEditSession) return
        const response = existing ? await updateApiScenario(ruleId, existing.id, saveRequest) : await createApiScenario(ruleId, saveRequest)
        if (!this.isActiveRuleContext(contextRequestId, ruleId) || session !== this.testCaseEditSession) return
        const saved = this.unwrapResponse(response)
        if (!saved?.id || !this.belongsToRule(saved, ruleId) || (existing && String(saved.id) !== String(existing.id))) {
          throw new Error('无法确认保存的用例，请刷新后核对')
        }
        this.loadedTestCase = { ...saveRequest, ...saved }
        this.loadedRequestJson = requestJson
        this.loadedInputParamsJson = paramsJson
        await this.loadTestCases({ preserveSelection: true })
        this.$refs.caseDirectory?.refresh()
        this.notifySuccess(existing ? '测试用例已更新' : '固定测试用例已收藏')
      } catch (error) {
        if (error && typeof error === 'object' && error.message) this.notifyWarning(error.message)
      } finally {
        if (session === this.testCaseEditSession) this.savingCaseMode = null
      }
    },
    belongsToRule(testCase, ruleId) {
      return testCase && (testCase.definitionId == null || String(testCase.definitionId) === String(ruleId))
    },
    readCaseInput(testCase, ruleId) {
      if (!this.belongsToRule(testCase, ruleId)) throw new Error('用例不属于所选规则，请重新选择')
      const request = parseExactJson(testCase.requestJson ?? '{}')
      const object = value => value && typeof value === 'object' && !Array.isArray(value) && !isExactNumber(value)
      if (!object(request) || Object.hasOwn(request, 'params') && !object(request.params)) throw new Error('用例请求和 params 必须是 JSON 对象')
      return scenarioParams(request)
    },
    selectFixedCase(id) {
      if (id == null || id === '') return this.releaseTestCase()
      const saved = this.testCases.find(item => String(item.id) === String(id))
      if (saved) return this.applyTestCase(saved)
    },
    releaseTestCase(clearExpected = false) {
      if (!this.loadedTestCase && !this.exampleHint) return
      this.testCaseEditSession++
      this.savingCaseMode = null
      this.loadedTestCase = null
      this.loadedRequestJson = ''
      this.loadedInputParamsJson = ''
      this.exampleHint = ''
      if (clearExpected) {
        this.expectationJson = '{"version":1,"mode":"NONE","checks":[]}'
        this.expectedSnapshotJson = ''
      }
      this.invalidateRun()
      this.resetExecutionState()
    },
    async applyTestCase(testCase, reload = true) {
      if (this.isExperiment || !this.selectedRuleId) return
      const ruleId = this.selectedRuleId
      let values
      try { values = this.readCaseInput(testCase, ruleId) }
      catch (error) { this.notifyWarning(error.message); return }
      if (this.isProduction) {
        this.runMode = 'OFFLINE'
        this.resetRunInputs()
      }
      this.releaseTestCase()
      const session = ++this.testCaseEditSession
      this.savingCaseMode = null
      this.testCaseLoading = true
      this.expectationJson = testCase.expectationJson ?? null
      this.expectedSnapshotJson = testCase.responseJson || ''
      this.resetExecutionState()
      try {
        if (reload) {
          this.params = []
          this.updateInputJson('{}')
          const loading = this.loadVariables()
          const inputRequestId = this.inputLoadRequestId
          await loading
          if (!this.isActiveInputRequest(inputRequestId, ruleId) || session !== this.testCaseEditSession) return
        }
        if (!this.testContextReady) {
          this.resetExpectationContext()
          this.notifyWarning('测试字段加载失败，请重新加载字段后再选择用例')
          return
        }
        this.fillSample(values)
        this.loadedTestCase = { ...testCase }
        this.loadedRequestJson = testCase.requestJson
        this.loadedInputParamsJson = stringifyExactJson(values)
      } finally {
        if (session === this.testCaseEditSession) this.testCaseLoading = false
      }
    },
    async executeSelectedTestCases() {
      if (this.batchExecuting || !this.testContextReady || this.isExperiment) return
      const selected = this.testCases.filter(
        (testCase) => this.selectedTestCaseIds.indexOf(testCase.id) >= 0
      ).map(testCase => ({ ...testCase }))
      if (selected.length === 0) return
      const ruleId = this.selectedRuleId
      const target = { ...this.runTarget, batch: false, mode: 'OFFLINE' }
      const source = target.executionSource
      const requestId = ++this.batchExecutionRequestId
      this.batchExecuting = true
      this.batchTotal = selected.length
      this.batchStopRequested = false
      this.batchResults = []
      try {
        for (const testCase of selected) {
          if (this.batchStopRequested || !this.isActiveBatchExecution(requestId, ruleId)) break
          try {
            const actual = await executeTestRun({
              request: { ...target, rows: [{ ...offlineDefaults(), ...this.readCaseInput(testCase, ruleId) }] },
              scenarioId: testCase.id,
              expectationJson: testCase.expectationJson ?? '{"version":1,"mode":"SNAPSHOT"}',
              expectedResponseJson: testCase.responseJson || '{}',
            }, this.requestTimeoutMs)
            if (!this.isActiveBatchExecution(requestId, ruleId)) return
            const payload = this.unwrapValidatedResponse(actual)
            requireExecutionIdentity(payload.execution.executionIdentity, ruleId, source)
            const normalized = normalizeTestResult(payload.execution)
            this.batchResults.push({
              scenarioId: testCase.id, reportId: payload.reportId,
              scenarioName: testCase.scenarioName,
              executionIdentity: payload.execution.executionIdentity,
              success: normalized.success === true,
              executionStatus: normalized.executionStatus || '',
              validationStatus: payload.validation.status, validationMessage: payload.validation.message,
              checks: payload.validation.checks, diffs: payload.validation.diffs,
            })
          } catch (e) {
            if (!this.isActiveBatchExecution(requestId, ruleId)) return
            this.batchResults.push({
              scenarioId: testCase.id, scenarioName: testCase.scenarioName,
              success: false,
              validationStatus: 'NOT_EVALUATED', validationMessage: e.message || '执行请求失败，未进行预期校验', checks: [], diffs: [],
            })
          }
        }
      } finally {
        if (this.isActiveBatchExecution(requestId, ruleId)) {
          this.batchExecuting = false
        }
      }
    },
    stopBatchExecution() { this.batchStopRequested = true },
    flattenCaseParams(value, prefix, target) {
      const output = target || Object.create(null)
      const currentPrefix = prefix || ''
      Object.keys(value || {}).forEach((key) => {
        const path = currentPrefix ? currentPrefix + '.' + key : key
        const item = value[key]
        if (item && typeof item === 'object' && !isExactNumber(item) && !Array.isArray(item) && Object.keys(item).length > 0)
          this.flattenCaseParams(item, path, output)
        else output[path] = item
      })
      return output
    },
    valueType(value) {
      if (typeof value === 'boolean') return 'BOOLEAN'
      if (typeof value === 'number' || isExactNumber(value)) return 'NUMBER'
      if (Array.isArray(value)) return 'LIST'
      if (value && typeof value === 'object') return 'OBJECT'
      return 'STRING'
    },
    caseDisplayValue(value) {
      if (isExactNumber(value)) return exactNumberText(value)
      return value && typeof value === 'object' ? stringifyExactJson(value) : value
    },
    flattenCaseParamEntries(value, fields, path = [], entries = []) {
      for (const key of Object.keys(value || {})) {
        const item = value[key], segments = [...path, key]
        const fieldName = segments.join('.')
        if (item && typeof item === 'object' && !isExactNumber(item) && !Array.isArray(item) && Object.keys(item).length
          && !this.complexType(fields[fieldName]?.type)) this.flattenCaseParamEntries(item, fields, segments, entries)
        else entries.push({ key: fieldName, value: item, path: segments })
      }
      return entries
    },
    async loadVariables() {
      const ruleId = this.selectedRuleId
      const jsonAtStart = this.paramsJson
      const validJson = !this.inputJsonError
      if (this.inputMode === 'json' && validJson) this.replaceParamsFromValues(this.parseInputJson())
      const loading = this.loadInputVariables()
      const requestId = this.inputLoadRequestId
      await loading
      if (!this.isActiveInputRequest(requestId, ruleId)) return
      if (this.inputMode === 'json' && validJson && this.paramsJson === jsonAtStart && this.inputLoadState !== 'ERROR') {
        this.updateInputJson(stringifyExactJson(this.buildFormParamMap(), 2))
      }
    },
    async loadInputVariables() {
      this.invalidateRun()
      if (!this.selectedRule || !this.selectedRuleId) {
        this.resetInputLoadState()
        return
      }
      const ruleId = this.selectedRuleId
      const requestId = ++this.inputLoadRequestId
      const source = this.selectedExecutionSource ? { ...this.selectedExecutionSource } : null
      const previousParams = this.params.map((param) => ({ ...param }))
      const previousValues = new Map(
        previousParams
          .filter((param) => param.key)
          .map((param) => [param.key, param.value])
      )
      const manualParams = previousParams.filter((param) => !param.fromVar)
      const warnings = []
      let schemaSucceeded = false
      this.inputLoadState = 'LOADING'
      this.inputExecutionIdentity = null
      this.testRuntimeNodes = []
      this.applyTestDesign(null)
      this.inputLoadError = ''
      this.inputLoadSource = ''
      this.inputLoadWarnings = []
      try {
        const response = await getTestRunSchema(this.runTarget)
        // 本入口按模式展示完整输入清单。无历史样本的字段也应允许用户手动补值。
        const raw = this.unwrapResponse(response)
        if (!Array.isArray(raw?.inputs)) throw new Error('测试字段响应不完整，请重试')
        const schema = normalizeTestSchema({ ...raw, generatedExamples: false })
        if (!this.isActiveInputRequest(requestId, ruleId)) return
        if (this.isExperiment) {
          const version = this.experimentVersion.versionId
          const identity = schema.executionIdentity
          if (version ? identity?.sourceType !== 'VERSION' || String(identity.sourceId) !== String(version) : identity?.sourceType !== 'LATEST') {
            throw new Error('测试响应与本次选择的分流版本不一致，请重新加载后测试')
          }
        } else if (source?.sourceType !== 'WORKSPACE' || schema.executionIdentity) requireExecutionIdentity(schema.executionIdentity, ruleId, source)
        this.runFields = schema.inputs
        this.inputExecutionIdentity = schema.executionIdentity || null
        this.testRuntimeNodes = schema.runtimeNodes || []
        this.applyTestDesign(schema.modelJson)
        schemaSucceeded = true
        if (source && source.sourceType !== 'WORKSPACE') this.varMap = Object.fromEntries(schema.inputs.map(field => [field.scriptName || field.code, field.label || field.code || field.scriptName]))
        this.testOutputFields = schema.outputs || []
        if (schema.sampleParamsJson) schema.sampleParams = parseExactJson(schema.sampleParamsJson)
        this.appendWarnings(warnings, schema.diagnostics)
        var schemaFields = schemaFieldsToTestFields(schema.inputs)
        // 与规则详情测试弹窗共用 Schema、字段转换和嵌套样例生成逻辑。
        if (this.isExperiment && !schemaFields.length && schema.inputs.length) {
          warnings.push('缺少有效字段路径，无法生成字段化入参。请在 JSON 编辑中核对输入。')
          this.inputMode = 'json'
        }
        if (schemaFields.length > 0) {
          const defaults = this.isProduction ? {} : offlineDefaults()
          const schemaParams = schemaFields.map((field) => {
            const sample = readParamPath(schema.sampleParams, field.fieldName)
            const initial = field.refType === 'SYSTEM' ? defaults[field.fieldName]
              : sample !== undefined ? sample : field.sourceType === 'MODEL' ? undefined
                : this.isExperiment && (field.sourceType === 'INPUT' || !field.sourceType)
                  ? flattenSchemaSample([field], {})[field.fieldName] : null
            return {
              key: field.fieldName,
              label: field.fieldLabel,
              value: previousValues.has(field.fieldName)
                ? previousValues.get(field.fieldName)
                : this.caseDisplayValue(initial),
              type: field.fieldType,
              refType: field.refType || '',
              sourceType: field.sourceType || '',
              example: field.exampleValue || '',
              fromVar: true,
              options: this.inputOptions(field),
            }
          })
          this.commitInputLoad(
            requestId,
            ruleId,
            this.mergeManualParams(schemaParams, manualParams),
            'SCHEMA',
            warnings
          )
          return
        }
        if (Object.keys(schema.sampleParams).length > 0) {
          var flattenedSample = this.flattenCaseParams(schema.sampleParams)
          var sampleParams = Object.keys(flattenedSample).map((key) => ({
            key: key,
            label: '',
            value: previousValues.has(key)
              ? previousValues.get(key)
              : this.caseDisplayValue(flattenedSample[key]),
            type: this.valueType(flattenedSample[key]),
            refType: '',
            example: '',
            fromVar: false,
            options: [],
          }))
          this.commitInputLoad(
            requestId,
            ruleId,
            this.mergeManualParams(sampleParams, manualParams),
            'SCHEMA',
            warnings
          )
          return
        }
        if (raw.generatedExamples || source || this.isProduction || this.isExperiment) {
          this.commitInputLoad(requestId, ruleId, manualParams, 'SCHEMA', warnings)
          return
        }
      } catch (e) {
        if (!this.isActiveInputRequest(requestId, ruleId)) return
        if (source || this.isProduction || this.isExperiment) {
          this.inputLoadState = 'ERROR'
          this.inputLoadError = this.requestErrorMessage(e, '所选版本的测试字段读取失败')
          return
        }
        warnings.push(
          '统一测试结构加载失败：' +
            this.requestErrorMessage(e, '服务暂时不可用')
        )
      }

      try {
        var fields = await this.loadInputFieldsFromServer(ruleId)
        if (!this.isActiveInputRequest(requestId, ruleId)) return
        if (fields.length > 0) {
          var fallbackParams = await this.buildInputFieldParams(
            fields,
            previousValues,
            warnings
          )
          if (!this.isActiveInputRequest(requestId, ruleId)) return
          this.commitInputLoad(
            requestId,
            ruleId,
            this.mergeManualParams(fallbackParams, manualParams),
            'FALLBACK',
            warnings
          )
          return
        }
        this.params = manualParams
        this.inputLoadState = 'EMPTY'
        this.inputLoadSource = 'FALLBACK'
        this.inputLoadWarnings = this.uniqueMessages(warnings)
      } catch (e) {
        if (!this.isActiveInputRequest(requestId, ruleId)) return
        const fallbackMessage = this.requestErrorMessage(
          e,
          '规则输入字段服务暂时不可用'
        )
        if (schemaSucceeded) {
          warnings.push('规则输入字段回退加载失败：' + fallbackMessage)
          this.params = manualParams
          this.inputLoadState = 'EMPTY'
          this.inputLoadSource = 'SCHEMA'
          this.inputLoadWarnings = this.uniqueMessages(warnings)
          return
        }
        this.params = manualParams
        this.inputLoadState = 'ERROR'
        this.inputLoadError = '规则输入字段加载失败：' + fallbackMessage
        this.inputLoadWarnings = this.uniqueMessages(warnings)
      }
    },
    async loadInputFieldsFromServer(ruleId = this.selectedRuleId) {
      var res = await listInputFields(ruleId)
      var fields = this.unwrapResponse(res)
      return Array.isArray(fields)
        ? fields.filter(function (field) {
            return field && (field.scriptName || field.fieldName)
          })
        : []
    },
    async buildInputFieldParams(fields, previousValues, warnings) {
      var params = []
      var seenKeys = new Set()
      for (var i = 0; i < fields.length; i++) {
        var field = fields[i]
        var key = field.scriptName || field.fieldName
        if (!key || seenKeys.has(key)) continue
        var fieldType = await this.resolveInputFieldType(field, warnings)
        var param = {
          key: key,
          label: field.fieldLabel || field.fieldName || key,
          value:
            previousValues && previousValues.has(key)
              ? previousValues.get(key)
              : this.sampleValueForInputField(field, fieldType),
          type: fieldType,
          refType: field.refType || '',
          example: '',
          fromVar: true,
          options: [],
        }
        if (param.type === 'ENUM') {
          try {
            var optionResponse =
              field.refType === 'DATA_OBJECT'
                ? await getDataObjectFieldOptions(field.varId)
                : await getVariableOptions(field.varId)
            param.options = this.unwrapResponse(optionResponse) || []
          } catch (e) {
            warnings.push(
              `${param.label}的枚举选项加载失败，可手工输入后继续测试`
            )
          }
        }
        params.push(param)
        seenKeys.add(key)
      }
      return params
    },
    async applyInputFieldsToParams(fields) {
      var previousParams = this.params.map((param) => ({ ...param }))
      var previousValues = new Map(
        previousParams
          .filter((param) => param.key)
          .map((param) => [param.key, param.value])
      )
      var warnings = []
      var structured = await this.buildInputFieldParams(
        fields,
        previousValues,
        warnings
      )
      this.params = this.mergeManualParams(
        structured,
        previousParams.filter((param) => !param.fromVar)
      )
      this.inputLoadWarnings = this.uniqueMessages([
        ...this.inputLoadWarnings,
        ...warnings,
      ])
      return structured.length
    },
    async resolveInputFieldType(field, warnings = []) {
      var fieldType = field && field.fieldType ? field.fieldType : 'STRING'
      if (!field || field.refType !== 'MODEL' || !field.varId) return fieldType
      try {
        var res = await getModel(field.varId)
        var model = this.unwrapResponse(res)
        var outputs =
          model && Array.isArray(model.outputFields) ? model.outputFields : []
        if (outputs.length === 1 && outputs[0].fieldType) {
          return outputs[0].fieldType
        }
      } catch (e) {
        warnings.push(
          `${field.fieldLabel || field.fieldName || '模型字段'}的输出类型加载失败，暂按${fieldType}测试`
        )
      }
      return fieldType
    },
    sampleValueForInputField(field, fieldType) {
      if (
        field &&
        field.exampleValue !== undefined &&
        field.exampleValue !== null &&
        field.exampleValue !== ''
      ) {
        return field.exampleValue
      }
      if (
        field &&
        field.defaultValue !== undefined &&
        field.defaultValue !== null &&
        field.defaultValue !== ''
      ) {
        return field.defaultValue
      }
      return sampleValueForVarType(
        fieldType || (field && (field.fieldType || field.varType))
      )
    },
    addParam() {
      this.params.push({
        key: '',
        label: '',
        value: '',
        type: 'STRING',
        example: '',
        fromVar: false,
        options: [],
      })
    },
    inputOptions(field) {
      return field.validValues.map(item => {
        const value = item?.optionValue ?? item
        let optionValue = value
        if (['BOOLEAN', 'BOOL'].includes(field.fieldType)) {
          optionValue = ['true','1'].includes(String(value).toLowerCase())
        } else if (this.isNumberType(field.fieldType)) optionValue = String(value)
        const optionLabel = item?.optionLabel ? item.optionLabel + ' (' + value + ')' : String(value)
        return { optionValue, optionLabel }
      })
    },
    complexType(type) { return ['LIST', 'ARRAY', 'VECTOR', 'OBJECT', 'MAP'].includes(type) },
    validateComplex(type, key, value) {
      if (value == null || !this.complexType(type)) return
      if (['LIST', 'ARRAY', 'VECTOR'].includes(type)) {
        if (!Array.isArray(value)) throw new Error('字段 ' + key + ' 请输入 JSON 数组')
      } else if (typeof value !== 'object' || Array.isArray(value) || isExactNumber(value)) {
        throw new Error('字段 ' + key + ' 请输入 JSON 对象')
      }
    },
    complexFieldError(param) {
      try { this.buildFormParamMap([param]); return '' } catch (error) { return error.message }
    },
    parseInputJson() {
      const value = parseExactJson(this.paramsJson)
      if (!value || typeof value !== 'object' || Array.isArray(value) || isExactNumber(value)) throw new Error('输入参数必须是 JSON 对象')
      for (const field of this.runFields) {
        this.validateComplex(field.valueType, field.scriptName, readParamPath(value, field.scriptName))
      }
      return value
    },
    updateInputJson(value) {
      this.paramsJson = value
      // 与测试弹窗一样，主动替换内容时重建编辑器，避免沿用上次输入事件的编辑状态。
      this.inputEditorKey++
    },
    replaceParamsFromValues(values) {
      const existing = Object.create(null)
      this.params.forEach((param) => { existing[param.key] = param })
      this.params = this.flattenCaseParamEntries(values, existing).map(({ key, value, path }) => {
        const display = this.caseDisplayValue(value)
        return { key, label: '', type: this.valueType(value), example: '', fromVar: false, options: [],
          ...existing[key], value: display, caseValue: value, caseDisplay: display, caseKey: key, casePath: path, fromCase: true }
      })
    },
    switchInputMode(mode) {
      if (mode === this.inputMode) return
      try {
        if (mode === 'json') this.updateInputJson(stringifyExactJson(this.buildFormParamMap(), 2))
        else this.replaceParamsFromValues(this.parseInputJson())
        this.inputMode = mode
      } catch (error) { this.notifyWarning(error.message) }
    },
    async loadRequestSample() {
      const ruleId = this.selectedRuleId
      const inputRequest = this.inputLoadRequestId
      if (this.testCasesError) await this.loadTestCases()
      if (!this.isActiveInputRequest(inputRequest, ruleId) || this.activeTestTab !== 'test') return
      if (this.testCasesError) { this.notifyError(this.testCasesError); return }
      for (const sample of this.testCases) {
        if (sample.status != null && Number(sample.status) !== 1) continue
        let values
        try { values = parseExactJson(sample.requestJson).params }
        catch { continue }
        if (!values || typeof values !== 'object' || Array.isArray(values) || isExactNumber(values)) continue
        this.fillSample(values)
        this.notifySuccess('已载入样例：' + sample.scenarioName)
        return
      }
      this.notifyInfo('当前规则暂无可用的样例请求')
    },
    async generateMock() {
      const source = this.selectedExecutionSource
      if (!source || this.generatingMock || this.inputLoadState !== 'READY') return
      const ruleId = this.selectedRuleId
      const inputRequest = this.inputLoadRequestId
      const session = this.testCaseEditSession
      this.generatingMock = true
      try {
        const { data } = await generateTestInput(ruleId, { executionSource: source, projectId: this.selectedProjectId || undefined })
        if (this.activeTestTab !== 'test' || !this.isActiveInputRequest(inputRequest,ruleId) || session !== this.testCaseEditSession) return
        requireExecutionIdentity(data.executionIdentity,ruleId,source)
        if (this.inputExecutionIdentity?.modelDigest && data.executionIdentity.modelDigest !== this.inputExecutionIdentity.modelDigest) throw new Error('测试版本已更新，请重新加载字段')
        const values = parseExactJson(data.paramsJson)
        this.fillSample(values)
      } catch (e) { this.notifyError(this.requestErrorMessage(e, '测试输入生成失败')) }
      finally { this.generatingMock = false }
    },
    openCaseTools() {
      this.caseToolsVisible = true
      if (!this.batchExecuting && !this.testCaseSaving) this.loadTestCases({ preserveSelection: true })
    },
    async onWorkspaceTabChange(tab) {
      this.caseToolsVisible = false
      if (tab !== 'test' || !this.selectedRuleId || this.batchExecuting || this.restoringRun || this.testCaseLoading) return
      await this.loadTestCases({ preserveSelection: true })
    },
    syncCatalogDefault(row, json, originalJson) {
      if (row.type !== 'RULE' || String(this.selectedRuleId) !== String(row.ownerId)) return
      if (this.isExperiment || this.isProduction || this.loadedTestCase || this.testCaseLoading || this.exampleHint) return
      const next = parseExactJson(json)
      if (originalJson != null) {
        try {
          const original = parseExactJson(originalJson)
          const current = this.buildParamMap()
          for (const key of ['create_time', 'trace_id']) {
            if (!Object.hasOwn(next, key) && Object.hasOwn(current, key)) next[key] = current[key]
            if (!Object.hasOwn(original, key)) delete current[key]
          }
          if (stringifyExactJson(current) !== stringifyExactJson(original)) return
        } catch { return }
      }
      this.fillSample(next)
    },
    async openCatalogCase(row) {
      if (row.type !== 'RULE' || !['CASE', 'DEFAULT'].includes(row.source) || !row.ownerId) return
      const sequence = ++this.restoreSequence
      this.restoringRun = true
      try {
        const [{ data: rule }, sample] = await Promise.all([
          getDefinition(row.ownerId),
          row.source === 'DEFAULT' ? readCatalogSample(row, false) : listApiScenarios(row.ownerId),
        ])
        if (sequence !== this.restoreSequence || this.activeTestTab !== 'cases') return
        if (String(rule?.id) !== String(row.ownerId)) throw new Error('用例所属规则已变更，请刷新用例列表')
        const cases = row.source === 'CASE' ? sample.data : undefined
        const saved = cases?.find(item => String(item.id) === String(row.id))
        // 目录只存所属资源与样例 ID。先取原配置核对，不能把工作区自动生成的样例当作已保存的输入。
        if (row.source === 'CASE') {
          if (!saved) throw new Error('用例已不存在，请刷新用例列表')
          this.readCaseInput(saved, rule.id)
        }
        const defaults = row.source === 'DEFAULT' ? parseExactJson(sample.text) : null
        const sameRule = !this.isExperiment && String(this.selectedRuleId) === String(rule.id)
        const preferredSource = (sameRule && this.selectedTestSourceValue) || (saved?.revisionId ? 'REVISION:' + saved.revisionId : '')
        this.restoringTab = true
        this.activeTestTab = 'test'
        this.restoringTab = false
        this.targetType = 'RULE'
        this.runMode = 'OFFLINE'
        if (!sameRule) {
          const currentProject = rule.projectId && String(rule.projectId) === String(this.contextProjectId)
          this.ruleScope = rule.scope === 'GLOBAL' ? 'GLOBAL' : currentProject ? 'PROJECT' : 'ALL'
          this.selectedProjectId = this.ruleScope === 'ALL' ? null : this.contextProjectId
        }
        this.ruleListRequestId++
        this.ruleListLoading = false
        this.ruleListError = ''
        this.selectedRuleId = rule.id
        this.rules = [rule]
        await this.onRuleChange(null, { preferredSource, cases })
        if (sequence !== this.restoreSequence || !this.testContextReady || this.isExperiment || String(this.selectedRuleId) !== String(rule.id)) return
        if (saved) await this.applyTestCase(saved, false)
        else this.fillSample(defaults)
      } catch (error) {
        if (sequence === this.restoreSequence) this.notifyError(this.requestErrorMessage(error, '用例加载失败，请刷新列表'))
      } finally {
        if (sequence === this.restoreSequence) this.restoringRun = false
      }
    },
    handleClear() {
      this.releaseTestCase(true)
      if (this.runFields.some(field => field.scriptName === 'trace_id')) {
        const values = offlineDefaults()
        this.params = this.params.filter(p => p.fromVar).map(p => ({
          ...p, value: p.refType === 'SYSTEM' ? values[p.key] : p.sourceType === 'MODEL' ? undefined : null,
          fromCase: false,
        }))
        this.updateInputJson(stringifyExactJson(this.buildFormParamMap(), 2))
      } else {
        this.params = []
        this.updateInputJson('{}')
      }
      this.invalidateRun()
      this.resetExecutionState()
    },
    handleClearParams() {
      this.handleClear()
    },
    unwrapResponse(res) {
      if (res && Object.prototype.hasOwnProperty.call(res, 'data'))
        return res.data
      return res
    },
    resetInputLoadState() {
      this.applyTestDesign(null)
      this.runFields = []
      this.testRuntimeNodes = []
      this.inputExecutionIdentity = null
      ++this.inputLoadRequestId
      this.inputLoadState = 'IDLE'
      this.inputLoadError = ''
      this.inputLoadSource = ''
      this.inputLoadWarnings = []
    },
    resetExecutionState() {
      this.executing = false
      this.result = null
      this.lastRawResponse = null
      this.lastRawResponseJson = ''
      this.testValidation = { status: 'NOT_EVALUATED', message: '执行后查看预期校验', checks: [], diffs: [] }
      this.executedInputParamsJson = ''
    },
    isActiveInputRequest(requestId, ruleId) {
      return (
        requestId === this.inputLoadRequestId &&
        String(ruleId) === String(this.selectedRuleId)
      )
    },
    isActiveRuleContext(contextRequestId, ruleId) {
      return (
        String(ruleId) === String(this.selectedRuleId) &&
        (contextRequestId == null ||
          contextRequestId === this.ruleContextRequestId)
      )
    },
    isActiveTestCaseRequest(requestId, ruleId) {
      return (
        requestId === this.testCasesRequestId &&
        String(ruleId) === String(this.selectedRuleId)
      )
    },
    isActiveBatchExecution(requestId, ruleId) {
      return (
        requestId === this.batchExecutionRequestId &&
        String(ruleId) === String(this.selectedRuleId)
      )
    },
    commitInputLoad(requestId, ruleId, params, source, warnings) {
      if (!this.isActiveInputRequest(requestId, ruleId)) return false
      this.params = params
      this.inputLoadState = params.length ? 'READY' : 'EMPTY'
      this.inputLoadError = ''
      this.inputLoadSource = source
      this.inputLoadWarnings = this.uniqueMessages(warnings)
      return true
    },
    mergeManualParams(structured, manual) {
      const result = structured.map((param) => ({ ...param }))
      const keys = new Set(result.map((param) => param.key).filter(Boolean))
      manual.forEach((param) => {
        if (!param.key || keys.has(param.key)) return
        result.push({ ...param })
        keys.add(param.key)
      })
      return result
    },
    appendWarnings(target, warnings) {
      ;(warnings || []).forEach((warning) => {
        const message =
          typeof warning === 'string'
            ? warning
            : warning && (warning.message || warning.code)
        if (message) target.push(message)
      })
    },
    uniqueMessages(messages) {
      return Array.from(
        new Set((messages || []).filter((message) => String(message).trim()))
      )
    },
    addContextWarning(message) {
      if (message && !this.contextWarnings.includes(message)) {
        this.contextWarnings.push(message)
      }
    },
    requestErrorMessage(error, fallback) {
      const responseMessage =
        error &&
        error.response &&
        error.response.data &&
        error.response.data.message
      const message = responseMessage || (error && error.message)
      return message && String(message).trim() ? String(message) : fallback
    },
    notifyInfo(message) {
      if (this.$message && this.$message.info) this.$message.info(message)
    },
    notifyWarning(message) {
      if (this.$message && this.$message.warning) this.$message.warning(message)
    },
    notifyError(message) {
      if (this.$message && this.$message.error) this.$message.error(message)
    },
    notifySuccess(message) {
      if (this.$message && this.$message.success) this.$message.success(message)
    },
    buildParamMap() {
      return this.inputMode === 'json' ? this.parseInputJson() : this.buildFormParamMap()
    },
    buildFormParamMap(params = this.params) {
      const paramMap = Object.create(null)
      for (const p of params) {
        if (!p.key && !p.fromCase) continue
        let val = p.value
        if (p.fromCase && p.key === p.caseKey && Object.is(val, p.caseDisplay)) {
          val = val === undefined ? undefined : cloneExactJson(p.caseValue)
        } else if (this.isNumberType(p.type) && val !== '' && val != null) {
          val = isExactNumber(val) ? val : createExactNumber(typeof val === 'number' ? exactNumberText(val) : String(val))
        } else if (['BOOLEAN', 'BOOL'].includes(p.type) && val !== '' && val != null) {
          val = val === true || val === 'true'
        } else if (this.complexType(p.type) && typeof val === 'string' && val !== '') {
          val = parseExactJson(val)
        }
        if (val === undefined) continue
        if (p.fromVar && val === '' && p.type !== 'STRING') val = null
        this.validateComplex(p.type, p.key, val)
        this.setParamValue(paramMap, p.key, val, p.fromCase && p.key === p.caseKey ? p.casePath : null)
      }
      return paramMap
    },
    isNumberType(type) {
      return (
        [
          'NUMBER',
          'INTEGER',
          'DOUBLE',
          'FLOAT',
          'DECIMAL',
          'LONG',
          'PROBABILITY',
          'BIGDECIMAL',
          'BYTE',
          'SHORT',
          'INT',
        ].indexOf(type) >= 0
      )
    },
    setParamValue(target, key, value, sourcePath = null) {
      const set = (object, name, data) => Object.defineProperty(object, name, { value: data, writable: true, enumerable: true, configurable: true })
      if (!sourcePath && (!key || key.indexOf('.') < 0)) {
        set(target, key, value)
        return
      }
      var parts = sourcePath || key.split('.').filter(Boolean)
      if (parts.length === 0) return
      var cur = target
      for (var i = 0; i < parts.length - 1; i++) {
        if (
          !Object.hasOwn(cur, parts[i]) || !cur[parts[i]] ||
          typeof cur[parts[i]] !== 'object' ||
          Array.isArray(cur[parts[i]])
        ) {
          set(cur, parts[i], Object.create(null))
        }
        cur = cur[parts[i]]
      }
      set(cur, parts[parts.length - 1], value)
    },
    ruleOptionLabel(rule) {
      if (!rule) return ''
      if (this.isExperiment) return [rule.experimentName, rule.experimentCode].filter(Boolean).join(' · ')
      const name = rule.ruleName || ''
      const code = rule.ruleCode ? ' (' + rule.ruleCode + ')' : ''
      if (rule.scope === 'GLOBAL') return '[全局] ' + name + code
      const project =
        this.projects.find(
          (item) => String(item.id) === String(rule.projectId)
        ) || {}
      const identity = [
        rule.projectName || project.projectName,
        rule.projectCode || project.projectCode,
      ].filter((part) => part != null && String(part).trim())
      const prefix = identity.length ? '[' + identity.join(' / ') + '] ' : ''
      return prefix + name + code
    },
    mtl(t) {
      return (
        {
          TABLE: '决策表',
          TREE: '决策树',
          FLOW: '决策流',
          RULE_SET: '规则集',
          CROSS: '交叉表',
          SCORE: '评分卡',
          CROSS_ADV: '复杂交叉表',
          SCORE_ADV: '复杂评分卡',
          SCRIPT: 'QL脚本',
        }[t] || t
      )
    },
    formatJson(obj) {
      if (obj === null || obj === undefined) return '(空)'
      try {
        if (typeof obj === 'string') {
          return JSON.stringify(JSON.parse(obj), null, 2)
        }
        return JSON.stringify(obj, null, 2)
      } catch (e) {
        return String(obj)
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.rule-test-page {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.test-page-tabs, .test-workspace {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}
.test-page-tabs > :deep(.el-tabs__content) {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}
.test-management { overflow: auto; }
.execution-identity {
  display: grid;
  gap: 4px;
  font-size: 12px;
  padding: 12px;
  line-height: 1.6;
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
  overflow-wrap: anywhere;
}
.run-heading, .run-status {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  flex-shrink: 0;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  padding-bottom: 12px;
  overflow-wrap: anywhere;
}
.run-heading > span { flex: 1 1 240px; }
.run-heading .production-note { color: var(--tianshu-warning-text); }
.run-field { margin-top: 8px; font-size: 12px; overflow-wrap: anywhere; }
.test-workspace > :deep(.execution-impact) { max-height: 24vh; overflow: auto; flex-shrink: 0; }
.test-layout {
  display: flex;
  flex: 1;
  gap: 16px;
  min-height: 0;
  overflow: hidden;
}
.test-left {
  flex: 0 0 480px;
  min-width: 380px;
  min-height: 0;
  padding-bottom: 8px;
  overflow-x: hidden;
  overflow-y: auto;
}
.input-parameters-title,
.input-mode-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.input-mode-toolbar {
  justify-content: space-between;
  margin-bottom: 12px;
}
.input-parameters-title { justify-content: space-between; }
.input-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0; max-width: 100%; }
.input-actions .el-button { margin: 0; max-width: 100%; height: auto; min-height: var(--el-component-size-small); white-space: normal; }
.input-actions .el-button :deep(span) { overflow-wrap: anywhere; }
.rule-info summary { cursor: pointer; font-size: 12px; color: var(--tianshu-text-secondary); }
.rule-info[open] summary { margin-bottom: 8px; }
.input-panel-loading { display: grid; min-height: 96px; place-items: center; }
.result-loading { display: grid; flex: 1; min-height: 160px; place-items: center; }
.input-json-editor {
  margin-top: 12px;
}
.input-json-error {
  margin-top: 8px;
  color: var(--tianshu-danger-text);
  font-size: 12px;
}
.test-actions {
  position: sticky;
  bottom: 0;
  z-index: 1;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin-top: 16px;
  padding: 12px 8px;
  background: var(--tianshu-bg-surface);

  .el-button + .el-button {
    margin-left: 0;
  }
}
.test-timeout-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-inline-end: auto;
  color: var(--tianshu-text-secondary);
}
.test-timeout-unit {
  color: var(--tianshu-text-tertiary);
}
.test-timeout-input {
  width: 108px;
}
.fixed-case-empty {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 20px;
}
.case-offline-warning { margin-bottom: 12px; }
.case-binding-note {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  line-height: 1.6;
  margin-block-start: 4px;
  overflow-wrap: anywhere;
}
.case-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.case-actions .el-button { margin: 0; }
.batch-actions { margin-top: 12px; color: var(--tianshu-text-secondary); font-size: 12px; }
.case-state {
  padding: 12px 0;
  color: var(--tianshu-text-tertiary);
  text-align: center;
}
.case-state-error {
  color: var(--tianshu-danger-text);
}
.fixed-case-list {
  max-height: 168px;
  overflow: auto;
}
.fixed-case-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 0;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.batch-result-table {
  margin-top: 12px;
}
.test-validation-result {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 16px;
  padding: 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-soft);
  overflow-wrap: anywhere;

  > div {
    flex-basis: 100%;
  }
}
.diff-pass {
  color: var(--tianshu-success-text);
}
.diff-lines {
  max-height: 96px;
  overflow: auto;
  color: var(--tianshu-danger-text);
  font-size: 12px;
  line-height: 1.6;
}
.trace-filter-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  flex: 0 0 auto;
  gap: 8px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.test-right {
  flex: 1;
  min-width: 0;
  min-height: 0;
}
.test-result-card {
  height: 100%;
  margin-bottom: 0;
  overflow: auto;
  display: block;
}
.trace-tabs {
  display: block;
  height: auto;
  margin-top: 8px;
}
.trace-tabs :deep(.el-tabs__content),
.trace-tabs :deep(.el-tab-pane) {
  height: auto;
  min-height: 0;
  overflow: visible;
}
.rule-info {
  margin-top: 12px;
}
.test-setup-state {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-top: 10px;
  padding: 10px 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-soft);
}
.test-setup-state strong,
.test-setup-state span {
  display: block;
}
.test-setup-state strong {
  color: var(--tianshu-text-primary);
  font-size: 12px;
}
.test-setup-state span {
  margin-top: 3px;
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
  line-height: 1.45;
}
.test-setup-state.is-error,
.input-load-state.is-error {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
}
.test-setup-state.is-error strong,
.input-load-state.is-error :deep(.guidance-heading) {
  color: var(--tianshu-danger-text);
}
.input-load-state.is-ready {
  border-color: var(--tianshu-success-border);
  background: var(--tianshu-success-bg);
}
.input-load-state.is-ready :deep(.guidance-heading) {
  color: var(--tianshu-success-text);
}
.input-load-state.is-loading {
  border-color: var(--tianshu-info-border);
  background: var(--tianshu-info-bg);
}
.input-load-state, .input-load-warnings + .el-form { margin-block-start: 12px; }
.input-load-state { margin-bottom: 12px; }

.input-load-warnings,
.context-load-warnings {
  margin: 8px 0 0;
  padding: 8px 10px 8px 28px;
  border-radius: 5px;
  background: var(--tianshu-warning-bg);
  color: var(--tianshu-warning-text);
  font-size: 11px;
  line-height: 1.55;
}
.param-row {
  display: flex;
  align-items: center;
  margin-bottom: 8px;
}
.complex-row {
  flex-wrap: wrap;
  row-gap: 4px;
  .param-key { flex: 1; }
  .param-value { flex: 0 0 100%; order: 1; }
}
.param-key {
  flex: 0 1 140px;
  min-width: 0;
  margin-right: 8px;
}
.param-label {
  flex: 0 1 auto;
  max-width: 32%;
  overflow-wrap: anywhere;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  margin-right: 8px;
  white-space: normal;
}
.param-value {
  flex: 1;
  min-width: 0;
}
.result-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 300px;
}
.result-section-title {
  font-weight: bold;
  font-size: 13px;
  margin-bottom: 8px;
  color: var(--tianshu-text-primary);
}
.result-section-title.is-error {
  color: var(--tianshu-danger-text);
}
.result-section-title.is-throttled {
  color: var(--tianshu-warning-text);
}
.result-pre {
  background: var(--tianshu-bg-muted);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  color: var(--tianshu-text-primary);
  padding: 12px;
  font-size: 13px;
  line-height: 1.5;
  overflow: auto;
  max-height: 300px;
  white-space: pre-wrap;
  word-break: break-all;
}
.result-pre.is-error {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.result-pre.is-throttled {
  border-color: var(--tianshu-warning-border);
  background: var(--tianshu-warning-bg);
  color: var(--tianshu-warning-text);
}
.trace-tree-wrap {
  padding: 8px 0;
}
@media screen and (max-width: 1000px) {
  .rule-test-page,
  .test-page-tabs,
  .test-workspace,
  .test-layout,
  .test-left,
  .test-right,
  .test-result-card,
  .test-result-content,
  .trace-section,
  .trace-tabs {
    height: auto;
  }
  .test-layout {
    flex: none;
    flex-direction: column;
    overflow: visible;
  }
  .test-left,
  .test-result-card,
  .test-result-content,
  .trace-section {
    overflow: visible;
  }
  .test-left {
    flex: none;
    min-width: 0;
  }
  .trace-tabs {
    display: block;
    flex: none;
  }
  .trace-tabs :deep(.el-tabs__content) {
    overflow: visible;
  }
  .trace-tabs :deep(#pane-json),
  .trace-tabs :deep(#pane-tree) {
    height: auto;
    overflow: visible;
  }
  .trace-tree-wrap {
    min-height: 0;
  }
}
</style>
