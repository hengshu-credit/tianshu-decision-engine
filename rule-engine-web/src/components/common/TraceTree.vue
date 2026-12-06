<template>
  <div class="trace-wrap">
    <div v-if="traceTruncated" class="trace-truncated-notice" role="status">
      <strong>表达式追踪已截断</strong>
      <span>持久化内容超过大小上限，当前仅保留结果与截断信息；重新执行并降低追踪范围后可查看完整过程。</span>
    </div>
    <div v-else-if="experimentTraceFrame" class="experiment-trace-session">
      <div class="rule-trace-head">
        <div class="rule-trace-identity">
          <span class="rule-trace-type">分流实验</span>
          <div>
            <div class="rule-trace-name">{{ experimentTraceFrame.stage === 'TEST' ? '空跑测试组执行' : '生产组执行' }}</div>
            <div class="rule-trace-code">从分流判断到实际规则执行</div>
          </div>
        </div>
      </div>
      <div class="experiment-trace-ids">
        <div>
          experiment_trace_id：<code>{{
            experimentTraceFrame.experimentTraceId
          }}</code>
        </div>
        <div>
          child_trace_id：<code>{{ experimentTraceFrame.childTraceId }}</code>
        </div>
      </div>
      <div v-if="experimentRoutingTree" class="dt-body experiment-routing-tree">
        <decision-tree-trace-node
          :node="experimentRoutingTree"
          :is-root="true"
          :var-map="varMap"
        />
      </div>
      <div
        v-if="experimentRoutingRuleTraces.length"
        class="experiment-routing-rules"
      >
        <trace-tree
          v-for="(routeTrace, routeIndex) in experimentRoutingRuleTraces"
          :key="'route-rule-' + routeIndex"
          :trace-info="traceJson(routeTrace)"
          :var-map="varMap"
          :input-params="inputParams"
          :function-name-map="functionNameMap"
          :rule-version="executedRuleVersion"
          :rule-revision-no="ruleRevisionNo"
          :nested="true"
        />
      </div>
      <div v-if="experimentRuleTrace" class="experiment-rule-execution">
        <div class="rule-trace-section-title">实际规则执行</div>
        <trace-tree
          :trace-info="traceJson(experimentRuleTrace)"
          :var-map="varMap"
          :input-params="inputParams"
          :output-result="outputResult"
          :function-name-map="functionNameMap"
          :rule-version="executedRuleVersion"
          :rule-revision-no="ruleRevisionNo"
          :nested="true"
        />
      </div>
    </div>
    <div v-else-if="ruleTraceFrame" class="rule-trace-session">
      <div class="rule-trace-head">
        <div class="rule-trace-identity">
          <span class="rule-trace-type">{{
            ruleModelTypeLabel(ruleTraceFrame.modelType)
          }}</span>
          <div>
            <content-reference :value="{ refType: 'RULE', refId: ruleTraceFrame.ruleId, code: ruleTraceFrame.ruleCode, label: ruleTraceFrame.ruleName, version: executedRuleVersion, valueType: 'RULE' }" mode="trace" wrap />
          </div>
        </div>
        <div class="rule-trace-meta">
          <span
            class="rule-trace-status"
            :class="'is-' + String(ruleTraceFrame.status || '').toLowerCase()"
            :title="executionStatusHint(ruleTraceFrame.status)"
          >
            {{ ruleTraceStatusLabel(ruleTraceFrame.status) }}
          </span>
          <span>{{ ruleTraceFrame.durationMs || 0 }} ms</span>
          <el-button v-if="frameRuleLocation" link type="primary" @click="$router.push(frameRuleLocation)">查看规则配置</el-button>
        </div>
      </div>

      <div class="rule-trace-id">
        trace_id：<code>{{ ruleTraceFrame.traceId }}</code>
      </div>

      <div v-if="ruleModuleEvents.length" class="rule-trace-modules">
        <div class="rule-trace-section-title">过程调用</div>
        <div
          v-for="event in ruleModuleEvents"
          :key="event.traceId"
          class="rule-trace-module"
        >
          <span class="rule-trace-module-type">{{
            moduleTypeLabel(event.moduleType)
          }}</span>
          <content-reference mode="trace" :value="{ refType: event.moduleType === 'DATASOURCE' ? 'EXTERNAL_API' : event.moduleType, code: event.resourceCode, label: event.resourceName, version: event.modelVersion || event.version, valueType: event.valueType }" />
          <code>{{ event.traceId }}</code>
          <span
            class="rule-trace-module-status"
            :class="'is-' + String(event.status || '').toLowerCase()"
            :title="executionStatusHint(event.status)"
          >
            {{ ruleTraceStatusLabel(event.status) }} ·
            {{ event.durationMs || 0 }} ms
          </span>
          <div v-if="event.moduleType === 'MODEL'" class="rule-trace-model-detail">
            <span v-if="event.modelVersion">版本 v{{ event.modelVersion }}</span>
            <span v-if="event.configuredProvider">配置 {{ event.configuredProvider }}</span>
            <span v-if="event.effectiveProvider">实际 {{ event.effectiveProvider }}</span>
            <span v-if="event.executionStatus">状态 {{ executionStatusLabel(event.executionStatus) }}</span>
            <span v-if="event.outputKeys && event.outputKeys.length">输出 {{ event.outputKeys.join('、') }}</span>
          </div>
          <div
            v-if="event.moduleType === 'DATABASE' && event.databaseQuery"
            class="rule-trace-database-detail"
          >
            <div><span>SQL</span><code>{{ event.databaseQuery.sql || '-' }}</code></div>
            <div>
              <span>结果</span>
              <strong>{{ event.databaseQuery.rowCount || 0 }} 行</strong>
              <span v-if="event.databaseQuery.resultPath"> · {{ event.databaseQuery.resultPath }}</span>
            </div>
            <div v-if="event.databaseQuery.errorMessage" class="is-error">
              {{ event.databaseQuery.errorMessage }}
            </div>
          </div>
          <external-call-trace
            v-if="event.moduleType !== 'MODEL' || event.traceSteps.length"
            :steps="moduleTraceSteps(event)"
            :title="event.moduleType === 'MODEL' ? '模型调用过程' : undefined"
            :subtitle="moduleTraceSubtitle(event)"
            empty-text="历史记录未保存外数阶段链，仅保留模块调用摘要。"
            compact
          />
        </div>
      </div>

      <div
        v-if="
          ruleTraceFrame.expressionTrace &&
          ruleTraceFrame.expressionTrace.length
        "
        class="rule-trace-expression"
      >
        <div class="rule-trace-section-title">规则执行过程</div>
        <trace-tree
          :trace-info="traceJson(ruleTraceFrame.expressionTrace)"
          :var-map="varMap"
          :model-type="ruleExpressionModelType"
          :input-params="inputParams"
          :output-result="outputResult"
          :rule-name="ruleTraceFrame.ruleName"
          :rule-version="executedRuleVersion"
          :rule-revision-no="ruleRevisionNo"
          :execute-time-ms="ruleTraceFrame.durationMs"
          :model-data="ruleDefinitionModel"
          :definition-model="ruleDefinitionModel"
          :rule-set-events="ruleTraceFrame.events || []"
          :function-name-map="functionNameMap"
        />
      </div>

      <div v-if="ruleTraceChildren.length" class="rule-trace-children">
        <div class="rule-trace-section-title">子规则执行</div>
        <trace-tree
          v-for="child in ruleTraceChildren"
          :key="child.traceId"
          :trace-info="traceJson(child)"
          :var-map="varMap"
          :model-type="child.modelType"
          :input-params="inputParams"
          :output-result="outputResult"
          :function-name-map="functionNameMap"
          :rule-version="executedRuleVersion"
          :rule-revision-no="ruleRevisionNo"
          :nested="true"
        />
      </div>
    </div>
    <div v-else-if="hasTraceData">
      <!-- ========== 决策流追踪（卡片式） ========== -->
      <!-- 执行日志详情：统一不展示各模型顶部标题横幅（规则名/耗时/版本/结果） -->
      <!-- SCRIPT：在能解析出 flowCards 时与 FLOW 共用同一时间线卡片；否则回退下方树形追踪 -->
      <div v-if="showFlowCardTrace" class="fc-wrap">
        <flow-trace-graph
          v-if="effectiveType === 'FLOW' && modelData && modelData.nodes && modelData.nodes.length"
          :model-data="modelData"
          :cards="flowExecutionCards"
        />
        <div
          v-if="effectiveType === 'FLOW' && modelData && modelData.nodes && modelData.nodes.length"
          class="rule-trace-section-title flow-card-detail-title"
        >
          表达式执行明细
        </div>
        <!-- 步骤卡片列表 -->
        <div class="fc-steps">
          <div v-for="(card, idx) in flowCards" :key="idx" class="fc-step">
            <!-- 步骤间连线 -->
            <div class="fc-connector" v-if="idx > 0">
              <div class="fc-conn-line"></div>
            </div>
            <div class="fc-step-row">
              <!-- 左侧图标 -->
              <div class="fc-icon" :class="'fc-icon--' + card.stepType">
                {{
                  card.stepType === 'decision'
                    ? '判'
                    : card.stepType === 'end'
                    ? '终'
                    : card.stepType === 'function'
                    ? '函'
                    : card.stepType === 'assign'
                    ? '赋'
                    : '算'
                }}
              </div>
              <!-- 右侧卡片 -->
              <div class="fc-card" :class="'fc-card--' + card.stepType">
                <div class="fc-card-head">
                  <span class="fc-card-title"
                    >{{ card.stepNo }}. {{ card.title }}</span
                  >
                  <span
                    class="fc-card-badge"
                    :class="'fc-badge--' + card.status"
                    >{{ card.statusText }}</span
                  >
                </div>
                <div class="fc-card-body">
                  <!-- 判断类 -->
                  <template v-if="card.stepType === 'decision'">
                    <div
                      v-for="(c, ci) in card.conditions"
                      :key="ci"
                      class="fc-cond-row"
                      :style="ci > 0 ? 'padding-left:20px' : ''"
                    >
                      <content-reference mode="trace" :value="c.leftOperand || c" />
                      <span class="fc-cond-op">{{ c.operator }}</span>
                      <content-reference mode="trace" :value="c.rightOperand || { kind: 'LITERAL', value: c.compareDisplay, valueType: c.varType }" />
                      <span
                        class="fc-cond-check"
                        :class="c.result ? 'is-true' : 'is-false'"
                      >
                        {{ c.result ? '✓ 满足' : '✗ 不满足' }}
                      </span>
                    </div>
                    <div
                      v-if="card.actions.length"
                      class="fc-action-bar"
                      :class="{ 'fc-action-bar--else': card.isElseBranch }"
                    >
                      <span class="fc-action-prefix">{{
                        card.isElseBranch ? '未满足，执行：' : '满足，执行：'
                      }}</span>
                      <strong
                        v-for="(a, ai) in card.actions"
                        :key="ai"
                        class="fc-action-text"
                        > <content-reference mode="trace" :value="a.targetOperand || { varCode: a.targetVar, varLabel: a.targetLabel, valueType: a.valueType }" /> = {{ a.valueDisplay }}</strong
                      >
                    </div>
                  </template>
                  <!-- 函数调用类 -->
                  <template v-else-if="card.stepType === 'function'">
                    <div class="fc-func-row">
                      <div class="fc-func-name">
                        <span class="fc-func-icon">ƒ</span>
                        <content-reference mode="trace" :value="card.functionReference" />
                      </div>
                      <div
                        v-if="card.funcArgs && card.funcArgs.length"
                        class="fc-func-args"
                      >
                        <span class="fc-func-args-label">参数：</span>
                        <span
                          v-for="(arg, ai) in card.funcArgs"
                          :key="ai"
                          class="fc-func-arg"
                        >
                          <span class="fc-func-arg-name">{{ arg.label }}</span>
                          <span class="fc-func-arg-eq">=</span>
                          <code class="fc-func-arg-val" tabindex="0" :aria-label="'参数 ' + arg.label">{{ arg.value }}</code>
                        </span>
                      </div>
                    </div>
                  </template>
                  <!-- 表达式与结果各自限宽；最终输出汇总占整行。 -->
                  <div
                    v-if="card.stepType !== 'decision'"
                    class="fc-expr-row"
                    :class="{ 'fc-expr-row--result-only': card.targetVar === '_result' }"
                  >
                    <div v-if="card.targetVar !== '_result'" class="fc-expr-panel">
                      <div class="fc-panel-label">规则表达式</div>
                      <pre class="fc-expr" tabindex="0" aria-label="规则表达式">{{ card.expression }}</pre>
                    </div>
                    <div class="fc-result-panel">
                      <div class="fc-panel-label">执行结果</div>
                      <pre
                        class="fc-expr-result"
                        :class="{
                          'is-end': card.stepType === 'end',
                          'is-result-map': card.targetVar === '_result',
                        }"
                        tabindex="0"
                        aria-label="执行结果"
                        >{{ card.resultDisplay }}</pre
                      >
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- ========== 决策树追踪（层级树） ========== -->
      <div v-else-if="effectiveType === 'TREE'" class="mv-tree">
        <!-- 命中路径摘要 -->
        <div class="dt-path" v-if="treePath.length">
          <span class="dt-path-label">命中路径：</span>
          <span v-for="(seg, si) in treePath" :key="si" class="dt-path-seg">
            <span class="dt-path-arrow" v-if="si > 0">&rarr;</span>
            <span class="dt-path-text">{{ seg }}</span>
          </span>
        </div>
        <!-- 层级树主体 -->
        <div class="dt-body" v-if="treeData">
          <decision-tree-trace-node
            :node="treeData"
            :is-root="true"
            :var-map="varMap"
          />
        </div>
        <!-- 图例 -->
        <div class="dt-legend">
          <span class="dt-legend-item"
            ><span class="dt-legend-dot dt-legend-dot--hit"></span>
            命中：条件满足，路径通过</span
          >
          <span class="dt-legend-item"
            ><span class="dt-legend-dot dt-legend-dot--blocked"></span>
            阻断：条件不满足，路径终止</span
          >
          <span class="dt-legend-item"
            ><span class="dt-legend-dot dt-legend-dot--skipped"></span>
            跳过：兄弟已命中，未执行</span
          >
        </div>
      </div>

      <!-- ========== 评分卡 / 复杂评分卡追踪 ========== -->
      <!-- SCORE / SCORE_ADV：简单评分卡本无顶部横幅；复杂评分卡与执行日志统一去掉标题区 -->
      <div
        v-else-if="effectiveType === 'SCORE' || effectiveType === 'SCORE_ADV'"
        class="mv-score"
      >
        <table class="sc-table">
          <thead>
            <tr>
              <th>评估维度</th>
              <th>输入值</th>
              <th>规则条件</th>
              <th>得分</th>
              <th v-if="effectiveType === 'SCORE_ADV'">状态</th>
              <th>小计</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="(item, idx) in effectiveScoreItems"
              :key="idx"
              :class="{
                'sc-hit': item.hit,
                'sc-result': item.isResult,
                'sc-skipped': item.status === 'skipped',
                'sc-miss': item.status === 'miss',
              }"
            >
              <td>{{ item.dimension }}</td>
              <td>{{ item.inputValue }}</td>
              <td>{{ scoreRuleConditionText(item) }}</td>
              <td
                :class="{ 'is-pos': item.score > 0, 'is-neg': item.score < 0 }"
              >
                {{ item.scoreDisplay }}
              </td>
              <td v-if="effectiveType === 'SCORE_ADV'">
                <span class="sc-status" :class="'sc-status--' + item.status">{{
                  item.status === 'hit'
                    ? '✓ 命中'
                    : item.status === 'miss'
                    ? '✗ 不满足'
                    : item.status === 'skipped'
                    ? '— 跳过'
                    : ''
                }}</span>
              </td>
              <td>{{ item.subtotalDisplay }}</td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- ========== 交叉表追踪：矩阵展示 + 命中单元格高亮 ========== -->
      <div
        v-else-if="effectiveType === 'CROSS'"
        class="mv-table mv-cross-trace"
      >
        <div v-if="traceCrossSimpleModel" class="trace-cross-matrix-wrap">
          <table class="trace-cross-matrix trace-cross-matrix--simple">
            <thead>
              <tr>
                <th class="trace-corner-cell">
                  <div class="trace-corner-row">
                    {{
                      traceCrossSimpleModel.rowVar &&
                      traceCrossSimpleModel.rowVar.varLabel
                        ? traceCrossSimpleModel.rowVar.varLabel
                        : '行'
                    }}
                  </div>
                  <div class="trace-corner-divider" />
                  <div class="trace-corner-col">
                    {{
                      traceCrossSimpleModel.colVar &&
                      traceCrossSimpleModel.colVar.varLabel
                        ? traceCrossSimpleModel.colVar.varLabel
                        : '列'
                    }}
                  </div>
                </th>
                <th
                  v-for="(ch, ci) in traceCrossSimpleModel.colHeaders"
                  :key="'sch-' + ci"
                  class="trace-col-header"
                  :class="{
                    'trace-cross-axis--hit':
                      crossSimpleHitCoords && crossSimpleHitCoords.c === ci,
                  }"
                >
                  {{ ch }}
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="(rh, ri) in traceCrossSimpleModel.rowHeaders"
                :key="'sr-' + ri"
              >
                <td
                  class="trace-row-header"
                  :class="{
                    'trace-cross-axis--hit':
                      crossSimpleHitCoords && crossSimpleHitCoords.r === ri,
                  }"
                >
                  {{ rh }}
                </td>
                <td
                  v-for="(ch, ci) in traceCrossSimpleModel.colHeaders"
                  :key="'sc-' + ri + '-' + ci"
                  class="trace-data-cell"
                  :class="{
                    'trace-cross-cell--hit':
                      crossSimpleHitCoords &&
                      crossSimpleHitCoords.r === ri &&
                      crossSimpleHitCoords.c === ci,
                  }"
                >
                  <span class="trace-cell-inner">{{
                    traceCrossSimpleCellDisplay(ri, ci)
                  }}</span>
                </td>
              </tr>
            </tbody>
          </table>
          <div class="trace-cross-legend">
            <span class="trace-cross-legend-dot" />
            绿色高亮为本次执行命中的单元格（与设计器交叉矩阵一致）
          </div>
        </div>
        <table v-else class="rt-table">
          <thead>
            <tr>
              <th>规则编号</th>
              <th v-for="c in ruleCols" :key="c"><content-reference mode="trace" :value="traceVariablesByCode.get(c) || { varCode: c, varLabel: varMap[c] }" /></th>
              <th v-for="a in actionCols" :key="a"><content-reference mode="trace" :value="traceVariablesByCode.get(a) || { varCode: a, varLabel: varMap[a] }" /></th>
              <th>当前匹配</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="r in tableRules"
              :key="r.no"
              :class="{ 'rt-hit': r.hit }"
            >
              <td>R{{ r.no }}</td>
              <td v-for="c in ruleCols" :key="c">
                <strong v-if="r.hit">{{ r.conds[c] || '-' }}</strong
                ><template v-else>{{ r.conds[c] || '-' }}</template>
              </td>
              <td v-for="a in actionCols" :key="a">{{ r.acts[a] || '-' }}</td>
              <td>
                <span v-if="r.hit" class="rt-badge">命中</span
                ><span v-else>-</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- ========== 复杂交叉表追踪：多维矩阵 + 命中高亮 ========== -->
      <div
        v-else-if="effectiveType === 'CROSS_ADV'"
        class="mv-table mv-cross-trace"
      >
        <div v-if="traceCrossAdvModel" class="trace-cross-matrix-wrap">
          <table class="trace-cross-matrix trace-cross-matrix--adv">
            <thead>
              <tr
                v-for="(headerRow, level) in traceAdvColHeaderRows"
                :key="'adv-ch-' + level"
              >
                <th
                  v-if="level === 0"
                  class="trace-corner-cell trace-corner-cell--adv"
                  :rowspan="traceAdvColDimLevels"
                  :colspan="traceAdvRowDimLevels"
                >
                  <div class="trace-corner-inner-adv">
                    <div class="trace-corner-row">
                      {{ traceAdvRowDimLabel }}
                    </div>
                    <div class="trace-corner-divider" />
                    <div class="trace-corner-col">
                      {{ traceAdvColDimLabel }}
                    </div>
                  </div>
                </th>
                <th
                  v-for="(cell, hci) in headerRow"
                  :key="'adv-chc-' + level + '-' + hci"
                  class="trace-col-header"
                  :colspan="cell.colspan"
                  :class="{
                    'trace-cross-axis--hit':
                      crossAdvHitCoords &&
                      crossAdvHitCoords.ci >= cell.colStart &&
                      crossAdvHitCoords.ci < cell.colEnd,
                  }"
                >
                  {{ cell.label }}
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="(rowCombo, ri) in traceAdvRowCombinations"
                :key="'adv-r-' + ri"
              >
                <td
                  v-for="cell in traceAdvRowHeaderCells[ri]"
                  :key="'adv-rh-' + ri + '-' + cell.level"
                  class="trace-row-header"
                  :rowspan="cell.rowspan"
                  :class="{
                    'trace-cross-axis--hit':
                      crossAdvHitCoords &&
                      crossAdvHitCoords.ri >= ri &&
                      crossAdvHitCoords.ri < ri + cell.rowspan,
                  }"
                >
                  {{ cell.label }}
                </td>
                <td
                  v-for="(cc, ci) in traceAdvColCombinations"
                  :key="'adv-d-' + ri + '-' + ci"
                  class="trace-data-cell"
                  :class="{
                    'trace-cross-cell--hit':
                      crossAdvHitCoords &&
                      crossAdvHitCoords.ri === ri &&
                      crossAdvHitCoords.ci === ci,
                  }"
                >
                  <span class="trace-cell-inner">{{
                    traceAdvCellDisplay(ri, ci)
                  }}</span>
                </td>
              </tr>
            </tbody>
          </table>
          <div class="trace-cross-legend">
            <span class="trace-cross-legend-dot" />
            绿色高亮为本次执行命中的单元格
          </div>
        </div>
        <table v-else class="rt-table">
          <thead>
            <tr>
              <th>规则编号</th>
              <th v-for="c in ruleCols" :key="c"><content-reference mode="trace" :value="traceVariablesByCode.get(c) || { varCode: c, varLabel: varMap[c] }" /></th>
              <th v-for="a in actionCols" :key="a"><content-reference mode="trace" :value="traceVariablesByCode.get(a) || { varCode: a, varLabel: varMap[a] }" /></th>
              <th>当前匹配</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="r in tableRules"
              :key="r.no"
              :class="{ 'rt-hit': r.hit }"
            >
              <td>R{{ r.no }}</td>
              <td v-for="c in ruleCols" :key="c">
                <strong v-if="r.hit">{{ r.conds[c] || '-' }}</strong
                ><template v-else>{{ r.conds[c] || '-' }}</template>
              </td>
              <td v-for="a in actionCols" :key="a">{{ r.acts[a] || '-' }}</td>
              <td>
                <span v-if="r.hit" class="rt-badge">命中</span
                ><span v-else>-</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- 决策表和规则集共用逐条规则的追踪布局。 -->
      <div v-else-if="effectiveType === 'TABLE' || effectiveType === 'RULE_SET'" class="mv-ruleset" :class="{ 'dt-trace': effectiveType === 'TABLE' }">
        <div
          class="rs-trace-summary"
          :class="{ 'is-empty': traceHitRows.length === 0 }"
        >
          <span class="rs-summary-label">命中规则</span>
          <template v-if="traceHitRows.length">
            <span
              v-for="row in traceHitRows"
              :key="row.key"
              class="rs-hit-pill"
            >
              {{ row.ruleCode }} {{ row.ruleName }}
            </span>
          </template>
          <span v-else class="rs-summary-empty">{{ traceSummaryEmpty }}</span>
          <span v-if="effectiveType === 'TABLE' && tablePolicyLabel" class="dt-trace-policy">命中策略 · {{ tablePolicyLabel }}</span>
        </div>
        <table class="rt-table rs-table">
          <thead>
            <tr>
              <th>规则</th>
              <th>条件明细</th>
              <th>{{ effectiveType === 'TABLE' ? '配置动作' : '动作' }}</th>
              <th>状态</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in traceRuleRows"
              :key="row.key"
              :class="{
                'rt-hit': row.hit,
                'rs-row-skipped': row.status === 'skipped',
              }"
            >
              <td class="rs-rule-cell">
                <div class="rs-rule-code">{{ row.ruleCode }}</div>
                <div v-if="row.ruleName" class="rs-rule-name">{{ row.ruleName }}</div>
                <div v-if="row.priority != null" class="rs-rule-meta">
                  优先级 {{ row.priority }} / 顺序 {{ row.order }}
                </div>
              </td>
              <td class="rs-cond-cell">
                <rule-set-condition-trace-node
                  v-if="row.conditionTree"
                  :node="row.conditionTree"
                />
                <div v-else-if="row.conditions?.length" class="rs-cond-tree">
                  <template
                    v-for="(item, idx) in row.conditions"
                    :key="item.key || idx"
                  >
                    <div v-if="item.kind === 'join'" class="rs-cond-join">
                      {{ item.text }}
                    </div>
                    <div
                      v-else
                      class="rs-cond-line"
                      :class="{
                        'is-pass': item.result === true,
                        'is-fail': item.result === false,
                      }"
                    >
                      <div class="rs-cond-var">
                        <content-reference mode="trace" :value="item.contentOperand || { varCode: item.varCode, varLabel: item.varName, varType: item.varType }" />
                      </div>
                      <span class="rs-cond-part"
                        >实际值 <strong>{{ item.actualText }}</strong></span
                      >
                      <span class="rs-cond-op">{{ item.operatorText }}</span>
                      <span class="rs-cond-part"
                        >阈值 <strong>{{ item.thresholdText }}</strong></span
                      >
                      <span
                        class="rs-cond-result"
                        :class="{
                          'is-pass': item.result === true,
                          'is-fail': item.result === false,
                          'is-skip': item.result === null,
                        }"
                      >
                        {{
                          item.result === true
                            ? '满足'
                            : item.result === false
                            ? '不满足'
                            : '未执行'
                        }}
                      </span>
                    </div>
                  </template>
                </div>
                <span v-else>{{ row.conditionText || '—' }}</span>
              </td>
              <td class="rs-action-cell">
                <span v-if="effectiveType === 'TABLE'" class="dt-action-heading">配置动作</span>
                <div v-if="row.actions.length" class="rs-action-list">
                  <div
                    v-for="(action, ai) in row.actions"
                    :key="row.key + '-act-' + ai"
                    class="rs-action-line"
                  >
                    <content-reference v-if="action.targetOperand" mode="trace" :value="action.targetOperand" wrap />
                    <code v-else>{{ action.targetCode }}</code>
                    <span v-if="action.targetName">{{ action.targetName }}</span>
                    <strong>= {{ action.valueText }}</strong>
                  </div>
                </div>
                <span v-else>-</span>
              </td>
              <td class="rs-status-cell">
                <span class="rs-status" :class="'rs-status--' + row.status">{{
                  row.statusText
                }}</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- ========== 默认：表达式追踪树 ========== -->
      <template v-else>
        <div class="t-sec" v-if="usedVariables.length > 0">
          <div class="t-hd">输入变量</div>
          <div class="var-list">
            <span v-for="v in usedVariables" :key="v.code" class="var-tag">
              <content-reference mode="trace" :value="v" />
              <span class="var-v" :class="valCls(v.value)">{{
                fmtVal(v.value)
              }}</span>
            </span>
          </div>
        </div>
        <div class="t-sec">
          <div class="t-hd t-hd--process">
            <span>求值过程</span>
            <span v-if="rootTreeItems.length > 1" class="trace-count"
              >{{ rootTreeItems.length }} 个步骤</span
            >
            <el-button
              class="fullscreen-btn"
              link
              size="small"
              @click="fullscreen = true"
            >
              <el-icon><el-icon-full-screen /></el-icon> 全屏查看
            </el-button>
          </div>
          <div class="trace-step-list">
            <div
              v-for="item in rootTreeItems"
              :key="item.key"
              class="trace-step"
              :class="item.statusClass"
            >
              <div class="trace-step-index">{{ item.indexText }}</div>
              <div class="trace-step-main">
                <div class="trace-step-head">
                  <div>
                    <div class="trace-step-title">{{ item.title }}</div>
                    <div v-if="item.subtitle" class="trace-step-subtitle">
                      {{ item.subtitle }}
                    </div>
                  </div>
                  <span
                    v-if="item.resultText"
                    class="trace-step-result"
                    :class="item.resultClass"
                    >{{ item.resultText }}</span
                  >
                </div>
                <div class="tree-viewport">
                  <div class="tree-canvas">
                      <trace-node
                        :node="item.node"
                        :var-map="varMap"
                        :input-params="parsedInput"
                      />
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>
        <div class="fs-mask" v-if="fullscreen" @click.self="fullscreen = false">
          <div class="fs-panel">
            <div class="fs-bar">
              <span class="fs-title">求值过程</span>
              <el-button
                link
                class="fs-close"
                @click="fullscreen = false"
                ><el-icon><el-icon-close /></el-icon
              ></el-button>
            </div>
            <div class="fs-body">
              <div class="trace-step-list trace-step-list--fullscreen">
                <div
                  v-for="item in rootTreeItems"
                  :key="'fs-' + item.key"
                  class="trace-step"
                  :class="item.statusClass"
                >
                  <div class="trace-step-index">{{ item.indexText }}</div>
                  <div class="trace-step-main">
                    <div class="trace-step-head">
                      <div>
                        <div class="trace-step-title">{{ item.title }}</div>
                        <div v-if="item.subtitle" class="trace-step-subtitle">
                          {{ item.subtitle }}
                        </div>
                      </div>
                      <span
                        v-if="item.resultText"
                        class="trace-step-result"
                        :class="item.resultClass"
                        >{{ item.resultText }}</span
                      >
                    </div>
                    <div class="tree-viewport">
                      <div class="tree-canvas">
                        <trace-node
                          :node="item.node"
                          :var-map="varMap"
                          :input-params="parsedInput"
                        />
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>
        <div class="t-sec t-sec--result">
          <span class="result-label">最终结果</span>
          <span class="result-val" :class="finalCls">{{ finalText }}</span>
        </div>
      </template>
    </div>
    <div v-else class="t-empty">
      <el-icon><el-icon-info /></el-icon> 暂无追踪信息
    </div>
  </div>
