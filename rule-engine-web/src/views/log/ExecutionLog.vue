<template>
  <div class="uiue-list-page management-list-page">
    <el-alert
      v-if="contextError"
      class="context-error"
      title="无法加载当前项目"
      :description="contextError"
      type="error"
      show-icon
      :closable="false"
    />
    <el-tabs
      v-model="activeView"
      class="log-view-tabs"
      @tab-click="handleViewChange"
    >
      <el-tab-pane label="执行明细" name="logs" />
      <el-tab-pane label="规则集命中统计" name="ruleSetStats" />
      <el-tab-pane v-if="canViewRuntime" label="运行状态" name="runtime" />
    </el-tabs>
    <div class="management-table-region" v-if="activeView === 'logs'">
      <dismissible-guidance tag="p" guide-id="log.outcome" label="执行结果说明">仅展示本人及明确授权的执行记录。执行成功表示规则运行完成，不等于业务通过；通过、拒绝或人工审核等业务结论请查看输出结果。</dismissible-guidance>
      <div class="uiue-search-container uiue-filter-toolbar">
        <el-form :inline="true" size="small" @keyup.enter="handleQuery">
          <el-form-item label="来源" style="width: 150px">
            <el-select
              v-model="qp.source"
              clearable
              placeholder="全部"
              @change="onSourceChange"
            >
              <el-option label="服务端" value="SERVER" />
              <el-option label="客户端" value="CLIENT" />
            </el-select>
          </el-form-item>
          <el-form-item label="项目编码">
            <project-filter-select
              v-model:value="qp.projectCode"
              field="projectCode"
              placeholder="输入项目编码"
              style="width: 150px"
              @change="onProjectChange"
            />
          </el-form-item>
          <el-form-item label="项目名称">
            <project-filter-select
              v-model:value="qp.projectName"
              field="projectName"
              placeholder="输入项目名称"
              style="width: 150px"
            />
          </el-form-item>
          <el-form-item label="规则">
            <remote-filter-select
              :value="qp.ruleCode"
              @update:value="updateRuleCode"
              :fetch-options="fetchRuleOptions"
              option-label-key="ruleName"
              option-value-key="ruleCode"
              allow-free-input
              placeholder="全部规则"
            />
          </el-form-item>
          <el-form-item label="模型类型" style="width: 170px">
            <el-select v-model="qp.modelType" clearable placeholder="全部类型">
              <el-option label="决策表" value="TABLE" />
              <el-option label="决策树" value="TREE" />
              <el-option label="决策流" value="FLOW" />
              <el-option label="规则集" value="RULE_SET" />
              <el-option label="交叉表" value="CROSS" />
              <el-option label="评分卡" value="SCORE" />
              <el-option label="复杂交叉表" value="CROSS_ADV" />
              <el-option label="复杂评分卡" value="SCORE_ADV" />
              <el-option label="脚本" value="SCRIPT" />
            </el-select>
          </el-form-item>
          <el-form-item label="鉴权方式">
            <el-select
              v-model="qp.authType"
              clearable
              placeholder="全部方式"
              style="width: 130px"
            >
              <el-option label="兼容令牌" value="LEGACY_TOKEN" />
              <el-option label="账号密码" value="BASIC" />
              <el-option label="API Key" value="API_KEY" />
              <el-option label="HMAC-SHA256" value="HMAC_SHA256" />
            </el-select>
          </el-form-item>
          <el-form-item label="鉴权编码"
            ><el-input
              v-model="qp.authCode"
              clearable
              placeholder="如 BASIC_MAIN"
              style="width: 150px"
          /></el-form-item>
          <el-form-item label="Token 编码"
            ><el-input
              v-model="qp.tokenCode"
              clearable
              placeholder="如 TOKEN_..."
              style="width: 160px"
          /></el-form-item>
          <execution-version-filter v-model="qp" />
          <el-form-item label="Trace ID"
            ><el-input
              v-model="qp.traceId"
              clearable
              placeholder="完整 trace_id"
              style="width: 250px"
          /></el-form-item>
          <el-form-item label="时间范围">
            <el-date-picker
              :default-time="
                ['00:00:00', '23:59:59'].map((d) =>
                  dayjs(d, 'hh:mm:ss').toDate()
                )
              "
              :shortcuts="pickerOptions && pickerOptions.shortcuts"
              :disabled-date="pickerOptions && pickerOptions.disabledDate"
              :cell-class-name="pickerOptions && pickerOptions.cellClassName"
              v-model="timeRange"
              type="datetimerange"
              range-separator="-"
              start-placeholder="开始时间"
              end-placeholder="结束时间"
              value-format="YYYY-MM-DD HH:mm:ss"
              size="small"
              style="width: 360px"
            ></el-date-picker>
          </el-form-item>
          <el-form-item>
            <el-button
              type="primary"
              @click="handleQuery"
              >查询</el-button
            >
            <el-button @click="resetQuery">重置</el-button>
          </el-form-item>
        </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <table-column-settings v-model="tableColumnOrders.logColumns" :columns="logColumns" storage-key="tianshu:table-columns:execution-log" />
        </div>
      </div>
      </div>
      <el-table class="management-table" show-overflow-tooltip
        :data="list"
        border
        size="small"
        :aria-busy="loading"
        :empty-text="loadError || '暂无数据'"
        style="width: 100%"
      >
        <template v-for="columnKey in (tableColumnOrders.logColumns || logColumns.map(column => column.key))" :key="columnKey">
        <el-table-column v-if="columnKey === 'project'"
          prop="projectCode"
          label="项目"
          min-width="120"
          show-overflow-tooltip
        >
          <template v-slot="{ row }">{{
            projectMap[row.projectCode] || row.projectCode || '-'
          }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'rule'"
          prop="ruleCode"
          label="规则编码"
          min-width="140"
          show-overflow-tooltip
        >
          <template v-slot="{ row }">{{
            ruleMap[row.ruleCode] || row.ruleCode
          }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'traceId'"
          prop="traceId"
          label="会话 trace"
          min-width="190"
          show-overflow-tooltip
        />
        <el-table-column v-if="columnKey === 'model'"
          prop="modelType"
          label="模型类型"
          min-width="80"
          align="center"
        >
          <template v-slot="{ row }">{{
            modelTypeMap[row.modelType] || row.modelType
          }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'source'"
          prop="source"
          label="来源"
          min-width="70"
          align="center"
        >
          <template v-slot="{ row }"
            ><el-tag
              :type="sourceTagType(row.source)"
              size="small"
              >{{ row.source === 'SERVER' ? '服务端' : '客户端' }}</el-tag
            ></template
          >
        </el-table-column>
        <el-table-column v-if="columnKey === 'authCode'"
          prop="authCode"
          label="鉴权编码"
          min-width="130"
          show-overflow-tooltip
        >
          <template v-slot="{ row }">
            <div>{{ row.authCode || '-' }}</div>
            <div class="auth-type-text">{{ authTypeLabel(row.authType) }}</div>
          </template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'tokenCode'"
          prop="tokenCode"
          label="Token 编码"
          min-width="170"
          show-overflow-tooltip
        />
        <el-table-column v-if="columnKey === 'success'"
          prop="success"
          label="结果"
          min-width="65"
          align="center"
        >
          <template v-slot="{ row }"
            ><el-tag
              :type="row.success === 1 ? 'success' : 'danger'"
              size="small"
              >{{ row.success === 1 ? '成功' : '失败' }}</el-tag
            ></template
          >
        </el-table-column>
        <el-table-column v-if="columnKey === 'executeTimeMs'"
          prop="executeTimeMs"
          label="耗时(ms)"
          min-width="80"
          align="center"
        />
        <el-table-column v-if="columnKey === 'clientAppName'"
          prop="clientAppName"
          label="客户端"
          min-width="110"
          show-overflow-tooltip
        />
        <el-table-column v-if="columnKey === 'createTime'" prop="createTime" label="执行时间" width="150" >
          <template v-slot="{ row }">{{ formatTime(row.createTime) }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'trace'" label="追踪" width="70" align="center" >
          <template v-slot="{ row }">
            <el-tag
              v-if="hasExecutionTrace(row)"
              :type="row.success === 1 ? 'success' : 'danger'"
              size="small"
              ><el-icon><el-icon-view /></el-icon> 有</el-tag
            >
            <span v-else style="color: var(--tianshu-text-tertiary)">-</span>
          </template>
        </el-table-column>
        </template>
        <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['查看', '回放'])" align="center" fixed="right">
          <template v-slot="{ row }">
            <el-button link size="small" type="primary" @click="handleViewDetail(row)">详情</el-button>
            <el-button v-if="!hasExecutionTrace(row)" link size="small" type="warning" :loading="replayLoadingId === row.id" @click="handleReplay(row)">回溯</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        style="margin-top: 16px; text-align: right"
        v-show="!loadError"
        :disabled="loading"
        :current-page="qp.pageNum"
        :page-size="qp.pageSize"
        :total="total"
        layout="total,sizes,prev,pager,next"
        :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
        @current-change="
          (p) => {
            qp.pageNum = p
            load()
          }
        "
        @size-change="
          (s) => {
            qp.pageSize = s
            qp.pageNum = 1
            load()
          }
        "
      />
    </div>
    <div v-else-if="activeView === 'ruleSetStats'" class="rule-set-stats management-table-region">
      <div class="uiue-search-container uiue-filter-toolbar">
        <el-form :inline="true" size="small" @keyup.enter="loadRuleSetStats">
          <el-form-item label="项目编码">
            <project-filter-select
              v-model:value="qp.projectCode"
              field="projectCode"
              placeholder="输入项目编码"
              style="width: 150px"
              @change="onProjectChange"
            />
          </el-form-item>
          <el-form-item label="项目名称">
            <project-filter-select
              v-model:value="qp.projectName"
              field="projectName"
              placeholder="输入项目名称"
              style="width: 150px"
            />
          </el-form-item>
          <el-form-item label="规则集">
            <remote-filter-select
              :value="qp.ruleCode"
              @update:value="updateRuleCode"
              :fetch-options="fetchRuleSetOptions"
              option-label-key="ruleName"
              option-value-key="ruleCode"
              allow-free-input
              placeholder="全部规则集"
            />
          </el-form-item>
          <el-form-item label="时间范围">
            <el-date-picker
              :default-time="
                ['00:00:00', '23:59:59'].map((d) =>
                  dayjs(d, 'hh:mm:ss').toDate()
                )
              "
              :shortcuts="pickerOptions && pickerOptions.shortcuts"
              :disabled-date="pickerOptions && pickerOptions.disabledDate"
              :cell-class-name="pickerOptions && pickerOptions.cellClassName"
              v-model="timeRange"
              type="datetimerange"
              range-separator="-"
              start-placeholder="开始时间"
              end-placeholder="结束时间"
              value-format="YYYY-MM-DD HH:mm:ss"
              size="small"
              style="width: 360px"
            ></el-date-picker>
          </el-form-item>
          <el-form-item>
            <el-button type="primary" @click="loadRuleSetStats">查询</el-button>
            <el-button @click="resetQuery">重置</el-button>
          </el-form-item>
        </el-form>
        <div class="uiue-btn-bar">
          <div class="btn-right">
            <table-column-settings v-model="tableColumnOrders.ruleSetStatsColumns" :columns="ruleSetStatsColumns" storage-key="tianshu:table-columns:execution-log-rule-set" />
          </div>
        </div>
      </div>

      <dismissible-guidance guide-id="log.rule-set" label="规则集统计说明" popup>
        统计范围仅包含规则集；串行规则集中未执行、禁用及首条命中后跳过的规则不计入执行次数。
      </dismissible-guidance>
      <el-alert v-if="ruleSetCoverageHint(ruleSetStats.coverage)"
        :title="ruleSetCoverageHint(ruleSetStats.coverage)" type="warning" :closable="false" show-icon
        class="rule-set-coverage" data-testid="rule-set-coverage" />
      <p v-if="ruleSetStats.coverage?.queriedAt" class="rule-set-query-time">统计查询于 {{ formatTime(ruleSetStats.coverage.queriedAt) }}；新日志或历史补齐完成后，可重新查询。</p>
      <async-state
        class="management-table-region"
        :loading="ruleSetStatsLoading"
        :error="ruleSetStatsError"
        :empty="!ruleSetStats.ruleSets.length"
        empty-text="当前筛选范围内暂无规则集追踪统计"
        @retry="loadRuleSetStats"
      >
        <div class="stats-cards">
          <div class="stats-card">
            <span>规则集执行次数</span
            ><strong>{{ ruleSetStats.overview.evaluationCount || 0 }}</strong>
          </div>
          <div class="stats-card">
            <span>整体命中率</span
            ><strong>{{ ratePercent(ruleSetStats.overview.hitRate) }}</strong>
          </div>
          <div class="stats-card">
            <span>失败率</span
            ><strong>{{
              ratePercent(ruleSetStats.overview.failureRate)
            }}</strong>
          </div>
          <div class="stats-card">
            <span>平均耗时</span
            ><strong>{{
              formatCost(ruleSetStats.overview.avgCostTimeMs)
            }}</strong>
          </div>
          <div class="stats-card">
            <span>P95 耗时</span
            ><strong>{{
              formatCost(ruleSetStats.overview.p95CostTimeMs)
            }}</strong>
          </div>
          <div class="stats-card">
            <span>P99 耗时</span
            ><strong>{{
              formatCost(ruleSetStats.overview.p99CostTimeMs)
            }}</strong>
          </div>
        </div>

        <el-table show-overflow-tooltip
          :data="ruleSetStats.ruleSets"
          border
          size="small"
          class="rule-set-table management-table"
        >
          <el-table-column type="expand">
            <template v-slot="{ row }">
              <div class="item-table-title">规则集内部规则命中明细</div>
              <el-table show-overflow-tooltip
                v-if="row.items && row.items.length"
                :data="row.items"
                border
                size="small"
              >
                <el-table-column
                  prop="ruleCode"
                  label="规则编码"
                  min-width="150"
                />
                <el-table-column
                  prop="ruleName"
                  label="规则名称"
                  min-width="180"
                />
                <el-table-column
                  prop="evaluationCount"
                  label="实际执行次数"
                  min-width="110"
                  align="right"
                />
                <el-table-column
                  prop="hitCount"
                  label="命中次数"
                  min-width="90"
                  align="right"
                />
                <el-table-column label="命中率" min-width="90" align="right">
                  <template v-slot="itemScope">{{
                    ratePercent(itemScope.row.hitRate)
                  }}</template>
                </el-table-column>
                <el-table-column label="操作" align="center" fixed="right" class-name="table-operation-column"
                  :show-overflow-tooltip="false" :width="operationColumnWidth(['执行追踪树'])">
                  <template #default="itemScope">
                    <el-button link type="primary" size="small" @click.stop="openRuleSetTrace(row, itemScope.row)">执行追踪树</el-button>
                  </template>
                </el-table-column>
              </el-table>
              <el-empty
                v-else
                description="暂无实际执行的内部规则"
                :image-size="56"
              />
            </template>
          </el-table-column>
          <template v-for="columnKey in (tableColumnOrders.ruleSetStatsColumns || ruleSetStatsColumns.map(column => column.key))" :key="columnKey">
          <el-table-column v-if="columnKey === 'ruleCode'" prop="ruleCode" label="规则集编码" min-width="150" />
          <el-table-column v-if="columnKey === 'ruleName'" prop="ruleName" label="规则集名称" min-width="180" />
          <el-table-column v-if="columnKey === 'evaluationCount'"
            prop="evaluationCount"
            label="执行次数"
            min-width="90"
            align="right"
          />
          <el-table-column v-if="columnKey === 'hitCount'"
            prop="hitCount"
            label="命中次数"
            min-width="90"
            align="right"
          />
          <el-table-column v-if="columnKey === 'hitRate'" label="命中率" min-width="90" align="right">
            <template v-slot="{ row }">{{ ratePercent(row.hitRate) }}</template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'failureRate'" label="失败率" min-width="90" align="right">
            <template v-slot="{ row }">{{
              ratePercent(row.failureRate)
            }}</template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'avgCostTimeMs'"
            label="平均/P95/P99 耗时"
            min-width="190"
            align="right"
          >
            <template v-slot="{ row }"
              >{{ formatCost(row.avgCostTimeMs) }} /
              {{ formatCost(row.p95CostTimeMs) }} /
              {{ formatCost(row.p99CostTimeMs) }}</template
            >
          </el-table-column>
          </template>
          <el-table-column label="操作" align="center" fixed="right" class-name="table-operation-column"
            :show-overflow-tooltip="false" :width="operationColumnWidth(['执行追踪树'])">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click.stop="openRuleSetTrace(row)">执行追踪树</el-button>
            </template>
          </el-table-column>
        </el-table>
      </async-state>
      <rule-set-trace-drawer v-if="ruleSetTrace" :selection="ruleSetTrace" @detail="handleViewDetail" @close="ruleSetTrace = null" />
    </div>
    <section v-else-if="activeView === 'runtime' && canViewRuntime" class="execution-runtime-view">
      <dismissible-guidance tag="p" guide-id="log.runtime" label="运行状态说明" data-testid="execution-runtime-scope">
        运行状态不受项目、规则或时间筛选影响。进程内指标与本地恢复日志属于当前响应节点，数据库恢复队列和发布队列为共享存储汇总。
        多节点部署时，请核对面板中的当前节点；项目筛选仅用于执行明细和规则集命中统计。
      </dismissible-guidance>
      <execution-metrics-panel />
    </section>
    <el-drawer title="日志详情" v-model="detailVis" size="84%" resizable append-to-body>
      <div style="padding: 16px" v-if="detail">
        <el-tabs v-model="detailTab">
          <el-tab-pane label="基本信息" name="basic">
            <execution-diagnosis-panel :detail="detail" @view-trace="detailTab = 'trace'" />
            <el-alert
              v-if="detail.replayWarnings && detail.replayWarnings.length"
              title="本次回溯存在数据缺口"
              type="warning"
              show-icon
              :closable="false"
              style="margin-bottom: 12px"
            >
              <div v-for="(warning, index) in detail.replayWarnings" :key="index">{{ warning }}</div>
            </el-alert>
            <div class="uiue-card trace-id-card">
              <div class="uiue-card-title">共享执行会话</div>
              <code>{{ detail.traceId || '-' }}</code>
            </div>
            <div class="uiue-card runtime-identity-card">
              <div class="uiue-card-title">执行制品归因</div>
              <div class="runtime-identity-grid">
                <div>
                  <span>规则修订</span><code>{{ detail.revisionId || '-' }}</code>
                </div>
                <div>
                  <span>制品摘要</span><code>{{ detail.artifactDigest || '-' }}</code>
                </div>
              </div>
            </div>
            <div class="uiue-card auth-attribution-card">
              <div class="uiue-card-title">鉴权归因</div>
              <div class="auth-attribution-grid">
                <div>
                  <span>鉴权编码</span><code>{{ detail.authCode || '-' }}</code>
                </div>
                <div>
                  <span>鉴权方式</span
                  ><strong>{{ authTypeLabel(detail.authType) }}</strong>
                </div>
                <div>
                  <span>Token 编码</span
                  ><code>{{ detail.tokenCode || '-' }}</code>
                </div>
                <div>
                  <span>鉴权阶段</span
                  ><strong>{{ authPhaseLabel(detail.authPhase) }}</strong>
                </div>
              </div>
            </div>
            <div class="uiue-card">
              <div class="uiue-card-title">输入参数</div>
              <pre class="log-pre">{{ fj(detail.inputParams) }}</pre>
            </div>
            <div class="uiue-card" style="margin-top: 12px">
              <div class="uiue-card-title">输出结果</div>
              <pre class="log-pre">{{ fj(detail.outputResult) }}</pre>
            </div>
            <div v-if="detail.historyFields" class="uiue-card" style="margin-top: 12px">
              <div class="uiue-card-title">历史统计字段快照（字段 ID）</div>
              <pre class="log-pre">{{ fj(detail.historyFields) }}</pre>
            </div>
            <div
              class="uiue-card"
              style="margin-top: 12px"
              v-if="detail.errorMessage"
            >
              <div class="uiue-card-title log-error-title">错误信息</div>
              <pre class="log-pre error">{{ detail.errorMessage }}</pre>
            </div>
          </el-tab-pane>
          <el-tab-pane name="relations" label="调用与费用" lazy>
            <execution-relations v-if="detailTab === 'relations' && detail.traceId" :key="detail.traceId"
              :detail="detail" @view-trace="detailTab = 'trace'" />
          </el-tab-pane>
          <el-tab-pane name="trace" :disabled="!detail.traceInfo">
            <template v-slot:label>
              <span>
                <el-icon><el-icon-connection /></el-icon> 表达式追踪树
                <el-badge v-if="detail.traceInfo" is-dot class="trace-badge" />
              </span>
            </template>
            <template v-if="detail.replayed">
              <el-alert :type="detail.replaySource === 'HISTORICAL_ARTIFACT' ? 'info' : 'warning'" :closable="false" show-icon
                :title="'离线回溯 · ' + (detail.replaySource === 'HISTORICAL_ARTIFACT' ? '历史制品' : detail.replaySource === 'CURRENT_PUBLISHED' ? '当前发布版' : '制品来源未记录') + (detail.ruleVersion == null ? '' : ' v' + detail.ruleVersion)" />
              <el-alert v-for="(warning, i) in detail.replayWarnings" :key="i" type="warning" :closable="false" :title="warning" />
              <details v-if="detail.originalOutput != null" :key="detailRequestId" class="replay-output"
                @toggle="replayOutputOpen = $event.target.open">
                <summary>核对原执行与回溯输出</summary>
                <json-version-diff v-if="replayOutputOpen" :original="detail.originalOutput" :modified="detail.outputResult ?? ''"
                  :original-label="detail.originalRuleVersion == null ? '原执行' : '原执行 v' + detail.originalRuleVersion"
                  :modified-label="detail.ruleVersion == null ? '本次回溯' : '本次回溯 v' + detail.ruleVersion" height="300px" />
              </details>
              <p v-else-if="detail.originalOutputWarning" class="replay-output" role="status">{{ detail.originalOutputWarning }}</p>
            </template>
            <el-alert v-if="modelSnapshotWarning" :title="modelSnapshotWarning" type="info" :closable="false" show-icon />
            <trace-tree :key="detailRequestId"
              :trace-info="detail.traceInfo"
              :var-map="varMap"
              :function-name-map="functionNameMap"
              :model-type="detail.modelType"
              :input-params="detail.inputParams"
              :output-result="detail.outputResult"
              :rule-name="ruleMap[detail.ruleCode] || detail.ruleCode"
              :rule-version="detailRuleVersion"
              :execute-time-ms="detail.executeTimeMs"
              :model-data="modelData"
              :definition-model="definitionModel"
            />
          </el-tab-pane>
        </el-tabs>
      </div>
    </el-drawer>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import ExecutionVersionFilter from '@/components/common/ExecutionVersionFilter.vue'
import { executionRuleSelection } from '@/utils/executionVersion'
import ExecutionRelations from '@/components/ExecutionRelations.vue'
import ExecutionDiagnosisPanel from '@/components/common/ExecutionDiagnosisPanel.vue'
import { View as ElIconView, Connection as ElIconConnection } from '@element-plus/icons-vue'
import dayjs from 'dayjs'
import request from '@/api/request'
import { listVariables } from '@/api/variable'
import { getVariableTree } from '@/api/dataObject'
import { listDefinitions as listRules } from '@/api/definition'
import { getProject, listProjects } from '@/api/project'
import { listAllFunctionsByProject } from '@/api/function'
import { listAllModelsByProject } from '@/api/model'
import { getExecutionLogDetail, getRuleSetStats, replayExecutionLog } from '@/api/runtimeLog'
import TraceTree from '@/components/common/TraceTree.vue'
import RuleSetTraceDrawer from './RuleSetTraceDrawer.vue'
import JsonVersionDiff from '@/components/common/JsonVersionDiff.vue'
import AsyncState from '@/components/common/AsyncState.vue'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import ExecutionMetricsPanel from '@/components/dashboard/ExecutionMetricsPanel.vue'
import { hasPermission } from '@/security/permissionState'
import {
  clearPageState,
  restorePageState,
  savePageState,
} from '@/utils/pageStateCache'
import { normalizeProjectId, projectPageStateKey, routeProjectId } from '@/utils/projectContext'
import { ruleSetCoverageHint } from '@/utils/ruleSetStatistics'
import { readTraceData, readTraceModel } from '@/utils/traceSnapshot'
import { loadPagedCatalog } from '@/utils/pagedCatalog'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

export default {
  mixins: [pageTabState('activeView', vm => vm.canViewRuntime ? ['logs','ruleSetStats','runtime'] : ['logs','ruleSetStats'])],
  components: { DismissibleGuidance, ExecutionRelations, ExecutionDiagnosisPanel, ExecutionVersionFilter,
    TableColumnSettings,
    ExecutionMetricsPanel,
    TraceTree,
    RuleSetTraceDrawer,
    JsonVersionDiff,
AsyncState,
ProjectFilterSelect,
RemoteFilterSelect,
    ElIconView,ElIconConnection,
  },
  data() {

return {
      tableColumnOrders: { logColumns: null, ruleSetStatsColumns: null },
logColumns: [
  { key: 'project', label: '项目' },
  { key: 'rule', label: '规则编码' },
  { key: 'traceId', label: '会话 trace' },
  { key: 'model', label: '模型类型' },
  { key: 'source', label: '来源' },
  { key: 'authCode', label: '鉴权编码' },
  { key: 'tokenCode', label: 'Token 编码' },
  { key: 'success', label: '结果' },
  { key: 'executeTimeMs', label: '耗时(ms)' },
  { key: 'clientAppName', label: '客户端' },
  { key: 'createTime', label: '执行时间' },
  { key: 'trace', label: '追踪' },
],
ruleSetStatsColumns: [
  { key: 'ruleCode', label: '规则集编码' },
  { key: 'ruleName', label: '规则集名称' },
  { key: 'evaluationCount', label: '执行次数' },
  { key: 'hitCount', label: '命中次数' },
  { key: 'hitRate', label: '命中率' },
  { key: 'failureRate', label: '失败率' },
  { key: 'avgCostTimeMs', label: '平均/P95/P99 耗时' },
],
  activeView: 'logs',
loading: false,
loadRequestId: 0,
loadError: '',
list: [],
total: 0,
qp: {
pageNum: 1,
pageSize: DEFAULT_TABLE_PAGE_SIZE,
ruleCode: '',
projectCode: '',
projectName: '',
source: '',
modelType: '',
authType: '',
authCode: '',
tokenCode: '',
traceId: '',
},
/** 时间范围，默认最近三个月 */
timeRange: null,
/** 日期快捷选项 */
pickerOptions: {
shortcuts: [
{
text: '最近一周',
value: function() {
var end = new Date()
var start = new Date()
start.setTime(start.getTime() - 7 * 24 * 3600 * 1000)
return [start, end];
},
},
{
text: '最近一个月',
value: function() {
var end = new Date()
var start = new Date()
start.setMonth(start.getMonth() - 1)
return [start, end];
},
},
{
text: '最近三个月',
value: function() {
var end = new Date()
var start = new Date()
start.setMonth(start.getMonth() - 3)
return [start, end];
},
},
{
text: '最近半年',
value: function() {
var end = new Date()
var start = new Date()
start.setMonth(start.getMonth() - 6)
return [start, end];
},
},
{
text: '最近一年',
value: function() {
var end = new Date()
var start = new Date()
start.setFullYear(start.getFullYear() - 1)
return [start, end];
},
},
],
},
detailVis: false,
detail: null,
detailLoading: false,
detailRequestId: 0,
replayLoadingId: null,
replayOutputOpen: false,
detailTab: 'basic',
varMap: {},
ruleMap: {},
projectMap: {},
projectList: [],
ruleList: [],
projectOptionsLoading: false,
ruleOptionsLoading: false,
projectOptionsLoaded: false,
ruleOptionsLoaded: false,
contextProjectId: null,
focusedTrace: false,
contextProjectCode: '',
contextError: '',
ruleSetStatsLoading: false,
ruleSetStatsRequestId: 0,
ruleSetStatsScope: null,
ruleSetTrace: null,
ruleSetStatsError: '',
ruleSetStats: {
overview: {},
ruleSets: [],
},
modelTypeMap: {
TABLE: '决策表',
TREE: '决策树',
FLOW: '决策流',
RULE_SET: '规则集',
CROSS: '交叉表',
SCORE: '评分卡',
CROSS_ADV: '复杂交叉表',
SCORE_ADV: '复杂评分卡',
SCRIPT: '脚本',
},
/** 当前查看日志对应的规则模型数据（nodes + edges，决策树/决策流） */
modelData: null,
/** 规则设计器完整 modelJson 解析结果（交叉表/复杂交叉表矩阵展示依赖） */
definitionModel: null,
modelSnapshotWarning: '',
/** 当前日志项目下函数编码→中文名，供追踪树展示调用函数 */
functionNameMap: {},
  dayjs,
};
},
name: 'ExecutionLog',
computed: {
canViewRuntime: function () {
return hasPermission('log:view')
},
filteredRules: function () {
if (!this.qp.projectCode) return this.ruleList
var pc = this.qp.projectCode
var pid = null
for (var i = 0; i < this.projectList.length; i++) {
  if (this.projectList[i].projectCode === pc) {
    pid = this.projectList[i].id
    break
  }
}
if (!pid) return this.ruleList
return this.ruleList.filter(function (r) {
  return String(r.projectId) === String(pid)
})
},
filteredRuleSets: function () {
return this.filteredRules.filter(function (rule) {
  return rule.modelType === 'RULE_SET'
})
},
detailRuleVersion: function () {
  var detail = this.detail
  if (!detail) return null
  if (detail.ruleVersion !== null && detail.ruleVersion !== undefined && detail.ruleVersion !== '') return detail.ruleVersion
  if (detail.replayed) return null
  var rule = this.ruleList.find(function (item) {
    return item && item.ruleCode === detail.ruleCode
  })
  var published = rule && rule.publishedVersion
  return published !== null && published !== undefined && Number(published) > 0 ? published : null
},
},
watch: {
detailVis: function (val) {
if (val) this.detailTab = this.detail?.replayed ? 'trace' : 'basic'
else { this.detailRequestId++; this.detailLoading = false; this.replayLoadingId = null }
},
},
created: async function () {
var contextId = routeProjectId(
  this.$route,
  this.$store && this.$store.state.currentProject
)
this.contextProjectId = contextId
const trace = this.$route?.query?.traceId
this.focusedTrace = typeof trace === 'string' && Boolean(trace.trim())
if (this.focusedTrace) {
  this.activeView = 'logs'
  this.qp.traceId = trace
} else {
  this.initDefaultTimeRange()
  this.restoreCachedState()
}
if (contextId) {
  var currentProject = this.$store && this.$store.state.currentProject
  if (currentProject && normalizeProjectId(currentProject.id) === contextId && currentProject.projectCode) {
    this.applyProjectContext(currentProject)
  } else {
    try {
      var response = await getProject(contextId)
      if (!response.data) throw new Error('项目不存在')
      this.applyProjectContext(response.data)
    } catch (e) {
      this.contextProjectId = contextId
      this.contextError = '无法确认当前项目，已停止加载日志，避免显示其他项目的数据。'
      this.list = []
      this.total = 0
      this.$message.error(e.message || '加载项目范围失败')
      return
    }
  }
}
this.load()
if (this.activeView === 'ruleSetStats') this.loadRuleSetStats()
},
beforeUnmount() {
this.detailRequestId++
this.loadRequestId++
this.ruleSetStatsRequestId++
},
deactivated() { this.ruleSetTrace = null },
methods: {
hasExecutionTrace(row) { return row.traceAvailable ?? Boolean(row.traceInfo) },
operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
ruleSetCoverageHint,
applyProjectContext: function (project) {
if (!project || !project.id) return
this.contextProjectId = normalizeProjectId(project.id)
this.contextProjectCode = project.projectCode || ''
this.qp.projectCode = this.contextProjectCode
this.qp.projectName = ''
this.mergeProjects([project])
},
async handleViewChange(tab) {
var paneName = tab && (tab.paneName ?? tab.name ?? (tab.props && tab.props.name))
this.activeView = paneName && paneName.value !== undefined ? paneName.value : (paneName || this.activeView)
if (this.activeView === 'runtime' && !this.canViewRuntime) {
  this.activeView = 'logs'
  return
}
if (this.activeView === 'ruleSetStats') await this.loadRuleSetStats()
},
openRuleSetTrace(ruleSet, item) {
  if (this.ruleSetStatsLoading || !this.ruleSetStatsScope) return
  this.ruleSetTrace = { ruleSet, item, scope: this.ruleSetStatsScope }
},
async loadRuleSetStats() {
var requestId = ++this.ruleSetStatsRequestId
this.ruleSetTrace = null
this.ruleSetStatsScope = null
this.ruleSetStatsLoading = true
this.ruleSetStatsError = ''
this.ruleSetStats = { overview: {}, ruleSets: [] }
try {
  var params = {
    projectCode: this.qp.projectCode || '',
    projectName: this.qp.projectName || '',
    ruleCode: this.qp.ruleCode || '',
    startTime:
      this.timeRange && this.timeRange[0] ? this.timeRange[0] : '',
    endTime: this.timeRange && this.timeRange[1] ? this.timeRange[1] : '',
  }
  var result = await getRuleSetStats(params)
  if (requestId !== this.ruleSetStatsRequestId) return
  var data = result && result.data ? result.data : {}
  // 下钻跟随最后一次成功查询，不读取用户尚未提交的筛选输入。
  this.ruleSetStatsScope = params
  this.ruleSetStats = {
    overview: data.overview || {},
    ruleSets: data.ruleSets || [],
    coverage: data.coverage || null,
  }
} catch (e) {
  if (requestId === this.ruleSetStatsRequestId) this.ruleSetStatsError = '规则集命中统计加载失败'
} finally {
  if (requestId === this.ruleSetStatsRequestId) this.ruleSetStatsLoading = false
}
},
ratePercent: function (value) {
var rate = Number(value)
return (isFinite(rate) ? rate * 100 : 0).toFixed(2) + '%'
},
formatCost: function (value) {
var cost = Number(value)
return (isFinite(cost) ? cost.toFixed(2) : '0.00') + ' ms'
},
restoreCachedState: function () {
var state = restorePageState(projectPageStateKey('ExecutionLog', this.contextProjectId))
if (state.qp) {
  const query = { ...this.qp, ...state.qp }
  // 旧缓存可能混有另一条规则的 ID 与版本，只保留能独立使用的编码和其他条件。
  const bound = state.ruleBinding
  const matches = query.ruleId && bound?.id === query.ruleId && bound.ruleCode === query.ruleCode
  const rule = matches ? { id: query.ruleId, ruleCode: query.ruleCode, ruleName: query.ruleName } : { ruleCode: query.ruleCode }
  this.qp = executionRuleSelection(query, rule, query.versionMode === 'FIXED' ? query.ruleVersion : query.versionMode)
}
if (state.timeRange) this.timeRange = state.timeRange
this.normalizePagination()
},
normalizePagination: function () {
var allowedPageSizes = [10, 20, 30, 50, 100, 200, 500]
var pageNum = Number(this.qp.pageNum)
var pageSize = Number(this.qp.pageSize)
this.qp.pageNum = Number.isInteger(pageNum) && pageNum > 0 ? pageNum : 1
this.qp.pageSize = allowedPageSizes.indexOf(pageSize) >= 0 ? pageSize : DEFAULT_TABLE_PAGE_SIZE
},
saveCachedState: function () {
if (this.focusedTrace) return
savePageState(projectPageStateKey('ExecutionLog', this.contextProjectId), {
  qp: this.qp,
  ruleBinding: this.qp.ruleId ? { id: this.qp.ruleId, ruleCode: this.qp.ruleCode } : null,
  timeRange: this.timeRange,
})
},
async load() {
var requestId = ++this.loadRequestId
this.loading = true
this.loadError = ''
this.list = []
try {
  this.normalizePagination()
  this.saveCachedState()
  var params = Object.assign({}, this.qp, { summaryOnly: true })
  delete params.ruleName // 规则名称仅用于版本菜单回显
  if (this.contextProjectId) {
    params.projectId = this.contextProjectId
    if (this.focusedTrace && params.projectCode === this.contextProjectCode) delete params.projectCode
  }
  if (this.timeRange && this.timeRange.length === 2) {
    params.startTime = this.timeRange[0]
    params.endTime = this.timeRange[1]
  }
  var r = await request({
    url: '/rule/log/list',
    method: 'get',
    params: params,
  })
  if (requestId !== this.loadRequestId) return
  this.list = r.data.records
  this.total = r.data.total
} catch {
  if (requestId === this.loadRequestId) this.loadError = '执行日志加载失败，请重新查询'
} finally {
  if (requestId === this.loadRequestId) this.loading = false
}
},
async loadProjects(keyword) {
this.projectOptionsLoading = true
try {
  var r = await listProjects({
    pageNum: 1,
    pageSize: 50,
    keyword: keyword || '',
  })
  var list = r.data && r.data.records ? r.data.records : []
  this.mergeProjects(list)
  this.projectOptionsLoaded = true
} catch (e) {
  console.warn('加载项目列表失败:', e)
} finally {
  this.projectOptionsLoading = false
}
},
updateRuleCode(value) {
  const ruleCode = value ?? ''
  if (ruleCode !== this.qp.ruleCode) this.qp = executionRuleSelection(this.qp, { ruleCode })
},
fetchRuleOptions: function ({ query, pageNum, pageSize, modelType }) {
return listRules({
  projectCode: this.qp.projectCode || '',
  projectName: this.qp.projectName || '',
  keyword: query,
  modelType,
  pageNum,
  pageSize,
})
},
fetchRuleSetOptions: function (params) {
return this.fetchRuleOptions({ ...params, modelType: 'RULE_SET' })
},
async loadRules(keyword) {
this.ruleOptionsLoading = true
try {
  var r = await listRules({
    pageNum: 1,
    pageSize: 50,
    keyword: keyword || '',
    projectCode: this.qp.projectCode || '',
  })
  var list = r.data && r.data.records ? r.data.records : []
  this.mergeRules(list)
  this.ruleOptionsLoaded = true
} catch (e) {
  console.warn('加载规则列表失败:', e)
} finally {
  this.ruleOptionsLoading = false
}
},
mergeProjects: function (list) {
var byCode = {}
this.projectList.concat(list || []).forEach(function (project) {
  if (project && project.projectCode)
    byCode[project.projectCode] = project
})
this.projectList = Object.keys(byCode).map(function (code) {
  return byCode[code]
})
var map = Object.assign({}, this.projectMap)
this.projectList.forEach(function (project) {
  if (project.projectName) map[project.projectCode] = project.projectName
})
this.projectMap = map
},
mergeRules: function (list) {
var byCode = {}
this.ruleList.concat(list || []).forEach(function (rule) {
  if (rule && rule.ruleCode) byCode[rule.ruleCode] = rule
})
this.ruleList = Object.keys(byCode).map(function (code) {
  return byCode[code]
})
var map = Object.assign({}, this.ruleMap)
this.ruleList.forEach(function (rule) {
  if (rule.ruleName) map[rule.ruleCode] = rule.ruleName
})
this.ruleMap = map
},
onProjectFilterVisible: function (visible) {
if (visible && !this.projectOptionsLoaded) return this.loadProjects('')
return Promise.resolve()
},
onRuleFilterVisible: function (visible) {
if (visible && !this.ruleOptionsLoaded) return this.loadRules('')
return Promise.resolve()
},
searchProjects: function (keyword) {
return this.loadProjects(keyword || '')
},
searchRules: function (keyword) {
return this.loadRules(keyword || '')
},
async ensureDetailMetadata(row) {
var projectCode = row && row.projectCode
var ruleCode = row && row.ruleCode
var hasProject = this.projectList.some(function (project) {
  return project.projectCode === projectCode
})
if (projectCode && !hasProject) {
  var projectResult = await listProjects({
    pageNum: 1,
    pageSize: 1,
    projectCode: projectCode,
  })
  this.mergeProjects(
    projectResult.data && projectResult.data.records
      ? projectResult.data.records
      : []
  )
}
var hasRule = this.ruleList.some(function (rule) {
  return rule.ruleCode === ruleCode
})
if (ruleCode && !hasRule) {
  var ruleResult = await listRules({
    pageNum: 1,
    pageSize: 10,
    projectCode: projectCode || '',
    ruleCode: ruleCode,
  })
  this.mergeRules(
    ruleResult.data && ruleResult.data.records
      ? ruleResult.data.records
      : []
  )
}
},
async loadVarMap(requestId = this.detailRequestId) {
const pid = this.currentDetailProjectId()
try {
  var r = await loadPagedCatalog(listVariables)
  var vars = r.data && r.data.records ? r.data.records : []
  var map = {}
  for (var i = 0; i < vars.length; i++) {
    var code = vars[i].scriptName || vars[i].varCode
    if (code && vars[i].varLabel) {
      map[code] = vars[i].varLabel
    }
  }
  if (requestId !== this.detailRequestId) return
  const models = {}
  await Promise.all([this.appendDataObjectVarMap(map, pid), this.appendModelVarMap(models, pid)])
  if (requestId === this.detailRequestId) this.varMap = { ...map, ...models }
} catch (e) {
  console.warn('加载变量映射失败:', e)
}
},
currentDetailProjectId() {
if (this.detail?.projectId != null) return this.detail.projectId
if (!this.detail || !this.detail.projectCode) return 0
for (var i = 0; i < this.projectList.length; i++) {
  if (this.projectList[i].projectCode === this.detail.projectCode) {
    return this.projectList[i].id || 0
  }
}
return 0
},
async appendDataObjectVarMap(map, projectId) {
try {
  var r = await getVariableTree(projectId || 0)
  var data = r && r.data ? r.data : r
  var tree = Array.isArray(data)
    ? data
    : data && data.tree
    ? data.tree
    : []
  var visit = function (rows, objScriptName) {
    var rowsToVisit = rows || []
    rowsToVisit.forEach(function (row) {
      var scriptName = row.scriptName || row.varCode || ''
      var code = scriptName
      if (objScriptName && code.indexOf(objScriptName + '.') !== 0) {
        code = objScriptName + '.' + scriptName
      }
      if (code) map[code] = row.varLabel || row.varCode || code
      if (row.children && row.children.length)
        visit(row.children, objScriptName)
    })
  }
  var treeToVisit = tree || []
  treeToVisit.forEach(function (node) {
    var obj = node.object || node
    var objScriptName = obj.scriptName || obj.objectCode || ''
    var rows = node.flatVariables || node.variables || []
    visit(rows, objScriptName)
  })
} catch (e) {
  /* ignore */
}
},
async appendModelVarMap(map, projectId) {
try {
  var r = await listAllModelsByProject(projectId || 0)
  var data = r && r.data ? r.data : r
  var list = Array.isArray(data)
    ? data
    : data && data.records
    ? data.records
    : []
  for (var i = 0; i < list.length; i++) {
    if (list[i].modelCode)
      map[list[i].modelCode] = list[i].modelName || list[i].modelCode
  }
} catch (e) {
  /* ignore */
}
},
/**
* 按当前日志所属项目加载启用函数列表，构建编码→中文名映射
*/
async loadFunctionNameMap(requestId = this.detailRequestId) {
this.functionNameMap = {}
const pid = this.currentDetailProjectId()
if (!pid || pid === '0') return
try {
  var r = await listAllFunctionsByProject(pid)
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
  if (requestId === this.detailRequestId) this.functionNameMap = map
} catch (e) {
  console.warn('加载函数中文名映射失败:', e)
}
},
/** 历史图形只使用执行时保存的快照，不能用当前工作区内容补齐。 */
async loadModelJson() {
this.modelData = null
this.definitionModel = null
this.modelSnapshotWarning = ''
if (!this.detail || !this.detail.traceInfo) return
try {
  var frame = readTraceData(this.detail.traceInfo)
  if (Array.isArray(frame) && frame.length === 1) frame = frame[0]
  if (frame?.traceKind === 'EXPERIMENT_GROUP' || frame?.truncated) return
  if (!frame || frame.traceKind !== 'RULE' || !(Number(frame.schemaVersion) >= 2) || !frame.modelJson) {
    this.modelSnapshotWarning = '该日志未保存执行时的设计快照，无法还原历史图形；仍可查看已保存的表达式追踪。'
    return
  }
  var model = readTraceModel(frame.modelJson, frame.modelType || this.detail.modelType)
  if (!model) throw new Error('设计快照格式错误')
  this.definitionModel = model
  if (Array.isArray(model.nodes) && Array.isArray(model.edges)) this.modelData = { nodes: model.nodes, edges: model.edges }
} catch (e) {
  this.modelSnapshotWarning = '执行时的设计快照无法解析，无法还原历史图形；仍可查看日志原有的追踪信息。'
}
},
resetTracePreview() {
this.replayOutputOpen = false
this.varMap = {}
this.functionNameMap = {}
this.modelData = null
this.definitionModel = null
this.modelSnapshotWarning = ''
},
async handleViewDetail(row) {
const requestId = ++this.detailRequestId
this.replayLoadingId = null
this.detailLoading = true
this.resetTracePreview()
this.detail = Object.assign({}, row)
this.detailTab = 'basic'
this.detailVis = true
try {
  if (typeof row.traceAvailable === 'boolean') {
    const { data } = await getExecutionLogDetail(row.id, row.createTime)
    if (requestId !== this.detailRequestId || !this.detailVis) return
    this.detail = data
  }
  await this.ensureDetailMetadata(this.detail)
  if (requestId !== this.detailRequestId || !this.detailVis) return
  await Promise.all([this.loadVarMap(requestId), this.loadFunctionNameMap(requestId), this.loadModelJson()])
} catch (e) {
  if (requestId === this.detailRequestId) this.$message.error('加载日志详情失败')
} finally {
  if (requestId === this.detailRequestId) this.detailLoading = false
}
},
async handleReplay(row) {
  if (!row || !row.id || this.replayLoadingId) return
  this.replayLoadingId = row.id
  const requestId = ++this.detailRequestId
  try {
    var response = await replayExecutionLog(row.id)
    if (requestId !== this.detailRequestId) return
    var replay = response && response.data ? response.data : response
    if (!replay || !replay.replayed) throw new Error('回溯没有返回执行结果')
    this.resetTracePreview()
    this.detail = Object.assign({}, row, replay, {
      originalOutput: row.outputResult ?? replay.originalOutput,
      originalRuleVersion: row.ruleVersion,
      ruleVersion: replay.ruleVersion ?? null,
      replayWarnings: Array.isArray(replay.warnings) ? replay.warnings : [],
      traceInfo: replay.traceInfo || null,
      inputParams: replay.inputParams,
      outputResult: replay.outputResult,
    })
    this.detailVis = true
    // 日志列表通常只有摘要。按原日志 ID 与时间取回原输出，不能用本次回溯结果替代。
    if (this.detail.originalOutput == null && row.createTime) {
      this.loadOriginalOutput(row, requestId)
    }
    await this.ensureDetailMetadata(this.detail)
    if (requestId !== this.detailRequestId || !this.detailVis) return
    await Promise.all([this.loadVarMap(requestId), this.loadFunctionNameMap(requestId), this.loadModelJson()])
    if (requestId !== this.detailRequestId || !this.detailVis) return
    this.detailTab = 'trace'
    if (this.detail.replayWarnings.length) {
      var warningText = this.detail.replayWarnings.join('\n')
      if (typeof this.$alert === 'function') {
        this.$alert(warningText, '回溯提示', { type: 'warning', confirmButtonText: '知道了' })
      } else if (this.$message && typeof this.$message.warning === 'function') {
        this.$message.warning(this.detail.replayWarnings[0])
      }
    }
  } catch (error) {
    var message = error && error.message ? error.message : '历史规则回溯失败'
    if (requestId === this.detailRequestId && this.$message && typeof this.$message.error === 'function') this.$message.error(message)
  } finally {
    if (requestId === this.detailRequestId) this.replayLoadingId = null
  }
},
async loadOriginalOutput(row, requestId) {
  try {
    const { data } = await getExecutionLogDetail(row.id, row.createTime)
    if (requestId !== this.detailRequestId || !this.detailVis) return
    this.detail.originalOutput = data?.outputResult
    if (this.detail.originalOutput == null) this.detail.originalOutputWarning = '原执行未记录输出，无法对比。'
  } catch {
    if (requestId === this.detailRequestId && this.detailVis) this.detail.originalOutputWarning = '原执行输出读取失败，仍可查看本次回溯。'
  }
},
/** formatParams: formatParams 的别名，内部实现委托给 fj */
formatParams: function (s) {
return this.fj(s)
},
sourceTagType: function (source) {
return source === 'SERVER' ? undefined : 'success'
},
onSourceChange: function () {
this.ruleOptionsLoaded = false
},
onProjectChange: function () {
this.ruleList = []
this.ruleOptionsLoaded = false
},
/** handleQuery: 保留方法（别名），内部调用 load() */
handleQuery: function () {
this.qp.pageNum = 1
this.load()
},
resetQuery: function () {
this.qp = executionRuleSelection(this.qp, null)
this.qp.source = ''
this.qp.projectCode = this.contextProjectCode || ''
this.qp.projectName = ''
this.qp.modelType = ''
this.qp.authType = ''
this.qp.authCode = ''
this.qp.tokenCode = ''
this.qp.traceId = ''
this.qp.pageNum = 1
this.initDefaultTimeRange()
if (!this.focusedTrace) clearPageState(projectPageStateKey('ExecutionLog', this.contextProjectId))
if (this.activeView === 'ruleSetStats') this.loadRuleSetStats()
else this.load()
},
/** 初始化默认时间范围为最近三个月 */
initDefaultTimeRange: function () {
var end = new Date()
var start = new Date()
start.setMonth(start.getMonth() - 3)
start.setHours(0, 0, 0, 0)
end.setHours(23, 59, 59, 0)
var pad = function (n) {
  return String(n).padStart(2, '0')
}
var fmt = function (d) {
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
}
this.timeRange = [fmt(start), fmt(end)]
},
fj: function (s) {
if (s == null || s === '') return '-'
try {
  return JSON.stringify(JSON.parse(s), null, 2)
} catch (e) {
  return s
}
},
formatTime: function (time) {
if (!time) return '-'
var d = new Date(time)
if (isNaN(d.getTime())) return time
var pad = function (n) {
  return String(n).padStart(2, '0')
}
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
authTypeLabel: function (type) {
return (
  {
    LEGACY_TOKEN: '兼容令牌',
    BASIC: '账号密码',
    API_KEY: 'API Key',
    HMAC_SHA256: 'HMAC-SHA256',
  }[type] ||
  type ||
  '-'
)
},
authPhaseLabel: function (phase) {
return (
  { DIRECT: '直接鉴权', VALID: 'Token 有效期', GRACE: 'Token 冗余期' }[
    phase
  ] ||
  phase ||
  '-'
)
},
},
emits: ['pick']
}
</script>

<style scoped>
.log-view-tabs {
  margin-bottom: 12px;
}
.rule-set-stats {
  min-height: 260px;
}
.rule-set-coverage { margin-top: 12px; }
.rule-set-query-time { margin: 12px 0; color: var(--tianshu-text-secondary); font-size: 12px; line-height: 1.6; }
.stats-cards {
  display: grid;
  grid-template-columns: repeat(6, minmax(130px, 1fr));
  gap: 12px;
  margin: 16px 0;
}
.stats-card {
  min-width: 0;
  padding: 16px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-surface);
}
.stats-card span {
  display: block;
  margin-bottom: 10px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.stats-card strong {
  color: var(--tianshu-text-primary);
  font-size: 22px;
  line-height: 1;
}
.rule-set-table {
  width: 100%;
}
.item-table-title {
  margin: 0 0 10px 8px;
  color: var(--tianshu-text-secondary);
  font-weight: 600;
}
@media (max-width: 1280px) {
  .stats-cards {
    grid-template-columns: repeat(3, minmax(130px, 1fr));
  }
}
.replay-output {
  margin: 12px 0;
  padding: 10px 12px;
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-soft);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
}
.replay-output summary { cursor: pointer; color: var(--tianshu-primary-text); }
.replay-output[open] summary { margin-bottom: 12px; }
.log-pre {
  background: var(--tianshu-bg-muted);
  border: 1px solid var(--tianshu-border-subtle);
  padding: 12px;
  border-radius: 4px;
  color: var(--tianshu-text-primary);
  overflow: auto;
  max-height: 200px;
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
}
.log-pre.error {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.log-error-title {
  color: var(--tianshu-danger-text);
}
.trace-badge {
  margin-left: 4px;
}
.auth-type-text {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.4;
}
.trace-id-card {
  margin-bottom: 12px;
}
.trace-id-card code {
  display: block;
  margin-top: 10px;
  color: var(--tianshu-text-primary);
  font-family: Consolas, Monaco, monospace;
  word-break: break-all;
}
.auth-attribution-card {
  margin-bottom: 12px;
}
.runtime-identity-card {
  margin-bottom: 12px;
}
.auth-attribution-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 24px;
  margin-top: 12px;
}
.runtime-identity-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 24px;
  margin-top: 12px;
}
.runtime-identity-grid > div {
  display: grid;
  grid-template-columns: 90px minmax(0, 1fr);
  align-items: baseline;
  gap: 12px;
}
.runtime-identity-grid span {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.runtime-identity-grid code {
  color: var(--tianshu-text-primary);
  word-break: break-all;
}
.auth-attribution-grid > div {
  display: grid;
  grid-template-columns: 90px minmax(0, 1fr);
  align-items: baseline;
  gap: 12px;
}
.auth-attribution-grid span {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.auth-attribution-grid code {
  word-break: break-all;
}
:deep(.trace-badge .el-badge__content) {
  background-color: var(--el-color-primary);
}
</style>
