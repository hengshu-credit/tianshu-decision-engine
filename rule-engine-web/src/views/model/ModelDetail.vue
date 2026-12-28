<template>
  <div class="uiue-list-page uiue-compact-workbench">
    <!-- 页面头部 -->
    <div class="uiue-detail-header model-detail-header">
      <div class="uiue-detail-header__title">
        <route-button
          size="small"
          :icon="ElIconBack"
          class="uiue-detail-back"
          aria-label="返回"
          title="返回模型列表"
          to="/model"
        />
        <h2 style="margin: 0">{{ model.modelName || '模型详情' }}</h2>
      </div>
      <div class="uiue-detail-header__actions model-detail-actions">
        <detail-version-select ref="versionSelect" v-if="model.id" resource-type="MODEL" :resource-id="model.id"
          :selected="detailVersion" :draft-id="workspaceDraft?.id" :dirty="detailVersion ? versionChanged : configurationHasUnsavedChanges"
          :disabled="versionSwitchBusy" @change="selectDetailVersion" />
        <template v-if="!versionLocked">
        <template v-if="!detailVersion && isPythonModel && canEditPython && hasReplacePermission">
          <el-dropdown v-for="source in (canReadSftpInbox ? ['LOCAL','SFTP'] : ['LOCAL'])" :key="source"
            trigger="click" @command="target => choosePythonReplacement(source, target)">
            <el-button size="small">{{ source === 'LOCAL' ? '替换模型文件' : '从 SFTP 替换' }} ▾</el-button>
            <template #dropdown><el-dropdown-menu>
              <el-dropdown-item command="package">替换整个模型包</el-dropdown-item>
              <el-dropdown-item command="files">更新包内文件（可多项）</el-dropdown-item>
            </el-dropdown-menu></template>
          </el-dropdown>
        </template>
        <el-button v-if="!detailVersion && model.id && !isPythonModel" v-permission="{ allOf: ['model:edit', 'model:replace'], projectId: model.projectId, scope: model.scope }" size="small" @click="openImpact('REPLACE')">替换模型文件</el-button>
        <el-button v-if="!detailVersion && model.id && !isPythonModel && canReadSftpInbox" v-permission="{ allOf: ['model:edit', 'model:replace'], projectId: model.projectId, scope: model.scope }" size="small" @click="openImpact('REPLACE', true)">从 SFTP 替换</el-button>
        <el-button
          v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
          size="small"
          data-action="run-model-preflight"
          :disabled="loading || !model.id || !!detailVersion && !currentModelDraft"
          :title="detailVersion && !currentModelDraft ? '请先保存为草稿再检查' : '检查已保存的配置'"
          @click="runModelPreflight"
          >检查</el-button
        >
        <el-button
          v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
          size="small"
          :loading="modelSaving"
          :disabled="loading || modelPublishing || pythonFilesBusy || !model.id"
          @click="saveModelDraft"
          >保存</el-button
        >
        <el-button
          v-permission="{ allOf: ['model:edit', 'approval:submit'], projectId: model.projectId, scope: model.scope }"
          size="small"
          type="primary"
          :loading="modelPublishing"
          :disabled="loading || modelSaving || !model.id || !!detailVersion && !currentModelDraft"
          @click="publishModelDraft"
          >发布</el-button
        >
        <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
          size="small"
          type="primary"
          :icon="ElIconVideoPlay"
          :disabled="loading || !model.id || !!detailVersion && !currentModelDraft && !historyFileVersion"
          data-testid="model-open-test"
          @click="openTestDialog"
          >模型测试</el-button
        >
        </template>
      </div>
      <input ref="replaceFile" type="file" :accept="replaceAccept" hidden @change="handleReplaceFile" />
    </div>

    <div class="model-detail-body" :inert="modelSaving || modelPublishing">
    <!-- 基本信息 -->
    <el-descriptions
      :column="2"
      border
      size="small"
      style="margin-bottom: 16px"
      :aria-busy="loading"
    >
      <el-descriptions-item label="模型编码">{{
        model.modelCode
      }}</el-descriptions-item>
      <el-descriptions-item label="模型名称">{{
        model.modelName
      }}</el-descriptions-item>
      <el-descriptions-item label="模型大类">{{
        modelTypeLabel(model.modelType, model.modelFormat)
      }}</el-descriptions-item>
      <el-descriptions-item label="模型格式">{{
        modelFormatLabel(model.modelFormat)
      }}</el-descriptions-item>
      <el-descriptions-item label="作用范围">{{
        model.scope === 'GLOBAL' ? '全局' : '项目级'
      }}</el-descriptions-item>
      <el-descriptions-item label="所属项目">{{
        model.projectName || '—'
      }}</el-descriptions-item>
      <el-descriptions-item label="文件名">{{
        model.modelFileName
      }}</el-descriptions-item>
      <el-descriptions-item label="文件大小">{{
        formatFileSize(model.modelFileSize)
      }}</el-descriptions-item>
      <el-descriptions-item label="文件校验值">
        <model-digest :key="model.id" :value="model.modelDigest" />
      </el-descriptions-item>
      <el-descriptions-item label="样例校验">{{ modelSampleStatus }}</el-descriptions-item>
      <template v-if="isPythonModel">
        <el-descriptions-item label="Python 环境版本"><span v-if="currentPythonEnvironment">{{ currentPythonEnvironment.name }} · </span><code class="model-digest">{{ parsedModelConfig.environmentVersionId || '待绑定' }}</code></el-descriptions-item>
        <el-descriptions-item label="Python 解释器">{{ currentPythonEnvironment?.pythonVersion || parsedModelConfig.pythonVersion || '—' }}</el-descriptions-item>
        <el-descriptions-item label="执行入口">{{ parsedModelConfig.entrypoint?.target || '待配置' }}{{ parsedModelConfig.entrypoint?.method ? '.' + parsedModelConfig.entrypoint.method : '' }}
          <el-button v-if="canEditPython" link type="primary" @click="openPythonConfig('runtime')">配置</el-button>
        </el-descriptions-item>
        <el-descriptions-item label="输入模式">{{ parsedModelConfig.entrypoint?.inputMode }}</el-descriptions-item>
        <el-descriptions-item label="执行校验值"><model-digest execution :value="parsedModelConfig.executionDigest" /></el-descriptions-item>
        <el-descriptions-item v-if="!detailVersion" label="生产运行状态">
          <el-tag size="small" :type="productionRuntime.type">{{ productionRuntime.label }}</el-tag>
          <el-button v-if="productionActive" link type="primary" @click="openPythonRuntime">查看就绪节点</el-button>
        </el-descriptions-item>
      </template>
      <el-descriptions-item
        v-if="model.modelFormat === 'ONNX'"
        label="ONNX 推理任务"
        >{{ onnxTaskLabel }}</el-descriptions-item
      >
      <el-descriptions-item
        v-if="model.modelFormat === 'ONNX'"
        label="ONNX 原始节点"
        >{{ onnxNodeSummary }}</el-descriptions-item
      >
      <el-descriptions-item
        v-if="model.modelFormat === 'ONNX'"
        label="执行设备"
      >
        <el-tag
          :type="onnxExecutionProvider === 'CUDA' ? 'success' : 'info'"
          size="small"
          >{{ onnxExecutionProvider }}</el-tag
        >
      </el-descriptions-item>
      <el-descriptions-item
        v-if="model.modelFormat === 'ONNX' && onnxExecutionProvider === 'CUDA'"
        label="GPU 参数"
      >
        {{ onnxGpuSummary }}
      </el-descriptions-item>
      <el-descriptions-item
        v-if="model.modelFormat === 'ONNX' || isPythonModel"
        label="启动预加载"
        >{{ model.preloadOnStartup === 1 ? '是' : '否' }}</el-descriptions-item
      >
      <el-descriptions-item label="执行超时"
        >{{ model.executionTimeoutMs || 120000 }} ms</el-descriptions-item
      >
    </el-descriptions>

    <resource-preflight-panel v-if="!detailVersion || currentModelDraft" :key="detailVersion?.value || 'workspace'"
      ref="modelPreflight"
      resource-type="MODEL"
      :resource-id="model.id"
      :config-signature="preflightConfigSignature"
      :draft-id="currentModelDraft?.id" :draft-digest="currentModelDraft?.snapshotDigest"
      :show-action="false"
    />

    <!-- 描述 -->
    <el-card
      v-if="model.description"
      shadow="never"
      style="margin-bottom: 16px"
    >
      <template v-slot:header>
        <div style="font-weight: 600">描述</div>
      </template>
      <div style="color: var(--tianshu-text-secondary); font-size: 14px; line-height: 1.6">
        {{ model.description }}
      </div>
    </el-card>

    <!-- 输入输出字段 -->
    <el-tabs v-model="activeModelTab" type="border-card">
      <!-- 输入字段 tab -->
      <el-tab-pane name="inputs">
        <template v-slot:label>
          <span
            ><el-icon><el-icon-arrow-down /></el-icon> 输入字段</span
          >
        </template>
        <div class="model-field-toolbar">
          <span style="color: var(--tianshu-text-tertiary); font-size: 12px">
            共
            {{ model.inputFields ? model.inputFields.length : 0 }}
            个字段{{ versionLocked ? '' : '，请关联引擎变量' }}
          </span>
          <div class="uiue-action-group">
            <el-button v-if="isPythonModel" size="small" @click="openPythonConfig('input')">输入契约</el-button>
            <el-button v-if="isPythonModel && canEditPython" size="small" @click="generateDeclaration('input')">生成输入声明</el-button>
            <el-button v-if="!detailVersion" size="small" :icon="ElIconRefresh" @click="load">刷新</el-button>
          </div>
        </div>

        <el-table show-overflow-tooltip
          :data="pagedInputFields"
          border
          size="small"
          max-height="500"
          :aria-busy="loading"
          :row-class-name="inputRowClassName"
        >
          <!-- 序号 -->
          <el-table-column label="序号" width="60" align="center">
            <template v-slot="{ $index }">{{
              inputFieldOffset + $index + 1
            }}</template>
          </el-table-column>
          <!-- 字段名称 -->
          <el-table-column prop="fieldName" label="字段名称" min-width="130">
            <template v-slot="{ row }">
              <span style="font-weight: 500">{{ row.fieldName }}</span>
            </template>
          </el-table-column>
          <!-- 对应变量 -->
          <el-table-column label="对应变量" min-width="260">
            <template v-slot="{ row }">
              <div v-if="row._editing" class="var-picker-cell">
                <operand-picker
                  :vars="varPickerOptions"
                  :functions="projectFunctions"
                  :value="row.sourceOperand"
                  :allowed-kinds="valueOperandKinds"
                  :expected-type="row.fieldType"
                  placeholder="选择阈值、路径、字段或方法"
                  width="100%"
                  @input="
                    (operand) =>
                      onFieldOperandSelect(row, 'sourceOperand', operand)
                  "
                />
              </div>
              <div v-else>
                <operand-value-display
                  :operand="row.sourceOperand"
                  empty-text="未关联"
                />
              </div>
            </template>
          </el-table-column>
          <el-table-column v-if="hasExternalInputs" label="外数接口版本" min-width="190">
            <template #default="{ row }">
              <template v-if="inputApiId(row)">
                <field-version-select v-if="row._editing" :item="{ _refType: 'EXTERNAL_API', _varId: inputApiId(row) }"
                  :selection="inputApiSelection(row)" :disabled="row._saving"
                  @loading="row._apiVersionLoading = $event" @change="selectInputApiVersion(row, $event)" />
                <span v-else>{{ inputApiVersionLabel(row) }}</span>
              </template>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column label="默认值" min-width="230">
            <template v-slot:header>
              <span>默认值</span>
              <el-tooltip
                :content="isPythonModel ? '仅当来源缺失时使用默认值。显式传入的 null 会按字段契约校验。' : '来源为空或未取到值时使用默认值；未配置则按空值传入模型。'"
                placement="top"
              >
                <el-icon class="default-value-info"><el-icon-info /></el-icon>
              </el-tooltip>
            </template>
            <template v-slot="{ row }">
              <div v-if="row._editing" class="default-value-editor">
                <operand-picker
                  :value="row.defaultOperand"
                  :vars="varPickerOptions"
                  :functions="projectFunctions"
                  :allowed-kinds="valueOperandKinds"
                  :expected-type="row.fieldType"
                  placeholder="选择默认阈值、路径或字段"
                  width="100%"
                  @input="
                    (operand) =>
                      onFieldOperandSelect(row, 'defaultOperand', operand)
                  "
                />
                <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
                  v-if="row.defaultOperand"
                  link
                  size="small"
                  type="info"
                  @click="clearDefaultOperand(row)"
                >
                  恢复未配置
                </el-button>
              </div>
              <operand-value-display v-else :operand="row.defaultOperand" />
            </template>
          </el-table-column>
          <!-- 字段类型 -->
          <el-table-column
            prop="fieldType"
            label="字段类型"
            width="100"
            align="center"
          >
            <template v-slot="{ row }">
              <el-tag size="small" type="info">{{
                row.fieldType || '-'
              }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isPythonModel" label="字段校验" width="164" align="center">
            <template #default="{ row }">
              <el-button link type="primary" size="small" :disabled="row._editing"
                @click="openPythonConfig('input', row.fieldName)">
                {{ pythonValidationLabel(parsedModelConfig, 'INPUT', row.fieldName) }}
              </el-button>
            </template>
          </el-table-column>
          <!-- 操作 -->
          <el-table-column v-if="!versionLocked" class-name="table-operation-column" :show-overflow-tooltip="false"
            label="操作"
            :width="operationColumnWidth(['保存', '取消'])"
            align="center"
            fixed="right"
          >
            <template v-slot="{ row, $index }">
              <template v-if="row._editing">
                <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
                  link
                  size="small"
                  type="success"
                  :loading="row._saving"
                  @click="saveInputField(row, inputFieldOffset + $index)"
                  >保存</el-button
                >
                <el-button
                  link
                  size="small"
                  type="info"
                  @click="cancelEditInput(row)"
                  >取消</el-button
                >
              </template>
              <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
                v-else
                link
                size="small"
                type="warning"
                @click="editInputField(row)"
              >
                <el-icon><el-icon-edit /></el-icon> 编辑
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          v-if="inputFieldNeedsPaging"
          style="margin-top: 12px; text-align: right"
          :current-page="inputFieldPage"
          :page-size="fieldPageSize"
          :total="inputFieldsTotal"
          layout="total,prev,pager,next"
          @current-change="inputFieldPage = $event"
        />
        <div
          v-if="!model.inputFields || model.inputFields.length === 0"
          style="text-align: center; padding: 40px 0; color: var(--tianshu-text-tertiary)"
        >
          暂无输入字段
        </div>
      </el-tab-pane>

      <!-- 输出字段 tab -->
      <el-tab-pane name="outputs">
        <template v-slot:label>
          <span
            ><el-icon><el-icon-arrow-up /></el-icon> 输出字段</span
          >
        </template>
        <div class="model-field-toolbar">
          <span style="color: var(--tianshu-text-tertiary); font-size: 12px">
            共
            {{ model.outputFields ? model.outputFields.length : 0 }}
            个字段{{ versionLocked ? '' : '，请关联引擎变量' }}
          </span>
          <div class="uiue-action-group">
            <el-button v-if="isPythonModel" size="small" @click="openPythonConfig('output')">输出契约</el-button>
            <el-button v-if="isPythonModel && canEditPython" size="small" @click="generateDeclaration('output')">生成输出声明</el-button>
            <el-button v-if="!detailVersion" size="small" :icon="ElIconRefresh" @click="load">刷新</el-button>
          </div>
        </div>

        <el-table
          :data="pagedOutputFields"
          border
          size="small"
          max-height="500"
          :aria-busy="loading"
          :row-class-name="outputRowClassName"
        >
          <!-- 序号 -->
          <el-table-column label="序号" width="60" align="center">
            <template v-slot="{ $index }">{{
              outputFieldOffset + $index + 1
            }}</template>
          </el-table-column>
          <!-- 字段名称 -->
          <el-table-column prop="fieldName" label="字段名称" min-width="130">
            <template v-slot="{ row }">
              <span style="font-weight: 500">{{ row.fieldName }}</span>
            </template>
          </el-table-column>
          <!-- 对应变量 -->
          <el-table-column label="对应变量" min-width="260">
            <template v-slot="{ row }">
              <div v-if="row._editing" class="var-picker-cell">
                <operand-picker
                  :vars="varPickerOptions"
                  :value="row.targetOperand"
                  :allowed-kinds="writeOperandKinds"
                  writable-only
                  placeholder="选择目标路径或字段"
                  width="100%"
                  @input="
                    (operand) =>
                      onFieldOperandSelect(row, 'targetOperand', operand)
                  "
                />
              </div>
              <div v-else>
                <operand-value-display
                  :operand="row.targetOperand"
                  empty-text="未关联"
                />
              </div>
            </template>
          </el-table-column>
          <!-- 字段类型 -->
          <el-table-column
            prop="fieldType"
            label="字段类型"
            width="100"
            align="center"
          >
            <template v-slot="{ row }">
              <el-tag size="small" type="info">{{
                row.fieldType || '-'
              }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isPythonModel" label="字段校验" width="164" align="center">
            <template #default="{ row }">
              <el-button link type="primary" size="small" :disabled="row._editing"
                @click="openPythonConfig('output', row.fieldName)">
                {{ pythonValidationLabel(parsedModelConfig, 'OUTPUT', row.fieldName) }}
              </el-button>
            </template>
          </el-table-column>
          <!-- 转换方法（可编辑） -->
          <el-table-column label="记录字段结果" width="125">
            <template v-slot="{ row }">
              <el-switch v-if="row._editing" v-model="row.recordResult" aria-label="记录模型输出结果" />
              <span v-else>{{ row.recordResult ? '已开启' : '未开启' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="转换方法" min-width="420">
            <template v-slot="{ row }">
              <div v-if="row._editing" class="transform-editor">
                <resource-picker
                  :value="transformFunctionId(row)"
                  :resources="projectFunctions"
                  :version-selection="row.transformOperand || {}"
                  category="function"
                  placeholder="选择转换函数"
                  @select="fn => onTransformResourceSelect(row, fn)"
                />
                <div
                  v-for="(param, paramIndex) in transformFunctionParams(row)"
                  :key="param.name || paramIndex"
                  class="transform-param-row"
                >
                  <span class="transform-param-label">{{
                    param.name || '参数 ' + (paramIndex + 1)
                  }}</span>
                  <operand-picker
                    :value="
                      row.transformOperand && row.transformOperand.args
                        ? row.transformOperand.args[paramIndex]
                        : null
                    "
                    :vars="varPickerOptions"
                    :functions="projectFunctions"
                    :allowed-kinds="transformArgKinds"
                    :expected-type="param.type || ''"
                    placeholder="选择参数"
                    width="100%"
                    @input="
                      (operand) =>
                        onTransformArgSelect(row, paramIndex, operand)
                    "
                  />
                  <el-button v-if="param.javaType === 'java.lang.Number'" link :aria-label="param.name + ' 传入空值'"
                    @click="onTransformArgSelect(row, paramIndex, { kind: 'LITERAL', valueType: 'NULL', value: null })">传入 null</el-button>
                </div>
              </div>
              <content-expression
                v-if="row.transformOperand"
                class="transform-formula"
                :value="transformExpression(row.transformOperand)"
                :options="detailVersion ? [] : varPickerOptions"
              />
              <span v-else-if="!row._editing" class="transform-formula">-</span>
            </template>
          </el-table-column>
          <!-- 操作 -->
          <el-table-column v-if="!versionLocked" class-name="table-operation-column" :show-overflow-tooltip="false"
            label="操作"
            :width="operationColumnWidth(['保存', '取消'])"
            align="center"
            fixed="right"
          >
            <template v-slot="{ row, $index }">
              <template v-if="row._editing">
                <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
                  link
                  size="small"
                  type="success"
                  :loading="row._saving"
                  @click="saveOutputField(row, outputFieldOffset + $index)"
                  >保存</el-button
                >
                <el-button
                  link
                  size="small"
                  type="info"
                  @click="cancelEditOutput(row)"
                  >取消</el-button
                >
              </template>
              <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
                v-else
                link
                size="small"
                type="warning"
                @click="editOutputField(row)"
              >
                <el-icon><el-icon-edit /></el-icon> 编辑
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          v-if="outputFieldNeedsPaging"
          style="margin-top: 12px; text-align: right"
          :current-page="outputFieldPage"
          :page-size="fieldPageSize"
          :total="outputFieldsTotal"
          layout="total,prev,pager,next"
          @current-change="outputFieldPage = $event"
        />
        <div
          v-if="!model.outputFields || model.outputFields.length === 0"
          style="text-align: center; padding: 40px 0; color: var(--tianshu-text-tertiary)"
        >
          暂无输出字段
        </div>
      </el-tab-pane>
      <el-tab-pane v-if="isPythonModel || pythonFilesDirty" :disabled="!isPythonModel" label="文件与代码" name="files" lazy>
        <template v-if="canReadPythonCode">
          <!-- 仅缓存可编辑工作区。切换历史文件不能复用草稿的 Monaco 模型。 -->
          <keep-alive>
            <python-model-files v-if="!detailVersion" ref="pythonFiles" :model-id="model.id" :draft="workspaceDraft" :version="model.currentVersion" :read-latest="readLatestPythonDraft"
              :config="parsedModelConfig" :editable="canEditPython" :sftp="canReadSftpInbox" :project-id="model.scope === 'GLOBAL' ? null : model.projectId"
              @saved="pythonDraftSaved" @dirty="pythonFilesDirty = $event" @busy="pythonFilesBusy = $event" @create-draft="createPythonDraft" />
          </keep-alive>
          <template v-if="detailVersion && isPythonModel">
            <python-model-files v-if="historyFileVersion || currentModelDraft" ref="versionFiles"
              :key="detailVersion.editorKey" :editor-key="detailVersion.editorKey" :model-id="model.id"
              :version="historyFileVersion" :draft="currentModelDraft" :ensure-draft="ensurePythonVersionDraft"
              :config="parsedModelConfig" :project-id="model.scope === 'GLOBAL' ? null : model.projectId"
              :editable="canEditPython" :sftp="canReadSftpInbox"
              @saved="pythonDraftSaved" @dirty="versionFilesDirty = $event" @busy="pythonFilesBusy = $event" />
            <el-empty v-else :description="fileVersionLoading ? '正在读取文件版本…' : '该修订没有可读取的模型文件版本'" :image-size="64" />
          </template>
        </template>
        <el-empty v-else description="查看源码需要 Python 代码权限" :image-size="64" />
      </el-tab-pane>
    </el-tabs>
    <python-config-dialog v-if="configMode" :key="[configMode,currentModelDraft?.id].join(':')" :visible="true" :mode="configMode" :field-name="configField" :model="model"
      :draft="currentModelDraft" :writable="canEditPython && !!currentModelDraft?.snapshotDigest" @close="closePythonConfig"
      :can-start="canEditPython && !currentModelDraft" @create-draft="createPythonDraft"
      @saved="pythonDraftSaved" @dirty="pythonConfigDirty = $event" @busy="pythonConfigBusy = $event" />



    <el-dialog v-model="runtimeVisible" title="Python 生产运行状态" width="min(760px, 94vw)">
      <el-alert v-if="runtimeError" type="error" :title="runtimeError" :closable="false" />
      <template v-else-if="pythonRuntime">
        <el-descriptions :column="1" size="small" border>
          <el-descriptions-item label="运行服务">{{ pythonRuntime.enabled ? '已启用' : '未启用' }}</el-descriptions-item>
          <el-descriptions-item label="生产执行校验值"><model-digest execution :value="pythonRuntime.executionDigest" empty-text="暂无生效版本" /></el-descriptions-item>
        </el-descriptions>
        <el-table :data="pythonRuntime.nodes || []" size="small" border empty-text="暂无节点就绪报告">
          <el-table-column prop="index" label="节点" /><el-table-column label="就绪状态"><template #default="{ row }">{{ row.ready ? '就绪' : '未就绪' }}</template></el-table-column>
        </el-table>
      </template>
      <span v-else role="status">正在获取生产节点状态…</span>
      <template #footer><el-button @click="openPythonRuntime">刷新</el-button><el-button @click="runtimeVisible = false">关闭</el-button></template>
    </el-dialog>

    <!-- 模型测试对话框 -->
    <el-dialog
      class="model-test-dialog"
      title="模型测试"
      v-model="testVisible"
      width="900px"
      :close-on-click-modal="false"
      @closed="closeTestDialog"
    >
      <div class="version-compare-toolbar model-test-version-toolbar" data-testid="model-test-version-toolbar">
        <span>测试目标</span>
        <el-select :model-value="testVersion" :disabled="testSaving" data-testid="model-test-version" @change="openTestDialog">
          <el-option v-for="id in testDraftIds" :key="'d:' + id" :value="'d:' + id" :label="'发布前草稿 #' + id" />
          <el-option v-for="item in testVersionOptions" :key="item.version" :value="item.version"
            :label="modelTestVersionLabel(item.version)" />
        </el-select>
        <span v-if="testDraftCatalogError" class="field-help">{{ testDraftCatalogError }}</span>
        <span v-if="isHistoricalModelTest" class="field-help">历史版本仅供测试，参数不会覆盖当前配置。</span>
      </div>
      <div
        v-if="testLoadStatus === 'LOADING'"
        class="test-load-state"
      >
        <strong>正在准备模型测试</strong>
        <span>加载选定版本的输入字段、样例与执行快照...</span>
      </div>
      <div
        v-else-if="testLoadStatus === 'ERROR'"
        class="test-load-state is-error"
      >
        <strong>模型测试配置加载失败</strong>
        <span>{{ testLoadError }}</span>
        <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }" size="small" type="primary" @click="openTestDialog(testVersion)"
          >重新加载</el-button
        >
      </div>
      <template v-else-if="testReady">
        <resource-test-cases v-if="testVisible && model.id" ref="resourceCases" kind="MODEL" :owner="model"
          :key="'cases-' + testVersion" :endpoint="'/rule/model/'+model.id+'/test-cases'"
          :params="modelCaseInput" :outcome="testResultOutdated ? null : testResult" @apply="applyModelCase" />
        <div
          class="test-readiness"
          :class="{ 'is-degraded': testLoadStatus === 'DEGRADED' }"
        >
          <div class="test-readiness-main">
            <div>
              <strong>{{ testLoadStatusTitle }}</strong>
              <span
                >已生成 {{ testFields.length }} 个输入项，参数来源：{{
                  testParamSourceLabel
                }}</span
              >
            </div>
            <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
              v-if="testLoadStatus === 'DEGRADED' || testVersionContext?.draftId"
              :disabled="testSaving"
              link
              type="primary"
              @click="openTestDialog(testVersion)"
              >重新加载测试配置</el-button
            >
          </div>
          <ul v-if="testLoadWarnings.length" class="test-load-warnings">
            <li v-for="warning in testLoadWarnings" :key="warning">
              {{ warning }}
            </li>
          </ul>
        </div>

        <div
          class="test-toolbar"
        >
          <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
            size="small"
            type="primary"
            :icon="ElIconVideoPlay"
            :loading="testExecuting"
            :disabled="!testReady"
            @click="doTest"
            >执行测试</el-button
          >
          <el-button v-permission="{ code: 'model:edit', projectId: model.projectId, scope: model.scope }"
            size="small"
            :icon="ElIconDocument"
            :loading="testSaving"
            :disabled="testSaving || isHistoricalModelTest || !!detailVersion && !testVersionContext?.draftId"
            @click="handleSaveParams"
            >保存测试参数</el-button
          >
          <el-button size="small" :icon="ElIconDelete" @click="handleClearParams"
            >清空参数</el-button
          >
          <el-tooltip content="从输入字段自动生成表单填写" placement="top">
            <el-button
              size="small"
              :type="testMode === 'manual' ? 'primary' : ''"
              @click="switchToManualMode"
              >表单填写</el-button
            >
          </el-tooltip>
          <el-tooltip content="直接编辑 JSON 参数" placement="top">
            <el-button
              size="small"
              :type="testMode === 'json' ? 'primary' : ''"
              @click="switchToJsonMode"
              >JSON 编辑</el-button
            >
          </el-tooltip>
        </div>

        <el-alert
          v-if="testModel.modelFormat && !supportsOnlineExecution"
          :title="
            testModel.modelFormat +
            ' 格式暂不支持在线执行'
          "
          type="warning"
          :closable="false"
          style="margin-bottom: 12px"
        />
        <el-alert
          v-else
          :title="
            '模型执行超时 ' +
            (testModel.executionTimeoutMs || 120000) +
            ' ms；页面请求超时 ' +
            modelRequestTimeoutMs +
            ' ms'
          "
          type="info"
          :closable="false"
          style="margin-bottom: 12px"
        />

        <template v-if="genericOnnxInputs.length">
          <dismissible-guidance guide-id="model.onnx-inputs" label="ONNX 入参说明" popup>
            通用 ONNX：按以下节点类型和维度填写参数，动态维度可使用实际批次数；数组各行长度必须一致。
          </dismissible-guidance>
          <el-table :data="genericOnnxInputs" size="small" border style="margin: 12px 0">
            <el-table-column prop="name" label="原始输入节点" />
            <el-table-column prop="type" label="元素类型" />
            <el-table-column prop="shape" label="维度（含批次）" />
          </el-table>
        </template>

        <python-test-input v-if="testModel.modelFormat === 'PYTHON_PACKAGE' && testMode === 'manual'" :key="testDialogKey"
          v-model:value="testJsonStr" :schema="testPythonSchema" @invalid="pythonInputError = $event" />
        <div v-else-if="testMode === 'manual'" class="test-form-wrapper">
          <div v-if="testFields.length > 0" class="test-form-grid">
            <div
              v-for="field in testFields"
              :key="field.fieldName"
              class="test-field-cell"
            >
              <div class="test-field-label">
                {{ field.fieldLabel || field.fieldName }}
              </div>
              <el-input
                v-if="
                   ['NUMBER', 'DOUBLE', 'INTEGER', 'LONG', 'DECIMAL', 'FLOAT', 'PROBABILITY'].includes(field.fieldType)
                "
                :model-value="testNumericText(testParams[field.fieldName])"
                @update:model-value="testParams[field.fieldName] = $event"
                placeholder="输入值"
                inputmode="decimal"
                clearable
                style="width: 100%"
              />
              <el-select
                v-else-if="
                  field.fieldType === 'ENUM' &&
                  field.validValues &&
                  field.validValues.length
                "
                v-model="testParams[field.fieldName]"
                style="width: 100%"
                clearable
                filterable
                placeholder="选择值"
              >
                <el-option
                  v-for="v in field.validValues"
                  :key="v"
                  :label="v"
                  :value="v"
                />
              </el-select>
              <el-select
                v-else-if="field.fieldType === 'BOOLEAN'"
                v-model="testParams[field.fieldName]"
                style="width: 100%"
              >
                <el-option label="true" :value="true" />
                <el-option label="false" :value="false" />
              </el-select>
              <el-date-picker
                v-else-if="field.fieldType === 'DATE'"
                v-model="testParams[field.fieldName]"
                type="date"
                placeholder="选择日期"
                style="width: 100%"
                format="YYYY-MM-DD"
                value-format="YYYY-MM-DD"
              />
              <code-input
                v-else-if="['ARRAY', 'LIST', 'VECTOR', 'OBJECT', 'MAP'].includes(field.fieldType)"
                :model-value="testStructuredText(testParams[field.fieldName])"
                @update:model-value="testParams[field.fieldName] = $event"
                :label="field.fieldName + ' 测试值'"
                :height="128"
                :placeholder="['OBJECT', 'MAP'].includes(field.fieldType) ? 'JSON 对象，例如 {&quot;value&quot;: 1}' : 'JSON 数组，例如 [[1, 2]]'"
              />
              <el-input
                v-else
                v-model="testParams[field.fieldName]"
                placeholder="输入值"
              />
              <div class="test-field-hint">{{ field.fieldName }}</div>
            </div>
          </div>
          <div
            v-else
            style="text-align: center; padding: 30px 0; color: var(--tianshu-text-tertiary)"
          >
            暂无输入字段，请切换到 JSON 模式手动编辑参数
          </div>
        </div>

        <div v-else class="test-form-wrapper">
          <code-input
            v-model="testJsonStr"
            label="模型测试参数"
            :height="300"
            :key="testDialogKey"
            @update:model-value="onJsonInput"
          />
          <div
            v-if="jsonError"
            style="color: var(--tianshu-danger-text); font-size: 12px; margin-top: 4px"
          >
            {{ jsonError }}
          </div>
        </div>

        <div v-if="testExecuting" class="test-execution-state">
          <strong>模型正在执行</strong>
          <span>请等待当前模型返回结果，参数可在完成后继续修改。</span>
        </div>

        <div v-if="testResult" style="margin-top: 16px">
          <el-divider content-position="left">执行结果</el-divider>
          <el-alert
            :title="testResultOutdated ? '输入已变更，下方为上次结果，请重新执行测试' : testResult.success ? '执行成功' : '执行失败'"
            :type="testResultOutdated ? 'warning' : testResult.success ? 'success' : 'error'"
            :closable="false"
            show-icon
            style="margin-bottom: 8px"
          >
            <span v-if="testResult.executeTimeMs"
              >耗时 {{ testResult.executeTimeMs }} ms</span
            >
            <span v-if="testResult.modelType"
              >，模型类型：{{ testResult.modelType }}</span
            >
          </el-alert>
          <div
            v-if="testResult.errorMessage || testResult.error"
            style="color: var(--tianshu-danger-text); margin-bottom: 8px"
          >
            {{ testResult.errorMessage || testResult.error }}
          </div>
          <div
            v-if="testResult.message"
            style="color: var(--tianshu-warning-text); margin-bottom: 8px"
          >
            {{ testResult.message }}
          </div>
          <div
            v-if="testResult.note"
            style="color: var(--tianshu-text-tertiary); font-size: 12px; margin-bottom: 8px"
          >
            {{ testResult.note }}
          </div>
          <preview-code-editor v-if="testResult.hasOutput" class="model-test-output" label="模型测试输出"
            :language="typeof testResult.output === 'string' ? 'plaintext' : 'json'" :value="formatResult(testResult.output)" />
        </div>
      </template>

      <template v-slot:footer>
        <div>
          <el-button size="small" @click="testVisible = false">关闭</el-button>
        </div>
      </template>
    </el-dialog>
    <sftp-dialog ref="sftpDialog" title="从内置 SFTP 替换模型" @select="handleReplaceFile(null, $event)" @cancel="replaceImpactToken = ''" />
    <model-impact-dialog
      v-if="model.id"
      v-model="impactVisible"
      :model-id="model.id"
      :action="impactAction"
      :from-sftp="replaceFromSftp"
      @confirmed="handleImpactConfirmed"
    />
    </div>
  </div>
</template>

<script>
import SftpDialog from '@/components/sftp/SftpDialog.vue'
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import ResourceTestCases from '@/components/common/ResourceTestCases.vue'
import CodeInput from '@/components/common/CodeInput.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import { loadPagedCatalog } from '@/utils/pagedCatalog'
import { hasPermission } from '@/security/permissionState'
import { getWorkspaceDraft, submitGovernanceRequest } from '@/api/governance'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import { getResourceVersions } from '@/api/resourceVersions'
import { getFieldVersion } from '@/api/fieldPickerVersion'
import { resourceVersionIdentity } from '@/utils/resourceVersion'
import { canChoosePublishTarget, saveDetailVersion, savedDetailVersion } from '@/utils/detailVersionDraft'
import DetailVersionSelect from '@/components/common/DetailVersionSelect.vue'
import FieldVersionSelect from '@/components/common/FieldVersionSelect.vue'
import { versionDisplayLabel } from '@/utils/versionRestore'
import ResourcePicker from '@/components/common/ResourcePicker.vue'
import workspaceTabTitleMixin from '@/mixins/workspaceTabTitleMixin'
import configurationDraftMixin from '@/mixins/configurationDraftMixin'
import { markRaw } from 'vue'
import {
  ArrowDown as ElIconArrowDown,
  InfoFilled as ElIconInfo,
  Edit as ElIconEdit,
  ArrowUp as ElIconArrowUp,
  VideoPlay as ElIconVideoPlay,
  Back as ElIconBack,
  Refresh as ElIconRefresh,
  Document as ElIconDocument,
  Delete as ElIconDelete,
} from '@element-plus/icons-vue'
import { createExactNumber, exactNumberText, isExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import * as api from '@/api/model'
import { isRequestErrorNotified } from '@/api/request'
import { getOnnxTaskLabel } from '@/constants/onnxTasks'
import { listVariablesByProject, listVariables } from '@/api/variable'
import { getVariableTree } from '@/api/dataObject'
import { listAllFunctionsByProject } from '@/api/function'
import OperandPicker from '@/components/common/OperandPicker.vue'
import OperandValueDisplay from '@/components/common/OperandValueDisplay.vue'
import ContentExpression from '@/components/common/ContentExpression.vue'
import ResourcePreflightPanel from '@/components/common/ResourcePreflightPanel.vue'
import ModelImpactDialog from '@/components/model/ModelImpactDialog.vue'
import ModelDigest from '@/components/model/ModelDigest.vue'
import PythonModelFiles from '@/components/model/PythonModelFiles.vue'
import PythonConfigDialog from '@/components/model/PythonConfigDialog.vue'
import PythonTestInput from '@/components/model/PythonTestInput.vue'
import { beginPythonModelDraft, getPythonEnvironment, getPythonRuntimeStatus } from '@/api/pythonModel'
import { modelFormatLabel, PYTHON_PACKAGE, pythonValidationLabel, pythonFileAccept, supportsModelExecution } from '@/utils/pythonModel'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import {
  createFunctionOperand,
  createLiteralOperand,
  operandDisplay,
  operandFromReferenceFields,
  syncOperandReference,
} from '@/utils/operand'
import { getExpressionContext } from '@/constants/expressionContexts'
import {
  buildDetailReferenceMap,
  buildDetailReferenceState,
  buildReferenceCatalog,
  resolveDetailReference,
} from '@/utils/referenceCatalog'
import { formatTestOutput, normalizeTestResult } from '@/utils/testResult'
import {
  normalizeTestSchema,
  schemaFieldsToTestFields,
  flattenSchemaSample,
  buildNestedSchemaParams,
  readParamPath,
} from '@/utils/testSchema'

import { modelTypeLabel } from './modelType'
import { pythonRuntimeLabel } from './pythonRuntime'

const testableDraft = draft => draft?.status === 'EDITING' && ['CREATE', 'UPDATE', 'RESTORE', 'ENABLE'].includes(draft.action)
const positiveId = value => /^[1-9]\d*$/.test(String(value ?? ''))

export default {
  data() {
    return {
      activeModelTab: 'inputs',
      loading: false,
      detailActivated: false,
      detailVersion: null,
      workspaceModel: {},
      historyFileVersion: null,
      fileVersionLoading: false,
      versionFilesDirty: false,
      modelSaving: false,
      modelPublishing: false,
      impactVisible: false,
      impactAction: 'REPLACE',
      replaceFromSftp: false,
      replaceImpactToken: '',
      /** refType:id -> 字段对象映射（从变量管理/模型管理加载） */
      varMap: {},
      variableVersionApis: {},
      /** VarPicker 分层下拉选项（普通变量 / 常量 / 数据对象字段 / 模型） */
      varPickerGroups: [
        { label: '普通变量', options: [] },
        { label: '常量', options: [] },
        { label: '数据对象字段', options: [] },
        { label: '模型', options: [] },
      ],
      projectFunctions: [],
      valueOperandKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      transformArgKinds: getExpressionContext('READ_EXPRESSION').allowedKinds,
      writeOperandKinds: getExpressionContext('WRITE_TARGET').allowedKinds,
      // 测试相关
      testVisible: false,
      testReady: false,
      testLoadStatus: 'IDLE',
      testLoadError: '',
      testLoadWarnings: [],
      testParamSource: 'DEFAULTS',
      testSetupRequestId: 0,
      testVersion: null,
      workspaceDraft: null,
      pythonFilesDirty: false,
      pythonFilesBusy: false,
      configMode: '',
      configField: '',
      pythonConfigDirty: false,
      pythonConfigBusy: false,
      pythonInputError: '',
      runtimeVisible: false,
      productionModel: null,
      pythonRuntime: null,
      runtimeError: '',
      runtimeSequence: 0,
      currentPythonEnvironment: null,
      effectiveTestVersion: null,
      testDraftIds: [],
      testDraftCatalogError: '',
      testVersionContext: null,
      testVersionOptions: [],
      testMode: 'manual',
      testFields: [],
      testParams: {},
      testJsonStr: '{}',
      testInputBaseJson: '{}',
      testJsonSkeleton: '{}',
      jsonEdited: false,
      jsonError: '',
      testExecuting: false,
      testExecutionRequestId: 0,
      testSaveRequestId: 0,
      testSaving: false,
      testResult: null,
      testedParamsJson: '',
      testDialogKey: 1,
      fieldPageSize: DEFAULT_TABLE_PAGE_SIZE,
      inputFieldPage: 1,
      outputFieldPage: 1,
      ElIconVideoPlay: markRaw(ElIconVideoPlay),
      ElIconBack: markRaw(ElIconBack),
      ElIconRefresh: markRaw(ElIconRefresh),
      ElIconDocument: markRaw(ElIconDocument),
      ElIconDelete: markRaw(ElIconDelete),
    }
  },
  components: { SftpDialog, ResourceTestCases, CodeInput, PreviewCodeEditor, DismissibleGuidance,
    DetailVersionSelect, FieldVersionSelect,
    ResourcePicker,
    OperandPicker,
    OperandValueDisplay,
    ContentExpression,
    ModelImpactDialog,
    ModelDigest,
    PythonModelFiles, PythonConfigDialog, PythonTestInput,
    ElIconArrowDown,
    ElIconInfo,
    ElIconEdit,
    ElIconArrowUp,
    ResourcePreflightPanel,
  },
  name: 'ModelDetail',
  mixins: [pageTabState('activeModelTab', ['inputs', 'outputs', 'files']), configurationDraftMixin(vm => ({ model: vm.workspaceModel,
    versionChanged: vm.versionChanged, pythonFilesDirty: vm.pythonFilesDirty, pythonConfigDirty: vm.pythonConfigDirty }), vm => vm.pythonFilesBusy || vm.pythonConfigBusy), workspaceTabTitleMixin(vm => vm.model.modelName)],
  computed: {
    model: {
      get() { return this.detailVersion?.snapshot || this.workspaceModel },
      set(value) { this.workspaceModel = value },
    },
    versionLocked() { return this.detailVersion?.editable === false },
    currentModelDraft() {
      if (!this.detailVersion) return this.workspaceDraft
      return this.detailVersion.group === 'REVISION' && this.detailVersion.editable ? this.detailVersion.row : null
    },
    filesDirty() { return this.detailVersion ? this.versionFilesDirty : this.pythonFilesDirty },
    workspaceFieldsChanged() {
      // 文件编辑器有独立的“保存并继续”流程，只比较工作区模型字段。
      return !this.configurationBaseline || JSON.stringify(JSON.parse(this.configurationFingerprint).model)
        !== JSON.stringify(JSON.parse(this.configurationBaseline).model)
    },
    versionFieldsChanged() {
      return !!this.detailVersion && this.detailVersion.baseline !== this.modelFingerprint(this.model)
    },
    versionChanged() { return this.versionFieldsChanged || this.versionFilesDirty },
    versionSwitchBusy() {
      return this.loading || this.modelSaving || this.modelPublishing || this.pythonFilesBusy || this.pythonConfigBusy
        || this.testVisible || this.impactVisible || !!this.configMode
        || [...(this.model.inputFields || []), ...(this.model.outputFields || [])].some(field => field._saving)
    },
    isPythonModel() { return this.model.modelFormat === PYTHON_PACKAGE },
    productionActive() { return !!this.productionModel?.publishedVersion && this.productionModel.status !== 0 },
    productionRuntime() { return pythonRuntimeLabel(this.productionModel, this.pythonRuntime, this.runtimeError) },
    pythonEnvironmentKey() { return this.isPythonModel && this.parsedModelConfig.environmentVersionId
      ? [this.model.projectId || '', this.parsedModelConfig.environmentVersionId].join('/') : '' },
    canReadPythonCode() { return hasPermission('model:python-code') },
    canTestModelDraft() { return hasPermission('model:edit', this.model) && (!this.isPythonModel || this.canReadPythonCode) },
    canEditPython() { return !this.versionLocked && this.canReadPythonCode && hasPermission('model:edit', this.model) && this.hasReplacePermission },
    hasReplacePermission() { return hasPermission('model:replace', this.model) },
    replaceAccept() { return this.isPythonModel ? pythonFileAccept : this.model.modelFormat === 'PMML' ? '.pmml' : '.onnx' },
    canReadSftpInbox() { return hasPermission('builtin-sftp:download', { scope: 'GLOBAL' }) },
    preflightConfigSignature() {
      if (!this.model || !this.model.id) return ''
      return [this.model.id, this.model.updateTime, this.model.currentVersion, this.model.publishedVersion, this.currentModelDraft?.snapshotDigest].join(':')
    },
    modelSampleStatus() {
      try {
        const report = JSON.parse(this.model.validationReportJson || '{}')
        if (this.isPythonModel) return ({ PASSED: '已执行并通过', FAILED: '验分失败', NOT_PROVIDED: '未提供验分用例（可选）' }[report.sampleStatus] || '暂无验分报告')
        return report.sampleStatus === 'PASSED' ? '已执行并通过' : '未提供样例（允许）'
      } catch {
        return '—'
      }
    },
    parsedModelConfig() {
      const config = this.model && this.model.modelConfig
      if (!config) return {}
      if (typeof config === 'object') return config
      try {
        return JSON.parse(config)
      } catch (e) {
        return {}
      }
    },
    modelCaseInput() {
      // 表单尚未切换到 JSON 时，也要与执行测试读取同一份最新输入。校验失败时不能沿用旧快照。
      if (this.testMode === 'json') return this.testJsonStr
      try { return stringifyExactJson(this.readModelTestParams(), 2) }
      catch { return '' }
    },
    testResultOutdated() {
      if (!this.testResult || !this.testedParamsJson) return false
      try { return stringifyExactJson(this.readModelTestParams()) !== this.testedParamsJson }
      catch { return true }
    },
    testModel() {
      return this.testVersionContext?.model || this.model
    },
    testPythonSchema() { return this.parseModelConfig(this.testModel.modelConfig).inputSchema },
    supportsOnlineExecution() {
      return supportsModelExecution(this.testModel.modelFormat)
    },
    genericOnnxInputs() {
      const model = this.testModel
      const config = this.parseModelConfig(model.modelConfig)
      if (model.modelFormat !== 'ONNX' || config.onnxTaskType !== 'GENERIC') return []
      return Object.entries(config.nodeMetadata?.inputs || {}).map(([name, metadata]) => ({
        name,
        type: metadata.type,
        shape: metadata.shape?.length
          ? '[' + metadata.shape.map(size => size < 0 ? '动态' : size).join(', ') + ']'
          : '标量',
      }))
    },
    onnxTaskLabel() {
      return getOnnxTaskLabel(this.parsedModelConfig.onnxTaskType)
    },
    onnxNodeSummary() {
      const metadata = this.parsedModelConfig.nodeMetadata || {}
      const inputs = metadata.inputs ? Object.keys(metadata.inputs).length : 0
      const outputs = metadata.outputs
        ? Object.keys(metadata.outputs).length
        : 0
      return inputs + ' 入 / ' + outputs + ' 出'
    },
    onnxExecutionProvider() {
      return String(
        this.parsedModelConfig.executionProvider || 'CPU'
      ).toUpperCase() === 'CUDA'
        ? 'CUDA'
        : 'CPU'
    },
    onnxGpuSummary() {
      const config = this.parsedModelConfig
      const deviceId = Number.isInteger(Number(config.cudaDeviceId))
        ? Number(config.cudaDeviceId)
        : 0
      const memory = Number.isFinite(Number(config.cudaGpuMemLimitMb))
        ? Number(config.cudaGpuMemLimitMb)
        : 0
      const arena = config.cudaArenaExtendStrategy || 'kNextPowerOfTwo'
      const algorithm = config.cudaCudnnConvAlgoSearch || 'EXHAUSTIVE'
      const defaultStream =
        config.cudaDoCopyInDefaultStream !== false ? '默认流' : '独立流'
      return (
        'GPU ' +
        deviceId +
        '，显存 ' +
        (memory > 0 ? memory + ' MB' : '不显式限制') +
        '，' +
        arena +
        '，' +
        algorithm +
        '，' +
        defaultStream
      )
    },
    modelRequestTimeoutMs() {
      return (this.testModel.executionTimeoutMs || 120000) + 5000
    },
    isHistoricalModelTest() {
      return Boolean(this.testVersionContext && this.testVersionContext.draftId == null && String(this.testVersion) !== String(this.testVersionContext.currentVersion))
    },
    testLoadStatusTitle() {
      return this.testLoadStatus === 'DEGRADED'
        ? '测试配置已降级加载'
        : '测试配置已就绪'
    },
    testParamSourceLabel() {
      const labels = {
        FIXED_CASE: '固定测试用例',
        SAVED: '已保存测试参数',
        UPLOAD_SAMPLE: '模型上传样例',
        CONFIG_SAMPLE: '模型配置样例（来源未标记）',
        SCHEMA_SAMPLE: '测试 Schema 样例',
        DEFAULTS: '字段默认值',
      }
      return labels[this.testParamSource] || labels.DEFAULTS
    },
    hasExternalInputs() { return (this.model.inputFields || []).some(row => this.inputApiId(row)) },
    inputFieldsTotal() {
      return this.model && this.model.inputFields
        ? this.model.inputFields.length
        : 0
    },
    outputFieldsTotal() {
      return this.model && this.model.outputFields
        ? this.model.outputFields.length
        : 0
    },
    inputFieldNeedsPaging() {
      return this.inputFieldsTotal > this.fieldPageSize
    },
    outputFieldNeedsPaging() {
      return this.outputFieldsTotal > this.fieldPageSize
    },
    inputFieldOffset() {
      return this.inputFieldNeedsPaging
        ? (this.inputFieldPage - 1) * this.fieldPageSize
        : 0
    },
    outputFieldOffset() {
      return this.outputFieldNeedsPaging
        ? (this.outputFieldPage - 1) * this.fieldPageSize
        : 0
    },
    pagedInputFields() {
      const fields = (this.model && this.model.inputFields) || []
      if (!this.inputFieldNeedsPaging) return fields
      return fields.slice(
        this.inputFieldOffset,
        this.inputFieldOffset + this.fieldPageSize
      )
    },
    pagedOutputFields() {
      const fields = (this.model && this.model.outputFields) || []
      if (!this.outputFieldNeedsPaging) return fields
      return fields.slice(
        this.outputFieldOffset,
        this.outputFieldOffset + this.fieldPageSize
      )
    },
    /** 构建 VarPicker 需要的 vars 数组格式 */
    varPickerOptions() {
      const options = []
      this.varPickerGroups.forEach((group) => {
        group.options.forEach((v) => {
          options.push({
            varCode: v.varCode,
            varLabel: v.varLabelText || v.varCode,
            varType: v.varType,
            varObj: v.varObj,
            _varId: v.id,
            _refType: v.refType,
            refType: v.refType,
            _ref: {
              category:
                v.sourceType === 'dataObject'
                  ? 'object'
                  : v.sourceType === 'constant'
                  ? 'constant'
                  : v.sourceType === 'model'
                  ? 'model'
                  : 'standalone',
              objectCode: v.sourceCode || '',
              objectScriptName: v.sourceCode || '',
              objectLabel: v.sourceLabel || '',
            },
          })
        })
      })
      return options
    },
  },
  async created() {
    const route = this.$route
    await this.load()
    if (route?.query?.pythonSource && this.model?.id && this.canReadPythonCode) {
      await this.openPythonFilePage(route)
      return
    }
    const version = this.$route?.query?.testVersion
    const draftId = this.$route?.query?.testDraft
    if (this.model?.id) {
      if (positiveId(draftId) && this.canTestModelDraft) this.openTestDialog('d:' + draftId)
      else if (version === 'current' || positiveId(version)) this.openTestDialog(version === 'current' ? 'current' : Number(version))
      else if (this.isPythonModel && this.$route?.query?.runtime === '1') this.openPythonRuntime()
    }
  },
  activated() {
    if (!this.detailActivated) { this.detailActivated = true; return }
    if (this.detailVersion || this.configurationHasUnsavedChanges) return
    if (this.loading || this.pythonFilesDirty || this.pythonFilesBusy || this.testVisible || [...(this.model.inputFields || []), ...(this.model.outputFields || [])].some(field => field._editing)) return
    this.load()
  },
  deactivated() {
    this.closePythonConfig(); this.runtimeVisible = false; this.runtimeSequence++
    if (this.isPythonModel && this.testVisible) this.closeTestDialog()
  },
  watch: {
    async pythonEnvironmentKey(key) {
      this.currentPythonEnvironment = null
      if (!key) return
      try {
        const response = await getPythonEnvironment(this.parsedModelConfig.environmentVersionId, this.model.scope === 'GLOBAL' ? null : this.model.projectId)
        if (key === this.pythonEnvironmentKey) this.currentPythonEnvironment = response.data
      } catch { /* 模型本身仍可按已冻结的环境版本 ID 展示。 */ }
    },
  },
  methods: {
    modelFormatLabel,
    pythonValidationLabel,
    filesEditor() { return this.detailVersion ? this.$refs.versionFiles : this.$refs.pythonFiles },
    async openPythonFilePage(route) {
      await this.$nextTick()
      if (this.$route.fullPath !== route.fullPath || String(this.model.id) !== String(route.params.id)) return
      const source = route.query.pythonSource
      const workspace = this.workspaceDraft ? 'DRAFT:' + this.workspaceDraft.id : 'CURRENT:' + this.model.currentVersion
      if (source !== workspace && typeof source === 'string' && /^(DRAFT|VERSION):[1-9]\d*$/.test(source)) {
        const select = this.$refs.versionSelect
        await select?.load(true)
        if (this.$route.fullPath !== route.fullPath || this.detailVersion || this.configurationHasUnsavedChanges) return
        await select?.choose(source)
      }
      if (this.$route.fullPath !== route.fullPath) return
      if ((this.detailVersion?.value || workspace) !== source || !this.isPythonModel) {
        this.$message.warning('文件所属的草稿或版本已不可用，请重新选择')
        return
      }
      // 从文件链接直达历史版本时仅浏览，编辑工作区仍通过版本选择器显式进入。
      if (this.detailVersion?.group === 'VERSION') this.detailVersion.editable = false
      this.activeModelTab = 'files'
    },
    async readLatestPythonDraft(draftId) {
      const modelId = this.model.id
      const { data: draft } = await getWorkspaceDraft('MODEL', modelId)
      if (!testableDraft(draft) || !draft.snapshotDigest || String(draft.id) !== String(draftId)
        || String(this.workspaceDraft?.id) !== String(draftId) || this.detailVersion || String(this.model.id) !== String(modelId)) {
        throw new Error('原工作区草稿已不可用，请在新页面核对')
      }
      const snapshot = parseMetadataResponse(draft.draftSnapshotJson)
      if (snapshot?.modelFormat !== PYTHON_PACKAGE || String(snapshot.id) !== String(modelId)) throw new Error('草稿与当前模型不一致')
      if (this.pythonConfigDirty || this.pythonConfigBusy || this.workspaceFieldsChanged) {
        throw new Error('本页还有未保存的模型配置，请先核对配置修改')
      }
      return { draft, config: this.parseModelConfig(snapshot.modelConfig) }
    },
    async generateDeclaration(direction) {
      if (!this.currentModelDraft && !this.detailVersion) await this.createPythonDraft()
      if (!this.currentModelDraft && !this.detailVersion) return
      this.activeModelTab = 'files'; await this.$nextTick(); this.filesEditor()?.previewAdapter([direction])
    },
    async openPythonConfig(mode, field = '') {
      if (this.versionFieldsChanged) { this.$message.info('请先保存字段修改，再调整契约'); return }
      if ((this.filesDirty || this.pythonFilesBusy) && !await this.confirmPythonFilesSaved()) return
      if (!this.currentModelDraft && this.canEditPython && (this.detailVersion || mode === 'runtime')) {
        await this.createPythonDraft()
        if (!this.currentModelDraft) return
      }
      this.configMode = mode; this.configField = field
    },
    closePythonConfig() { this.configMode = ''; this.configField = ''; this.pythonConfigDirty = false; this.pythonConfigBusy = false },
    openPythonRuntime() {
      if (!this.productionActive) return
      this.runtimeVisible = true
      return this.loadPythonRuntime()
    },
    async loadPythonRuntime() {
      const request = ++this.runtimeSequence
      this.pythonRuntime = null
      this.runtimeError = ''
      if (!this.productionActive) return
      try {
        const { data } = await getPythonRuntimeStatus(this.productionModel.id)
        if (!data) throw new Error('暂无运行状态')
        if (request === this.runtimeSequence) this.pythonRuntime = data
      } catch (error) {
        if (request === this.runtimeSequence) this.runtimeError = error.message || '运行状态读取失败'
      }
    },
    async pythonDraftSaved(draft) {
      this.pythonConfigDirty = false
      if (this.detailVersion) {
        this.applyModelVersionDraft(draft)
        this.versionFilesDirty = false
        return
      }
      this.pythonFilesDirty = false
      if (draft?.draftSnapshotJson) {
        this.workspaceDraft = { id: draft.id, action: draft.action, snapshotDigest: draft.snapshotDigest }
        this.model = parseMetadataResponse(draft.draftSnapshotJson)
        this.normalizeModelFields(); this.markConfigurationSaved()
      } else await this.load()
    },
    async ensurePythonVersionDraft(saveFields = false) {
      if (!this.canEditPython || !this.detailVersion) throw new Error('当前版本无法编辑')
      if (saveFields) {
        const choice = await this.$refs.versionSelect.chooseSave()
        if (!choice) return null
        const sameDraft = this.currentModelDraft && String(choice.target?.id) === String(this.currentModelDraft.id)
        if (this.versionFieldsChanged || (!sameDraft && (this.currentModelDraft || choice.target))) {
          if (!await this.saveSelectedModel(true, choice)) return null
        }
      }
      if (this.currentModelDraft) return this.currentModelDraft
      const selected = this.detailVersion
      if (selected.group !== 'VERSION') throw new Error('请选择可编辑的模型版本')
      const { data } = await beginPythonModelDraft(this.model.id, null, selected.row.id)
      if (this.detailVersion !== selected) throw new Error('所选版本已变化，请重新打开')
      this.detailVersion = savedDetailVersion(selected, data)
      return data
    },
    async createPythonDraft() {
      if (!this.canEditPython || this.modelSaving) return
      this.modelSaving = true
      try {
        if (this.detailVersion) { await this.ensurePythonVersionDraft(); return }
        const response = await beginPythonModelDraft(this.model.id, this.model.currentVersion)
        await this.pythonDraftSaved(response.data)
      } catch (error) { this.$message.error(error.message || '创建模型编辑草稿失败') }
      finally { this.modelSaving = false }
    },
    async choosePythonReplacement(source, target) {
      if (target === 'package') { if (await this.confirmPythonFilesSaved()) this.openImpact('REPLACE', source === 'SFTP'); return }
      this.activeModelTab = 'files'
      if (!this.workspaceDraft) await this.createPythonDraft()
      await this.$nextTick()
      this.$refs.pythonFiles?.openUpload(false, source)
    },
    async confirmPythonFilesSaved() {
      if (this.pythonFilesBusy) return false
      if (!this.filesDirty) return true
      try { await this.$confirm('当前有未保存的文件修改。保存本次修改后继续？', '保存模型草稿', { confirmButtonText: '保存并继续', cancelButtonText: '继续编辑' }) }
      catch { return false }
      return Boolean(await this.filesEditor()?.save())
    },
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    openImpact(action, fromSftp = false) {
      this.replaceFromSftp = fromSftp
      this.impactAction = action
      this.impactVisible = true
    },
    async handleImpactConfirmed({ impactToken }) {
      this.replaceImpactToken = impactToken
      this.impactVisible = false
      if (this.replaceFromSftp) {
        this.$refs.sftpDialog.open()
      } else this.$refs.replaceFile.click()
    },
    async handleReplaceFile(event, sftpPath) {
      const file = event?.target?.files?.[0]
      if ((!file && !sftpPath) || !this.replaceImpactToken) return
      const formData = new FormData()
      if (sftpPath) formData.append('sftpPath', sftpPath)
      else formData.append('file', file)
      formData.append('changeLog', '影响分析确认后的模型替换')
      if (this.model.modelFormat === 'ONNX') {
        const config = this.parseModelConfig(this.model.modelConfig)
        if (config.onnxTaskType) formData.append('onnxTaskType', config.onnxTaskType)
        formData.append('onnxConfig', JSON.stringify(config))
      }
      try {
        const response = await api.replaceModel(
          this.model.id,
          formData,
          this.replaceImpactToken
        )
        this.replaceImpactToken = ''
        if (event) event.target.value = ''
        await completeResourceChange(this, response, () => this.load())
      } catch (error) {
        this.$message.error(error.message || '模型替换失败')
      }
    },
    parseModelConfig(value) {
      try { return typeof value === 'string' ? JSON.parse(value || '{}') : value || {} } catch { return {} }
    },
    operandDisplay,
    parseOperand(value) {
      if (!value) return null
      if (typeof value === 'object') return JSON.parse(JSON.stringify(value))
      try {
        return parseMetadataResponse(value)
      } catch (e) {
        return null
      }
    },
    async loadVariableVersionApi(operand) {
      if (operand?.refType !== 'VARIABLE' || operand.versionMode !== 'FIXED'
        || operand.versionSource !== 'BUSINESS_VERSION' || !operand.versionId) return
      const identity = resourceVersionIdentity(operand)
      if (!identity) return
      const key = identity.refId + ':' + operand.versionId
      const catalog = this.variableVersionApis
      if (Object.hasOwn(catalog, key)) return
      catalog[key] = null
      try {
        const { data } = await getFieldVersion(identity, operand.versionId, operand.versionSource)
        if (String(data.refId) !== identity.refId || data.refType !== 'VARIABLE'
          || String(data.versionId) !== String(operand.versionId) || data.versionSource !== 'BUSINESS_VERSION') {
          throw new Error('返回的变量版本与所选业务版本不一致')
        }
        catalog[key] = data.varSource === 'API' ? data.externalApiId : null
      } catch (error) {
        delete catalog[key]
        if (!isRequestErrorNotified(error)) this.$message.error(error.message || '输入变量的外数版本读取失败')
      }
    },
    inputApiId(row) {
      const operand = row.sourceOperand
      if (!operand || operand.refType !== 'VARIABLE') return null
      if (operand.versionMode === 'FIXED') {
        if (operand.versionSource !== 'BUSINESS_VERSION') return null
        return this.variableVersionApis[operand.refId + ':' + operand.versionId] || operand.externalApiVersion?.refId
      }
      const variable = this.varPickerOptions.find(item => item.refType === 'VARIABLE' && String(item._varId) === String(operand.refId))?.varObj
      if (variable?.varSource === 'API') return this.parseOperand(variable.sourceConfig)?.apiConfigId || null
      return variable ? null : operand.externalApiVersion?.refId
    },
    inputApiSelection(row) {
      const selected = row.sourceOperand?.externalApiVersion
      return selected ? { ...selected, versionOwnerId: String(selected.refId) } : {}
    },
    inputApiVersionLabel(row) {
      const selection = row.sourceOperand?.externalApiVersion
      if (!selection || selection.versionMode === 'LATEST') return '最新版'
      return String(selection.refId) === String(this.inputApiId(row)) && selection.displayVersion
        ? '指定业务版本 v' + selection.displayVersion : '请重新核对外数接口版本'
    },
    selectInputApiVersion(row, selection) {
      const id = this.inputApiId(row)
      if (!id || !row._editing || this.versionLocked || String(id) !== String(selection.versionOwnerId)) return
      const reference = { refType: 'EXTERNAL_API', refId: id, versionMode: selection.versionMode }
      if (selection.versionMode === 'FIXED') {
        if (selection.versionSource !== 'BUSINESS_VERSION' || !selection.versionId) return
        Object.assign(reference, { versionSource: 'BUSINESS_VERSION', versionId: selection.versionId, displayVersion: selection.displayVersion })
      }
      row.sourceOperand = { ...row.sourceOperand, externalApiVersion: reference }
    },
    onFieldOperandSelect(row, field, operand) {
      if (field === 'sourceOperand') this.loadVariableVersionApi(operand)
      if (field === 'sourceOperand' && operand?.refType === 'VARIABLE'
        && String(operand.versionId ?? '') === String(row.sourceOperand?.versionId ?? '')
        && String(row.sourceOperand?.refId) === String(operand.refId) && row.sourceOperand?.externalApiVersion) {
        operand = { ...operand, externalApiVersion: row.sourceOperand.externalApiVersion }
      }
      row[field] = operand || null
      if (field === 'defaultOperand') {
        row['defaultValue'] =
          operand && operand.kind === 'LITERAL' ? operand.value : ''
        return
      }
      row['varId'] = operand && operand.refId != null ? operand.refId : null
      row['refType'] = (operand && operand.refType) || ''
      const scriptName =
        operand && (operand.kind === 'PATH' || operand.kind === 'REFERENCE')
          ? operand.code || operand.value
          : row.fieldName
      row['scriptName'] = scriptName || ''
      row['fieldLabel'] =
        (operand && operand.label) || row.fieldLabel || row.fieldName || ''
    },
    clearDefaultOperand(row) {
      this.onFieldOperandSelect(row, 'defaultOperand', null)
    },
    transformFunctionId(row) {
      return row && row.transformOperand
        ? row.transformOperand.functionId
        : null
    },
    parseFunctionParams(fn) {
      if (!fn || !fn.paramsJson) return []
      try {
        const params = JSON.parse(fn.paramsJson)
        return Array.isArray(params) ? params : []
      } catch (e) {
        return []
      }
    },
    transformCallParams(fn, params, argCount) {
      if (argCount !== 5 || params.length !== 7) return params
      if (!fn?.supportsLegacyPdo) return params
      return [{ ...params[0], name: 'bad_rate' }, params[1], { ...params[2], javaType: 'double' }, params[5], params[6]]
    },
    transformFunctionParams(row) {
      if (!row || !row.transformOperand) return []
      if (row.transformOperand.versionMode === 'FIXED') return row.transformOperand.parameters || []
      const fn = this.projectFunctions.find(
        (item) => String(item.id) === String(row.transformOperand.functionId)
      )
      return this.transformCallParams(fn, this.parseFunctionParams(fn), row.transformOperand.args?.length)
    },
    onTransformFunctionSelect(row, functionId) {
      if (
        functionId === undefined ||
        functionId === null ||
        functionId === ''
      ) {
        row['transformOperand'] = null
        return
      }
      const fn = this.projectFunctions.find(
        (item) => String(item.id) === String(functionId)
      )
      if (!fn) {
        row['transformOperand'] = null
        return
      }
      const args = this.parseFunctionParams(fn).map(() => null)
      row['transformOperand'] = createFunctionOperand(fn, args)
    },
    onTransformResourceSelect(row, fn) {
      if (!fn) { row.transformOperand = null; return }
      const previous = row.transformOperand
      const sameFunction = previous && String(previous.functionId) === String(fn.id)
      const params = this.parseFunctionParams(fn)
      const callParams = sameFunction ? this.transformCallParams(fn, params, previous.args?.length) : params
      const selected = createFunctionOperand({ ...fn, params: callParams }, callParams.map(() => null))
      if (sameFunction && (JSON.stringify(selected.parameterTypes) === JSON.stringify(previous.parameterTypes)
        || (callParams !== params && !previous.parameterTypes))) selected.args = previous.args
      row.transformOperand = selected
    },
    onTransformArgSelect(row, index, operand) {
      if (!row || !row.transformOperand) return
      if (!Array.isArray(row.transformOperand.args))
        row.transformOperand['args'] = []
      row.transformOperand.args[index] = operand || null
    },
    transformExpression(operand) {
      if (this.detailVersion || operand.kind !== 'FUNCTION' || operand.versionMode === 'FIXED' || operand.functionId == null) return operand
      const fn = this.projectFunctions.find(item => String(item.id) === String(operand.functionId))
      if (!fn) return operand
      return {
        ...operand,
        functionCode: fn.funcCode || operand.functionCode,
        label: fn.funcName || operand.label,
        valueType: fn.returnType || operand.valueType,
      }
    },
    selectDetailVersion(item) {
      if (this.versionSwitchBusy) return
      if (item) {
        const snapshot = { ...item.snapshot, id: this.workspaceModel.id }
        if ([snapshot.inputFields, snapshot.outputFields].some(fields => fields != null && !Array.isArray(fields))) {
          this.$message.error('所选模型的字段配置无法读取')
          return
        }
        this.normalizeModelFields(snapshot)
        this.detailVersion = { ...item, snapshot, editorKey: item.value, baseline: this.modelFingerprint(snapshot) }
      } else {
        this.detailVersion = null
      }
      this.versionFilesDirty = false
      this.normalizeFieldPages()
      if (!this.isPythonModel && this.activeModelTab === 'files') this.activeModelTab = 'inputs'
      this.resolveFileVersion()
    },
    async resolveFileVersion() {
      const selection = this.detailVersion
      this.historyFileVersion = null
      this.fileVersionLoading = false
      if (selection?.group !== 'VERSION' || (this.isPythonModel && !this.canReadPythonCode)) return
      const { id, _modelContentVersionId: fileId, currentVersion } = selection.snapshot
      // 治理版本号和文件版本号各自独立，覆盖发布时用不可变的文件记录 ID 定位。
      if (fileId == null) {
        if (positiveId(currentVersion)) this.historyFileVersion = currentVersion
        return
      }
      this.fileVersionLoading = true
      try {
        const { data } = await api.listVersions(id)
        if (selection !== this.detailVersion) return
        const file = data?.find(row => String(row.id) === String(fileId) && (row.modelId == null || String(row.modelId) === String(id)))
        if (positiveId(file?.version)) this.historyFileVersion = file.version
      } catch (error) {
        if (selection === this.detailVersion && !isRequestErrorNotified(error)) this.$message.error(error.message || '文件版本读取失败')
      } finally { if (selection === this.detailVersion) this.fileVersionLoading = false }
    },
    normalizeModelFields(model = this.model) {
      if (model.inputFields) {
        model.inputFields.forEach((f) => {
          f['_editing'] = false
          const sourceOperand = this.parseOperand(f.sourceOperand) || operandFromReferenceFields({ ...f, valueType: f.fieldType }, 'scriptName', 'varId', 'refType')
          if (sourceOperand && !sourceOperand.valueType) sourceOperand.valueType = f.fieldType || ''
          f['sourceOperand'] = sourceOperand
          this.loadVariableVersionApi(sourceOperand)
          f['defaultOperand'] = this.parseOperand(f.defaultOperand) || (f.defaultValue ? createLiteralOperand(f.defaultValue, f.fieldType) : null)
        })
      }
      if (model.outputFields) {
        model.outputFields.forEach((f) => {
          f['_editing'] = false
          const targetOperand = this.parseOperand(f.targetOperand) || operandFromReferenceFields({ ...f, valueType: f.fieldType }, 'scriptName', 'varId', 'refType')
          if (targetOperand && !targetOperand.valueType) targetOperand.valueType = f.fieldType || ''
          f['targetOperand'] = targetOperand
          f['transformOperand'] = this.parseOperand(f.transformOperand)
        })
      }
      if (model === this.model) this.normalizeFieldPages()
    },
    modelFingerprint(model) {
      return JSON.stringify(model, (key, value) => ['_editing', '_saving', '_origin', '_apiVersionLoading'].includes(key) ? undefined : value)
    },
    applyModelVersionDraft(draft, choice) {
      const selected = savedDetailVersion(this.detailVersion, draft, choice)
      const snapshot = parseMetadataResponse(draft.draftSnapshotJson)
      if (!snapshot || (snapshot.id != null && String(snapshot.id) !== String(this.model.id))) {
        throw new Error('未能核对保存后的模型内容')
      }
      snapshot.id = this.model.id
      this.normalizeModelFields(snapshot)
      this.detailVersion = { ...selected, snapshot, baseline: this.modelFingerprint(snapshot) }
      if (String(draft.id) === String(this.workspaceDraft?.id)) {
        this.workspaceDraft = draft
        this.workspaceModel = parseMetadataResponse(draft.draftSnapshotJson)
        this.normalizeModelFields(this.workspaceModel)
        this.markConfigurationSaved()
      }
      this.normalizeFieldPages()
    },
    async saveSelectedModel(withFiles = false, choice) {
      if (this.versionLocked || this.modelSaving || this.modelPublishing) return
      if (this.model.inputFields?.some(row => row._apiVersionLoading)) { this.$message.warning('请等待外数接口版本加载完成'); return }
      if (!withFiles && !this.versionFieldsChanged) { this.$message.info('模型字段未修改，无需保存'); return }
      if (this.versionFilesDirty && !withFiles) { this.$message.warning('请点击顶部保存，一并保存模型字段和文件'); return }
      this.modelSaving = true
      try {
        choice ||= await this.$refs.versionSelect.chooseSave()
        if (!choice) return false
        const snapshot = parseMetadataResponse(this.modelFingerprint(this.model))
        for (const row of [...(snapshot.inputFields || []), ...(snapshot.outputFields || [])]) {
          for (const key of ['sourceOperand', 'defaultOperand', 'targetOperand', 'transformOperand']) {
            if (row[key] && typeof row[key] === 'object') row[key] = JSON.stringify(row[key])
          }
        }
        const { data } = await saveDetailVersion('MODEL', this.model.id, this.detailVersion, snapshot, '修改模型版本字段', choice)
        this.applyModelVersionDraft(data, choice)
        if (!withFiles) this.$message.success('模型字段已保存到草稿')
        return true
      } catch (error) {
        if (!isRequestErrorNotified(error)) this.$message.error(error.message || '保存模型版本失败')
      } finally { this.modelSaving = false }
    },
    async runModelPreflight() {
      await this.$refs.modelPreflight?.runCheck?.()
    },
    async saveModelDraft() {
      if (this.model.inputFields?.some(row => row._apiVersionLoading)) { this.$message.warning('请等待外数接口版本加载完成'); return }
      if (this.versionLocked) return
      if (this.filesDirty) { await this.filesEditor()?.save(); return }
      if (this.detailVersion) return this.saveSelectedModel()
      if (this.modelSaving || !this.model.id || this.skipUnchangedConfiguration(this.model.id)) return
      this.modelSaving = true
      try {
        const snapshot = JSON.parse(JSON.stringify(this.model))
        ;(snapshot.inputFields || []).forEach(field => { delete field._apiVersionLoading; delete field._editing; delete field._origin; delete field._saving })
        ;(snapshot.outputFields || []).forEach(field => { delete field._editing; delete field._origin; delete field._saving })
        const response = await api.updateModel(snapshot)
        await completeResourceChange(this, response, () => this.load())
      } catch (error) {
        this.$message.error(error.message || '模型保存失败')
      } finally {
        this.modelSaving = false
      }
    },
    async publishModelDraft() {
      if (this.versionLocked || this.versionSwitchBusy || !this.model.id) return
      if (this.model.inputFields?.some(row => row._apiVersionLoading)) { this.$message.warning('请等待外数接口版本加载完成'); return }
      const changed = () => this.detailVersion ? !this.currentModelDraft || this.versionFieldsChanged
        : this.pythonConfigDirty || this.workspaceFieldsChanged
      if (changed()) {
        this.$message.warning('请先保存当前版本的修改再发布')
        return
      }
      if ((this.filesDirty || this.pythonFilesBusy) && !await this.confirmPythonFilesSaved()) return
      const shown = this.currentModelDraft
      this.modelPublishing = true
      try {
        const response = this.detailVersion ? { data: shown } : await api.publishModel(this.model.id, '提交模型发布审批', shown)
        const draft = response?.data
        if (draft?.id && draft.status === 'EDITING') {
          const selectable = canChoosePublishTarget(draft, this.detailVersion)
          const choice = selectable ? await this.$refs.versionSelect.choosePublish(draft) : {}
          if (!choice) return
          if (changed() || this.filesDirty || shown !== this.currentModelDraft || !draft.snapshotDigest) {
            throw new Error('草稿已变化，请保存后重新发布')
          }
          await submitGovernanceRequest(draft.id, choice.comment || '提交模型发布审批', draft.snapshotDigest, choice.options)
          this.$message.success('模型已提交发布审批')
          if (this.detailVersion) {
            this.detailVersion = null
            if (String(this.workspaceDraft?.id) === String(draft.id)) await this.load()
            this.normalizeFieldPages()
          } else await this.load()
        } else {
          await completeResourceChange(this, response, () => this.load())
        }
      } catch (error) {
        this.$message.error(error.message || '模型发布失败')
      } finally {
        this.modelPublishing = false
      }
    },
    async load() {
      this.variableVersionApis = {}
      const id = this.$route.params.id
      if (!id) return
      this.loading = true
      try {
        const res = await api.getModel(id)
        const draft = res.data?.id && hasPermission('model:edit', res.data) && (res.data.modelFormat !== PYTHON_PACKAGE || this.canReadPythonCode)
          ? (await getWorkspaceDraft('MODEL', res.data.id))?.data : null
        this.workspaceDraft = testableDraft(draft) ? { id: draft.id, action: draft.action, snapshotDigest: draft.snapshotDigest } : null
        this.effectiveTestVersion = draft?.action === 'CREATE' ? null : res.data?.currentVersion
        this.model = draft?.draftSnapshotJson ? parseMetadataResponse(draft.draftSnapshotJson) : res.data || {}
        // 文件和契约可以来自编辑草稿，节点状态只属于当前生产模型。
        this.productionModel = res.data?.modelFormat === PYTHON_PACKAGE && draft?.action !== 'CREATE' ? res.data : null
        this.loadPythonRuntime()
        this.normalizeModelFields()
        // 模型加载后加载变量库
        await this.loadVars()
        this.markConfigurationSaved()
      } catch (e) {
        this.$message.error(e.message || '加载模型详情失败')
      } finally {
        this.loading = false
      }
    },
    normalizeFieldPages() {
      const inputMax = Math.max(
        1,
        Math.ceil(this.inputFieldsTotal / this.fieldPageSize)
      )
      const outputMax = Math.max(
        1,
        Math.ceil(this.outputFieldsTotal / this.fieldPageSize)
      )
      if (this.inputFieldPage > inputMax) this.inputFieldPage = inputMax
      if (this.outputFieldPage > outputMax) this.outputFieldPage = outputMax
    },
    /** 加载当前项目下的所有变量，建立 id->变量 映射供关联使用 */
    async loadVars() {
      const projectId = this.model.projectId
      if (this.model.scope === 'GLOBAL') {
        // 全局模型以 scope 为准，避免历史残留 projectId 泄漏项目级资源
        await this.loadGlobalVars()
      } else if (projectId && projectId > 0) {
        // 项目级模型：加载项目变量 + 全局变量 + 常量 + 数据对象字段
        await this.loadVarsByProject(projectId)
      } else {
        // 全局模型（projectId 为 null/0）或 projectId 无效：加载全局变量 + 全局常量 + 全局数据对象字段
        await this.loadGlobalVars()
      }
    },
    async loadVarsByProject(projectId) {
      try {
        const [varsRes, constRes, treeRes, modelRes, functionRes] =
          await Promise.all([
            listVariablesByProject(projectId),
            loadPagedCatalog(listVariables, {
              projectId,
              varSource: 'CONSTANT',
              }),
            getVariableTree(projectId),
            api.listAllModelsByProject(projectId),
            listAllFunctionsByProject(projectId),
          ])
        const vars = Array.isArray(varsRes.data) ? varsRes.data : []
        const consts =
          constRes.data && Array.isArray(constRes.data.records)
            ? constRes.data.records
            : Array.isArray(constRes.data)
            ? constRes.data
            : []
        const tree = this.normalizeVariableTree(treeRes.data)
        const models = this.normalizeListResponse(modelRes)
        this.projectFunctions = this.normalizeListResponse(functionRes)
        this.buildVarOptions([...vars, ...consts], tree, models)
      } catch (e) {
        this.varMap = {}
        this.varPickerGroups.splice(
          0,
          this.varPickerGroups.length,
          ...[
            { label: '普通变量', options: [] },
            { label: '常量', options: [] },
            { label: '数据对象字段', options: [] },
            { label: '模型', options: [] },
          ]
        )
      }
    },
    async loadGlobalVars() {
      try {
        const [varsRes, constRes, treeRes, modelRes, functionRes] =
          await Promise.all([
            loadPagedCatalog(listVariables, { scope: 'GLOBAL', }),
            loadPagedCatalog(listVariables, {
              scope: 'GLOBAL',
              varSource: 'CONSTANT',
              }),
            getVariableTree(0),
            api.listAllModelsByProject(0),
            listAllFunctionsByProject(0),
          ])
        const vars =
          varsRes.data && Array.isArray(varsRes.data.records)
            ? varsRes.data.records
            : Array.isArray(varsRes.data)
            ? varsRes.data
            : []
        const consts =
          constRes.data && Array.isArray(constRes.data.records)
            ? constRes.data.records
            : Array.isArray(constRes.data)
            ? constRes.data
            : []
        const tree = this.normalizeVariableTree(treeRes.data)
        const models = this.normalizeListResponse(modelRes)
        this.projectFunctions = this.normalizeListResponse(functionRes)
        this.buildVarOptions([...vars, ...consts], tree, models)
      } catch (e) {
        this.varMap = {}
        this.varPickerGroups.splice(
          0,
          this.varPickerGroups.length,
          ...[
            { label: '普通变量', options: [] },
            { label: '常量', options: [] },
            { label: '数据对象字段', options: [] },
            { label: '模型', options: [] },
          ]
        )
      }
    },
    normalizeVariableTree(data) {
      if (Array.isArray(data)) return data
      if (data && Array.isArray(data.tree)) return data.tree
      return []
    },
    normalizeListResponse(res) {
      const data = res && res.data ? res.data : res
      if (Array.isArray(data)) return data
      if (data && Array.isArray(data.records)) return data.records
      return []
    },
    getRowVarMap(row) {
      return resolveDetailReference(this.varMap, row)
    },
    bindingDisplay(row) {
      const item = this.getRowVarMap(row)
      if (!item) {
        return {
          label: row.fieldLabel || row.scriptName || '未关联',
          code: row.scriptName || '-',
          type: row.fieldType || '-',
          source: this.refTypeLabel(row.refType),
        }
      }
      return {
        label: item.varLabelText || item.varLabel || item.varCode,
        code: item.varCodeText || item.varCode || row.scriptName || '-',
        type: this.varTypeLabel(item.varType || row.fieldType),
        source: this.refTypeLabel(item.refType || row.refType),
      }
    },
    varTypeLabel(type) {
      return (
        {
          STRING: '字符串',
          NUMBER: '数值',
          INTEGER: '整数',
          DOUBLE: '小数',
          BOOLEAN: '布尔',
          DATE: '日期',
          ENUM: '枚举',
          OBJECT: '对象',
          LIST: '列表',
          MAP: '映射',
          MODEL: '模型',
        }[type] ||
        type ||
        '-'
      )
    },
    refTypeLabel(type) {
      return (
        {
          VARIABLE: '变量',
          CONSTANT: '常量',
          DATA_OBJECT_ROOT: '数据对象',
          DATA_OBJECT: '对象字段',
          MODEL: '模型',
        }[type] ||
        type ||
        '变量'
      )
    },
    syncModelOperandReferences() {
      const options = this.varPickerOptions
      const syncField = (row, field) => {
        if (!row || !row[field]) return
        const result = syncOperandReference(row[field], options)
        if (result.changed) row[field] = result.operand
      }
      ;(this.model.inputFields || []).forEach((row) => {
        syncField(row, 'sourceOperand')
        syncField(row, 'defaultOperand')
      })
      ;(this.model.outputFields || []).forEach((row) => {
        syncField(row, 'targetOperand')
        syncField(row, 'transformOperand')
      })
    },
    buildVarOptions(vars, doTree, models = []) {
      const referenceModels = this.withCurrentModel(models)
      const state = buildDetailReferenceState(
        buildReferenceCatalog(vars, doTree, referenceModels)
      )
      this.varMap = buildDetailReferenceMap(state)
      this.varPickerGroups.splice(
        0,
        this.varPickerGroups.length,
        ...state.groups.map((group) => ({
          label: group.label,
          options: group.options,
        }))
      )
      this.syncModelOperandReferences()
    },
    withCurrentModel(models) {
      const list = Array.isArray(models) ? models.slice() : []
      if (!this.model || !this.model.modelCode) return list
      const index = list.findIndex(
        (item) =>
          (item.id != null &&
            this.model.id != null &&
            String(item.id) === String(this.model.id)) ||
          item.modelCode === this.model.modelCode
      )
      if (index < 0) {
        list.push(this.model)
      } else if (
        !Array.isArray(list[index].outputFields) ||
        !list[index].outputFields.length
      ) {
        list.splice(index, 1, {
          ...list[index],
          outputFields: this.model.outputFields || [],
          inputFields: this.model.inputFields || [],
        })
      }
      return list
    },
    modelTypeLabel,
    formatFileSize(size) {
      if (!size) return '-'
      if (size < 1024) return size + ' B'
      if (size < 1024 * 1024) return (size / 1024).toFixed(1) + ' KB'
      return (size / 1024 / 1024).toFixed(2) + ' MB'
    },

    // ========== 输入字段编辑 ==========
    editInputField(row) {
      if (this.versionLocked) return
      this.loadVariableVersionApi(row.sourceOperand)
      if (this.model.inputFields) {
        this.model.inputFields.forEach((f) => {
          if (f !== row) f['_editing'] = false
        })
      }
      row['_editing'] = true
      row['_origin'] = {
        varId: row.varId,
        refType: row.refType,
        fieldLabel: row.fieldLabel,
        scriptName: row.scriptName,
        sourceOperand: row.sourceOperand,
        defaultOperand: row.defaultOperand,
        defaultValue: row.defaultValue,
      }
    },
    async saveInputField(row, index) {
      if (row._apiVersionLoading) { this.$message.warning('请等待外数接口版本加载完成'); return }
      if (this.detailVersion) return this.saveSelectedModel()
      row['_saving'] = true
      try {
        const response = await api.updateModelInputField(
          row.id,
          {
            varId: row.varId,
            refType: row.refType,
            scriptName: row.scriptName,
            fieldLabel: row.fieldLabel,
            fieldType: row.fieldType,
            defaultValue: row.defaultValue,
            sourceOperand: row.sourceOperand
              ? JSON.stringify(row.sourceOperand)
              : null,
            defaultOperand: row.defaultOperand
              ? JSON.stringify(row.defaultOperand)
              : null,
            transformType: row.transformType,
            transformParams: row.transformParams,
            validValues: row.validValues,
          },
          this.model.id, { index, fieldName: row.fieldName }
        )
        row['_editing'] = false
        row['_saving'] = false
        await completeResourceChange(this, response, () => this.load())
      } catch (e) {
        row['_saving'] = false
        if (!isRequestErrorNotified(e)) {
          this.$message.error('保存失败: ' + (e.message || e))
        }
      }
    },
    cancelEditInput(row) {
      if (row._origin) {
        row['varId'] = row._origin.varId
        row['refType'] = row._origin.refType
        row['fieldLabel'] = row._origin.fieldLabel
        row['scriptName'] = row._origin.scriptName
        row['sourceOperand'] = row._origin.sourceOperand
        row['defaultOperand'] = row._origin.defaultOperand
        row['defaultValue'] = row._origin.defaultValue
      }
      row['_editing'] = false
    },
    inputRowClassName({ row }) {
      return row._editing ? 'editing-row' : ''
    },

    // ========== 输出字段编辑 ==========
    editOutputField(row) {
      if (this.versionLocked) return
      if (this.model.outputFields) {
        this.model.outputFields.forEach((f) => {
          if (f !== row) f['_editing'] = false
        })
      }
      row['_editing'] = true
      row['_origin'] = {
        varId: row.varId,
        refType: row.refType,
        fieldLabel: row.fieldLabel,
        scriptName: row.scriptName,
        transformOperand: this.parseOperand(row.transformOperand),
        recordResult: row.recordResult,
        targetOperand: row.targetOperand,
      }
    },
    async saveOutputField(row, index) {
      if (this.detailVersion) return this.saveSelectedModel()
      row['_saving'] = true
      try {
        const response = await api.updateModelOutputField(
          row.id,
          {
            varId: row.varId,
            refType: row.refType,
            scriptName: row.scriptName,
            fieldLabel: row.fieldLabel,
            fieldType: row.fieldType,
            targetField: row.targetField,
            recordResult: row.recordResult === true,
            targetOperand: row.targetOperand
              ? JSON.stringify(row.targetOperand)
              : null,
            transformOperand: row.transformOperand
              ? JSON.stringify(row.transformOperand)
              : null,
          },
          this.model.id, { index, fieldName: row.fieldName }
        )
        row['_editing'] = false
        row['_saving'] = false
        await completeResourceChange(this, response, () => this.load())
      } catch (e) {
        row['_saving'] = false
        if (!isRequestErrorNotified(e)) {
          this.$message.error('保存失败: ' + (e.message || e))
        }
      }
    },
    cancelEditOutput(row) {
      if (row._origin) {
        row['varId'] = row._origin.varId
        row['refType'] = row._origin.refType
        row['fieldLabel'] = row._origin.fieldLabel
        row['scriptName'] = row._origin.scriptName
        row['transformOperand'] = this.parseOperand(
          row._origin.transformOperand
        )
        row['targetOperand'] = row._origin.targetOperand
        row['recordResult'] = row._origin.recordResult
      }
      row['_editing'] = false
    },
    outputRowClassName({ row }) {
      return row._editing ? 'editing-row' : ''
    },

    // ========== 模型测试 ==========
    async loadTestDraftCatalog(requestId, modelId) {
      try {
        const { data } = await getResourceVersions('MODEL', modelId)
        if (!this.isActiveTestSetup(requestId, modelId)) return
        const owners = data?.actorNames || [data?.actor]
        const drafts = (data?.drafts || []).filter(draft => testableDraft(draft) && draft.applicant && owners.includes(draft.applicant))
        this.testDraftIds = [...new Set([...this.testDraftIds, ...drafts.map(draft => String(draft.id))])]
      } catch {
        if (this.isActiveTestSetup(requestId, modelId)) this.testDraftCatalogError = '草稿目录加载失败，请重新打开测试以刷新目录。'
      }
    },
    async openTestDialog(selectedVersion) {
      if (this.loading || !this.model.id) return
      if (this.versionFieldsChanged) { this.$message.info('请先保存当前版本的字段修改，再测试'); return }
      if ((this.filesDirty || this.pythonFilesBusy) && !await this.confirmPythonFilesSaved()) return
      const requestId = ++this.testSetupRequestId
      const modelId = this.model.id
      const defaultTarget = this.currentModelDraft ? 'd:' + this.currentModelDraft.id : this.detailVersion ? this.historyFileVersion : this.effectiveTestVersion
      let version = defaultTarget
      if (selectedVersion === 'current') version = this.effectiveTestVersion
      else if (typeof selectedVersion === 'number' || typeof selectedVersion === 'string') version = selectedVersion
      const draftId = /^d:([1-9]\d*)$/.exec(String(version))?.[1]
      this.testVersion = version
      this.testVersionContext = null
      this.testExecutionRequestId++
      this.testSaveRequestId++
      this.testVisible = true
      this.testReady = false
      this.testLoadStatus = 'LOADING'
      this.testLoadError = ''
      this.testLoadWarnings = []
      this.testDraftCatalogError = ''
      this.testDraftIds = [...new Set([this.currentModelDraft?.id, draftId].filter(positiveId).map(String))]
      this.testVersionOptions = this.currentModelDraft?.action === 'CREATE' ? []
        : [this.effectiveTestVersion].filter(positiveId).map(value => ({ version: value }))
      this.testParamSource = 'DEFAULTS'
      this.testFields = []
      this.testParams = {}
      this.testJsonStr = '{}'
      this.testResult = null
      this.testExecuting = false
      this.testSaving = false
      this.testMode = 'manual'
      this.pythonInputError = ''
      this.jsonEdited = false
      this.jsonError = ''
      this.testDialogKey++

      try {
        const warnings = []
        if (this.canTestModelDraft) this.loadTestDraftCatalog(requestId, modelId)
        else if (draftId) throw new Error('当前账户没有测试此模型草稿的权限')
        api.listVersions(modelId).then((response) => {
          if (!this.isActiveTestSetup(requestId, modelId)) return
          const versions = response.data || []
          if (Array.isArray(versions) && versions.length) this.testVersionOptions = versions
        }).catch(() => {
          // 版本目录加载失败不改变用户已经选定的版本；执行上下文仍必须独立验证成功。
        })
        if (!draftId && !positiveId(version)) throw new Error('请选择可测试的模型草稿或已发布版本')
        const response = draftId ? await api.getModelDraftTestContext(modelId, draftId)
          : await api.getModelVersionTestContext(modelId, version)
        if (!this.isActiveTestSetup(requestId, modelId)) return
        const context = response.data
        const sameTarget = draftId
          ? String(context?.draftId) === draftId && context.snapshotDigest && context.executionSource === 'DRAFT'
          : context?.draftId == null && String(context?.version) === String(version) && positiveId(context?.currentVersion)
            && String(context?.model?.currentVersion) === String(version)
        if (!sameTarget || String(context.modelId) !== String(modelId)
          || !context.configurationDigest || !context.modelDigest || !context.model
          || String(context.model.id) !== String(modelId)
          || !Array.isArray(context.schema?.inputs) || !Array.isArray(context.schema?.outputs)) {
          throw new Error('模型版本执行快照不完整或与选定版本不一致')
        }
        const freshModel = context.model
        const schema = normalizeTestSchema({ data: context.schema })
        if (schema.sampleParamsJson) schema.sampleParams = parseExactJson(schema.sampleParamsJson)
        const testFields = schemaFieldsToTestFields(schema.inputs)
        this.testVersionContext = context

        let configParams = null
        let configParamSource = 'CONFIG_SAMPLE'
        try {
          const rawConfig = freshModel.modelConfig
          const config = freshModel.modelFormat === PYTHON_PACKAGE && typeof rawConfig === 'string' ? parseExactJson(rawConfig) :
            typeof rawConfig === 'string'
              ? JSON.parse(rawConfig)
              : rawConfig || {}
          if (!config || typeof config !== 'object' || Array.isArray(config)) {
            throw new Error('模型配置不是 JSON 对象')
          }
          if (
            config.testParams !== null &&
            config.testParams !== undefined &&
            config.testParams !== ''
          ) {
            const parsed =
              typeof config.testParams === 'string'
                ? parseExactJson(config.testParams)
                : config.testParams
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
              throw new Error('参数内容不是 JSON 对象')
            }
            configParams = parsed
            if (['SAVED', 'UPLOAD_SAMPLE'].includes(config.testParamsSource)) {
              configParamSource = config.testParamsSource
            }
          }
        } catch (error) {
          warnings.push(
            '模型配置样例解析失败，当前改用 Schema 样例或字段默认值：' +
              this.testRequestErrorMessage(error, '样例格式错误')
          )
        }
        if (!this.isActiveTestSetup(requestId, modelId)) return

        let initObj = {}
        let paramSource = 'DEFAULTS'
        if (configParams !== null) {
          initObj = configParams
          paramSource = configParamSource
        } else if (
          schema.sampleParams &&
          Object.keys(schema.sampleParams).length
        ) {
          initObj = schema.sampleParams
          paramSource = 'SCHEMA_SAMPLE'
        }

        const testParams = flattenSchemaSample(testFields, initObj)
        const jsonObj = freshModel.modelFormat === PYTHON_PACKAGE || Object.keys(initObj).length ? initObj : buildNestedSchemaParams(testFields, testParams)
        Object.keys(testParams).forEach(key => { testParams[key] = this.testFormValue(testParams[key]) })
        if (!this.isActiveTestSetup(requestId, modelId)) return

        this.testFields = testFields
        this.testParams = testParams
        this.testInputBaseJson = stringifyExactJson(jsonObj)
        this.testJsonStr = stringifyExactJson(jsonObj, 2)
        this.testJsonSkeleton = JSON.stringify({}, null, 2)
        this.testParamSource = paramSource
        this.testLoadWarnings = warnings
        this.testLoadStatus = warnings.length ? 'DEGRADED' : 'READY'
        this.testReady = true
      } catch (error) {
        if (!this.isActiveTestSetup(requestId, modelId)) return
        this.testVersionContext = null
        this.testLoadStatus = 'ERROR'
        this.testLoadError = this.testRequestErrorMessage(
          error,
          '模型测试配置加载失败'
        )
        this.testReady = false
      }
    },
    modelTestVersionLabel(version) {
      const current = this.testVersionContext?.currentVersion ?? this.effectiveTestVersion
      const entry = this.testVersionOptions.find(item => String(item.version) === String(version)) || { version }
      return `${versionDisplayLabel(entry)}${current == null ? '' : String(version) === String(current) ? ' · 载入时现行版本' : ' · 历史配置'}`
    },
    closeTestDialog() {
      this.testVisible = false
      this.testVersionContext = null
      this.testSetupRequestId++
      this.testExecutionRequestId++
      this.testSaveRequestId++
      this.testReady = false
      this.testLoadStatus = 'IDLE'
      this.testLoadError = ''
      this.testLoadWarnings = []
      this.testFields = []
      this.testParams = {}
      this.testExecuting = false
      this.testSaving = false
      this.testResult = null
      this.testJsonStr = '{}'; this.testInputBaseJson = '{}'; this.testJsonSkeleton = '{}'; this.pythonInputError = ''
    },
    isActiveTestSetup(requestId, modelId) {
      return (
        requestId === this.testSetupRequestId &&
        this.testVisible &&
        String(modelId) === String(this.model.id)
      )
    },
    testRequestErrorMessage(error, fallback) {
      const responseMessage = error?.response?.data?.detail || error?.response?.data?.message
      const message = responseMessage || (error && error.message)
      return message && String(message).trim() ? String(message) : fallback
    },
    applyModelCase(value) {
      this.testExecutionRequestId++
      this.testExecuting = false
      this.testResult = null
      this.testMode = 'json'
      this.testJsonStr = value
      this.pythonInputError = ''
      this.testParamSource = 'FIXED_CASE'
      this.syncJsonToParams()
    },
    /**
     * 切换到 JSON 编辑模式：同步 testParams → testJsonStr
     */
    switchToJsonMode() {
      if (this.testMode === 'json') return
      if (this.testModel.modelFormat === PYTHON_PACKAGE) {
        if (this.pythonInputError) { this.$message.warning(this.pythonInputError); return }
        this.testMode = 'json'; return
      }
      this.syncParamsToJson()
      if (this.jsonError) { this.$message.warning(this.jsonError); return }
      this.testMode = 'json'
    },
    /**
     * 切换到表单填写模式：同步 testJsonStr → testParams
     * JSON 校验失败时保留编辑内容，避免切换后使用上一次的表单值。
     */
    switchToManualMode() {
      if (this.testMode === 'manual') return
      if (this.testModel.modelFormat === PYTHON_PACKAGE) {
        try { this.readModelTestParams(); this.testMode = 'manual' } catch (error) { this.$message.warning(error.message) }
        return
      }
      this.syncJsonToParams()
      if (this.jsonError) { this.$message.warning(this.jsonError); return }
      this.testMode = 'manual'
    },
    testNumericText(value) {
      return isExactNumber(value) ? exactNumberText(value) : value == null ? '' : String(value)
    },
    testFormValue(value) {
      if (!isExactNumber(value)) return value
      const text = exactNumberText(value)
      const number = Number(text)
      return String(number) === text && (Number.isSafeInteger(number) || !Number.isInteger(number)) ? number : value
    },
    testStructuredText(value) {
      return typeof value === 'string' ? value : stringifyExactJson(value ?? null)
    },
    buildModelTestParams() {
      const values = parseExactJson(this.testInputBaseJson || '{}')
      for (const field of this.testFields) {
        const path = field.fieldName
        let value = this.testParams[path]
        if (value === undefined) continue
        if (['NUMBER', 'DOUBLE', 'INTEGER', 'LONG', 'DECIMAL', 'FLOAT', 'PROBABILITY'].includes(field.fieldType) && value !== null && value !== '') {
          value = createExactNumber(this.testNumericText(value))
        }
        if (['ARRAY', 'LIST', 'VECTOR', 'OBJECT', 'MAP'].includes(field.fieldType) && value !== null) {
          if (typeof value === 'string') value = parseExactJson(value)
          const expectsArray = ['ARRAY', 'LIST', 'VECTOR'].includes(field.fieldType)
          if (value !== null && (expectsArray ? !Array.isArray(value) : typeof value !== 'object' || Array.isArray(value) || isExactNumber(value))) {
            throw new Error(`参数 ${path} 必须是 JSON ${expectsArray ? '数组' : '对象'}`)
          }
        }
        const parts = Object.hasOwn(values, path) ? [path] : path.split('.')
        let target = values
        for (const key of parts.slice(0, -1)) {
          if (!Object.hasOwn(target, key)) Object.defineProperty(target, key, { value: Object.create(null), enumerable: true, configurable: true, writable: true })
          if (!target[key] || typeof target[key] !== 'object' || Array.isArray(target[key]) || isExactNumber(target[key])) {
            throw new Error(`参数 ${path} 的父字段不是对象，请在 JSON 中核对`)
          }
          target = target[key]
        }
        Object.defineProperty(target, parts.at(-1), { value, enumerable: true, configurable: true, writable: true })
      }
      return values
    },
    syncParamsToJson() {
      try {
        this.testJsonStr = stringifyExactJson(this.buildModelTestParams(), 2)
        this.jsonEdited = false
        this.jsonError = ''
      } catch (error) { this.jsonError = error.message }
    },
    buildJsonStr() {
      return stringifyExactJson(this.buildModelTestParams(), 2)
    },
    onJsonInput() {
      this.jsonEdited = true
      this.jsonError = ''
      try {
        parseExactJson(this.testJsonStr)
      } catch (e) {
        this.jsonError = 'JSON 格式错误: ' + e.message
      }
    },
    /**
     * 按新输入覆盖表单，保留未登记字段作为后续编辑的基础。
     */
    syncJsonToParams() {
      try {
        const obj = parseExactJson(this.testJsonStr)
        if (!obj || typeof obj !== 'object' || Array.isArray(obj) || isExactNumber(obj)) throw new Error('模型参数必须是 JSON 对象')
        this.testInputBaseJson = this.testJsonStr
        this.testFields.forEach((field) => {
          const value = Object.hasOwn(obj, field.fieldName) ? obj[field.fieldName] : readParamPath(obj, field.fieldName)
          this.testParams[field.fieldName] = this.testFormValue(value)
        })
        this.jsonError = ''
      } catch (e) {
        this.jsonError = 'JSON 格式错误: ' + e.message
      }
    },
    readModelTestParams() {
      const python = this.testModel.modelFormat === PYTHON_PACKAGE
      if (python && this.testMode === 'manual' && this.pythonInputError) throw new Error(this.pythonInputError)
      const params = python || this.testMode === 'json' ? parseExactJson(this.testJsonStr) : this.buildModelTestParams()
      if (!params || typeof params !== 'object' || Array.isArray(params) || isExactNumber(params)) throw new Error('模型参数必须是 JSON 对象')
      return params
    },
    async doTest() {
      const requestId = ++this.testExecutionRequestId
      const modelId = this.model.id
      const context = this.testVersionContext
      if (!this.testReady || !context) return
      this.testResult = null
      if (!supportsModelExecution(context.model.modelFormat)) {
        this.testResult = {
          success: false,
          error: '当前模型格式不支持在线执行',
        }
        return
      }
      let params
      try { params = this.readModelTestParams() }
      catch (error) { this.$message.error('测试参数无效: ' + error.message); return }
      this.testExecuting = true
      try {
        const paramsJson = stringifyExactJson(params)
        this.testedParamsJson = paramsJson
        const res = context.draftId == null
          ? await api.executeModel(modelId, paramsJson, this.modelRequestTimeoutMs, context.version)
          : await api.executeModelDraft(modelId, context.draftId, context.configurationDigest, paramsJson, this.modelRequestTimeoutMs)
        if (!this.isActiveTestExecution(requestId, modelId)) return
        const sameTarget = context.draftId == null
          ? res.data?.draftId == null && String(res.data?.version) === String(context.version)
          : String(res.data?.draftId) === String(context.draftId) && String(res.data?.modelId) === String(modelId)
            && res.data?.executionSource === context.executionSource && res.data?.snapshotDigest === context.snapshotDigest
        if (!sameTarget
          || res.data?.configurationDigest !== context.configurationDigest || res.data?.modelDigest !== context.modelDigest) {
          throw new Error('执行结果与选定模型版本不一致，请重新载入后测试')
        }
        this.testResult = normalizeTestResult(res)
        if (this.testResult.success && !this.testResultOutdated) {
          this.testJsonStr = stringifyExactJson(params, 2)
          this.jsonEdited = true
        }
      } catch (e) {
        if (!this.isActiveTestExecution(requestId, modelId)) return
        this.testResult = {
          success: false,
          error: this.testRequestErrorMessage(e, '测试执行失败'),
        }
      } finally {
        if (this.isActiveTestExecution(requestId, modelId)) {
          this.testExecuting = false
        }
      }
    },
    isActiveTestExecution(requestId, modelId) {
      return (
        requestId === this.testExecutionRequestId &&
        String(modelId) === String(this.model.id)
      )
    },
    async handleSaveParams() {
      if (this.testSaving || !this.testReady || !this.testVersionContext) return
      if (this.isHistoricalModelTest || (this.detailVersion && !this.testVersionContext.draftId)) {
        this.$message.error('历史版本的测试参数不能覆盖当前模型配置')
        return
      }
      const requestId = ++this.testSaveRequestId
      const modelId = this.model.id
      let params
      try { params = this.readModelTestParams() }
      catch (error) { this.$message.error('测试参数无效: ' + error.message); return }
      this.testSaving = true
      try {
        const context = this.testVersionContext
        const paramsJson = stringifyExactJson(params)
        const response = context.draftId == null
          ? await api.saveTestParams(modelId, paramsJson, context.version)
          : await api.saveModelDraftTestParams(modelId, context.draftId, context.snapshotDigest, paramsJson)
        if (!this.isActiveTestSave(requestId, modelId)) return
        if (this.detailVersion) {
          if (String(context.draftId) === String(this.currentModelDraft?.id)) this.applyModelVersionDraft(response.data)
          await completeResourceChange(this, response)
        } else await completeResourceChange(this, response, () => this.load())
        if (context.draftId != null && this.isActiveTestSave(requestId, modelId)) {
          await this.openTestDialog('d:' + context.draftId)
        }
      } catch (e) {
        if (this.isActiveTestSave(requestId, modelId)) {
          this.$message.error('保存失败: ' + (e.message || e))
        }
      } finally {
        if (requestId === this.testSaveRequestId) {
          this.testSaving = false
        }
      }
    },
    isActiveTestSave(requestId, modelId) {
      return (
        requestId === this.testSaveRequestId &&
        this.testVisible &&
        String(modelId) === String(this.model.id)
      )
    },
    /**
     * 清空参数：数字字段重置为 0，布尔重置为 false，字符串重置为空
     */
    handleClearParams() {
      this.$refs.resourceCases?.clearSelection()
      this.testParamSource = 'DEFAULTS'
      this.testInputBaseJson = '{}'
      if (this.testModel.modelFormat === PYTHON_PACKAGE) {
        this.testJsonStr = '{}'; this.pythonInputError = ''; this.jsonError = ''; this.jsonEdited = true; this.testResult = null; this.testDialogKey++; return
      }
      this.testParams = {}
      this.testFields.forEach((f) => {
        if (f.fieldType === 'BOOLEAN') this.testParams[f.fieldName] = false
        else if (['ARRAY', 'LIST', 'VECTOR', 'OBJECT', 'MAP'].includes(f.fieldType)) this.testParams[f.fieldName] = null
        else if (
          ['NUMBER', 'DOUBLE', 'INTEGER', 'LONG', 'DECIMAL', 'FLOAT', 'PROBABILITY'].includes(f.fieldType)
        )
          this.testParams[f.fieldName] = 0
        else this.testParams[f.fieldName] = ''
      })
      const jsonObj = buildNestedSchemaParams(this.testFields, this.testParams)
      this.testJsonStr = JSON.stringify(jsonObj, null, 2)
      this.jsonEdited = false
      this.testResult = null
      this.jsonError = ''
    },
    formatResult(outputs) {
      return formatTestOutput(outputs)
    },
  },
}
</script>

<style scoped>
.model-field-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 12px;
}
.model-field-toolbar .uiue-action-group { flex-wrap: wrap; }
.script-name-text {
  font-family: 'Courier New', monospace;
  font-size: 13px;
  color: var(--el-color-primary);
}
.binding-display {
  min-width: 0;
}
.binding-name {
  color: var(--tianshu-text-primary);
  font-weight: 600;
  font-size: 13px;
  line-height: 1.4;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.binding-meta {
  color: var(--tianshu-text-tertiary);
  font-family: Menlo, Monaco, Consolas, monospace;
  font-size: 11px;
  line-height: 1.4;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.script-unbound {
  color: var(--tianshu-text-tertiary);
  font-style: italic;
}
.default-value-info {
  margin-left: 4px;
  color: var(--tianshu-text-disabled);
  cursor: help;
}
.default-value-editor {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}
.default-value-editor .operand-picker {
  width: 100%;
}
.transform-editor {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.transform-param-row {
  display: grid;
  grid-template-columns: 88px minmax(0, 1fr);
  align-items: center;
  gap: 6px;
}
.transform-param-label {
  overflow: hidden;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.transform-formula {
  display: block;
  white-space: normal;
}
.transform-editor + .transform-formula {
  margin-top: 6px;
}
.var-picker-cell {
  display: flex;
  align-items: center;
  gap: 4px;
  width: 100%;
}
.var-picker-cell :deep(.var-picker-wrap) {
  flex: 1;
  min-width: 0;
}
.custom-var-input {
  flex: 1;
  min-width: 0;
}
.var-switch-btn {
  padding: 4px 6px;
  color: var(--tianshu-text-tertiary);
  flex-shrink: 0;
}
.var-switch-btn:hover {
  color: var(--el-color-primary);
}
.version-compare-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}
.model-detail-actions {
  flex-wrap: wrap;
}
.model-version-select {
  width: 180px;
}
.version-compare-toolbar .el-select {
  width: 150px;
}
.model-test-version-toolbar {
  flex-wrap: wrap;
}
.model-test-version-toolbar .el-select {
  width: 320px;
  max-width: 100%;
  flex-shrink: 0;
}
:deep(.editing-row),
:deep(.el-table .editing-row td) {
  background-color: var(--tianshu-success-bg);
}
.test-form-wrapper {
  max-height: 420px;
  overflow-y: auto;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  padding: 4px 0;
}
.test-load-state {
  min-height: 180px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  color: var(--tianshu-text-secondary);
  text-align: center;
}
.test-load-state strong {
  color: var(--tianshu-text-primary);
  font-size: 15px;
}
.test-load-state span {
  max-width: 560px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
.test-load-state.is-error strong,
.test-load-state.is-error span {
  color: var(--tianshu-danger-text);
}
.test-readiness {
  padding: 10px 12px;
  margin-bottom: 12px;
  border: 1px solid var(--tianshu-success-border);
  border-radius: 4px;
  background: var(--tianshu-success-bg);
}
.test-readiness.is-degraded {
  border-color: var(--tianshu-warning-border);
  background: var(--tianshu-warning-bg);
}
.test-readiness-main {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.test-readiness-main > div {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.test-readiness-main strong {
  color: var(--tianshu-success-text);
  font-size: 13px;
}
.test-readiness.is-degraded .test-readiness-main strong {
  color: var(--tianshu-warning-text);
}
.test-readiness-main span,
.test-load-warnings {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.5;
}
.test-load-warnings {
  padding-left: 18px;
  margin: 8px 0 0;
  color: var(--tianshu-warning-text);
}
.test-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.test-execution-state {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 10px 12px;
  margin-top: 12px;
  border: 1px solid var(--tianshu-info-border);
  border-radius: 4px;
  background: var(--tianshu-info-bg);
  color: var(--tianshu-info-text);
}
.test-execution-state span {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
:deep(.model-test-dialog .el-dialog__body) {
  max-height: calc(100vh - 150px);
  overflow-y: auto;
}
.test-form-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0;
  padding: 8px;
}
.test-field-cell {
  min-width: 0;
  padding: 8px 12px;
  border-radius: 4px;
  transition: background-color 0.15s;
}
.test-field-cell:hover {
  background-color: var(--tianshu-bg-muted);
}
.test-field-cell:has(.code-input) { grid-column: 1 / -1; }
.test-field-label {
  font-size: 13px;
  color: var(--tianshu-text-primary);
  font-weight: 500;
  margin-bottom: 6px;
  line-height: 1.3;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.test-field-hint {
  font-size: 11px;
  color: var(--tianshu-text-tertiary);
  margin-top: 4px;
  font-family: 'Courier New', monospace;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.model-digest {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  overflow-wrap: anywhere;
}
@container workspace-dialog (max-width: 760px) {
  .test-form-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@container workspace-dialog (max-width: 520px) {
  .test-form-grid { grid-template-columns: minmax(0, 1fr); padding: 0; }
  .test-field-cell { padding-inline: 0; }
}
</style>