</template>

<script>
import { hasPermission } from '@/security/permissionState'
import { normalizeProjectId } from '@/utils/projectContext'
import ContentReference from './ContentReference.vue'
import { findConditionOperator, isSourceStatusOperator } from '@/constants/conditionOperators'
import {
  FullScreen as ElIconFullScreen,
  Close as ElIconClose,
  InfoFilled as ElIconInfo,
} from '@element-plus/icons-vue'
import TraceNode from './TraceNode.vue'
import DecisionTreeTraceNode from './DecisionTreeTraceNode.vue'
import RuleSetConditionTraceNode from './RuleSetConditionTraceNode.vue'
import ExternalCallTrace from './ExternalCallTrace.vue'
import FlowTraceGraph from './FlowTraceGraph.vue'
import { traceContentValue, traceResourceVersions } from '@/utils/contentReference'
import { recordedValueType } from '@/utils/contentDisplay'
import { declaredContentType } from '@/constants/varTypes'
import { compileOperand, operandDisplay } from '@/utils/operand'
import { resolveTraceReferences } from '@/utils/traceReference'
import { executionStatusLabel, executionStatusHint } from '@/utils/executionStatus'
import { formatConditionTreeDescription, formatExpressionFormula } from '@/utils/expressionDisplay'

/** 运算符中文映射 */
var OP_CN = {
  '==': '等于',
  '!=': '不等于',
  '>': '大于',
  '>=': '大于等于',
  '<': '小于',
  '<=': '小于等于',
  '&&': '且',
  '||': '或',
}

/**
 * 追踪树中常见的内置/QL 函数名 → 中文展示（无项目配置时回退英文原名）
 */
var BUILTIN_FUNC_CN = {
  max: '最大值',
  min: '最小值',
  abs: '绝对值',
  round: '四舍五入',
  floor: '向下取整',
  ceil: '向上取整',
  sqrt: '平方根',
  pow: '幂',
  random: '随机数',
  parseInt: '转整数',
  parseDouble: '转小数',
  parseFloat: '转浮点',
  substring: '子串',
  length: '长度',
  size: '大小',
  isEmpty: '是否为空',
  trim: '去首尾空白',
  toUpperCase: '转大写',
  toLowerCase: '转小写',
  contains: '包含',
  startsWith: '前缀匹配',
  endsWith: '后缀匹配',
  String: '文本',
  Integer: '整数',
  Long: '长整数',
  Double: '小数',
  BigDecimal: '高精度数',
  Math: '数学',
}

export default {
  components: { ContentReference,
    TraceNode,
    DecisionTreeTraceNode,
    RuleSetConditionTraceNode,
    ExternalCallTrace,
    FlowTraceGraph,
    ElIconFullScreen,
    ElIconClose,
    ElIconInfo,
  },
  name: 'TraceTree',
  props: {
    traceInfo: { type: String, default: '' },
    varMap: {
      type: Object,
      default: function () {
        return {}
      },
    },
    modelType: { type: String, default: '' },
    inputParams: { type: String, default: '' },
    outputResult: { type: String, default: '' },
    /** 规则名称（从 ExecutionLog 传入） */
    ruleName: { type: String, default: '' },
    /** 规则版本号 */
    ruleVersion: { type: [Number, String], default: null },
    ruleRevisionNo: { type: [Number, String], default: null },
    /** 执行耗时(ms) */
    executeTimeMs: { type: [Number, String], default: '' },
    /** 规则模型数据（含 nodes/edges，用于提取节点中文名称） */
    modelData: { type: Object, default: null },
    /** 规则完整 modelJson 对象（交叉表矩阵高亮依赖 rowHeaders/cells 等） */
    definitionModel: { type: Object, default: null },
    /** 规则集运行时逐条评估事件，优先于表达式追踪推断命中状态 */
    ruleSetEvents: {
      type: Array,
      default: function () {
        return []
      },
    },
    /** 函数编码 → 中文名称（项目自定义函数，来自执行日志页加载） */
    functionNameMap: {
      type: Object,
      default: function () {
        return {}
      },
    },
    /** 是否为共享会话中的子规则追踪 */
    nested: { type: Boolean, default: false },
  },
  provide() {
    return { getTraceVersionContext: () => this.traceVersionContext }
  },
  data: function () {
    return { fullscreen: false }
  },
  watch: {
    fullscreen: function (val) {
      if (val) document.addEventListener('keydown', this._onEsc)
      else document.removeEventListener('keydown', this._onEsc)
    },
  },
  beforeUnmount: function () {
    document.removeEventListener('keydown', this._onEsc)
  },
  computed: {
    frameRuleLocation() {
      const frame = this.ruleTraceFrame
      const id = normalizeProjectId(frame?.ruleId)
      const projectId = normalizeProjectId(frame?.projectId)
      if (!id || !hasPermission('rule:view', projectId ? { scope: 'PROJECT', projectId } : undefined)) return null
      return { name: 'RuleDetail', params: { id: String(id) }, query: projectId ? { projectId } : {} }
    },
    executedRuleVersion() {
      return this.ruleTraceFrame?.ruleVersion ?? this.ruleTraceFrame?.version ?? this.ruleVersion
    },
    traceRuleVersionLabel() {
      if (this.executedRuleVersion != null && this.executedRuleVersion !== '') return `规则 v${this.executedRuleVersion}`
      if (this.ruleRevisionNo != null) return `规则修订 ${this.ruleRevisionNo}`
      return '版本未记录'
    },
    traceVersionContext() {
      return { ruleVersionLabel: this.traceRuleVersionLabel, resourceVersions: traceResourceVersions(this.ruleTraceFrame?.events || this.ruleSetEvents) }
    },
    rawTraceData: function () {
      if (!this.traceInfo) return null
      try {
        return resolveTraceReferences(JSON.parse(this.traceInfo))
      } catch (e) {
        return null
      }
    },
    traceTruncated: function () {
      var data = this.rawTraceData
      return Boolean(data && !Array.isArray(data) && data.truncated === true)
    },
    ruleTraceFrame: function () {
      var data = this.rawTraceData
      if (Array.isArray(data) && data.length === 1) data = data[0]
      if (!data || data.traceKind !== 'RULE' || Number(data.schemaVersion) < 2)
        return null
      return data
    },
    experimentTraceFrame: function () {
      var data = this.rawTraceData
      if (Array.isArray(data) && data.length === 1) data = data[0]
      if (
        !data ||
        data.traceKind !== 'EXPERIMENT_GROUP' ||
        Number(data.schemaVersion) < 2
      )
        return null
      return data
    },
    experimentRoutingTrace: function () {
      return this.experimentTraceFrame &&
        Array.isArray(this.experimentTraceFrame.routingTrace)
        ? this.experimentTraceFrame.routingTrace
        : []
    },
    experimentRoutingTree: function () {
      if (!this.experimentRoutingTrace.length) return null
      var start =
        this.experimentRoutingTrace.find(function (event) {
          return event && event.type === 'ROUTING_START'
        }) || {}
      var random = this.experimentRoutingTrace.find(function (event) {
        return event && event.type === 'RANDOM_VALUE'
      })
      var selected = this.experimentRoutingTrace.filter(function (event) {
        return event && event.type === 'GROUP_SELECTED'
      })
      var conditions = this.experimentRoutingTrace.filter(function (event) {
        return (
          event &&
          (event.type === 'CONDITION_EVALUATED' ||
            event.type === 'CONDITION_RULE')
        )
      })
      var stage = start.stage === 'TEST' ? '空跑测试' : '生产分流'
      var ratio = start.routingMode !== 'CONDITION'
      var label = stage + ' · ' + (ratio ? '随机分流' : '条件分流')
      if (random && random.value !== undefined)
        label += '（随机值 ' + random.value + '）'
      var children = conditions.map(function (event) {
        var matched =
          event.matched !== undefined ? event.matched : event.result === true
        var code = event.groupCode || event.ruleCode || '条件规则'
        return {
          branchLabel: code,
          conditionText:
            event.expression || '返回 ' + this.fmtVal(event.result),
          status: matched ? 'hit' : 'blocked',
          label: matched ? '条件满足，进入该分支' : '条件不满足，继续匹配',
        }
      }, this)
      if (!children.length) {
        children = selected.map(function (event) {
          return {
            branchLabel: event.groupCode || '命中分组',
            conditionText:
              event.reason || (random ? '随机值 ' + random.value : ''),
            status: 'hit',
            label: '执行 ' + (event.groupCode || '命中分组'),
          }
        })
      } else if (
        !children.some(function (child) {
          return child.status === 'hit'
        }) &&
        selected.length
      ) {
        children.push({
          branchLabel: selected[0].groupCode || '兜底分组',
          conditionText: selected[0].reason || '条件均未命中',
          status: 'hit',
          label: '执行 ' + (selected[0].groupCode || '兜底分组'),
        })
      }
      return { label: label, children: children }
    },
    experimentRoutingRuleTraces: function () {
      return this.experimentRoutingTrace
        .filter(function (event) {
          return event && event.type === 'CONDITION_RULE' && event.trace
        })
        .map(function (event) {
          return event.trace
        })
    },
    experimentRuleTrace: function () {
      var execution =
        this.experimentTraceFrame && this.experimentTraceFrame.ruleExecution
      return execution && execution.trace ? execution.trace : null
    },
    ruleTraceChildren: function () {
      return this.ruleTraceFrame && Array.isArray(this.ruleTraceFrame.children)
        ? this.ruleTraceFrame.children
        : []
    },
    ruleModuleEvents: function () {
      var events =
        this.ruleTraceFrame && Array.isArray(this.ruleTraceFrame.events)
          ? this.ruleTraceFrame.events
          : []
      var moduleEvents = events.filter(function (event) {
        return event && event.type === 'MODULE_CALL'
      }).map(function (event) {
        return Object.assign({}, event, {
          traceSteps: Array.isArray(event.traceSteps) ? event.traceSteps.slice() : [],
        })
      })
      var byCallId = new Map()
      moduleEvents.forEach(function (event) {
        var callId = event.callId || (event.traceSteps || []).find(function (step) {
          return step && step.callId
        })?.callId
        if (callId && !event.callId) event.callId = callId
        if (callId && !byCallId.has(callId)) byCallId.set(callId, event)
        else if (callId && byCallId.has(callId)) {
          var target = byCallId.get(callId)
          target.traceSteps = (target.traceSteps || []).concat(event.traceSteps || [])
        }
      })
      events.filter(function (event) {
        return event && event.type === 'EXTERNAL_ASSIGNMENT' && event.callId
      }).forEach(function (assignment) {
        var existing = byCallId.get(assignment.callId)
        if (existing) {
          existing.traceSteps = (existing.traceSteps || []).concat(assignment)
          return
        }
        var synthetic = {
          type: 'MODULE_CALL',
          traceId: assignment.traceId || ('external-' + assignment.callId),
          callId: assignment.callId,
          moduleType: 'DATASOURCE',
          resourceCode: assignment.apiConfigCode || assignment.apiConfigId || '外数 API',
          status: assignment.status || 'SUCCESS',
          traceSteps: [assignment],
          synthetic: true,
        }
        moduleEvents.push(synthetic)
        byCallId.set(assignment.callId, synthetic)
      })
      var returned = []
      var returnedCallIds = new Set()
      moduleEvents.forEach(function (event) {
        var callId = event.callId
        if (callId && returnedCallIds.has(callId)) return
        if (callId) returnedCallIds.add(callId)
        returned.push(event)
      })
      return returned
    },
    ruleExpressionModelType: function () {
      return (
        this.modelType ||
        (this.ruleTraceFrame && this.ruleTraceFrame.modelType) ||
        ''
      )
    },
    ruleDefinitionModel: function () {
      var modelJson = this.ruleTraceFrame && this.ruleTraceFrame.modelJson
      if (modelJson && typeof modelJson === 'object') return modelJson
      if (typeof modelJson === 'string' && modelJson.trim()) {
        try {
          return JSON.parse(modelJson)
        } catch (e) {
          /* 兼容没有模型快照的历史追踪数据 */
        }
      }
      return this.definitionModel || this.modelData || null
    },
    traceData: function () {
      var d = this.rawTraceData
      if (!d) return null
      while (Array.isArray(d) && d.length > 0 && Array.isArray(d[0]))
        d = d.flat()
      return d
    },
    hasTraceData: function () {
      return (
        this.traceData &&
        (Array.isArray(this.traceData) ? this.traceData.length > 0 : true)
      )
    },
    effectiveType: function () {
      if (this.modelType) return this.modelType
      if (this._isFlowFormat()) return 'FLOW'
      return ''
    },
    /**
     * 是否渲染决策流式步骤卡片区域：FLOW 与现网一致始终展示；SCRIPT 仅在 flowCards 非空时展示，否则回退树形追踪
     */
    showFlowCardTrace: function () {
      if (this.effectiveType === 'FLOW') return true
      if (
        this.modelType === 'SCRIPT' &&
        this.flowCards &&
        this.flowCards.length > 0
      )
        return true
      return false
    },
    rootNodes: function () {
      var nodes = Array.isArray(this.traceData)
        ? this.traceData
        : [this.traceData]
      if (
        nodes.length === 1 &&
        nodes[0] &&
        nodes[0].type === 'BLOCK' &&
        nodes[0].children
      )
        nodes = nodes[0].children
      if (
        nodes.length === 1 &&
        nodes[0] &&
        nodes[0].type === 'STATEMENT' &&
        nodes[0].children
      )
        nodes = nodes[0].children
      return nodes.filter(function (n) {
        return n && typeof n === 'object'
      })
    },
    rootTreeItems: function () {
      var self = this
      return this.rootNodes.map(function (node, idx) {
        var value = self._nodeResultValue(node)
        var evaluated = node && node.evaluated !== false
        return {
          key: idx + '-' + (node.type || 'node') + '-' + (node.token || ''),
          node: node,
          indexText: String(idx + 1),
          title: self._traceNodeTitle(node),
          subtitle: self._traceNodeSubtitle(node),
          resultText:
            evaluated && value !== undefined
              ? self.fmtVal(value)
              : evaluated
              ? ''
              : '未执行',
          resultClass: self.valCls(value),
          statusClass: {
            'is-false': value === false,
            'is-true': value === true,
            'is-skipped': !evaluated,
          },
        }
      })
    },
    /** 解析后的输入参数 */
    parsedInput: function () {
      try {
        return JSON.parse(this.inputParams)
      } catch (e) {
        return {}
      }
    },
    parsedOutput: function () {
      try {
        return JSON.parse(this.outputResult)
      } catch (e) {
        return null
      }
    },

    // 交叉表按编译顺序将 if 链映射到矩阵单元格。
    tableRules: function () {
      const first = this._findFirstIf(this._getStatements())
      return first ? this._walkIfChain(first) : []
    },
    tablePolicyLabel() {
      if (!Array.isArray(this.definitionModel?.rules)) return ''
      return { FIRST: '首次命中', ALL: '全部执行', UNIQUE: '唯一命中' }[this.tablePolicy] || ''
    },
    tablePolicy() {
      return String(this.definitionModel?.hitPolicy || 'FIRST').trim().toUpperCase()
    },
    decisionTableRows() {
      const model = this.definitionModel || {}
      const rules = Array.isArray(model.rules) ? model.rules : []
      const branches = this._getStatements().filter(node => node.type === 'IF')
      // UNIQUE 先逐行评估条件，再检查冲突，最后才按行号执行动作。
      const guard = branches.findIndex(node =>
        node.children?.[1]?.children?.some(child => child.token === 'UNIQUE_HIT_POLICY_MATCHED_MULTIPLE_RULES'))
      const unique = this.tablePolicy === 'UNIQUE' || guard >= 0
      const predicates = unique ? branches.slice(0, guard >= 0 ? guard : rules.length) : branches
      const traceRows = predicates.flatMap(node => this._walkIfChain(node))
      const uniqueActions = unique && guard >= 0 ? this._walkIfChain(branches[guard + 1]) : []
      let priorHit = false
      return Array.from({ length: rules.length || traceRows.length }, (_, index) => {
        const rule = rules[index]
        const trace = traceRows[index]
        const condition = trace?.condNode
        const firstStopped = !unique && this.tablePolicy === 'FIRST' && priorHit && branches.length === 1
        let status = 'missing'
        if (trace?.evaluated === false || (!trace && firstStopped)) status = 'skipped'
        else if (trace?.evaluated && (typeof condition?.value === 'boolean' || trace.defaultBranch)) status = trace.hit ? 'hit' : 'miss'
        const root = rule ? rule.conditionRoot || this._legacyTableConditionRoot(rule, model) : this._tableConditionFromTrace(condition)
        const conditionTree = root && (root.type !== 'group' || root.children?.length)
          ? this._buildRuleSetConditionTree(root, condition || (status === 'skipped' ? { evaluated: false } : null))
          : null
        let conditionText = ''
        if (!conditionTree) {
          if (root) conditionText = this._modelConditionText(root)
          else if (condition) conditionText = this._traceCondText(condition)
          else conditionText = trace?.defaultBranch ? '默认规则' : '未记录条件'
        }
        const tracedActions = unique ? uniqueActions[index]?.actionBlock : trace?.actionBlock
        priorHit ||= status === 'hit'
        return {
          key: index, ruleCode: 'R' + (index + 1), ruleName: rule?.ruleName || rule?.name || rule?.ruleCode || '',
          status, statusText: this._tableRuleStatusText(status, firstStopped), hit: status === 'hit',
          conditionTree, conditionText,
          actions: this._tableTraceActions(rule, model, tracedActions),
        }
      })
    },
    traceRuleRows() {
      return this.effectiveType === 'TABLE' ? this.decisionTableRows : this.ruleSetRows
    },
    traceHitRows() {
      return this.effectiveType === 'TABLE' ? this.decisionTableRows.filter(row => row.hit) : this.ruleSetHitRows
    },
    traceSummaryEmpty() {
      if (this.effectiveType === 'TABLE' && (!this.decisionTableRows.length ||
          this.decisionTableRows.some(row => row.status === 'missing'))) return '未记录命中结果'
      return '无命中'
    },
    ruleCols: function () {
      var cols = [],
        seen = {}
      for (var i = 0; i < this.tableRules.length; i++) {
        var keys = Object.keys(this.tableRules[i].conds)
        for (var j = 0; j < keys.length; j++) {
          if (!seen[keys[j]]) {
            seen[keys[j]] = true
            cols.push(keys[j])
          }
        }
      }
      return cols
    },
    actionCols: function () {
      var cols = [],
        seen = {}
      for (var i = 0; i < this.tableRules.length; i++) {
        var keys = Object.keys(this.tableRules[i].acts)
        for (var j = 0; j < keys.length; j++) {
          if (!seen[keys[j]]) {
            seen[keys[j]] = true
            cols.push(keys[j])
          }
        }
      }
      return cols
    },
    ruleSetModelRules: function () {
      var m = this.definitionModel
      var rules = m && Array.isArray(m.rules) ? m.rules : []
      var list = []
      for (var i = 0; i < rules.length; i++) {
        var rule = rules[i]
        if (!rule) continue
        if (rule.enabled === false || rule.status === 0) continue
        list.push(Object.assign({ _originOrder: i + 1 }, rule))
      }
      list.sort(function (a, b) {
        var pa =
          a.priority === undefined || a.priority === null
            ? 1
            : Number(a.priority)
        var pb =
          b.priority === undefined || b.priority === null
            ? 1
            : Number(b.priority)
        if (pb !== pa) return pb - pa
        return (a._originOrder || 0) - (b._originOrder || 0)
      })
      return list
    },
    ruleSetIfNodes: function () {
      var stmts = this._getStatements()
      var nodes = []
      for (var i = 0; i < stmts.length; i++) {
        if (stmts[i] && stmts[i].type === 'IF') nodes.push(stmts[i])
      }
      return nodes
    },
    ruleSetConditionTraces: function () {
      var assignments = Object.create(null)
      var markers = []
      var walk = function (node) {
        if (!node || node.type === 'DEFINE_FUNCTION' || node.type === 'DEFINE_MACRO') return
        var children = node.children || []
        if (node.type === 'OPERATOR' && node.token === '=' && children[0] &&
            /^_ruleSetEval\d+$/.test(children[0].token)) {
          assignments[children[0].token] = children[1]
        }
        if (node.type === 'FUNCTION' && node.token === 'recordRuleSetItem' && children.length >= 3) {
          // 未执行的字符串常量仍保留 token，用它定位被串行模式跳过的规则。
          var code = children[0].value
          if (code === undefined) {
            try { code = JSON.parse(children[0].token) } catch (e) { code = null }
          }
          if (code != null) markers.push({ code: String(code), variable: children[2].token })
        }
        children.forEach(walk)
      }
      this._getStatements().forEach(walk)
      var conditions = Object.create(null)
      markers.forEach(function (marker) {
        if (Object.prototype.hasOwnProperty.call(assignments, marker.variable))
          conditions[marker.code] = assignments[marker.variable]
      })
      return conditions
    },
    ruleSetOutputHits: function () {
      var output = this.parsedOutput
      if (!Array.isArray(output)) return null
      var hits = {}
      for (var i = 0; i < output.length; i++) {
        if (output[i] && output[i].ruleCode)
          hits[String(output[i].ruleCode)] = output[i]
      }
      return hits
    },
    ruleSetEventStatuses: function () {
      if (!Array.isArray(this.ruleSetEvents)) return null
      var statuses = {}
      var found = false
      for (var i = 0; i < this.ruleSetEvents.length; i++) {
        var event = this.ruleSetEvents[i]
        if (!event || event.type !== 'RULE_SET_ITEM' || !event.ruleCode)
          continue
        found = true
        statuses[String(event.ruleCode)] =
          event.evaluated === false
            ? 'skipped'
            : event.hit === true
            ? 'hit'
            : 'miss'
      }
      return found ? statuses : null
    },
    ruleSetRows: function () {
      var rules = this.ruleSetModelRules
      var rows = []
      for (var i = 0; i < rules.length; i++) {
        var rule = rules[i]
        var ifNode = this.ruleSetIfNodes[i] || null
        var ruleCode = rule.ruleCode || 'R' + String(rule._originOrder || i + 1).padStart(4, '0')
        var currentTrace = Object.prototype.hasOwnProperty.call(this.ruleSetConditionTraces, ruleCode)
        var conditionTrace = currentTrace
          ? this.ruleSetConditionTraces[ruleCode] : this._ruleSetConditionNode(ifNode)
        var conditionTree = this._buildRuleSetConditionTree(rule.conditionRoot, conditionTrace)
        var traceStatus = currentTrace
          ? !conditionTrace || conditionTrace.evaluated === false || typeof conditionTrace.value !== 'boolean'
            ? 'skipped' : conditionTrace.value ? 'hit' : 'miss'
          : this._ruleSetRowStatus(ifNode)
        var status = traceStatus
        if (this.ruleSetEventStatuses !== null) {
          status = Object.prototype.hasOwnProperty.call(
            this.ruleSetEventStatuses,
            String(ruleCode)
          )
            ? this.ruleSetEventStatuses[String(ruleCode)]
            : 'skipped'
        } else if (this.ruleSetOutputHits !== null) {
          status = this.ruleSetOutputHits[String(ruleCode)]
            ? 'hit'
            : traceStatus === 'skipped'
            ? 'skipped'
            : 'miss'
        }
        rows.push({
          key: ruleCode + '-' + i,
          ruleCode: ruleCode,
          ruleName: rule.ruleName || ruleCode,
          priority:
            rule.priority === undefined || rule.priority === null
              ? 1
              : rule.priority,
          order: rule._originOrder || i + 1,
          status: status,
          statusText:
            status === 'hit'
              ? '命中'
              : status === 'skipped'
              ? '跳过'
              : '未命中',
          hit: status === 'hit',
          conditionTree: conditionTree,
          conditions: this._buildRuleSetConditionItems(conditionTree),
          actions:
            status === 'hit'
              ? this._buildRuleSetActionItems(rule.actionData)
              : [],
        })
      }
      return rows
    },
    ruleSetHitRows: function () {
      var result = []
      var output = this.parsedOutput
      if (Array.isArray(output)) {
        var rowsByCode = {}
        for (var i = 0; i < this.ruleSetRows.length; i++) {
          rowsByCode[String(this.ruleSetRows[i].ruleCode)] = this.ruleSetRows[i]
        }
        for (var j = 0; j < output.length; j++) {
          var outputHit = output[j]
          if (!outputHit || !outputHit.ruleCode) continue
          result.push(
            rowsByCode[String(outputHit.ruleCode)] || {
              key: 'output-' + j + '-' + outputHit.ruleCode,
              ruleCode: outputHit.ruleCode,
              ruleName: outputHit.ruleName || outputHit.ruleCode,
            }
          )
        }
        return result
      }
      for (var k = 0; k < this.ruleSetRows.length; k++) {
        if (this.ruleSetRows[k].hit) result.push(this.ruleSetRows[k])
      }
      return result
    },

    // ─── 评分卡 ───
    scoreItems: function () {
      var stmts = this._getStatements()
      var items = []
      var running = 0
      for (var i = 0; i < stmts.length; i++) {
        var s = stmts[i]
        if (s.type === 'OPERATOR' && s.token === '=' && items.length === 0) {
          var vn = s.children && s.children[0] && s.children[0].token
          if (vn === 'totalScore') {
            var iv = this._getAssignLiteral(s)
            running = typeof iv === 'number' ? iv : 0
            items.push({
              dimension: '基础分',
              inputValue: '-',
              ruleText: '-',
              score: running,
              scoreDisplay: String(running),
              subtotalDisplay: String(running),
              hit: false,
              isResult: false,
            })
          }
        } else if (s.type === 'IF') {
          var assigns = this._extractAssigns(s.children && s.children[1])
          if (assigns.length > 0 && assigns[0].varName === 'totalScore') {
            var cond = s.children && s.children[0]
            var condHit = cond && cond.value === true
            var delta = this._getScoreDelta(s.children && s.children[1])
            var dim = this._getScoreDimension(cond)
            var inputVal = this._getScoreInputValue(cond)
            if (condHit) running = running + delta
            items.push({
              dimension: dim,
              inputValue: inputVal,
              ruleText: this._condTextSimple(cond),
              score: delta,
              scoreDisplay: (delta >= 0 ? '+' : '') + delta,
              subtotalDisplay: condHit ? String(running) : '-',
              hit: condHit,
              isResult: false,
            })
          } else if (assigns.length > 0 && assigns[0].varName === 'riskLevel') {
            var condR = s.children && s.children[0]
            var hitR = condR && condR.value === true
            var rv = hitR
              ? assigns[0].value
              : this._findThresholdResult(stmts, i)
            items.push({
              dimension: '风险评级',
              inputValue: '-',
              ruleText: this._buildThresholdText(stmts, i),
              score: '',
              scoreDisplay: '',
              subtotalDisplay: rv || '-',
              hit: true,
              isResult: true,
            })
            break
          }
        }
      }
      return items
    },

    /** 复杂评分卡专用解析：遍历完整 if/else if 链（含未求值分支） */
    scoreAdvItems: function () {
      var stmts = this._getStatements()
      var items = []
      var running = 0
      var resCode = null
      var i = 0

      while (i < stmts.length) {
        var s = stmts[i]
        if (
          s &&
          s.type === 'OPERATOR' &&
          s.token === '=' &&
          s.children &&
          s.children[0]
        ) {
          resCode = s.children[0].token
          var iv = this._getAssignLiteral(s)
          running = typeof iv === 'number' ? iv : 0
          items.push({
            dimension: '基础分',
            inputValue: '-',
            ruleText: '-',
            score: running,
            scoreDisplay: String(running),
            subtotalDisplay: String(running),
            hit: false,
            isResult: false,
            status: '',
          })
          i++
          break
        }
        i++
      }

      while (i < stmts.length) {
        var stmt = stmts[i]
        if (!stmt) {
          i++
          continue
        }

        if (
          stmt.type === 'OPERATOR' &&
          stmt.token === '=' &&
          stmt.children &&
          stmt.children[0]
        ) {
          var varName = stmt.children[0].token
          if (varName && varName.indexOf('_dim_') === 0) {
            var nextStmt = i + 1 < stmts.length ? stmts[i + 1] : null
            if (nextStmt && nextStmt.type === 'IF') {
              var dimItems = this._walkScoreAdvChain(nextStmt, varName)
              var scoreWeight = this._scoreAdvWeight(varName)
              var dimHitScore = 0
              var anyHit = false
              for (var d = 0; d < dimItems.length; d++) {
                dimItems[d].score = dimItems[d].score * scoreWeight
                dimItems[d].scoreDisplay = (dimItems[d].score >= 0 ? '+' : '') + dimItems[d].score
                if (dimItems[d].hit) {
                  dimHitScore = dimItems[d].score
                  anyHit = true
                }
                items.push(dimItems[d])
              }
              i += 2

              if (
                i < stmts.length &&
                stmts[i] &&
                stmts[i].type === 'OPERATOR' &&
                stmts[i].token === '='
              ) {
                var accumTarget =
                  stmts[i].children &&
                  stmts[i].children[0] &&
                  stmts[i].children[0].token
                if (accumTarget === resCode) {
                  if (anyHit) running = running + dimHitScore
                  for (var d2 = items.length - 1; d2 >= 0; d2--) {
                    if (items[d2].hit && !items[d2].isResult) {
                      items[d2].subtotalDisplay = String(running)
                      break
                    }
                  }
                  i++
                }
              }
              continue
            }
          }
          i++
          continue
        }

        if (stmt.type === 'IF') {
          var assigns = this._extractAssigns(stmt.children && stmt.children[1])
          if (assigns.length > 0 && assigns[0].varName !== resCode) {
            var levelVarName = assigns[0].varName
            var condR = stmt.children && stmt.children[0]
            var hitR = condR && condR.value === true
            var rv = hitR
              ? this._fv(assigns[0].value)
              : this._findThresholdResult(stmts, i)
            items.push({
              dimension: this.varMap[levelVarName] || '风险评级',
              inputValue: '-',
              ruleText: this._buildThresholdText(stmts, i),
              score: '',
              scoreDisplay: '',
              subtotalDisplay: rv || '-',
              hit: true,
              isResult: true,
              status: '',
            })
            break
          }
        }
        i++
      }
      return items
    },
    /** 根据模型类型返回对应的评分卡行数据 */
    effectiveScoreItems: function () {
      return this.effectiveType === 'SCORE_ADV'
        ? this.scoreAdvItems
        : this.scoreItems
    },

    /**
     * 合并内置函数中文名与项目函数中文名（项目配置覆盖内置）
     */
    effectiveFunctionNameMap: function () {
      var m = Object.assign({}, BUILTIN_FUNC_CN)
      var ext = this.functionNameMap || {}
      for (var k in ext) {
        if (ext[k]) m[k] = ext[k]
      }
      return m
    },

    /**
     * 评分卡「风险等级」行规则条件列展示的汇总公式（仅命中分支；形如 100 +IF(…)×分）
     */
    scoreFormulaDisplayText: function () {
      var items = this.effectiveScoreItems
      if (!items || items.length === 0) return ''
      var parts = []
      for (var i = 0; i < items.length; i++) {
        var item = items[i]
        if (item.isResult) continue
        if (item.dimension === '基础分') {
          parts.push(String(item.score))
          continue
        }
        if (!item.hit) continue
        var condLabel = this._condTextCompact(item.ruleText, item.dimension)
        parts.push('+IF(' + condLabel + ')×' + item.score)
      }
      return parts.join(' ')
    },

    /** 复杂评分卡最终得分 */
    scoreAdvFinalResult: function () {
      var items = this.effectiveScoreItems
      if (!items || items.length === 0) return null
      for (var i = items.length - 1; i >= 0; i--) {
        if (items[i].isResult) return items[i].subtotalDisplay
      }
      var running = 0
      for (var r = 0; r < items.length; r++) {
        if (items[r].hit && items[r].subtotalDisplay !== '-') {
          running = Number(items[r].subtotalDisplay)
        }
      }
      return running || null
    },

    /** 复杂交叉表命中结果汇总 */
    crossAdvHitResult: function () {
      var rules = this.tableRules
      for (var i = 0; i < rules.length; i++) {
        if (rules[i].hit) {
          var vals = []
          var keys = Object.keys(rules[i].acts)
          for (var j = 0; j < keys.length; j++) {
            vals.push(rules[i].acts[keys[j]])
          }
          return vals.join(', ') || 'R' + rules[i].no
        }
      }
      return ''
    },

    /** 简单交叉表：来自设计器的模型快照 */
    traceCrossSimpleModel: function () {
      var m = this.definitionModel
      if (
        !m ||
        !Array.isArray(m.rowHeaders) ||
        !Array.isArray(m.colHeaders) ||
        !Array.isArray(m.cells)
      )
        return null
      return m
    },
    /** 复杂交叉表：含多维 rowDimensions / colDimensions */
    traceCrossAdvModel: function () {
      var m = this.definitionModel
      if (
        !m ||
        !Array.isArray(m.rowDimensions) ||
        !Array.isArray(m.colDimensions) ||
        !Array.isArray(m.cells)
      )
        return null
      if (m.rowDimensions.length < 1 || m.colDimensions.length < 1) return null
      return m
    },
    /** 行维度笛卡尔积（复杂交叉表） */
    traceAdvRowCombinations: function () {
      if (!this.traceCrossAdvModel) return []
      return this._cartesianProductSegs(this.traceCrossAdvModel.rowDimensions)
    },
    /** 列维度笛卡尔积（复杂交叉表） */
    traceAdvColCombinations: function () {
      if (!this.traceCrossAdvModel) return []
      return this._cartesianProductSegs(this.traceCrossAdvModel.colDimensions)
    },
    traceAdvColDimLevels: function () {
      if (!this.traceCrossAdvModel) return 1
      return Math.max(1, this.traceCrossAdvModel.colDimensions.length)
    },
    traceAdvRowDimLevels: function () {
      if (!this.traceCrossAdvModel) return 1
      return Math.max(1, this.traceCrossAdvModel.rowDimensions.length)
    },
    traceAdvRowDimLabel: function () {
      if (!this.traceCrossAdvModel) return '行'
      var dims = this.traceCrossAdvModel.rowDimensions || []
      return (
        dims
          .map(function (d) {
            return d.varLabel || d.varCode || ''
          })
          .join(' / ') || '行'
      )
    },
    traceAdvColDimLabel: function () {
      if (!this.traceCrossAdvModel) return '列'
      var dims = this.traceCrossAdvModel.colDimensions || []
      return (
        dims
          .map(function (d) {
            return d.varLabel || d.varCode || ''
          })
          .join(' / ') || '列'
      )
    },
    /**
     * 与 AdvancedCrossTable 一致的多级列表头；每格带 colStart/colEnd（数据列下标区间，左闭右开），
     * 用于命中时同时高亮第一级合并列头。
     */
    traceAdvColHeaderRows: function () {
      var m = this.traceCrossAdvModel
      if (!m) return []
      var dims = m.colDimensions || []
      if (dims.length === 0) return []
      var rows = []
      for (var level = 0; level < dims.length; level++) {
        var cells = []
        var colspan = 1
        for (var l = level + 1; l < dims.length; l++) {
          colspan *= (dims[l].segments || []).length || 1
        }
        var repeat = 1
        for (var l2 = 0; l2 < level; l2++) {
          repeat *= (dims[l2].segments || []).length || 1
        }
        var segs = dims[level].segments || []
        var colCursor = 0
        for (var r = 0; r < repeat; r++) {
          for (var s = 0; s < segs.length; s++) {
            var seg = segs[s]
            var colStart = colCursor
            var colEnd = colCursor + colspan
            cells.push({
              label: seg.label || seg.value || '-',
              colspan: colspan,
              colStart: colStart,
              colEnd: colEnd,
            })
            colCursor = colEnd
          }
        }
        rows.push(cells)
      }
      return rows
    },
    /** 与 AdvancedCrossTable 一致的多级行表头（每行一组 td） */
    traceAdvRowHeaderCells: function () {
      var m = this.traceCrossAdvModel
      if (!m) return []
      var dims = m.rowDimensions || []
      var combos = this.traceAdvRowCombinations
      var totalRows = combos.length
      var result = []
      for (var ri = 0; ri < totalRows; ri++) {
        var cells = []
        for (var level = 0; level < dims.length; level++) {
          var rowspan = 1
          for (var l = level + 1; l < dims.length; l++) {
            rowspan *= (dims[l].segments || []).length || 1
          }
          if (ri % rowspan === 0) {
            var combo = combos[ri]
            var seg = combo && combo[level]
            cells.push({
              label: seg ? seg.label || seg.value || '-' : '-',
              rowspan: rowspan,
              level: level,
            })
          }
        }
        result.push(cells)
      }
      return result
    },
    /** 简单交叉：与编译器相同的非空单元格顺序下，命中分支对应的 (r,c) */
    crossSimpleHitCoords: function () {
      var m = this.traceCrossSimpleModel
      if (!m) return null
      var order = this._crossCompileOrder(m.rowHeaders, m.colHeaders, m.cells)
      var rules = this.tableRules
      for (var i = 0; i < rules.length; i++) {
        if (rules[i].hit && i < order.length) return order[i]
      }
      return null
    },
    /** 复杂交叉：命中单元格 (ri,ci)，顺序与 AdvancedCrossTableCompiler 一致 */
    crossAdvHitCoords: function () {
      var m = this.traceCrossAdvModel
      if (!m) return null
      var order = this._advCrossCompileOrder(
        m.rowDimensions,
        m.colDimensions,
        m.cells
      )
      var rules = this.tableRules
      for (var i = 0; i < rules.length; i++) {
        if (rules[i].hit && i < order.length) return order[i]
      }
      return null
    },

    // ─── 决策树 ───
    treeData: function () {
      var stmts = this._getStatements()
      var ifNode = this._findFirstIf(stmts)
      if (!ifNode) return null
      var labelIdx = { i: 0 }
      return this._buildTree(ifNode, this.treeGraphLabels, labelIdx)
    },
    /** 从 modelData 按图遍历顺序提取决策树标注：[{ name, edges: [{ name, targetName, isLeaf }] }] */
    treeGraphLabels: function () {
      if (!this.modelData || !this.modelData.nodes || !this.modelData.edges)
        return []
      var nodes = this.modelData.nodes
      var edges = this.modelData.edges
      var nodeMap = {}
      var outEdgeMap = {}
      for (var i = 0; i < nodes.length; i++) {
        nodeMap[nodes[i].id] = nodes[i]
        outEdgeMap[nodes[i].id] = []
      }
      for (var j = 0; j < edges.length; j++) {
        if (!outEdgeMap[edges[j].source]) outEdgeMap[edges[j].source] = []
        outEdgeMap[edges[j].source].push(edges[j])
      }
      var startId = null
      for (var k in nodeMap) {
        if (nodeMap[k].type === 'start') {
          startId = k
          break
        }
      }
      if (!startId) return []
      var result = []
      var startOuts = outEdgeMap[startId] || []
      var firstTarget = startOuts.length > 0 ? startOuts[0].target : null
      this._walkTreeGraph(firstTarget, nodeMap, outEdgeMap, result)
      return result
    },
    treePath: function () {
      if (!this.treeData) return []
      var path = []
      this._collectPath(this.treeData, path)
      return path
    },
    /** 决策树最终命中结果（叶子节点的值） */
    treeHitResult: function () {
      if (!this.treeData) return ''
      var result = this._findHitLeaf(this.treeData)
      return result || ''
    },

    // ─── 决策流 ───
    flowSteps: function () {
      var steps = []
      var self = this
      var inp = this.parsedInput || {}
      var params = Object.keys(inp).map(function (k) {
        return { label: self.varMap[k] || k, value: self._fv(inp[k]) }
      })
      steps.push({ type: 'start', params: params })
      var stmts = this._getStatements()
      this._walkFlow(stmts, steps)
      var lastAction = null
      for (var i = steps.length - 1; i >= 0; i--) {
        if (steps[i].type === 'action') {
          lastAction = steps[i]
          break
        }
      }
      var endText = lastAction
        ? lastAction.text
            .split('=')
            .map(function (s) {
              return s.trim()
            })
            .join(' 确定为 ')
        : ''
      steps.push({ type: 'end', text: endText })
      return steps
    },

    /** 决策流卡片式数据（增强版） */
    flowExecutionCards: function () {
      var cards = []
      var stmts = this._getStatements()
      var stepNo = { n: 1 }
      var nameIdx = { i: 0 }
      var nodeNames = this.orderedNodeNames
      this._buildFlowCards(stmts, cards, stepNo, nodeNames, nameIdx)
      return cards
    },
    flowCards: function () {
      var cards = this.flowExecutionCards.slice()
      if (cards.length > 0) {
        cards[cards.length - 1] = {
          ...cards[cards.length - 1], stepType: 'end', title: '最终结果汇总',
          status: 'end', statusText: '流程结束',
        }
      }
      return cards
    },
    /** 决策流最终输出值 */
    flowFinalResult: function () {
      var cards = this.flowCards
      if (cards.length > 0) {
        var last = cards[cards.length - 1]
        if (last.result !== undefined) return last.result
      }
      return this.parsedOutput
    },
    /** 决策流最终结果标签 */
    flowFinalLabel: function () {
      var nn = this.orderedNodeNames
      if (nn.length > 0) {
        for (var i = nn.length - 1; i >= 0; i--) {
          if (nn[i].type === 'task' && nn[i].name) return nn[i].name
        }
      }
      var cards = this.flowCards
      if (cards.length > 0) {
        var last = cards[cards.length - 1]
        if (last.targetVar && this.varMap[last.targetVar])
          return this.varMap[last.targetVar]
      }
      return '最终结果'
    },
    /** 决策流最终结果展示文本 */
    flowFinalDisplay: function () {
      var v = this.flowFinalResult
      if (v === null || v === undefined) return '-'
      if (typeof v === 'object') {
        try {
          return JSON.stringify(v)
        } catch (e) {
          return String(v)
        }
      }
      return String(v)
    },

    /** 从 modelData 按图遍历顺序提取节点名称列表 [{type, name}] */
    orderedNodeNames: function () {
      if (!this.modelData || !this.modelData.nodes || !this.modelData.edges)
        return []
      var nodes = this.modelData.nodes
      var edges = this.modelData.edges
      var nodeMap = {}
      var outEdgeMap = {}
      for (var i = 0; i < nodes.length; i++) {
        nodeMap[nodes[i].id] = nodes[i]
        outEdgeMap[nodes[i].id] = []
      }
      for (var j = 0; j < edges.length; j++) {
        if (!outEdgeMap[edges[j].source]) outEdgeMap[edges[j].source] = []
        outEdgeMap[edges[j].source].push(edges[j])
      }
      var startId = null
      for (var k in nodeMap) {
        if (nodeMap[k].type === 'start') {
          startId = k
          break
        }
      }
      if (!startId) return []
      var result = []
      var visited = {}
      var current = startId
      while (current && !visited[current]) {
        visited[current] = true
        var nd = nodeMap[current]
        if (!nd) break
        if (nd.type === 'task') {
          result.push({ type: 'task', name: nd.name || '' })
          var outs = outEdgeMap[current] || []
          current = outs.length > 0 ? outs[0].target : null
        } else if (nd.type === 'decision') {
          result.push({ type: 'decision', name: nd.name || '' })
          current = this._findGraphMerge(current, outEdgeMap, nodeMap)
        } else {
          outs = outEdgeMap[current] || []
          current = outs.length > 0 ? outs[0].target : null
        }
      }
      return result
    },

    // ─── 默认表达式追踪树 ───
    usedVariables: function () {
      var vars = [],
        seen = {}
      this._walk(this.rootNodes, vars, seen)
      return vars
    },
    traceVariablesByCode() {
      return new Map(this.usedVariables.map(variable => [variable.code, variable]))
    },
    finalResult: function () {
      if (!this.rootNodes || this.rootNodes.length === 0) return undefined
      var po = this.parsedOutput
      if (po !== null && po !== undefined && !this._isTraceJsonRefStub(po))
        return po
      var value = this.rootNodes[this.rootNodes.length - 1].value
      if (this._isTraceJsonRefStub(value)) {
        var resolved = this._resolveTraceRef(value.$ref)
        if (resolved !== undefined && !this._isTraceJsonRefStub(resolved))
          return resolved
        return undefined
      }
      return value
    },
    finalText: function () {
      return this.fmtVal(this.finalResult)
    },
    finalCls: function () {
      if (this.finalResult === true) return 'is-true'
      if (this.finalResult === false) return 'is-false'
      return 'is-val'
    },
  },
  methods: {
    traceJson: function (value) {
      try {
        return JSON.stringify(value)
      } catch (e) {
        return ''
      }
    },
    experimentRouteLabel: function (event) {
      if (!event) return '未知分流步骤'
      if (event.type === 'ROUTING_START') {
        var stage = event.stage === 'TEST' ? '空跑测试' : '生产分流'
        var mode = event.routingMode === 'CONDITION' ? '条件分流' : '比例分流'
        return stage + '开始 · ' + mode
      }
      if (event.type === 'RANDOM_VALUE') return '随机值 ' + event.value
      if (event.type === 'CONDITION_EVALUATED') {
        return (
          (event.groupCode || '实验组') +
          ' 条件' +
          (event.matched ? '满足' : '不满足')
        )
      }
      if (event.type === 'CONDITION_RULE') {
        return (
          '条件规则 ' +
          (event.ruleCode || '-') +
          ' 返回 ' +
          this.fmtVal(event.result)
        )
      }
      if (event.type === 'GROUP_SELECTED') {
        return (
          '命中 ' +
          (event.groupCode || '-') +
          (event.reason ? ' · ' + event.reason : '')
        )
      }
      return event.type || '分流步骤'
    },
    ruleModelTypeLabel: function (modelType) {
      var labels = {
        TABLE: '决策表',
        TREE: '决策树',
        FLOW: '决策流',
        RULE_SET: '规则集',
        CROSS: '交叉表',
        SCORE: '评分卡',
        CROSS_ADV: '复杂交叉表',
        SCORE_ADV: '复杂评分卡',
        SCRIPT: 'QL 脚本',
      }
      return labels[modelType] || modelType || '规则'
    },
    moduleTypeLabel: function (moduleType) {
      var labels = {
        DATASOURCE: '外数 API',
        EXTERNAL_API: '外数 API',
        DATABASE: '数据库查询',
        SFTP: 'SFTP 文件读取',
        LIST: '名单查询',
        MODEL: '模型执行',
      }
      return labels[moduleType] || moduleType || '过程调用'
    },
    moduleTraceSteps: function (event) {
      var steps = event && Array.isArray(event.traceSteps) ? event.traceSteps.slice() : []
      if (event && event.moduleType === 'LIST' && (event.input || event.output)) {
        steps.unshift({
          type: 'LIST_MATCH',
          label: '名单匹配',
          status: event.status,
          input: event.input,
          output: event.output,
        })
      }
      var events = this.ruleTraceFrame && Array.isArray(this.ruleTraceFrame.events)
        ? this.ruleTraceFrame.events : []
      var callId = event && event.callId
      events.filter(function (item) {
        return item && item.type === 'EXTERNAL_ASSIGNMENT' && callId && item.callId === callId
      }).forEach(function (item) {
        if (!steps.some(function (step) { return step === item })) {
          steps.push(item)
        }
      })
      return steps
    },
    moduleTraceSubtitle: function (event) {
      if (event && event.synthetic) return '仅保留赋值事件，关联 callId：' + (event.callId || '-')
      if (event && event.callId) return 'callId：' + event.callId
      return ''
    },
    executionStatusLabel: function (status) {
      return executionStatusLabel(status, status || '处理中')
    },
    moduleStepKey: function (event, step) {
      return (event && event.traceId ? event.traceId : 'module') + '-' + (step && step.sequence ? step.sequence : (step && step.type ? step.type : 'step'))
    },
    moduleStepStatusLabel: function (status) {
      return executionStatusLabel(status, '处理中')
    },
    moduleStepValue: function (value) {
      if (value === null || value === undefined) return '-'
      if (typeof value === 'string') return value
      try {
        return JSON.stringify(value, null, 2)
      } catch (e) {
        return String(value)
      }
    },
    ruleTraceStatusLabel: function (status) {
      return executionStatusLabel(status)
    },
    executionStatusHint,
    /**
     * 决策流卡片等处：模板中使用的函数展示名
     */
    funcDisplayName: function (code) {
      if (code === undefined || code === null || code === '') return '?'
      var s = String(code)
      var m = this.effectiveFunctionNameMap
      return (m && m[s]) || s
    },
    /**
     * 评分卡表格「规则条件」列：汇总行展示 scoreFormulaDisplayText，其余行仍为 ruleText
     */
    scoreRuleConditionText: function (item) {
      if (!item) return '-'
      if (
        item.isResult &&
        (this.effectiveType === 'SCORE' || this.effectiveType === 'SCORE_ADV')
      ) {
        return this.scoreFormulaDisplayText || '-'
      }
      return item.ruleText == null || item.ruleText === '' ? '-' : item.ruleText
    },
    /**
     * 简单交叉表矩阵单元格展示（只读）
     */
    traceCrossSimpleCellDisplay: function (ri, ci) {
      var m = this.traceCrossSimpleModel
      if (!m || !m.cells[ri]) return ''
      var operand =
        m.cellOperands && m.cellOperands[ri] ? m.cellOperands[ri][ci] : null
      if (operand && typeof operand === 'object') return operandDisplay(operand)
      var v = m.cells[ri][ci]
      if (v == null) return ''
      if (typeof v === 'object') return operandDisplay(v)
      return String(v)
    },
    /**
     * 复杂交叉表矩阵单元格展示（只读）
     */
    traceAdvCellDisplay: function (ri, ci) {
      var m = this.traceCrossAdvModel
      if (!m || !m.cells[ri]) return ''
      var raw = this._getAdvCellValue(m.cells[ri], ci)
      if (raw && typeof raw === 'object') return operandDisplay(raw)
      return raw != null && raw !== '' ? String(raw) : ''
    },
    /**
     * 与 CrossTableCompiler 一致：行优先遍历非空单元格，顺序对应 trace 中 if/else if 链
     */
    _crossCompileOrder: function (rowHeaders, colHeaders, cells) {
      var order = []
      if (!rowHeaders || !colHeaders || !cells) return order
      for (var r = 0; r < rowHeaders.length; r++) {
        for (var c = 0; c < colHeaders.length; c++) {
          var row = cells[r]
          var raw = row && row[c]
          var v = raw != null ? String(raw).trim() : ''
          if (v !== '') order.push({ r: r, c: c })
        }
      }
      return order
    },
    /**
     * 与 AdvancedCrossTableCompiler.getCellValue 一致解析单元格
     */
    _getAdvCellValue: function (rowCells, colIndex) {
      try {
        if (!rowCells) return null
        var val = rowCells[colIndex]
        if (Array.isArray(val)) return val[0] != null ? val[0] : null
        return val != null ? val : null
      } catch (e) {
        return null
      }
    },
    /**
     * 维度分段笛卡尔积（复杂交叉表），返回 segment 对象数组的数组
     */
    _cartesianProductSegs: function (dimensions) {
      if (!dimensions || dimensions.length === 0) return []
      var result = [[]]
      for (var d = 0; d < dimensions.length; d++) {
        var dim = dimensions[d]
        var segs = dim.segments || []
        if (segs.length === 0) return []
        var newResult = []
        for (var i = 0; i < result.length; i++) {
          var existing = result[i]
          for (var s = 0; s < segs.length; s++) {
            newResult.push(existing.concat([segs[s]]))
          }
        }
        result = newResult
      }
      return result
    },
    /**
     * 与 AdvancedCrossTableCompiler 一致：按 ri、ci 双层循环跳过空单元格后的顺序
     */
    _advCrossCompileOrder: function (rowDims, colDims, cells) {
      var order = []
      if (!rowDims || !colDims || !cells) return order
      var rowProduct = this._cartesianProductSegs(rowDims)
      var colProduct = this._cartesianProductSegs(colDims)
      for (var ri = 0; ri < rowProduct.length; ri++) {
        var rowCells = cells[ri]
        if (!rowCells) continue
        for (var ci = 0; ci < colProduct.length; ci++) {
          var cv = this._getAdvCellValue(rowCells, ci)
          if (cv != null && String(cv).trim() !== '')
            order.push({ ri: ri, ci: ci })
        }
      }
      return order
    },
    _onEsc: function (e) {
      if (e.key === 'Escape') this.fullscreen = false
    },
    _nodeResultValue: function (node) {
      if (!node || node.value === undefined) return undefined
      if (this._isTraceJsonRefStub(node.value)) {
        var resolved = this._resolveTraceRef(node.value.$ref)
        return resolved === undefined ? undefined : resolved
      }
      return node.value
    },
    _traceNodeValue: function (node) {
      if (!node) return undefined
      if (node.value !== undefined) return node.value
      return node.type === 'VARIABLE' ? this.getInputValue(node.token) : undefined
    },
    _traceNodeTitle: function (node) {
      if (!node) return '表达式'
      if (node.type === 'OPERATOR') {
        if (node.token === '=') {
          var target =
            node.children && node.children[0] && node.children[0].token
          return '赋值：' + (this.varMap[target] || target || '变量')
        }
        return (OP_CN[node.token] || node.token || '运算') + ' 运算'
      }
      if (node.type === 'IF') return '条件判断'
      if (node.type === 'FUNCTION' || node.type === 'METHOD')
        return '调用函数：' + this.funcDisplayName(node.token)
      if (node.type === 'VARIABLE')
        return this.varMap[node.token] || node.token || '变量'
      if (node.type === 'VALUE' || node.type === 'PRIMARY') return '常量值'
      return node.token || node.type || '表达式'
    },
    _traceNodeSubtitle: function (node) {
      if (!node) return ''
      if (node.type === 'OPERATOR' && node.token === '=') {
        var rhs = node.children && node.children[1]
        if (rhs) return this._formatExprReadable(rhs)
      }
      if (node.type === 'IF') return '按条件结果选择执行分支'
      return ''
    },
    _resolveTraceRef: function (path) {
      if (!path || path.charAt(0) !== '$') return undefined
      var cur = this.rawTraceData
      var re = /(?:\[(\d+)\])|(?:\.([A-Za-z_$][\w$]*))/g
      var m
      while ((m = re.exec(path)) !== null) {
        if (cur === null || cur === undefined) return undefined
        if (m[1] !== undefined) cur = cur[Number(m[1])]
        else cur = cur[m[2]]
      }
      return cur
    },
    fmtVal: function (v) {
      if (v === true) return '真'
      if (v === false) return '假'
      if (v === null || v === undefined) return '空'
      if (this._isTraceJsonRefStub(v)) {
        var resolved = this._resolveTraceRef(v.$ref)
        if (resolved !== undefined && !this._isTraceJsonRefStub(resolved))
          return this.fmtVal(resolved)
        return '空'
      }
      if (typeof v === 'object') {
        try {
          return JSON.stringify(v)
        } catch (e) {
          return String(v)
        }
      }
      return String(v)
    },
    valCls: function (v) {
      if (v === true) return 'is-true'
      if (v === false) return 'is-false'
      return 'is-val'
    },
    _fv: function (v) {
      if (v === true) return 'true'
      if (v === false) return 'false'
      if (v === null || v === undefined) return '空'
      if (typeof v === 'object') {
        try {
          return JSON.stringify(v)
        } catch (e) {
          return String(v)
        }
      }
      return String(v)
    },
    /** 面向展示的值格式化：布尔值转中文，其他原样 */
    _displayVal: function (v) {
      if (v === true) return '是'
      if (v === false) return '否'
      if (v === null || v === undefined) return '空'
      if (typeof v === 'object') {
        try {
          return JSON.stringify(v)
        } catch (e) {
          return String(v)
        }
      }
      return String(v)
    },
    _isFlowFormat: function () {
      if (!this.traceData || !Array.isArray(this.traceData)) return false
      var f = this.traceData[0]
      return f && f.node && ['task', 'decision', 'end'].indexOf(f.type) !== -1
    },
    _walk: function (nodes, vars, seen) {
      var list = Array.isArray(nodes) ? nodes : [nodes]
      for (var i = 0; i < list.length; i++) {
        var n = list[i]
        if (!n || typeof n !== 'object') continue
        if (n.type === 'VARIABLE' && n.token && !seen[n.token]) {
          seen[n.token] = true
          vars.push(this._traceContent(n))
        }
        if (n.children) this._walk(n.children, vars, seen)
      }
    },
    /** 展开 BLOCK/STATEMENT 包装，获取实际语句列表 */
    _getStatements: function () {
      var nodes = this.rootNodes
      var result = []
      for (var i = 0; i < nodes.length; i++) {
        var n = nodes[i]
        if (n && (n.type === 'DEFINE_FUNCTION' || n.type === 'DEFINE_MACRO'))
          continue
        if (n && (n.type === 'BLOCK' || n.type === 'STATEMENT') && n.children) {
          for (var j = 0; j < n.children.length; j++) {
            if (
              n.children[j] &&
              typeof n.children[j] === 'object' &&
              n.children[j].type !== 'DEFINE_FUNCTION' &&
              n.children[j].type !== 'DEFINE_MACRO'
            )
              result.push(n.children[j])
          }
        } else if (n) {
          result.push(n)
        }
      }
      return result
    },
    _findFirstIf: function (stmts) {
      for (var i = 0; i < stmts.length; i++) {
        if (stmts[i] && stmts[i].type === 'IF') return stmts[i]
      }
      return null
    },

    // ─── 决策表/交叉表解析 ───
    _tableConditionFromTrace(node) {
      if (node?.type !== 'OPERATOR' || node.children?.length !== 2) return null
      if (node.token === '&&' || node.token === '||') {
        const children = node.children.map(child => this._tableConditionFromTrace(child))
        return children.every(Boolean) ? { type: 'group', op: node.token === '&&' ? 'AND' : 'OR', children } : null
      }
      if (!['==', '!=', '>', '>=', '<', '<='].includes(node.token) ||
          !node.children.every(child => ['VARIABLE', 'VALUE', 'PRIMARY'].includes(child?.type))) return null
      return { type: 'leaf', operator: node.token, leftOperand: this._traceContent(node.children[0]),
        rightOperand: this._traceContent(node.children[1]) }
    },
    _legacyTableConditionRoot(rule, model) {
      return { type: 'group', op: 'AND', children: (rule.conditions || []).map((condition, index) => ({
        ...(model.conditions?.[index] || condition), type: 'leaf', operator: condition.operator || '==', value: condition.value,
      })) }
    },
    _modelConditionText(node) {
      return formatConditionTreeDescription(node, { labels: this.varMap })
    },
    _traceOperandLabel(operand) {
      const code = operand?.code || operand?.value
      if (code && operand.label?.endsWith(' ' + code)) {
        return { ...operand, label: operand.label.slice(0, -(String(code).length + 1)).trim() || code }
      }
      return operand
    },
    _tableTraceActions(rule, model, traced) {
      if (!rule) return this._extractAssigns(traced).map(action => ({
        targetOperand: action.targetOperand,
        valueText: action.value === undefined ? this._formatExprReadable(action.rhs) : this._displayVal(action.value),
      }))
      return (rule.actions || []).flatMap((action, index) => {
        const target = action.targetOperand || (action.varCode ? action : model.actions?.[index])
        if (!target) return []
        const value = action.valueOperand ? this._modelOperandText(action.valueOperand) : action.value
        return [{ targetOperand: this._traceOperandLabel(target), valueText: value === '' ? '""' : this._displayVal(value) }]
      })
    },
    _modelOperandText: function (operand) {
      if (!operand) return ''
      if (operand.kind === 'LITERAL') return operand.value
      return formatExpressionFormula(operand, { humanReadable: true })
    },
    _tableRuleStatusText: function (status, skippedByFirst) {
      if (status === 'hit') return '命中'
      if (status === 'miss') return '未命中'
      if (status === 'missing') return '未记录追踪'
      return skippedByFirst ? '未执行（首次命中后终止）' : '未执行'
    },
    _walkIfChain: function (node) {
      var rules = []
      var current = node
      var no = 1
      while (current && current.type === 'IF') {
        var ch = current.children || []
        var condNode = ch[0]
        var thenNode = ch[1]
        var elseNode = ch[2]
        var evaluated = condNode && condNode.evaluated !== false
        var hit = evaluated && condNode.value === true
        rules.push({
          no: no++,
          conds: this._extractConds(condNode),
          condNode: condNode,
          acts: this._extractActMap(thenNode),
          actionBlock: thenNode,
          evaluated: evaluated,
          hit: hit,
        })
        if (!elseNode) break
        var next = this._unwrapToIf(elseNode)
        if (next) {
          current = next
        } else {
          var isEvaled = elseNode.evaluated !== false
          rules.push({
            no: no++,
            conds: { _default: '其他' },
            defaultBranch: true,
            condNode: null,
            acts: this._extractActMap(elseNode),
            actionBlock: elseNode,
            evaluated: isEvaled,
            hit: isEvaled && !this._anyHit(rules),
          })
          break
        }
      }
      return rules
    },
    _anyHit: function (rules) {
      for (var i = 0; i < rules.length; i++) {
        if (rules[i].hit) return true
      }
      return false
    },
    _unwrapToIf: function (node) {
      if (!node) return null
      if (node.type === 'IF') return node
      if (
        (node.type === 'BLOCK' || node.type === 'STATEMENT') &&
        node.children
      ) {
        for (var i = 0; i < node.children.length; i++) {
          if (node.children[i] && node.children[i].type === 'IF')
            return node.children[i]
        }
      }
      return null
    },
    _extractConds: function (node) {
      var map = {}
      if (!node) return map
      var comps = this._flattenAnd(node)
      for (var i = 0; i < comps.length; i++) {
        var c = comps[i]
        if (c.type === 'OPERATOR' && c.children && c.children.length === 2) {
          var left = c.children[0]
          var right = c.children[1]
          var varName = left && left.token ? left.token : ''
          var val =
            right && right.value !== undefined
              ? right.value
              : (right && right.token) || ''
          map[varName] = this._fv(val)
        }
      }
      return map
    },
    _flattenAnd: function (node) {
      if (!node) return []
      if (node.type === 'OPERATOR' && node.token === '&&' && node.children) {
        return this._flattenAnd(node.children[0]).concat(
          this._flattenAnd(node.children[1])
        )
      }
      return [node]
    },
    _extractActMap: function (block) {
      var map = {}
      var assigns = this._extractAssigns(block)
      for (var i = 0; i < assigns.length; i++) {
        map[assigns[i].varName] = this._fv(assigns[i].value)
      }
      return map
    },
    _extractAssigns: function (block) {
      var acts = []
      const walk = (n) => {
        if (!n) return
        if (n.type === 'OPERATOR' && n.token === '=') {
          acts.push(this._traceAssignment(n))
          return
        }
        if (n.children) {
          for (var i = 0; i < n.children.length; i++) walk(n.children[i])
        }
      }
      walk(block)
      return acts
    },
    _ruleSetConditionNode: function (ifNode) {
      if (!ifNode || !ifNode.children) return null
      var cond = ifNode.children[0]
      if (
        cond &&
        cond.type === 'OPERATOR' &&
        cond.token === '&&' &&
        cond.children &&
        cond.children.length === 2
      ) {
        var left = cond.children[0]
        if (this._ruleSetIsMatchedGuard(left)) return cond.children[1]
      }
      return cond || null
    },
    _ruleSetIsMatchedGuard: function (node) {
      if (!node) return false
      if (
        node.type === 'OPERATOR' &&
        node.token === '!' &&
        node.children &&
        node.children[0]
      ) {
        return node.children[0].token === '_ruleSetMatched'
      }
      return node.token === '_ruleSetMatched'
    },
    _ruleSetRowStatus: function (ifNode) {
      if (!ifNode) return 'skipped'
      if (
        this._ruleSetHasEvaluatedHitAssign(
          ifNode.children && ifNode.children[1]
        )
      )
        return 'hit'
      var cond = this._ruleSetConditionNode(ifNode)
      if (!cond || cond.evaluated === false || cond.value === undefined)
        return 'skipped'
      return cond.value === true ? 'hit' : 'miss'
    },
    _ruleSetHasEvaluatedHitAssign: function (node) {
      var hit = false
      var walk = function (n) {
        if (!n || hit) return
        if (n.type === 'OPERATOR' && n.token === '=' && n.evaluated !== false) {
          var ch = n.children || []
          if (ch[0] && ch[0].token === '_ruleSetHit') hit = true
          return
        }
        if (n.children) {
          for (var i = 0; i < n.children.length; i++) walk(n.children[i])
        }
      }
      walk(node)
      return hit
    },
    _buildRuleSetConditionItems: function (tree) {
      var items = []
      var append = function (node) {
        if (!node) return
        if (node.kind !== 'group') { items.push(node); return }
        node.children.forEach(function (child, index) {
          if (index) items.push({ kind: 'join', text: node.operator === 'OR' ? '或' : '且' })
          append(child)
        })
      }
      append(tree)
      return items
    },
    _buildRuleSetConditionTree: function (node, traceNode) {
      if (!node) return null
      if (node.type !== 'group')
        return this._buildRuleSetConditionLeaf(node, traceNode)
      var operator =
        String(node.op || node.operator || 'AND').toUpperCase() === 'OR'
          ? 'OR'
          : 'AND'
      var traceOperator = operator === 'OR' ? '||' : '&&'
      var children = []
      var sourceChildren = node.children || []
      var childTraces = this._ruleSetGroupTraces(traceNode, traceOperator, sourceChildren.length)
      for (var i = 0; i < sourceChildren.length; i++) {
        var child = this._buildRuleSetConditionTree(
          sourceChildren[i],
          childTraces[i] || (traceNode?.evaluated === false ? traceNode : null)
        )
        if (child) children.push(child)
      }
      var skipped = traceNode && traceNode.evaluated === false
      var result = skipped
        ? null
        : traceNode && typeof traceNode.value === 'boolean'
        ? traceNode.value
        : this._ruleSetGroupResult(operator, children)
      return {
        kind: 'group',
        operator: operator,
        result: result,
        traceStatus: skipped ? 'skipped' : result === null ? 'missing' : 'evaluated',
        children: children,
      }
    },
    _ruleSetGroupTraces: function (traceNode, operator, count) {
      if (count <= 1) return [traceNode]
      if (!traceNode || traceNode.type !== 'OPERATOR' || traceNode.token !== operator) return []
      var children = traceNode.children || []
      if (children.length === count) return children
      // QLExpress 将 a && b && c 编成 (a && b) && c；只拆当前组，不拆子组/叶条件。
      if (children.length === 2) {
        var left = this._ruleSetGroupTraces(children[0], operator, count - 1)
        if (left.length === count - 1) return left.concat([children[1]])
      }
      return []
    },
    _ruleSetGroupResult: function (operator, children) {
      var results = (children || []).map(function (child) {
        return child.result
      })
      if (operator === 'OR' && results.indexOf(true) >= 0) return true
      if (operator === 'AND' && results.indexOf(false) >= 0) return false
      if (
        !results.length ||
        results.indexOf(null) >= 0 ||
        results.indexOf(undefined) >= 0
      )
        return null
      return operator === 'OR' ? false : true
    },
    _buildRuleSetConditionLeaf: function (leaf, traceNode) {
      var varCode = this._ruleSetLeafCode(leaf)
      const valueType = leaf.leftOperand?.valueType || leaf.varType
      const option = findConditionOperator(leaf.operator, valueType, leaf.leftOperand || leaf)
      const hasThreshold = !option?.noValue && !isSourceStatusOperator(leaf.operator)
      var skipped = traceNode && traceNode.evaluated === false
      var operands = this._ruleSetTraceOperands(leaf, traceNode)
      var actual = skipped ? undefined : this._traceOperandValue(operands[0])
      var actualSource = actual === undefined ? 'none' : 'trace'
      if (actual === undefined) {
        actual = this.getInputValue(varCode)
        if (actual !== undefined) actualSource = 'input'
      }
      var result = !skipped && traceNode && typeof traceNode.value === 'boolean'
        ? traceNode.value : null
      const contentOperand = this._traceOperandLabel(leaf.leftOperand) || { ...leaf, refType: leaf._refType || 'VARIABLE', refId: leaf._varId }
      const threshold = leaf.rightOperand || (leaf.valueKind === 'VAR'
        ? { refType: leaf._rightRefType || leaf.rightRefType || 'VARIABLE', refId: leaf._rightVarId ?? leaf.rightVarId, code: leaf.value, label: leaf.rightVarLabel }
        : { kind: 'LITERAL', value: leaf.value, valueType: leaf.varType })
      return {
        kind: 'condition',
        hasThreshold,
        contentOperand: { ...contentOperand, valueType: declaredContentType(contentOperand) || declaredContentType(operands[0]) || recordedValueType(actual) },
        thresholdOperand: hasThreshold ? { ...threshold, valueType: declaredContentType(threshold) || declaredContentType(operands[1]) || recordedValueType(this._traceOperandValue(operands[1])) } : null,
        varCode: varCode || '?',
        varName: this._ruleSetVarName(leaf),
        actualText: actual === undefined ? (skipped ? '未执行' : '未记录') : this.fmtVal(actual),
        actualSource: actualSource,
        traceStatus: skipped ? 'skipped' : result === null ? 'missing' : 'evaluated',
        operatorText: option?.label || this._ruleSetOperatorText(leaf.operator, leaf.varType),
        thresholdText: this._ruleSetThresholdText(leaf, skipped ? [] : operands),
        result: result,
      }
    },
    _ruleSetTraceOperands: function (leaf, traceNode) {
      var node = traceNode
      if (isSourceStatusOperator(leaf.operator)) return []
      // 否定条件编译为 !isBlank(left) && !predicate，读取保护判断中的原始操作数。
      const guard = node?.token === '&&' && node.children?.[0]
      if (guard?.token === '!' && guard.children?.[0]?.token === 'isBlank') return guard.children[0].children || []
      if (node && node.type === 'OPERATOR' && node.token === '!') node = (node.children || [])[0]
      if ((leaf.operator === 'between' || leaf.operator === 'not_between') &&
          node && node.token === '&&') node = (node.children || [])[0]
      if (!node) return []
      var children = node.children || []
      if (leaf.operator === 'in_array' || leaf.operator === 'not_in_array')
        return [children[1], children[0]]
      const dateComparison = ['DATE', 'DATETIME', 'TIMESTAMP', 'LOCALDATE', 'LOCALDATETIME'].includes(
        String(leaf.leftOperand?.valueType || leaf.varType || '').toUpperCase())
      return children.map(child => child?.type === 'FUNCTION' &&
        ((dateComparison && child.token === 'dateToMillis') || (leaf.operator?.startsWith('size_') && child.token === 'sizeOfValue'))
        ? child.children?.[0] : child)
    },
    _traceOperandValue: function (node) {
      if (!node || node.evaluated === false) return undefined
      if (node.value !== undefined) return node.value
      if (node.type === 'FIELD' && node.children && node.children[0]) {
        var ownerValue = this._traceOperandValue(node.children[0])
        if (ownerValue && typeof ownerValue === 'object' &&
            Object.prototype.hasOwnProperty.call(ownerValue, node.token))
          return ownerValue[node.token]
      }
      // QLExpress 已执行但返回 null 的节点，序列化时可能省略 value。
      return node.evaluated === true ? null : undefined
    },
    _ruleSetVarName: function (leaf) {
      var code = this._ruleSetLeafCode(leaf)
      var leftOperand = leaf && leaf.leftOperand
      var label =
        leftOperand && leftOperand.label
          ? leftOperand.label
          : leaf && leaf.varLabel
          ? leaf.varLabel
          : this.varMap[code] || ''
      if (!label) return code || '?'
      var text = String(label)
        .replace(new RegExp('\\s*' + this._escapeRegExp(code) + '$'), '')
        .trim()
      return text || label || code || '?'
    },
    _ruleSetThresholdText: function (leaf, operands) {
      var op = leaf && leaf.operator
      if (
        op === '*' ||
        op === 'is_null' ||
        op === 'not_null' ||
        op === 'is_empty' ||
        op === 'not_empty' ||
        op === 'is_true' ||
        op === 'is_false'
      ) {
        return this._ruleSetOperatorText(op, leaf && leaf.varType)
      }
      if (leaf && leaf.valueKind === 'VAR') {
        var label =
          leaf.rightVarLabel || this.varMap[leaf.value] || leaf.value || '?'
        var val = this._traceOperandValue(operands && operands[1])
        if (val === undefined) val = this.getInputValue(leaf.value)
        return label + (val !== undefined ? ' = ' + this.fmtVal(val) : '')
      }
      if (leaf && leaf.rightOperand) {
        var operand = leaf.rightOperand
        if (operand.kind === 'REFERENCE' || operand.kind === 'PATH') {
          var operandCode = operand.code || operand.value || ''
          var operandValue = this._traceOperandValue(operands && operands[1])
          if (operandValue === undefined) operandValue = this.getInputValue(operandCode)
          return (
            operandDisplay(operand) +
            (operandValue !== undefined
              ? ' = ' + this.fmtVal(operandValue)
              : '')
          )
        }
        return operandDisplay(operand)
      }
      return this.fmtVal(leaf ? leaf.value : '')
    },
    _ruleSetOperatorText: function (operator) {
      var map = {
        '==': '等于',
        '!=': '不等于',
        '>': '大于',
        '>=': '大于等于',
        '<': '小于',
        '<=': '小于等于',
        '*': '任意',
        is_null: '为空',
        not_null: '不为空',
        is_empty: '为空',
        not_empty: '非空',
        is_true: '为真',
        is_false: '为假',
        contains: '包含',
        not_contains: '不包含',
        starts_with: '以...开头',
        not_starts_with: '不以...开头',
        ends_with: '以...结尾',
        not_ends_with: '不以...结尾',
        in: '在列表中',
        not_in: '不在列表中',
        between: '介于',
        not_between: '不介于',
        contains_any: '包含任一',
        contains_all: '包含全部',
        has_key: '包含键',
        not_has_key: '不包含键',
      }
      return map[operator] || operator || '等于'
    },
    _ruleSetLeafCode: function (leaf) {
      if (!leaf) return ''
      return leaf.leftOperand
        ? compileOperand(leaf.leftOperand)
        : leaf.varCode || ''
    },
    _buildRuleSetActionItems: function (actionData) {
      var actions = Array.isArray(actionData) ? actionData : []
      var result = []
      for (var i = 0; i < actions.length; i++) {
        var a = actions[i]
        if (!a || a.type !== 'assign') continue
        var targetCode = a.targetOperand
          ? compileOperand(a.targetOperand)
          : a.target || '?'
        result.push({
          targetCode: targetCode,
          targetName: this._actionTargetName(a, targetCode),
          valueText: a.valueOperand
            ? operandDisplay(a.valueOperand)
            : this._displayVal(a.value),
        })
      }
      return result
    },
    _actionTargetName: function (action, targetCode) {
      var code = targetCode || (action && action.target ? action.target : '')
      var operandLabel =
        action && action.targetOperand ? action.targetOperand.label : ''
      var label = operandLabel || this.varMap[code] || action.varLabel || ''
      if (!label) return code || '?'
      return (
        String(label)
          .replace(new RegExp('\\s*' + this._escapeRegExp(code) + '$'), '')
          .trim() || label
      )
    },
    _escapeRegExp: function (s) {
      return String(s || '').replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
    },

    // ─── 评分卡解析 ───
    /** 生成评分卡公式中的条件紧凑文本，如 "信用等级A" 或 "年营收>=5000万" */
    _condTextCompact: function (ruleText, dimension) {
      if (!ruleText || ruleText === '-') return dimension || '?'
      var trimmed = ruleText.replace(/\s+/g, '')
      if (trimmed.indexOf('等于') !== -1) {
        return trimmed.replace(/等于/g, '')
      }
      return trimmed
    },
    _getAssignLiteral: function (assignNode) {
      if (!assignNode || !assignNode.children || !assignNode.children[1])
        return 0
      var rhs = assignNode.children[1]
      return rhs.value !== undefined ? rhs.value : 0
    },
    _getScoreDelta: function (thenBlock) {
      var delta = 0
      var walk = function (n) {
        if (!n) return
        if (
          n.type === 'OPERATOR' &&
          n.token === '=' &&
          n.children &&
          n.children[0] &&
          n.children[0].token === 'totalScore'
        ) {
          var rhs = n.children[1]
          if (
            rhs &&
            rhs.type === 'OPERATOR' &&
            (rhs.token === '+' || rhs.token === '-') &&
            rhs.children
          ) {
            var numChild = rhs.children[1]
            delta =
              numChild && numChild.value !== undefined ? numChild.value : 0
            if (rhs.token === '-') delta = -delta
          }
          return
        }
        if (n.children) {
          for (var i = 0; i < n.children.length; i++) walk(n.children[i])
        }
      }
      walk(thenBlock)
      return delta
    },
    /** 读取复杂评分卡编译器实际使用的组权重 × 维度权重。 */
    _scoreAdvWeight: function (dimVarName) {
      var match = /^_dim_(\d+)_(\d+)$/.exec(String(dimVarName || ''))
      var groups = this.definitionModel && this.definitionModel.dimensionGroups
      if (!match || !Array.isArray(groups)) return 1
      var group = groups[Number(match[1])]
      var dimension = group && Array.isArray(group.dimensions)
        ? group.dimensions[Number(match[2])] : null
      if (!group || !dimension) return 1
      var groupWeight = group.weight == null ? 1 : Number(group.weight)
      var dimensionWeight = dimension.weight == null ? 1 : Number(dimension.weight)
      return Number.isFinite(groupWeight) && groupWeight >= 0 && Number.isFinite(dimensionWeight) && dimensionWeight >= 0
        ? groupWeight * dimensionWeight : 1
    },

    /** 遍历复杂评分卡同维度 if/else if 完整链（含未求值分支） */
    _walkScoreAdvChain: function (ifNode, dimVarName) {
      var items = []
      var current = ifNode
      var dimName = null
      var inputValue = null

      while (current && current.type === 'IF') {
        var ch = current.children || []
        var condNode = ch[0]
        var thenNode = ch[1]
        var elseNode = ch[2]

        var wasEvaluated = condNode && condNode.evaluated !== false
        var condHit = wasEvaluated && condNode.value === true

        if (!dimName) {
          dimName = this._getScoreDimension(condNode)
          inputValue = this._getScoreInputValue(condNode)
        }

        var score = this._getDirectAssignScore(thenNode, dimVarName)
        var statusText = condHit ? 'hit' : wasEvaluated ? 'miss' : 'skipped'

        items.push({
          dimension: dimName,
          inputValue: inputValue,
          ruleText: this._condTextSimple(condNode),
          score: score,
          scoreDisplay: (score >= 0 ? '+' : '') + score,
          subtotalDisplay: '-',
          hit: condHit,
          isResult: false,
          status: statusText,
        })

        if (!elseNode) break
        var next = this._unwrapToIf(elseNode)
        if (!next) break
        current = next
      }
      return items
    },
    /** 从赋值块中提取直接赋值的分数（如 _dim_0_0 = 10） */
    _getDirectAssignScore: function (block, varName) {
      var result = null
      var walk = function (n) {
        if (!n || result !== null) return
        if (n.type === 'OPERATOR' && n.token === '=' && n.children) {
          var left = n.children[0]
          var right = n.children[1]
          if (left && left.token === varName && right) {
            if (n.value !== undefined && n.value !== null) {
              result = Number(n.value)
            } else if (right.value !== undefined && right.value !== null) {
              result = Number(right.value)
            } else if (right.token !== undefined && right.token !== null) {
              result = Number(right.token)
            }
          }
          return
        }
        if (n.children) {
          for (var i = 0; i < n.children.length; i++) walk(n.children[i])
        }
      }
      walk(block)
      return result !== null && !isNaN(result) ? result : 0
    },
    _getScoreDimension: function (condNode) {
      if (!condNode) return '-'
      var comps = this._flattenAnd(condNode)
      if (comps.length === 0) return '-'
      var first = comps[0]
      if (first.children && first.children[0]) {
        var vn = first.children[0].token
        return this.varMap[vn] || vn
      }
      return '-'
    },
    _getScoreInputValue: function (condNode) {
      if (!condNode) return '-'
      var comps = this._flattenAnd(condNode)
      if (comps.length === 0) return '-'
      var first = comps[0]
      if (first.children && first.children[0]) {
        var vn = first.children[0].token
        var val = this.getInputValue(vn)
        if (val !== undefined) return this._fv(val)
        if (first.children[0].value !== undefined)
          return this._fv(first.children[0].value)
      }
      return '-'
    },
    getInputValue: function (key) {
      if (!key) return undefined
      if (
        this.parsedInput &&
        Object.prototype.hasOwnProperty.call(this.parsedInput, key)
      ) {
        return this.parsedInput[key]
      }
      if (key.indexOf('.') < 0) return undefined
      var parts = key.split('.').filter(Boolean)
      var cur = this.parsedInput
      for (var i = 0; i < parts.length; i++) {
        if (cur === null || cur === undefined || typeof cur !== 'object')
          return undefined
        if (!Object.prototype.hasOwnProperty.call(cur, parts[i]))
          return undefined
        cur = cur[parts[i]]
      }
      return cur
    },
    _condTextSimple: function (node) {
      if (!node) return '-'
      var comps = this._flattenAnd(node)
      var parts = []
      for (var i = 0; i < comps.length; i++) {
        var c = comps[i]
        if (c.children && c.children.length === 2) {
          var vn =
            c.children[0] && c.children[0].token ? c.children[0].token : '?'
          var label = this.varMap[vn] || vn
          var op = c.token || '?'
          var opCn = OP_CN[op] || op
          var val =
            c.children[1] && c.children[1].value !== undefined
              ? c.children[1].value
              : (c.children[1] && c.children[1].token) || '?'
          parts.push(label + ' ' + opCn + ' ' + this._displayVal(val))
        }
      }
      return parts.join('，') || '-'
    },
    /**
     * 递归将条件追踪节点格式化为可读中文（支持 && 与 ||）。
     */
    _traceCondText: function (node) {
      if (!node) return '-'
      if (
        node.type === 'OPERATOR' &&
        (node.token === '&&' || node.token === '||')
      ) {
        var ch = node.children || []
        var describe = (child) => {
          if (!child) return ''
          var text = this._traceCondText(child)
          return child.type === 'OPERATOR' && ['&&', '||'].includes(child.token) ? '(' + text + ')' : text
        }
        var a = describe(ch[0])
        var b = describe(ch[1])
        var sep = node.token === '&&' ? ' 且 ' : ' 或 '
        if (!a && !b) return '-'
        return (a || '-') + sep + (b || '-')
      }
      if (
        node.type === 'OPERATOR' &&
        node.children &&
        node.children.length === 2
      ) {
        var vn =
          node.children[0] && node.children[0].token
            ? node.children[0].token
            : '?'
        var label = this.varMap[vn] || vn
        var opCn = OP_CN[node.token] || node.token
        var rv = node.children[1]
        var val =
          rv && rv.value !== undefined
            ? rv.value
            : rv && rv.token !== undefined
            ? rv.token
            : '?'
        return label + ' ' + opCn + ' ' + this._displayVal(val)
      }
      return this._formatExprReadable(node)
    },
    _findThresholdResult: function (stmts, fromIdx) {
      for (var i = fromIdx; i < stmts.length; i++) {
        var s = stmts[i]
        if (s.type === 'IF') {
          var a = this._extractAssigns(s.children && s.children[1])
          if (
            a.length > 0 &&
            a[0].varName === 'riskLevel' &&
            s.children &&
            s.children[0] &&
            s.children[0].value === true
          )
            return this._fv(a[0].value)
          var elseResult = this._findThresholdInElse(s)
          if (elseResult !== null) return elseResult
        }
      }
      return '-'
    },
    _findThresholdInElse: function (ifNode) {
      if (!ifNode || ifNode.type !== 'IF') return null
      var ch = ifNode.children || []
      if (ch[0] && ch[0].value === true) {
        var a = this._extractAssigns(ch[1])
        if (a.length > 0) return this._fv(a[0].value)
      }
      if (ch[2]) {
        var next = this._unwrapToIf(ch[2])
        if (next) return this._findThresholdInElse(next)
        var a2 = this._extractAssigns(ch[2])
        if (a2.length > 0 && ch[2].evaluated !== false)
          return this._fv(a2[0].value)
      }
      return null
    },
    _buildThresholdText: function (stmts, fromIdx) {
      var parts = []
      for (var i = fromIdx; i < stmts.length; i++) {
        var s = stmts[i]
        if (s.type !== 'IF') continue
        this._collectThresholds(s, parts)
        break
      }
      return parts.join('；') || '-'
    },
    _collectThresholds: function (ifNode, parts) {
      if (!ifNode || ifNode.type !== 'IF') return
      var a = this._extractAssigns(ifNode.children && ifNode.children[1])
      if (a.length > 0) {
        var cond = this._condTextSimple(ifNode.children && ifNode.children[0])
        parts.push(cond + ':' + this._fv(a[0].value))
      }
      if (ifNode.children && ifNode.children[2]) {
        var next = this._unwrapToIf(ifNode.children[2])
        if (next) this._collectThresholds(next, parts)
      }
    },

    // ─── 决策树解析 ───
    /** 递归遍历模型图，按编译器顺序提取标注信息 */
    _walkTreeGraph: function (nodeId, nodeMap, outEdgeMap, result) {
      if (!nodeId) return
      var nd = nodeMap[nodeId]
      if (!nd || nd.type !== 'decision') return
      var outs = outEdgeMap[nodeId] || []
      var condEdges = []
      var defaultEdge = null
      for (var i = 0; i < outs.length; i++) {
        if (outs[i].conditionExpression) {
          condEdges.push(outs[i])
        } else {
          defaultEdge = outs[i]
        }
      }
      var edgeLabels = []
      for (var k = 0; k < condEdges.length; k++) {
        var e2 = condEdges[k]
        var targetNd = nodeMap[e2.target]
        edgeLabels.push({
          name: e2.name || '',
          targetName:
            targetNd && targetNd.type === 'task' ? targetNd.name || '' : '',
          isLeaf: targetNd && targetNd.type === 'task',
        })
      }
      if (defaultEdge) {
        var defTarget = nodeMap[defaultEdge.target]
        edgeLabels.push({
          name: defaultEdge.name || '其他',
          targetName:
            defTarget && defTarget.type === 'task' ? defTarget.name || '' : '',
          isLeaf: defTarget && defTarget.type === 'task',
        })
      }
      result.push({ name: nd.name || '', edges: edgeLabels })
      for (var j = 0; j < condEdges.length; j++) {
        var tgtNd2 = nodeMap[condEdges[j].target]
        if (tgtNd2 && tgtNd2.type === 'decision') {
          this._walkTreeGraph(condEdges[j].target, nodeMap, outEdgeMap, result)
        }
      }
      if (defaultEdge) {
        var defTarget2 = nodeMap[defaultEdge.target]
        if (defTarget2 && defTarget2.type === 'decision') {
          this._walkTreeGraph(defaultEdge.target, nodeMap, outEdgeMap, result)
        }
      }
    },
    /** 三态判定：hit=命中, blocked=条件不满足, skipped=兄弟已命中未执行 */
    _resolveStatus: function (isHit, wasEvaluated) {
      if (isHit) return 'hit'
      if (wasEvaluated) return 'blocked'
      return 'skipped'
    },
    _buildTree: function (ifNode, graphLabels, labelIdx) {
      if (!ifNode || ifNode.type !== 'IF') return null
      var ch = ifNode.children || []
      var condNode = ch[0]
      var thenNode = ch[1]
      var elseNode = ch[2]
      var condInfo = this._parseTreeCond(condNode)
      var condHit = condNode && condNode.value === true
      var condEvaluated = condNode && condNode.evaluated !== false
      var gl =
        graphLabels && labelIdx && labelIdx.i < graphLabels.length
          ? graphLabels[labelIdx.i++]
          : null
      var edgeIdx = { e: 0 }
      var decisionLabel = gl && gl.name ? gl.name : condInfo.varLabel
      var children = []
      var thenChild = this._buildTreeBranch(thenNode, graphLabels, labelIdx)
      if (thenChild) {
        var edgeInfo =
          gl && gl.edges && edgeIdx.e < gl.edges.length
            ? gl.edges[edgeIdx.e++]
            : null
        thenChild.branchLabel =
          edgeInfo && edgeInfo.name ? edgeInfo.name : condInfo.valueText || '是'
        thenChild.hit = condHit
        thenChild.status = this._resolveStatus(condHit, condEvaluated)
        thenChild.conditionText =
          edgeInfo && edgeInfo.name ? '' : condInfo.condText
        if (edgeInfo && edgeInfo.targetName && thenChild.resultVar) {
          thenChild.taskName = edgeInfo.targetName
        }
        children.push(thenChild)
      }
      if (elseNode) {
        var elseIf = this._unwrapToIf(elseNode)
        if (elseIf) {
          this._flattenElseIfBranches(
            elseIf,
            children,
            !condHit,
            condEvaluated && !condHit,
            gl,
            edgeIdx,
            graphLabels,
            labelIdx
          )
        } else {
          var elseChild = this._buildTreeBranch(elseNode, graphLabels, labelIdx)
          if (elseChild) {
            var elseEdgeInfo =
              gl && gl.edges && edgeIdx.e < gl.edges.length
                ? gl.edges[edgeIdx.e++]
                : null
            elseChild.branchLabel =
              elseEdgeInfo && elseEdgeInfo.name ? elseEdgeInfo.name : '其他'
            var elseHit = !condHit && condEvaluated
            elseChild.hit = elseHit
            elseChild.status = this._resolveStatus(elseHit, condEvaluated)
            elseChild.conditionText = ''
            if (
              elseEdgeInfo &&
              elseEdgeInfo.targetName &&
              elseChild.resultVar
            ) {
              elseChild.taskName = elseEdgeInfo.targetName
            }
            children.push(elseChild)
          }
        }
      }
      return { label: decisionLabel, children: children }
    },
    _buildTreeBranch: function (node, graphLabels, labelIdx) {
      if (!node) return null
      var inner = this._unwrapToIf(node)
      if (inner) return this._buildTree(inner, graphLabels, labelIdx)
      var stmts = this._unwrapList(node)
      var funcCalls = []
      var assigns = []
      for (var i = 0; i < stmts.length; i++) {
        var s = stmts[i]
        if (!s) continue
        if (s.type === 'DEFINE_FUNCTION' || s.type === 'DEFINE_MACRO') continue
        if (s.type === 'FUNCTION' || s.type === 'METHOD') {
          funcCalls.push(this._traceFunctionCall(s))
        } else if (s.type === 'OPERATOR' && s.token === '=') {
          var ch = s.children || []
          var rhs = ch[1]
          var rhsFunc =
            rhs && (rhs.type === 'FUNCTION' || rhs.type === 'METHOD')
          for (const call of rhsFunc ? [rhs] : this._findFuncCalls(rhs)) {
            funcCalls.push(this._traceFunctionCall(call))
          }
          assigns.push(this._traceAssignment(s))
        }
      }
      if (assigns.length === 0 && funcCalls.length === 0) {
        assigns = this._extractAssigns(node)
      }
      if (assigns.length > 0) {
        var varName = assigns[0].varName
        return {
          label: this._displayVal(assigns[0].value),
          resultVar: varName,
          resultOperand: assigns[0].targetOperand,
          resultVarLabel: this.varMap[varName] || varName,
          taskName: '',
          children: null,
          branchLabel: '',
          hit: false,
          status: 'skipped',
          conditionText: '',
          funcCalls: funcCalls.length > 0 ? funcCalls : null,
        }
      }
      if (funcCalls.length > 0) {
        return {
          label: this._fv(funcCalls[0].functionReference.value),
          resultVar: '',
          resultVarLabel: '',
          taskName: '',
          children: null,
          branchLabel: '',
          hit: false,
          status: 'skipped',
          conditionText: '',
          funcCalls: funcCalls,
        }
      }
      return null
    },
    _flattenElseIfBranches: function (
      ifNode,
      children,
      parentCondFalse,
      parentWasEvaluated,
      gl,
      edgeIdx,
      graphLabels,
      labelIdx
    ) {
      if (!ifNode || ifNode.type !== 'IF') return
      var ch = ifNode.children || []
      var condNode = ch[0]
      var condInfo = this._parseTreeCond(condNode)
      var condHit = condNode && condNode.value === true
      var condEvaluated = condNode && condNode.evaluated !== false
      var isHit = parentCondFalse && parentWasEvaluated && condHit
      var wasEval = parentCondFalse && parentWasEvaluated && condEvaluated
      var edgeInfo =
        gl && gl.edges && edgeIdx.e < gl.edges.length
          ? gl.edges[edgeIdx.e++]
          : null
      var thenChild = this._buildTreeBranch(ch[1], graphLabels, labelIdx)
      if (thenChild) {
        thenChild.branchLabel =
          edgeInfo && edgeInfo.name
            ? edgeInfo.name
            : condInfo.valueText || condInfo.condText
        thenChild.hit = isHit
        thenChild.status = this._resolveStatus(isHit, wasEval)
        thenChild.conditionText =
          edgeInfo && edgeInfo.name ? '' : condInfo.condText
        if (edgeInfo && edgeInfo.targetName && thenChild.resultVar) {
          thenChild.taskName = edgeInfo.targetName
        }
        children.push(thenChild)
      }
      if (ch[2]) {
        var nextIf = this._unwrapToIf(ch[2])
        var nextParentFalse = parentCondFalse && !condHit
        var nextParentEval = parentWasEvaluated && condEvaluated && !condHit
        if (nextIf) {
          this._flattenElseIfBranches(
            nextIf,
            children,
            nextParentFalse,
            nextParentEval,
            gl,
            edgeIdx,
            graphLabels,
            labelIdx
          )
        } else {
          var elseChild = this._buildTreeBranch(ch[2], graphLabels, labelIdx)
          if (elseChild) {
            var elseEdgeInfo =
              gl && gl.edges && edgeIdx.e < gl.edges.length
                ? gl.edges[edgeIdx.e++]
                : null
            elseChild.branchLabel =
              elseEdgeInfo && elseEdgeInfo.name ? elseEdgeInfo.name : '其他'
            var elseIsHit = nextParentFalse && nextParentEval
            elseChild.hit = elseIsHit
            elseChild.status = this._resolveStatus(elseIsHit, nextParentEval)
            elseChild.conditionText = ''
            if (
              elseEdgeInfo &&
              elseEdgeInfo.targetName &&
              elseChild.resultVar
            ) {
              elseChild.taskName = elseEdgeInfo.targetName
            }
            children.push(elseChild)
          }
        }
      }
    },
    _parseTreeCond: function (condNode) {
      if (!condNode) return { varLabel: '?', valueText: '', condText: '' }
      var self = this
      var comps = this._flattenAnd(condNode)
      if (
        comps.length > 0 &&
        comps[0].children &&
        comps[0].children.length === 2
      ) {
        var vn = comps[0].children[0].token || ''
        var parts = []
        for (var i = 0; i < comps.length; i++) {
          if (comps[i].children && comps[i].children[1]) {
            var v = comps[i].children[1].value
            parts.push(self._displayVal(v))
          }
        }
        return {
          varLabel: this.varMap[vn] || vn,
          valueText: parts.join(' & '),
          condText: this._condTextSimple(condNode),
        }
      }
      return { varLabel: condNode.token || '?', valueText: '', condText: '' }
    },
    _collectPath: function (node, path) {
      if (!node) return
      if (node.children) {
        for (var i = 0; i < node.children.length; i++) {
          var ch = node.children[i]
          if (ch && ch.hit) {
            path.push(ch.branchLabel || '')
            if (ch.children && ch.children.length) {
              this._collectPath(ch, path)
            } else {
              path.push(ch.label || '')
            }
            return
          }
        }
      }
    },
    /** 递归查找命中的叶子节点值 */
    _findHitLeaf: function (node) {
      if (!node || !node.children) return null
      for (var i = 0; i < node.children.length; i++) {
        var ch = node.children[i]
        if (ch && ch.status === 'hit') {
          if (ch.children && ch.children.length) {
            return this._findHitLeaf(ch)
          }
          var varLabel = ch.resultVarLabel || ch.resultVar
          return (varLabel ? varLabel + ' = ' : '') + (ch.label || '')
        }
      }
      return null
    },

    // ─── 决策流卡片式解析 ───

    /**
     * 赋值右侧是否为简单右值（字面量、null、或单一变量引用，无运算与函数）。
     * 决策流时间线中此类步骤用「赋」与「赋值完成」，与真正的表达式运算「算」区分。
     */
    _isFlowSimpleAssignmentRhs: function (node) {
      if (!node) return true
      var t = node.type
      if (t === 'FUNCTION' || t === 'METHOD') return false
      if (t === 'VALUE' || t === 'PRIMARY') return true
      if (t === 'VARIABLE') return true
      return false
    },
    /** 递归构建决策流卡片数据 */
    _buildFlowCards: function (stmts, cards, stepNo, nodeNames, nameIdx) {
      for (var i = 0; i < stmts.length; i++) {
        var s = stmts[i]
        if (!s) continue
        if (s.type === 'DEFINE_FUNCTION' || s.type === 'DEFINE_MACRO') continue
        if (s.type === 'IF') {
          var cond = s.children && s.children[0]
          var thenBlock = s.children && s.children[1]
          var elseBlock = s.children && s.children[2]
          var condHit = cond && cond.value === true
          var conditions = this._extractFlowConditions(cond)
          var executedBlock = condHit ? thenBlock : elseBlock
          var branchStmts = executedBlock ? this._unwrapList(executedBlock) : []
          var directActions = []
          var remainingStmts = []
          var seenNonAssign = false
          for (var j = 0; j < branchStmts.length; j++) {
            var bs = branchStmts[j]
            if (
              !seenNonAssign &&
              bs &&
              bs.type === 'OPERATOR' &&
              bs.token === '='
            ) {
              const assignment = this._traceAssignment(bs)
              directActions.push({
                targetVar: assignment.varName,
                targetLabel: assignment.targetOperand.label,
                targetOperand: assignment.targetOperand,
                value: assignment.value,
                valueDisplay: this._fv(assignment.value),
              })
            } else {
              seenNonAssign = true
              remainingStmts.push(bs)
            }
          }
          var nodeName = this._matchNodeName(nodeNames, nameIdx, 'decision')
          cards.push({
            stepNo: stepNo.n++,
            stepType: 'decision',
            title: nodeName || this._deriveStepTitle(conditions, directActions),
            status: condHit ? 'hit' : 'miss',
            statusText: condHit ? '命中规则' : '条件不满足',
            conditions: conditions,
            expression: this._formatExprReadable(cond),
            engineTrace: cond,
            actions: directActions,
            isElseBranch: !condHit,
          })
          if (remainingStmts.length > 0) {
            this._buildFlowCards(
              remainingStmts,
              cards,
              stepNo,
              nodeNames,
              nameIdx
            )
          }
        } else if (s.type === 'FUNCTION' || s.type === 'METHOD') {
          var fnName = s.token || '?'
          var nodeName3 = this._matchNodeName(nodeNames, nameIdx, 'task')
          var fnDisp = this.funcDisplayName(fnName)
          cards.push({
            stepNo: stepNo.n++,
            stepType: 'function',
            title: nodeName3 || '调用 ' + fnDisp,
            status: 'done',
            statusText: '调用完成',
            ...this._traceFunctionCall(s),
            expression: this._formatFuncCallExpr(s),
            engineTrace: s,
            result: s.value,
            resultDisplay: this._flowCardValueDisplay(null, s.value),
          })
        } else if (s.type === 'OPERATOR' && s.token === '=') {
          var target = s.children && s.children[0] && s.children[0].token
          var targetLabel = this.varMap[target] || target
          var rhs = s.children && s.children[1]
          var rhsIsFunc =
            rhs && (rhs.type === 'FUNCTION' || rhs.type === 'METHOD')
          var call = rhsIsFunc ? rhs : this._findFuncCalls(rhs)[0]
          var simpleAssign = !call && this._isFlowSimpleAssignmentRhs(rhs)
          var nodeName2 = this._matchNodeName(nodeNames, nameIdx, 'task')
          var resultDisplay = this._flowCardValueDisplay(target, s.value)
          var card = {
            stepNo: stepNo.n++,
            stepType: call
              ? 'function'
              : simpleAssign
              ? 'assign'
              : 'calculation',
            title:
              nodeName2 ||
              (call
                ? '调用 ' + this.funcDisplayName(call.token)
                : simpleAssign
                ? '赋值：' + targetLabel
                : '计算' + targetLabel),
            status: 'done',
            statusText: call
              ? '调用完成'
              : simpleAssign
              ? '赋值完成'
              : '计算完成',
            targetVar: target,
            targetLabel: targetLabel,
            expression: target + ' = ' + this._formatExprReadable(rhs),
            engineTrace: s,
            result: target === '_result' ? this.parsedOutput ?? s.value : s.value,
            resultDisplay: resultDisplay,
          }
          if (call) Object.assign(card, this._traceFunctionCall(call))
          cards.push(card)
        }
      }
    },
    /**
     * 决策流步骤卡片右侧展示值：_result 优先用执行日志中的 outputResult（parsedOutput），避免 trace 里 Map 被序列化为 $ref 导致显示异常。
     */
    _flowCardValueDisplay: function (target, value) {
      if (target === '_result') {
        var po = this.parsedOutput
        if (
          po !== null &&
          po !== undefined &&
          typeof po === 'object' &&
          !Array.isArray(po)
        ) {
          return this._formatFlowResultMapDisplay(po)
        }
        if (
          value !== null &&
          value !== undefined &&
          typeof value === 'object' &&
          !Array.isArray(value) &&
          !this._isTraceJsonRefStub(value)
        ) {
          return this._formatFlowResultMapDisplay(value)
        }
        return '—'
      }
      if (
        value !== null &&
        value !== undefined &&
        typeof value === 'object'
      ) {
        try {
          return JSON.stringify(value, null, 2)
        } catch (e) {
          return String(value)
        }
      }
      return this._fv(value)
    },
    /**
     * 追踪 JSON 中是否为 JSON Pointer 风格的 $ref 占位（无法直接当 Map 展示）。
     */
    _isTraceJsonRefStub: function (v) {
      return !!(v && typeof v === 'object' && typeof v.$ref === 'string')
    },
    /**
     * 是否按「最后一个 task 节点」过滤决策流多键输出（需有 nodes/edges 模型）。
     */
    _shouldSummarizeFlowByLastTask: function () {
      var mt = this.modelType || this.effectiveType
      if (mt !== 'FLOW' && mt !== 'SCRIPT') return false
      return !!(this.modelData && this.modelData.nodes && this.modelData.edges)
    },
    /**
     * 将引擎返回的 Map 按「中文名：值」逐行展示，仅含最后一个 task 顶层动作对应的变量（可映射时）。
     */
    _formatFlowResultMapDisplay: function (obj) {
      if (!obj || typeof obj !== 'object' || Array.isArray(obj))
        return this._fv(obj)
      var filterKeys = this._shouldSummarizeFlowByLastTask()
        ? this._flowLastTaskOutputVarCodes()
        : []
      var keysToShow =
        filterKeys && filterKeys.length > 0
          ? filterKeys.filter(function (k) {
              return Object.prototype.hasOwnProperty.call(obj, k)
            })
          : Object.keys(obj)
      if (keysToShow.length === 0) keysToShow = Object.keys(obj)
      var self = this
      return keysToShow
        .map(function (k) {
          var lab = self.varMap[k] || k
          return lab + ':' + self._displayVal(obj[k])
        })
        .join('\n')
    },
    /**
     * 与 orderedNodeNames 相同主路径上，最后一个 task 节点 actionData「顶层」输出变量码（不递归条件分支内的赋值，便于「减免计算」类节点只展示最终一条赋值如 finalTaxAmount）。
     */
    _flowLastTaskOutputVarCodes: function () {
      if (!this.modelData || !this.modelData.nodes || !this.modelData.edges)
        return []
      var nodes = this.modelData.nodes
      var edges = this.modelData.edges
      var nodeMap = {}
      var outEdgeMap = {}
      for (var i = 0; i < nodes.length; i++) {
        nodeMap[nodes[i].id] = nodes[i]
        outEdgeMap[nodes[i].id] = []
      }
      for (var j = 0; j < edges.length; j++) {
        if (!outEdgeMap[edges[j].source]) outEdgeMap[edges[j].source] = []
        outEdgeMap[edges[j].source].push(edges[j])
      }
      var startId = null
      for (var k in nodeMap) {
        if (nodeMap[k].type === 'start') {
          startId = k
          break
        }
      }
      if (!startId) return []
      var lastTask = null
      var visited = {}
      var current = startId
      while (current && !visited[current]) {
        visited[current] = true
        var nd = nodeMap[current]
        if (!nd) break
        if (nd.type === 'task') {
          lastTask = nd
          var outs = outEdgeMap[current] || []
          current = outs.length > 0 ? outs[0].target : null
        } else if (nd.type === 'decision') {
          current = this._findGraphMerge(current, outEdgeMap, nodeMap)
        } else {
          var outs2 = outEdgeMap[current] || []
          current = outs2.length > 0 ? outs2[0].target : null
        }
      }
      if (!lastTask || !lastTask.actionData) return []
      return this._collectTopLevelActionDataTargets(lastTask.actionData)
    },
    /**
     * 仅收集 actionData 数组顶层块中的赋值目标（不进入 if-block / switch-block / foreach 内部）。
     */
    _collectTopLevelActionDataTargets: function (actionData) {
      var out = []
      var seen = {}
      if (!actionData || !actionData.length) return out
      for (var i = 0; i < actionData.length; i++) {
        var block = actionData[i]
        if (!block || !block.type) continue
        var t = block.type
        if (
          t === 'assign' ||
          t === 'func-call' ||
          t === 'ternary' ||
          t === 'in-check' ||
          t === 'template-str'
        ) {
          var tgt = block.target
          if (tgt && typeof tgt === 'string' && tgt.trim() && !seen[tgt]) {
            seen[tgt] = true
            out.push(tgt.trim())
          }
        }
      }
      return out
    },
    /** 从条件节点提取各个比较条件 */
    _extractFlowConditions: function (condNode) {
      if (!condNode) return []
      var comps = this._flattenAnd(condNode)
      var result = []
      for (var i = 0; i < comps.length; i++) {
        var c = comps[i]
        if (c.children && c.children.length === 2) {
          var left = c.children[0]
          var right = c.children[1]
          var cv = right.value !== undefined ? right.value : right.token
          var rawOp = c.token || '=='
          result.push({
            varCode: left.token || '?',
            varLabel: this.varMap[left.token] || left.token || '?',
            operator: OP_CN[rawOp] || rawOp,
            compareValue: cv,
            compareDisplay:
              typeof cv === 'string' ? '"' + cv + '"' : this._displayVal(cv),
            leftOperand: this._traceContent(left),
            rightOperand: this._traceContent(right),
            actualValue: this._traceNodeValue(left),
            result: c.value === true,
          })
        }
      }
      return result
    },
    /** 按类型顺序匹配节点名称 */
    _matchNodeName: function (nodeNames, nameIdx, type) {
      if (!nodeNames || !nameIdx) return ''
      while (nameIdx.i < nodeNames.length) {
        if (nodeNames[nameIdx.i].type === type) {
          var name = nodeNames[nameIdx.i].name
          nameIdx.i++
          return name || ''
        }
        nameIdx.i++
      }
      return ''
    },
    /** 自动推导步骤标题 */
    _deriveStepTitle: function (conditions, actions) {
      if (actions.length > 0) {
        return (
          (this.varMap[actions[0].targetVar] || actions[0].targetVar) + '判定'
        )
      }
      if (conditions.length > 0) {
        return conditions[0].varLabel + '判定'
      }
      return '条件判定'
    },
    /** 递归格式化表达式（变量后括号内嵌实际值） */
    _formatExprReadable: function (node, parentToken) {
      if (!node) return '?'
      if (node.type === 'VARIABLE') {
        var label = this.varMap[node.token] || node.token
        var value = this._traceNodeValue(node)
        if (value !== undefined)
          return label + ' (' + this._fv(value) + ')'
        return label
      }
      if (node.type === 'FIELD') {
        var fieldLabel = this.varMap[node.token] || node.token
        var fieldValue = this._traceNodeValue(node)
        if (fieldValue !== undefined)
          return fieldLabel + ' (' + this._fv(fieldValue) + ')'
        return fieldLabel || '?'
      }
      if (node.type === 'VALUE' || node.type === 'PRIMARY') {
        return this._fv(node.value !== undefined ? node.value : node.token)
      }
      if (node.type === 'OPERATOR' && node.children) {
        if (node.children.length === 2) {
          var left = this._formatExprReadable(node.children[0], node.token)
          var right = this._formatExprReadable(node.children[1], node.token)
          var op = node.token
          if (op === '*') op = '×'
          if (op === '/') op = '÷'
          var expr = left + ' ' + op + ' ' + right
          var needParen =
            parentToken && this._opPrec(parentToken) > this._opPrec(node.token)
          return needParen ? '(' + expr + ')' : expr
        }
        if (node.children.length === 1) {
          return (
            node.token + this._formatExprReadable(node.children[0], node.token)
          )
        }
      }
      if (node.type === 'FUNCTION' || node.type === 'METHOD') {
        var args = (node.children || []).map(
          function (c) {
            return this._formatExprReadable(c)
          }.bind(this)
        )
        return (node.token || '?') + '(' + args.join(', ') + ')'
      }
      return node.token || '?'
    },
    /** 运算符优先级（用于判断是否需要括号） */
    _opPrec: function (token) {
      var map = { '+': 1, '-': 1, '*': 2, '/': 2, '%': 2 }
      return map[token] || 0
    },

    /** 图遍历：找到决策节点的汇合点（复刻后端 GraphScriptGenerator.findMergeNode 逻辑） */
    _findGraphMerge: function (decisionId, outEdgeMap, nodeMap) {
      var outs = outEdgeMap[decisionId] || []
      if (outs.length < 2) return outs.length > 0 ? outs[0].target : null
      var branchSets = []
      for (var b = 0; b < outs.length; b++) {
        var reachable = {}
        var queue = [outs[b].target]
        while (queue.length > 0) {
          var nid = queue.shift()
          if (reachable[nid]) continue
          reachable[nid] = true
          var e = outEdgeMap[nid] || []
          for (var j = 0; j < e.length; j++) queue.push(e[j].target)
        }
        branchSets.push(reachable)
      }
      var firstKeys = Object.keys(branchSets[0])
      for (var ii = 0; ii < firstKeys.length; ii++) {
        var nid2 = firstKeys[ii]
        var ok2 = true
        for (var jj = 1; jj < branchSets.length; jj++) {
          if (!branchSets[jj][nid2]) {
            ok2 = false
            break
          }
        }
        if (ok2 && nodeMap[nid2] && nodeMap[nid2].type === 'join') return nid2
      }
      for (var kk = 0; kk < firstKeys.length; kk++) {
        var nid3 = firstKeys[kk]
        var ok3 = true
        for (var mm = 1; mm < branchSets.length; mm++) {
          if (!branchSets[mm][nid3]) {
            ok3 = false
            break
          }
        }
        if (ok3) return nid3
      }
      return null
    },

    // ─── 决策流解析 ───
    _walkFlow: function (stmts, steps) {
      for (var i = 0; i < stmts.length; i++) {
        var s = stmts[i]
        if (!s) continue
        if (s.type === 'DEFINE_FUNCTION' || s.type === 'DEFINE_MACRO') continue
        if (s.type === 'IF') {
          var cond = s.children && s.children[0]
          var thenBlock = s.children && s.children[1]
          var elseBlock = s.children && s.children[2]
          var condResult = cond && cond.value
          steps.push({
            type: 'decision',
            text: this._condTextFull(cond),
            result: condResult === true,
            detail: condResult !== true ? this._condActualValues(cond) : '',
          })
          if (condResult === true) {
            var branchLabel = this._condBranchLabel(cond, true)
            if (branchLabel) steps.push({ type: 'branch', label: branchLabel })
            this._walkFlow(this._unwrapList(thenBlock), steps)
          } else if (elseBlock) {
            var branchLabel2 = this._condBranchLabel(cond, false)
            if (branchLabel2)
              steps.push({ type: 'branch', label: branchLabel2 })
            this._walkFlow(this._unwrapList(elseBlock), steps)
          }
          return
        } else if (s.type === 'FUNCTION' || s.type === 'METHOD') {
          steps.push({
            type: 'action',
            text:
              '调用 ' + this._formatFuncCallExpr(s) + ' → ' + this._fv(s.value),
            value: this._fv(s.value),
            isFunc: true,
          })
        } else if (s.type === 'OPERATOR' && s.token === '=') {
          var vn = s.children && s.children[0] && s.children[0].token
          var val = s.value
          var rhs2 = s.children && s.children[1]
          var isFunc2 =
            rhs2 && (rhs2.type === 'FUNCTION' || rhs2.type === 'METHOD')
          if (isFunc2) {
            steps.push({
              type: 'action',
              text:
                (this.varMap[vn] || vn) +
                ' = ' +
                this._formatFuncCallExpr(rhs2),
              value: this._fv(val),
              isFunc: true,
            })
          } else {
            steps.push({
              type: 'action',
              text: (this.varMap[vn] || vn) + ' = ' + this._fv(val),
              value: this._fv(val),
            })
          }
        }
      }
    },
    _condTextFull: function (node) {
      if (!node) return '?'
      var comps = this._flattenAnd(node)
      var parts = []
      for (var i = 0; i < comps.length; i++) {
        var c = comps[i]
        if (c.children && c.children.length === 2) {
          var vn = c.children[0].token || '?'
          var label = this.varMap[vn] || vn
          var opCn = OP_CN[c.token] || c.token
          var val =
            c.children[1].value !== undefined
              ? c.children[1].value
              : c.children[1].token
          parts.push(label + ' ' + opCn + ' "' + this._displayVal(val) + '"')
        } else {
          parts.push(c.token || '?')
        }
      }
      return parts.join(' 且 ')
    },
    _condActualValues: function (condNode) {
      if (!condNode) return ''
      var comps = this._flattenAnd(condNode)
      var parts = []
      for (var i = 0; i < comps.length; i++) {
        var c = comps[i]
        if (c.children && c.children[0] && c.value === false) {
          var vn = c.children[0].token
          var label = this.varMap[vn] || vn
          parts.push(label + ' 实际值："' + this._fv(this._traceNodeValue(c.children[0])) + '"')
        }
      }
      return parts.join('，')
    },
    _condBranchLabel: function (condNode, result) {
      if (!condNode) return ''
      var comps = this._flattenAnd(condNode)
      if (comps.length === 0) return ''
      var first = comps[0]
      if (first.children && first.children[1]) {
        var val =
          first.children[1].value !== undefined
            ? first.children[1].value
            : first.children[1].token
        if (result) return this._fv(val)
        if (first.children[0] && first.children[0].value !== undefined)
          return this._fv(first.children[0].value)
      }
      return ''
    },
    _traceContent(node) {
      return traceContentValue({ ...node, value: this._traceNodeValue(node) }, this.varMap, this.effectiveFunctionNameMap)
    },
    _traceAssignment(node) {
      const [target, rhs] = node.children || []
      const value = node.value !== undefined ? node.value : rhs?.value
      const valueType = declaredContentType(target) || declaredContentType(rhs)
      return { varName: target?.token || '', rhs, value,
        targetOperand: traceContentValue({ ...target, value, valueType }, this.varMap) }
    },
    _traceFunctionCall(node) {
      return {
        functionReference: traceContentValue(node, this.varMap, this.effectiveFunctionNameMap),
        funcArgs: this._buildFuncArgs(node),
      }
    },
    /** 从 FUNCTION/METHOD 追踪节点中提取参数列表 */
    _buildFuncArgs: function (funcNode) {
      if (!funcNode || !funcNode.children) return []
      var self = this
      return funcNode.children.map(function (c) {
        var name = c.token || '?'
        var label = c.type === 'VARIABLE' ? self.varMap[name] || name : name
        var traceValue = self._traceNodeValue(c)
        var val = traceValue !== undefined ? self._fv(traceValue) : '?'
        return {
          name: name,
          label: label,
          value: val,
          display: label + '=' + val,
        }
      })
    },
    /** 递归在表达式树中查找所有 FUNCTION/METHOD 节点 */
    _findFuncCalls: function (node) {
      if (!node) return []
      var result = []
      if (node.type === 'FUNCTION' || node.type === 'METHOD') {
        result.push(node)
      }
      if (node.children) {
        for (var i = 0; i < node.children.length; i++) {
          result = result.concat(this._findFuncCalls(node.children[i]))
        }
      }
      return result
    },
    /** 格式化函数调用表达式（含参数值） */
    _formatFuncCallExpr: function (funcNode) {
      if (!funcNode) return '?'
      var name = this.funcDisplayName(funcNode.token || '?')
      var self = this
      var args = (funcNode.children || []).map(function (c) {
        if (c.type === 'VARIABLE') {
          var label = self.varMap[c.token] || c.token
          var traceValue = self._traceNodeValue(c)
          return traceValue !== undefined
            ? label + '(' + self._fv(traceValue) + ')'
            : label
        }
        return self._fv(c.value !== undefined ? c.value : c.token)
      })
      return name + '(' + args.join(', ') + ')'
    },
    _unwrapList: function (node) {
      if (!node) return []
      if (
        (node.type === 'BLOCK' || node.type === 'STATEMENT') &&
        node.children
      ) {
        var result = []
        for (var i = 0; i < node.children.length; i++) {
          var c = node.children[i]
          if (c && typeof c === 'object') {
            if ((c.type === 'BLOCK' || c.type === 'STATEMENT') && c.children) {
              for (var j = 0; j < c.children.length; j++) {
                if (c.children[j]) result.push(c.children[j])
              }
            } else {
              result.push(c)
            }
          }
        }
        return result
      }
      return [node]
    },
  },
}
</script>

<style scoped>
.trace-truncated-notice {
  display: grid;
  gap: 6px;
  padding: 14px 16px;
  border: 1px solid var(--tianshu-warning-border, var(--tianshu-warning-text));
  border-radius: 6px;
  background: var(--tianshu-warning-bg, #fdf6ec);
  color: var(--tianshu-text-secondary, #606266);
  line-height: 1.5;
}
.trace-truncated-notice strong {
  color: var(--tianshu-warning-text, #b88230);
}
.trace-wrap {
  font-size: 13px;
  color: var(--tianshu-text-primary);
  line-height: 1.5;
}
.experiment-trace-ids {
  display: grid;
  gap: 4px;
  margin-top: 10px;
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
  word-break: break-all;
}
.experiment-trace-ids code {
  color: var(--tianshu-text-secondary);
  font-family: Consolas, Monaco, monospace;
}
.experiment-routing-tree {
  margin-top: 14px;
}
.experiment-routing-rules {
  margin-top: 12px;
}
.experiment-rule-execution {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--tianshu-border-subtle);
}
.rule-trace-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}
.rule-trace-identity,
.rule-trace-meta,
.rule-trace-module {
  display: flex;
  align-items: center;
}
.rule-trace-identity {
  gap: 10px;
  min-width: 0;
}
.rule-trace-type {
  flex-shrink: 0;
  padding: 3px 8px;
  border-radius: 4px;
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
  font-size: 11px;
  font-weight: 700;
}
.rule-trace-name {
  color: var(--tianshu-text-primary);
  font-size: 14px;
  font-weight: 700;
}
.rule-trace-code {
  margin-top: 2px;
  color: var(--tianshu-text-tertiary);
  font-family: Consolas, Monaco, monospace;
  font-size: 11px;
}
.rule-trace-meta {
  flex-shrink: 0;
  gap: 10px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.rule-trace-status {
  font-weight: 700;
}
.rule-trace-status.is-success,
.rule-trace-module-status.is-success {
  color: var(--tianshu-success-text);
}
.rule-trace-status.is-failed,
.rule-trace-module-status.is-failed {
  color: var(--tianshu-danger-text);
}
.rule-trace-status.is-running,
.rule-trace-module-status.is-running,
.rule-trace-status.is-throttled,
.rule-trace-module-status.is-throttled {
  color: var(--tianshu-warning-text);
}
.rule-trace-id {
  margin-top: 8px;
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
  word-break: break-all;
}
.rule-trace-id code,
.rule-trace-module code {
  color: var(--tianshu-text-secondary);
  font-family: Consolas, Monaco, monospace;
}
.rule-trace-section-title {
  margin-bottom: 8px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 700;
}
.rule-trace-modules,
.rule-trace-expression,
.rule-trace-children {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--tianshu-border-subtle);
}
.rule-trace-module {
  flex-wrap: wrap;
  gap: 8px;
  min-height: 32px;
  padding: 5px 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 5px;
  background: var(--tianshu-bg-soft);
  font-size: 11px;
}
.rule-trace-module + .rule-trace-module {
  margin-top: 6px;
}
.rule-trace-module > .external-call-trace {
  flex: 1 0 100%;
  min-width: 0;
  box-sizing: border-box;
}
.rule-trace-module-type {
  color: var(--tianshu-text-secondary);
  font-weight: 700;
}
.rule-trace-module-resource {
  color: var(--tianshu-text-primary);
}
.rule-trace-module-status {
  margin-left: auto;
  font-weight: 600;
}
.rule-trace-database-detail {
  flex: 0 0 100%;
  display: grid;
  gap: 4px;
  color: var(--tianshu-text-secondary);
  line-height: 1.5;
}
.rule-trace-model-detail {
  flex: 0 0 100%;
  display: flex;
  flex-wrap: wrap;
  gap: 6px 12px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.rule-trace-database-detail > div {
  display: flex;
  gap: 8px;
  min-width: 0;
}
.rule-trace-database-detail > div > span:first-child {
  flex: 0 0 36px;
}
.rule-trace-database-detail code {
  min-width: 0;
  color: var(--tianshu-text-primary);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.rule-trace-database-detail .is-error {
  color: var(--tianshu-danger-text);
}
.rule-trace-module-steps {
  flex: 0 0 100%;
  display: grid;
  gap: 6px;
  margin: 4px 0 2px 0;
  padding-top: 8px;
  border-top: 1px dashed var(--tianshu-border);
}
.rule-trace-module-steps-title {
  color: var(--tianshu-text-secondary);
  font-size: 11px;
  font-weight: 700;
}
.rule-trace-module-step {
  display: grid;
  grid-template-columns: 22px minmax(0, 1fr);
  gap: 7px;
  align-items: start;
  padding: 6px 7px;
  border-radius: 4px;
  background: var(--tianshu-bg-surface);
}
.rule-trace-module-step-index {
  display: inline-flex;
  width: 20px;
  height: 20px;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
  font-size: 10px;
  font-weight: 700;
}
.rule-trace-module-step-main { min-width: 0; }
.rule-trace-module-step-head {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  color: var(--tianshu-text-primary);
  font-size: 11px;
}
.rule-trace-module-step-head span { color: var(--tianshu-info-text); }
.rule-trace-module-step-head span.is-failed { color: var(--el-color-danger); }
.rule-trace-module-step-head span.is-skipped { color: var(--tianshu-text-tertiary); }
.rule-trace-module-step-values {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 5px;
}
.rule-trace-module-step-values > div { min-width: 0; }
.rule-trace-module-step-values span {
  display: block;
  margin-bottom: 3px;
  color: var(--tianshu-text-tertiary);
  font-size: 10px;
}
.rule-trace-module-step-values pre {
  max-height: 120px;
  margin: 0;
  padding: 5px 6px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 3px;
  background: var(--tianshu-bg-soft);
  color: var(--tianshu-text-secondary);
  font: 10px/1.45 Consolas, Monaco, monospace;
}
.rule-trace-children > .trace-wrap + .trace-wrap {
  margin-top: 10px;
}
.t-sec {
  padding: 16px 0;
}
.t-sec + .t-sec {
  border-top: 1px solid var(--tianshu-border-subtle);
}
.t-hd {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
  margin-bottom: 12px;
  font-weight: 600;
}
.t-hd--process {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 24px;
}
.trace-count {
  padding: 1px 8px;
  border-radius: 10px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-secondary);
  font-size: 11px;
  font-weight: 500;
}
.var-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.var-tag {
  display: inline-flex;
  align-items: center;
  min-height: 30px;
  padding: 0 10px;
  background: var(--tianshu-bg-soft);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  font-size: 12px;
  gap: 6px;
}
.var-k {
  color: var(--tianshu-text-secondary);
}
.var-v {
  font-weight: 600;
}
.var-v.is-true {
  color: var(--tianshu-success-text);
}
.var-v.is-false {
  color: var(--tianshu-danger-text);
}
.var-v.is-val {
  color: var(--tianshu-info-text);
}
.trace-step-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.trace-step {
  display: grid;
  grid-template-columns: 32px minmax(0, 1fr);
  gap: 12px;
  align-items: stretch;
}
.trace-step-index {
  width: 32px;
  height: 32px;
  margin-top: 10px;
  border-radius: 50%;
  background: var(--tianshu-info-bg);
  border: 1px solid var(--tianshu-info-border);
  color: var(--tianshu-info-text);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
}
.trace-step.is-true .trace-step-index {
  background: var(--tianshu-success-bg);
  border-color: var(--tianshu-success-border);
  color: var(--tianshu-success-text);
}
.trace-step.is-false .trace-step-index {
  background: var(--tianshu-danger-bg);
  border-color: var(--tianshu-danger-border);
  color: var(--tianshu-danger-text);
}
.trace-step.is-skipped .trace-step-index {
  background: var(--tianshu-bg-muted);
  border-color: var(--tianshu-border);
  color: var(--tianshu-text-tertiary);
}
.trace-step-main {
  min-width: 0;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
  background: var(--tianshu-bg-surface);
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  overflow: hidden;
}
.trace-step-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-bg-soft);
}
.trace-step-title {
  color: var(--tianshu-text-primary);
  font-size: 13px;
  font-weight: 600;
}
.trace-step-subtitle {
  margin-top: 2px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  word-break: break-all;
}
.trace-step-result {
  max-width: 45%;
  padding: 2px 8px;
  border-radius: 4px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-info-text);
  font-size: 12px;
  font-weight: 700;
  line-height: 20px;
  white-space: normal;
  word-break: break-word;
  text-align: right;
}
.trace-step-result.is-true {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.trace-step-result.is-false {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.tree-viewport {
  overflow-x: auto;
  padding: 18px 14px 20px;
}
.tree-canvas {
  display: inline-flex;
  justify-content: center;
  min-width: 100%;
}
.t-sec--result {
  display: flex;
  align-items: center;
  gap: 10px;
}
.result-label {
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
  flex-shrink: 0;
}
.result-val {
  font-size: 15px;
  font-weight: 600;
  word-break: break-word;
  min-width: 0;
}
.result-val.is-true {
  color: var(--tianshu-success-text);
}
.result-val.is-false {
  color: var(--tianshu-danger-text);
}
.result-val.is-val {
  color: var(--tianshu-info-text);
}
.t-empty {
  text-align: center;
  padding: 36px 0;
  color: var(--tianshu-text-tertiary);
  font-size: 13px;
}
.fullscreen-btn {
  margin-left: auto;
  padding: 0;
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
}
.fullscreen-btn:hover {
  color: var(--tianshu-info-text);
}
.fs-mask {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background: rgba(0, 0, 0, 0.45);
  z-index: 3000;
  display: flex;
  align-items: center;
  justify-content: center;
}
.fs-panel {
  background: var(--tianshu-bg-surface);
  border-radius: 6px;
  width: 94vw;
  height: 90vh;
  display: flex;
  flex-direction: column;
  box-shadow: 0 4px 20px rgba(0, 0, 0, 0.15);
}
.fs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 20px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  flex-shrink: 0;
}
.fs-title {
  font-size: 14px;
  font-weight: 500;
  color: var(--tianshu-text-primary);
}
.fs-close {
  padding: 0;
  font-size: 18px;
  color: var(--tianshu-text-tertiary);
}
.fs-close:hover {
  color: var(--tianshu-text-primary);
}
.fs-body {
  flex: 1;
  overflow: auto;
  padding: 24px;
  background: var(--tianshu-bg-soft);
}
.trace-step-list--fullscreen .trace-step-main {
  box-shadow: 0 2px 8px rgba(15, 23, 42, 0.06);
}
.fc-wrap {
}
.flow-card-detail-title {
  margin-top: 18px;
  padding-top: 12px;
  border-top: 1px solid var(--tianshu-border-subtle);
}
.fc-steps {
  padding: 0 4px;
}
.fc-step {
}
.fc-connector {
  padding-left: 19px;
}
.fc-conn-line {
  width: 2px;
  height: 20px;
  background: var(--tianshu-border);
}
.fc-step-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}
.fc-icon {
  width: 40px;
  height: 40px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 14px;
  font-weight: 700;
  color: var(--tianshu-brand-foreground);
  flex-shrink: 0;
  margin-top: 8px;
}
.fc-icon--decision {
  background: var(--tianshu-warning-bg);
  color: var(--tianshu-warning-text);
}
.fc-icon--calculation {
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
}
.fc-icon--assign {
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
}
.fc-icon--function {
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
}
.fc-icon--end {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.fc-card {
  flex: 1;
  min-width: 0;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
  background: var(--tianshu-bg-surface);
  overflow: hidden;
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.06);
  border-left: 3px solid var(--tianshu-border-subtle);
}
.fc-card--decision {
  border-left-color: var(--tianshu-warning-text);
}
.fc-card--calculation {
  border-left-color: var(--tianshu-info-text);
}
.fc-card--assign {
  border-left-color: var(--tianshu-info-text);
}
.fc-card--function {
  border-left-color: var(--tianshu-info-text);
}
.fc-card--end {
  border-left-color: var(--tianshu-success-text);
  background: var(--tianshu-success-bg);
}
.fc-card-head {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 12px;
  justify-content: space-between;
  align-items: center;
  padding: 10px 16px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.fc-card-title {
  min-width: 0;
  overflow-wrap: anywhere;
  font-size: 14px;
  font-weight: 600;
  color: var(--tianshu-text-primary);
}
.fc-card-badge {
  flex-shrink: 0;
  font-size: 11px;
  padding: 2px 10px;
  border-radius: 10px;
  font-weight: 500;
  white-space: nowrap;
}
.fc-badge--hit {
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
}
.fc-badge--miss {
  background: var(--tianshu-warning-bg);
  color: var(--tianshu-warning-text);
}
.fc-badge--done {
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
}
.fc-badge--end {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.fc-card-body {
  padding: 12px 16px;
}
.fc-cond-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  font-size: 13px;
  line-height: 1.8;
}
.fc-cond-var {
  font-family: 'Consolas', 'Monaco', monospace;
  color: var(--tianshu-info-text);
  background: var(--tianshu-info-bg);
  padding: 1px 6px;
  border-radius: 3px;
}
.fc-cond-op {
  color: var(--tianshu-text-tertiary);
  font-weight: 600;
  letter-spacing: -1px;
}
.fc-cond-val {
  font-family: 'Consolas', 'Monaco', monospace;
  color: var(--tianshu-text-secondary);
}
.fc-cond-check {
  font-size: 12px;
  margin-left: auto;
  font-weight: 500;
  white-space: nowrap;
}
.fc-cond-check.is-true {
  color: var(--tianshu-success-text);
}
.fc-cond-check.is-false {
  color: var(--tianshu-danger-text);
}
.fc-action-bar {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-top: 8px;
  padding: 8px 12px;
  border-left: 3px solid var(--tianshu-success-text);
  background: var(--tianshu-success-bg);
  border-radius: 0 4px 4px 0;
  font-size: 13px;
}
.fc-action-bar--else {
  border-left-color: var(--tianshu-warning-text);
  background: var(--tianshu-warning-bg);
}
.fc-action-prefix {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.fc-action-text {
  min-width: 0;
  max-width: 100%;
  color: var(--tianshu-text-primary);
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.fc-func-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.fc-func-name {
  min-width: 0;
  max-width: 100%;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  font-weight: 600;
  color: var(--tianshu-info-text);
}
.fc-func-name code {
  min-width: 0;
  overflow-wrap: anywhere;
  font-family: 'Consolas', 'Monaco', monospace;
  background: var(--tianshu-info-bg);
  padding: 1px 8px;
  border-radius: 3px;
  border: 1px solid var(--tianshu-info-border);
}
.fc-func-icon {
  font-weight: 700;
  font-size: 15px;
  font-style: italic;
  color: var(--tianshu-info-text);
}
.fc-func-args {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  padding-left: 2px;
}
.fc-func-args-label {
  color: var(--tianshu-text-tertiary);
}
.fc-func-arg {
  display: inline-flex;
  align-items: flex-start;
  min-width: 0;
  max-width: 100%;
  box-sizing: border-box;
  gap: 3px;
  background: var(--tianshu-bg-muted);
  border: 1px solid var(--tianshu-border-subtle);
  padding: 1px 8px;
  border-radius: 3px;
}
.fc-func-arg-name {
  color: var(--tianshu-text-secondary);
  font-weight: 500;
  flex-shrink: 0;
  max-width: 160px;
  overflow-wrap: anywhere;
}
.fc-func-arg-eq {
  color: var(--tianshu-text-tertiary);
  flex-shrink: 0;
}
.fc-func-arg-val {
  font-family: 'Consolas', 'Monaco', monospace;
  color: var(--tianshu-info-text);
  min-width: 0;
  max-height: 96px;
  overflow: auto;
  overflow-wrap: anywhere;
}
.fc-expr-row {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr));
  align-items: start;
  gap: 16px;
}
.fc-func-row + .fc-expr-row {
  margin-top: 8px;
}
.fc-expr-panel,
.fc-result-panel {
  min-width: 0;
}
.fc-panel-label {
  margin-bottom: 6px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 600;
}
.fc-expr,
.fc-expr-result {
  display: block;
  box-sizing: border-box;
  min-width: 0;
  max-width: 100%;
  max-height: 240px;
  margin: 0;
  padding: 8px 10px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
  font-family: 'Consolas', 'Monaco', monospace;
  font-size: 13px;
  line-height: 1.7;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
}
.fc-expr {
  color: var(--tianshu-text-primary);
  background: var(--tianshu-bg-soft);
}
.fc-expr-result {
  font-weight: 500;
  color: var(--tianshu-info-text);
  background: var(--tianshu-info-bg);
}
.fc-expr-result.is-end {
  color: var(--tianshu-success-text);
  background: var(--tianshu-success-bg);
}
.fc-expr-row--result-only {
  grid-template-columns: minmax(0, 1fr);
}
.fc-expr-row--result-only .fc-expr-result.is-result-map {
  text-align: left;
  font-weight: 600;
}
.mv-tree {
  padding: 12px 0;
}
.dt-path {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  padding: 10px 14px;
  background: var(--tianshu-success-bg);
  border: 1px solid var(--tianshu-success-border);
  border-radius: 6px;
  margin-bottom: 16px;
  font-size: 13px;
}
.dt-path-label {
  color: var(--tianshu-success-text);
  font-weight: 600;
  margin-right: 4px;
}
.dt-path-seg {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.dt-path-arrow {
  color: var(--tianshu-success-border);
  font-size: 14px;
}
.dt-path-text {
  color: var(--tianshu-success-text);
  font-weight: 500;
}
.dt-body {
  padding: 16px 20px;
  background: var(--tianshu-bg-surface);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
}
.dt-legend {
  display: flex;
  gap: 24px;
  margin-top: 14px;
  padding: 8px 14px;
  background: var(--tianshu-bg-muted);
  border-radius: 4px;
  font-size: 12px;
  color: var(--tianshu-text-tertiary);
}
.dt-legend-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.dt-legend-dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
}
.dt-legend-dot--hit {
  background: var(--tianshu-success-text);
}
.dt-legend-dot--blocked {
  background: var(--tianshu-danger-text);
}
.dt-legend-dot--skipped {
  background: var(--tianshu-border);
}
.mv-score {
  padding: 12px 0;
}
.sc-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.sc-table th {
  background: var(--tianshu-bg-muted);
  padding: 8px 12px;
  border: 1px solid var(--tianshu-border-subtle);
  font-weight: 600;
  color: var(--tianshu-text-secondary);
  text-align: left;
}
.sc-table td {
  padding: 8px 12px;
  border: 1px solid var(--tianshu-border-subtle);
  color: var(--tianshu-text-primary);
}
.sc-table tr.sc-hit td {
  background: var(--tianshu-success-bg);
}
.sc-table tr.sc-result td {
  background: var(--tianshu-success-bg);
  font-weight: 600;
}
.sc-table tr.sc-skipped td {
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-tertiary);
}
.sc-table tr.sc-miss td {
  background: var(--tianshu-bg-surface);
}
.sc-table .is-pos {
  color: var(--tianshu-success-text);
}
.sc-table .is-neg {
  color: var(--tianshu-danger-text);
}
.sc-status {
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
}
.sc-status--hit {
  color: var(--tianshu-success-text);
}
.sc-status--miss {
  color: var(--tianshu-warning-text);
}
.sc-status--skipped {
  color: var(--tianshu-text-tertiary);
}
.trace-cross-matrix-wrap {
  overflow-x: auto;
  border-radius: 6px;
  border: 1px solid var(--tianshu-border-subtle);
  margin-top: 12px;
  background: var(--tianshu-bg-muted);
  padding: 12px;
}
.trace-cross-matrix {
  border-collapse: collapse;
  width: 100%;
  background: var(--tianshu-bg-surface);
}
.trace-cross-matrix th,
.trace-cross-matrix td {
  border: 1px solid var(--tianshu-border-subtle);
  padding: 8px 10px;
  text-align: center;
  vertical-align: middle;
  font-size: 13px;
}
.trace-corner-cell {
  background: var(--tianshu-bg-muted);
  position: relative;
  min-width: 100px;
  min-height: 56px;
  padding: 0 !important;
}
.trace-corner-inner-adv {
  position: relative;
  width: 100%;
  min-height: 56px;
}
.trace-corner-row {
  position: absolute;
  bottom: 6px;
  left: 8px;
  font-size: 11px;
  color: var(--tianshu-text-tertiary);
}
.trace-corner-col {
  position: absolute;
  top: 6px;
  right: 8px;
  font-size: 11px;
  color: var(--tianshu-text-tertiary);
}
.trace-corner-divider {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background: linear-gradient(
    to bottom right,
    transparent calc(50% - 0.5px),
    var(--tianshu-border-strong),
    transparent calc(50% + 0.5px)
  );
  pointer-events: none;
}
.trace-col-header {
  font-weight: 600;
  color: var(--tianshu-text-primary);
}
.trace-cross-matrix--simple .trace-col-header {
  background: var(--tianshu-info-bg);
}
.trace-cross-matrix--adv .trace-col-header {
  background: var(--tianshu-info-bg);
}
.trace-row-header {
  background: var(--tianshu-success-bg);
  font-weight: 500;
  color: var(--tianshu-text-primary);
  white-space: nowrap;
}
.trace-cross-matrix--adv .trace-row-header {
  background: var(--tianshu-success-bg);
}
.trace-data-cell {
  background: var(--tianshu-bg-surface);
}
.trace-cell-inner {
  display: inline-block;
  min-width: 48px;
  font-weight: 500;
}
.trace-cross-cell--hit {
  background: var(--tianshu-success-bg) !important;
  box-shadow: inset 0 0 0 2px var(--tianshu-success-text);
  border-radius: 4px;
}
.trace-cross-axis--hit {
  background: var(--tianshu-success-border) !important;
  box-shadow: inset 0 0 0 1px var(--tianshu-success-text);
}
.trace-cross-legend {
  margin-top: 10px;
  font-size: 12px;
  color: var(--tianshu-text-secondary);
  display: flex;
  align-items: center;
  gap: 8px;
}
.trace-cross-legend-dot {
  width: 12px;
  height: 12px;
  border-radius: 3px;
  background: var(--tianshu-success-bg);
  border: 2px solid var(--tianshu-success-text);
  flex-shrink: 0;
}
.mv-ruleset {
  padding: 12px 0;
}
.dt-trace {
  container-type: inline-size;
  overflow-wrap: anywhere;
}
.dt-trace-policy {
  margin-left: auto;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.dt-action-heading { display: none; }
.dt-trace :deep(.rs-trace-leaf-var) { flex-basis: 100%; }
.dt-trace :deep(.content-ref--wrap) { flex-wrap: wrap; }
.dt-trace :deep(.content-ref__code), .dt-trace :deep(.content-ref__name) { flex: 0 1 auto; }
.dt-trace .rs-action-line { align-items: flex-start; flex-direction: column; gap: 2px; }
.dt-trace .rs-table { table-layout: fixed; }
.dt-trace .rs-table th:first-child { width: 12%; }
.dt-trace .rs-table th:nth-child(3) { width: 22%; }
.dt-trace .rs-table th:last-child { width: 14%; }
.dt-trace .rs-status { height: auto; min-height: 24px; padding: 2px 8px; }
@container (max-width: 720px) {
  .dt-trace .rs-table, .dt-trace tbody { display: block; }
  .dt-trace thead { position: absolute; clip-path: inset(50%); }
  .dt-trace tbody { display: grid; gap: 10px; }
  .dt-trace tbody tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    padding: 10px;
    gap: 8px;
    border: 1px solid var(--tianshu-border);
    border-radius: 8px;
  }
  .dt-trace .rs-table td { padding: 0; border: 0; background: transparent; }
  .dt-trace .rs-row-skipped { background: var(--tianshu-bg-muted); }
  .dt-trace .rs-status-cell { grid-area: 1 / 2; }
  .dt-trace .rs-cond-cell, .dt-trace .rs-action-cell { grid-column: 1 / -1; min-width: 0; }
  .dt-trace .dt-action-heading { display: block; margin-bottom: 4px; font-weight: 600; color: var(--tianshu-text-secondary); }
}
.rs-trace-summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
  padding: 10px 12px;
  border: 1px solid var(--tianshu-info-border);
  border-radius: 8px;
  background: var(--tianshu-info-bg);
}
.rs-trace-summary.is-empty {
  border-color: var(--tianshu-border-subtle);
  background: var(--tianshu-bg-muted);
}
.rs-summary-label {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  font-weight: 600;
}
.rs-hit-pill {
  display: inline-flex;
  align-items: center;
  min-height: 24px;
  padding: 0 10px;
  border-radius: 12px;
  background: var(--tianshu-success-bg);
  border: 1px solid var(--tianshu-success-border);
  color: var(--tianshu-success-text);
  font-size: 12px;
  font-weight: 700;
}
.rs-summary-empty {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.rs-table th:nth-child(1) {
  width: 180px;
}
.rs-table th:nth-child(3) {
  width: 220px;
}
.rs-table th:nth-child(4) {
  width: 96px;
}
.rs-table td {
  vertical-align: top;
}
.rs-rule-cell,
.rs-cond-cell,
.rs-action-cell {
  text-align: left !important;
}
.rs-rule-code {
  color: var(--tianshu-text-primary);
  font-size: 13px;
  font-weight: 700;
}
.rs-rule-name {
  margin-top: 2px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.rs-rule-meta {
  margin-top: 6px;
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
}
.rs-cond-tree {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rs-cond-join {
  width: 28px;
  height: 20px;
  border-radius: 10px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
}
.rs-cond-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 7px 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-surface);
}
.rs-cond-line.is-pass {
  border-color: var(--tianshu-success-border);
  background: var(--tianshu-success-bg);
}
.rs-cond-line.is-fail {
  border-color: var(--tianshu-danger-border);
  background: var(--tianshu-danger-bg);
}
.rs-cond-var {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 180px;
}
.rs-cond-var code,
.rs-action-line code {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-info-text);
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}
.rs-cond-var span,
.rs-action-line span {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.rs-cond-part {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.rs-cond-part strong {
  color: var(--tianshu-text-primary);
  font-weight: 700;
}
.rs-cond-op {
  color: var(--tianshu-text-primary);
  font-size: 12px;
  font-weight: 700;
}
.rs-cond-result {
  margin-left: auto;
  padding: 1px 8px;
  border-radius: 10px;
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-tertiary);
  font-size: 11px;
  font-weight: 700;
}
.rs-cond-result.is-pass {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.rs-cond-result.is-fail {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.rs-action-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rs-action-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.rs-action-line strong {
  color: var(--tianshu-text-primary);
  font-size: 12px;
}
.rs-status-cell {
  text-align: center !important;
  vertical-align: middle !important;
}
.rs-status {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 56px;
  height: 24px;
  border-radius: 12px;
  font-size: 12px;
  font-weight: 700;
}
.rs-status--hit {
  background: var(--tianshu-success-bg);
  color: var(--tianshu-success-text);
}
.rs-status--miss {
  background: var(--tianshu-danger-bg);
  color: var(--tianshu-danger-text);
}
.rs-status--missing,
.rs-status--skipped {
  background: var(--tianshu-bg-muted);
  color: var(--tianshu-text-tertiary);
}
.rs-row-skipped td {
  color: var(--tianshu-text-tertiary);
  background: var(--tianshu-bg-muted);
}
.mv-table {
  padding: 12px 0;
}
.rt-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.rt-table th {
  background: var(--tianshu-bg-muted);
  padding: 8px 10px;
  border: 1px solid var(--tianshu-border-subtle);
  font-weight: 600;
  color: var(--tianshu-text-secondary);
  text-align: center;
  white-space: nowrap;
}
.rt-table td {
  padding: 8px 10px;
  border: 1px solid var(--tianshu-border-subtle);
  text-align: center;
  color: var(--tianshu-text-primary);
}
.rt-table tr.rt-hit {
  background: var(--tianshu-success-bg);
}
.rt-table tr.rt-hit td {
  font-weight: 600;
}
.rt-table tr.rt-skipped {
  background: var(--tianshu-bg-soft);
}
.rt-badge {
  color: var(--tianshu-success-text);
  font-weight: 700;
  white-space: nowrap;
}
.rt-footer {
  text-align: center;
  margin-top: 10px;
  font-size: 12px;
  color: var(--tianshu-text-secondary);
  line-height: 1.8;
}
</style>
