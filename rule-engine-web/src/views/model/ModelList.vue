<template>
  <div class="uiue-list-page management-list-page">
    <!-- 提示信息 -->
    <page-help tabs>
      <dismissible-guidance guide-id="model.intro" label="模型管理提示">
        支持导入 PMML、ONNX 和 Python 模型包。上传后可在详情页配置输入输出并执行测试。
      </dismissible-guidance>
    </page-help>

    <el-tabs class="management-table-region" v-model="activeTab">
      <el-tab-pane class="management-table-region" label="模型管理" name="list">
        <!-- 筛选条件 -->
        <div class="uiue-search-container uiue-filter-toolbar">
          <el-form :inline="true" size="small" @keyup.enter="handleQuery">
            <el-form-item label="作用范围">
              <el-select
                v-model="qp.scope"
                clearable
                filterable
                placeholder="全部"
                style="width: 100px"
                @change="handleQuery"
              >
                <el-option label="全局" value="GLOBAL" />
                <el-option label="项目" value="PROJECT" />
              </el-select>
            </el-form-item>
            <el-form-item label="项目编码">
              <project-filter-select
                v-model:value="qp.projectCode"
                field="projectCode"
                placeholder="输入筛选"
                style="width: 140px"
              />
            </el-form-item>
            <el-form-item label="项目名称">
              <project-filter-select
                v-model:value="qp.projectName"
                field="projectName"
                placeholder="输入筛选"
                style="width: 140px"
              />
            </el-form-item>
            <el-form-item label="模型大类">
              <el-select
                v-model="qp.modelType"
                clearable
                filterable
                placeholder="全部"
                style="width: 150px"
                @change="handleQuery"
              >
                <el-option label="LR（逻辑回归）" value="LR" />
                <el-option label="XGBoost" value="XGBOOST" />
                <el-option label="LightGBM" value="LIGHTGBM" />
                <el-option label="CatBoost" value="CATBOOST" />
                <el-option label="RandomForest" value="RANDOM_FOREST" />
                <el-option label="NeuralNet（神经网络）" value="NEURAL_NET" />
                <el-option label="SVM" value="SVM" />
                <el-option label="回归" value="REGRESSION" />
                <el-option label="决策树" value="TREE" />
                <el-option label="集成模型" value="MINING" />
                <el-option label="广义线性模型" value="GLM" />
                <el-option label="朴素贝叶斯" value="NAIVE_BAYES" />
                <el-option label="通用模型" value="ML" />
                <el-option label="Python 模型" value="PYTHON" />
              </el-select>
            </el-form-item>
            <el-form-item label="模型格式">
              <el-select
                v-model="qp.modelFormat"
                clearable
                filterable
                placeholder="全部"
                style="width: 150px"
                @change="handleQuery"
              >
                <el-option label="PMML" value="PMML" />
                <el-option label="ONNX" value="ONNX" />
                <el-option label="Python 模型包" value="PYTHON_PACKAGE" />
              </el-select>
            </el-form-item>
            <el-form-item label="模型编码">
              <remote-filter-select
                v-model:value="qp.modelCode"
                :fetch-options="fetchModelCodeOptions"
                option-label-key="modelCode"
                option-value-key="modelCode"
                allow-free-input
                aria-label="模型编码"
                placeholder="输入筛选"
                style="width: 140px"
              />
            </el-form-item>
            <el-form-item label="模型名称">
              <remote-filter-select
                v-model:value="qp.modelName"
                :fetch-options="fetchModelNameOptions"
                option-label-key="modelName"
                option-value-key="modelName"
                allow-free-input
                aria-label="模型名称"
                placeholder="输入筛选"
                style="width: 140px"
              />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" @click="handleQuery">查询</el-button>
              <el-button @click="resetQuery">重置</el-button>
            </el-form-item>
          </el-form>
          <div class="uiue-btn-bar">
            <div class="btn-right">
          <table-column-settings v-model="tableColumnOrders.modelColumns" :columns="modelColumns" storage-key="tianshu:table-columns:model-list" />
              <governance-workspace-toolbar resource-type="MODEL" />
              <el-button
                v-permission="{ allOf: ['model:create', 'model:upload'] }"
                size="small"
                type="primary"
                :icon="ElIconUpload2"
                @click="handleUpload"
                >上传模型</el-button
              >
            </div>
          </div>
        </div>

        <!-- 模型列表 -->
        <el-table class="management-table" show-overflow-tooltip
          :data="models"
          border
          size="small"
          :aria-busy="loading"
          style="width: 100%"
        >
          <template v-slot:empty>
            <div class="tab-empty">暂无模型，点击「上传模型」添加</div>
          </template>
          <template v-for="columnKey in (tableColumnOrders.modelColumns || modelColumns.map(column => column.key))" :key="columnKey">
          <el-table-column v-if="columnKey === 'scope'" label="作用范围" width="90" align="center">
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
          <el-table-column v-if="columnKey === 'projectName'"
            label="项目名称"
            min-width="120"
            show-overflow-tooltip
          >
            <template v-slot="{ row }">{{ modelProjectName(row) }}</template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'modelCode'"
            prop="modelCode"
            label="模型编码"
            min-width="140"
            show-overflow-tooltip
          />
          <el-table-column v-if="columnKey === 'modelName'"
            prop="modelName"
            label="模型名称"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column v-if="columnKey === 'modelType'" label="模型大类" min-width="170" align="center">
            <template v-slot="{ row }"
              ><el-tag size="small">{{
                modelTypeLabel(row.modelType, row.modelFormat)
              }}</el-tag></template
            >
          </el-table-column>
          <el-table-column v-if="columnKey === 'modelFormat'" label="模型格式" min-width="120" align="center">
            <template v-slot="{ row }">
              <el-tag size="small" type="info">{{ modelFormatLabel(row.modelFormat) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'provider'" label="配置设备" min-width="148" align="center">
            <template v-slot="{ row }">
              <el-tag
                v-if="row.modelFormat === 'ONNX'"
                :type="
                  modelExecutionProvider(row) === 'CUDA' ? 'success' : 'info'
                "
                size="small"
              >
                {{ modelExecutionProvider(row) }}
              </el-tag>
              <el-tooltip v-else-if="pythonRows[row.id]" :content="pythonRows[row.id].environment.title"
                :disabled="!pythonRows[row.id].environment.title" placement="top">
                <span class="python-environment">{{ pythonRows[row.id].environment.label }}</span>
              </el-tooltip>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'runtime'"
            label="实际运行状态"
            min-width="140"
            align="center"
          >
            <template v-slot="{ row }">
              <el-tooltip
                v-if="row.modelFormat === 'ONNX'"
                :content="modelRuntimeStateReason(row)"
                placement="top"
              >
                <el-tag :type="modelRuntimeStateType(row)" size="small">
                  {{ modelRuntimeStateLabel(row) }}
                </el-tag>
              </el-tooltip>
              <el-tag v-else-if="pythonRows[row.id]" :type="pythonRows[row.id].status.type" size="small">
                {{ pythonRows[row.id].status.label }}
              </el-tag>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'preload'" label="启动预加载" min-width="90" align="center">
            <template v-slot="{ row }">{{
              ['ONNX', 'PYTHON_PACKAGE'].includes(row.modelFormat) && row.preloadOnStartup === 1
                ? '是'
                : '否'
            }}</template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'timeout'" label="执行超时" min-width="90" align="center">
            <template v-slot="{ row }"
              >{{ row.executionTimeoutMs || 120000 }} ms</template
            >
          </el-table-column>
          <el-table-column v-if="columnKey === 'fieldCount'" label="字段数" min-width="80" align="center">
            <template #default="{ row }"><model-field-count :model="row" /></template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'currentVersion'"
            prop="currentVersion"
            label="设计版本"
            min-width="70"
            align="center"
          />
          <el-table-column v-if="columnKey === 'publishedVersion'"
            prop="publishedVersion"
            label="发布版本"
            min-width="70"
            align="center"
          >
            <template v-slot="{ row }">{{
              row.publishedVersion || '-'
            }}</template>
          </el-table-column>
          <el-table-column v-if="columnKey === 'status'"
            prop="status"
            label="状态"
            min-width="160"
            align="center"
          >
            <template v-slot="{ row }"
              ><governance-resource-status resource-type="MODEL" :resource-id="row.id" :status="row.status"><el-tag
                :type="row.status === 1 ? 'success' : 'info'"
                size="small"
                >{{ row.status === 1 ? '启用' : '停用' }}</el-tag
              ></governance-resource-status></template
            >
          </el-table-column>
          </template>
          <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情', '编辑', '版本', '发布', '转为全局', '删除'])" align="center" fixed="right">
            <template v-slot="{ row }">
              <route-button
                link
                data-action="detail"
                size="small"
                type="primary"
                :to="'/model/' + row.id"
                >详情</route-button
              >
              <el-button v-permission="{ code: 'model:edit', projectId: row.projectId, scope: row.scope }"
                link
                data-action="edit"
                size="small"
                type="warning"
                @click="editWorkspace('MODEL', row, handleEdit)"
                >编辑</el-button
              >
              <governance-publish-action resource-type="MODEL" :resource-id="row.id" />
              <el-button v-permission="{ code: 'model:edit', projectId: row.projectId, scope: row.scope }"
                v-if="row.scope === 'PROJECT'"
                link
                data-action="global"
                size="small"
                type="success"
                @click="handleToGlobal(row)"
                >转为全局</el-button
              >
              <el-button v-permission="{ code: 'model:delete', projectId: row.projectId, scope: row.scope }"
                link
                data-action="delete"
                size="small"
                type="danger"
                class="btn-delete"
                @click="handleDelete(row)"
                >删除</el-button
              >
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          style="margin-top: 12px; text-align: right"
          :current-page="qp.pageNum"
          :page-size="qp.pageSize"
          :total="total"
          layout="total,sizes,prev,pager,next"
          :page-sizes="[10, 20, 30, 50, 100]"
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
      </el-tab-pane>
      <el-tab-pane class="management-table-region" label="模型执行日志" name="logs" lazy>
        <module-call-log class="management-table-region" module-type="MODEL" title="模型执行日志" />
      </el-tab-pane>
      <el-tab-pane class="management-table-region" label="Python 环境" name="python-environments" lazy>
        <python-environment-list ref="pythonEnvironments" :projects="projects" :context-project-id="contextProjectId" :active="activeTab === 'python-environments'"
          @approval="id => $router.push('/approval/' + id)" />
      </el-tab-pane>
    </el-tabs>

    <!-- 上传模型对话框 -->
    <el-dialog
      title="上传模型"
      v-model="uploadVisible"
      width="700px"
      :close-on-click-modal="false"
      :close-on-press-escape="!uploading"
      :show-close="!uploading"
      :before-close="done => closeConfigurationDialog('uploadVisible', done)"
    >
      <el-form
        ref="uploadForm"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="uploadForm"
        :disabled="uploading"
        :rules="uploadRules"
        label-width="120px"
        size="small"
      >
        <el-form-item label="作用范围">
          <el-radio-group v-model="uploadForm.scope">
            <el-radio value="PROJECT">项目级</el-radio>
            <el-radio value="GLOBAL">全局</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item
          v-if="uploadForm.scope === 'PROJECT'"
          label="所属项目"
          prop="projectId"
        >
          <project-resource-select
            v-model="uploadForm.projectId"
            style="width: 100%"
            filterable
            clearable
            placeholder="请选择项目"
           :projects="projects" />
        </el-form-item>
        <el-form-item label="模型编码" prop="modelCode">
          <el-input
            v-model="uploadForm.modelCode"
            placeholder="英文编码，如 credit_score_model"
          />
        </el-form-item>
        <el-form-item label="模型名称" prop="modelName">
          <el-input
            v-model="uploadForm.modelName"
            placeholder="中文名称，如 信用评分模型"
          />
        </el-form-item>
        <el-form-item v-if="isPythonFile" label="模型大类">{{ modelTypeLabel('PYTHON') }}</el-form-item>
        <el-form-item v-else label="模型大类（可选）" prop="modelType">
          <el-select v-model="uploadForm.modelType" clearable placeholder="自动识别，可留空" style="width: 100%">
            <el-option label="LR（逻辑回归）" value="LR" />
            <el-option label="XGBoost" value="XGBOOST" />
            <el-option label="LightGBM" value="LIGHTGBM" />
            <el-option label="CatBoost" value="CATBOOST" />
            <el-option label="RandomForest" value="RANDOM_FOREST" />
            <el-option label="NeuralNet（神经网络）" value="NEURAL_NET" />
            <el-option label="SVM" value="SVM" />
          </el-select>
          <div class="runtime-hint">仅用于分类与筛选。PMML 按文件识别；无法确定算法时标为通用模型，不影响推理。</div>
        </el-form-item>
        <el-form-item label="模型文件" prop="file">
          <div class="model-file-field">
            <el-radio-group v-model="fileSource" aria-label="模型文件来源">
              <el-radio value="LOCAL">本地上传</el-radio>
              <el-radio v-permission="{ code: 'builtin-sftp:download', scope: 'GLOBAL' }" value="SFTP">内置 SFTP</el-radio>
            </el-radio-group>
            <template v-if="fileSource === 'SFTP'">
              <el-input
                v-model.trim="sftpPath"
                aria-label="SFTP 文件路径"
                placeholder="例如 models/score.pmml"
                :prefix-icon="FolderOpened"
                clearable
              >
                <template #append><el-button @click="$refs.sftpDialog.open()">浏览文件</el-button></template>
              </el-input>
              <sftp-dialog ref="sftpDialog" :accept="supportedModelAccept" @select="sftpPath = $event" />
              <p class="model-file-hint">填写个人上传目录中的相对路径。支持 {{ supportedModelFormats }}。</p>
            </template>
            <template v-else>
              <el-upload
                ref="upload"
                class="model-file-upload"
                drag
                action="#"
                :auto-upload="false"
                :accept="supportedModelAccept"
                :show-file-list="fileList.length > 0"
                :on-change="handleFileChange"
                :on-remove="clearSelectedFile"
                :file-list="fileList"
              >
                <el-icon class="model-file-icon" aria-hidden="true"><DocumentAdd /></el-icon>
                <span class="model-file-prompt">
                  <strong>{{ selectedFile ? '更换文件' : '选择文件' }}</strong> 或拖入模型
                  <small>支持 {{ supportedModelFormats }}</small>
                </span>
              </el-upload>
              <p class="model-file-hint">上传后自动解析输入输出字段，可在模型详情页填写测试参数。</p>
            </template>
          </div>
        </el-form-item>
        <python-upload-fields v-if="isPythonFile && canManagePython" v-model:form="uploadForm.python"
          :file="fileSource === 'LOCAL' ? selectedFile : null" :sftp-path="fileSource === 'SFTP' ? sftpPath : ''"
          :project-id="uploadForm.scope === 'PROJECT' ? uploadForm.projectId : null" />
        <template v-if="isOnnxFile">
          <el-form-item label="ONNX 推理任务" required>
            <el-select
              v-model="uploadForm.onnxTaskType"
              style="width: 100%"
              filterable
              placeholder="请选择该模型的推理任务"
              @change="onOnnxTaskChange"
            >
              <el-option
                v-for="task in onnxTasks"
                :key="task.value"
                :label="task.label"
                :value="task.value"
              >
                <span>{{ task.label }}</span>
                <span style="float: right; color: var(--tianshu-text-tertiary); font-size: 12px">{{
                  task.description
                }}</span>
              </el-option>
            </el-select>
          </el-form-item>
          <el-form-item v-if="uploadForm.onnxTaskType === 'GENERIC'" label="输入方式">
            <span>按模型原始节点名传入数值或嵌套 JSON 数组，保留原始输出；不自动处理图片或业务特征。图像预处理请选择对应专用任务。</span>
          </el-form-item>
          <template
            v-if="
              uploadForm.onnxTaskType === 'YUNET_FACE_DETECTION' ||
              uploadForm.onnxTaskType === 'SCRFD_FACE_DETECTION'
            "
          >
            <el-form-item label="置信度阈值">
              <el-input-number
                v-model="uploadForm.onnxConfig.confidenceThreshold"
                :min="0"
                :max="1"
                :step="0.05"
                :precision="2"
              />
            </el-form-item>
            <el-form-item label="NMS 阈值">
              <el-input-number
                v-model="uploadForm.onnxConfig.nmsThreshold"
                :min="0"
                :max="1"
                :step="0.05"
                :precision="2"
              />
            </el-form-item>
          </template>
          <template v-if="uploadForm.onnxTaskType === 'YUNET_FACE_DETECTION'">
            <el-form-item label="最小人脸尺寸">
              <el-input-number
                v-model="uploadForm.onnxConfig.minFaceSize"
                :min="1"
                :step="1"
              />
            </el-form-item>
            <el-form-item label="候选上限">
              <el-input-number
                v-model="uploadForm.onnxConfig.topK"
                :min="1"
                :step="100"
              />
            </el-form-item>
          </template>
          <template v-if="uploadForm.onnxTaskType === 'SCRFD_FACE_DETECTION'">
            <el-form-item label="模型输入尺寸">
              <el-input-number
                v-model="uploadForm.onnxConfig.inputWidth"
                :min="32"
                :step="32"
              />
              <span style="margin: 0 8px; color: var(--tianshu-text-tertiary)">×</span>
              <el-input-number
                v-model="uploadForm.onnxConfig.inputHeight"
                :min="32"
                :step="32"
              />
            </el-form-item>
          </template>
          <el-form-item v-if="uploadSupportsGpu" label="执行设备">
            <el-radio-group v-model="uploadForm.executionProvider">
              <el-radio value="CPU">CPU（默认）</el-radio>
              <el-radio value="CUDA">GPU（CUDA）</el-radio>
            </el-radio-group>
            <div
              class="runtime-hint"
              :class="{
                'runtime-hint-error':
                  uploadUsesCuda && !runtimeCapabilities.cudaAvailable,
              }"
            >
              {{ cudaRuntimeHint }}
            </div>
          </el-form-item>
          <template v-if="uploadSupportsGpu && uploadUsesCuda">
            <el-form-item label="GPU 设备号">
              <el-input-number
                v-model="uploadForm.cudaDeviceId"
                :min="0"
                :step="1"
                :precision="0"
              />
            </el-form-item>
            <el-form-item label="显存上限">
              <el-input-number
                v-model="uploadForm.cudaGpuMemLimitMb"
                :min="0"
                :step="1024"
                :precision="0"
              />
              <span class="runtime-unit">MB，0 表示不显式限制</span>
            </el-form-item>
            <el-form-item label="显存扩展策略">
              <el-select
                v-model="uploadForm.cudaArenaExtendStrategy"
                style="width: 260px"
              >
                <el-option label="按 2 的幂次扩展" value="kNextPowerOfTwo" />
                <el-option label="按实际申请量扩展" value="kSameAsRequested" />
              </el-select>
            </el-form-item>
            <el-form-item label="cuDNN 算法">
              <el-select
                v-model="uploadForm.cudaCudnnConvAlgoSearch"
                style="width: 260px"
              >
                <el-option label="EXHAUSTIVE（精确搜索）" value="EXHAUSTIVE" />
                <el-option label="HEURISTIC（启发式）" value="HEURISTIC" />
                <el-option label="DEFAULT（默认算法）" value="DEFAULT" />
              </el-select>
            </el-form-item>
            <el-form-item label="默认 CUDA 流">
              <el-switch
                v-model="uploadForm.cudaDoCopyInDefaultStream"
                active-text="启用"
                inactive-text="停用"
              />
            </el-form-item>
          </template>
        </template>
        <el-form-item v-if="isOnnxFile || isPythonFile" label="启动预加载">
          <el-switch
            v-model="uploadForm.preloadOnStartup"
            :active-value="1"
            :inactive-value="0"
            active-text="是"
            inactive-text="否"
          />
          <div style="color: var(--tianshu-text-tertiary); font-size: 11px; margin-top: 2px">
            服务启动时加载到内存，避免第一次推理再加载模型
          </div>
        </el-form-item>
        <el-form-item label="执行超时">
          <el-input-number
            v-model="uploadForm.executionTimeoutMs"
            :min="100"
            :max="1800000"
            :step="1000"
          />
          <span style="margin-left: 8px; color: var(--tianshu-text-tertiary)">毫秒</span>
        </el-form-item>
        <el-form-item label="变更说明">
          <el-input
            v-model="uploadForm.changeLog"
            type="textarea"
            :rows="2"
            placeholder="简要描述本次变更内容"
          />
        </el-form-item>
        <el-form-item label="描述">
          <el-input
            v-model="uploadForm.description"
            type="textarea"
            :rows="2"
          />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-progress
            v-if="uploading"
            :percentage="uploadProgress"
            style="margin-bottom: 10px"
          />
          <el-button size="small" :disabled="uploading" @click="closeConfigurationDialog('uploadVisible')"
            >取消</el-button
          >
          <el-button v-permission="{ allOf: ['model:create', 'model:upload'] }"
            size="small"
            type="primary"
            @click="handleDoUpload"
            :loading="uploading"
            >上传</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- 转为全局模型对话框 -->
    <el-dialog
      title="转为全局模型"
      v-model="toGlobalVisible"
      :close-on-click-modal="false"
      :close-on-press-escape="!toGlobalLoading"
      :show-close="!toGlobalLoading"
      :before-close="done => closeConfigurationDialog('toGlobalVisible', done)"
      width="500px"
    >
      <el-form
        ref="toGlobalForm"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="toGlobalForm"
        :disabled="toGlobalLoading"
        :rules="toGlobalRules"
        label-width="110px"
        size="small"
      >
        <el-form-item label="当前模型">{{
          toGlobalModelInfo.modelName
        }}</el-form-item>
        <el-form-item label="当前编码">{{
          toGlobalModelInfo.modelCode
        }}</el-form-item>
        <el-form-item label="新全局编码" prop="modelCode">
          <el-input
            v-model="toGlobalForm.modelCode"
            placeholder="重新填写全局唯一编码"
          />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="toGlobalLoading" @click="closeConfigurationDialog('toGlobalVisible')"
            >取消</el-button
          >
          <el-button v-permission="'model:edit'"
            size="small"
            type="primary"
            @click="handleDoToGlobal"
            :loading="toGlobalLoading"
            >确认转换</el-button
          >
        </div>
      </template>
    </el-dialog>

    <!-- 编辑模型对话框 -->
    <el-dialog
      title="编辑模型"
      v-model="editVisible"
      :close-on-click-modal="false"
      :close-on-press-escape="!editLoading"
      :show-close="!editLoading"
      :before-close="done => closeConfigurationDialog('editVisible', done)"
      width="600px"
    >
      <el-form
        ref="editForm"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="editForm"
        :disabled="editLoading"
        :rules="editRules"
        label-width="110px"
        size="small"
      >
        <el-form-item label="模型编码">{{ editForm.modelCode }}</el-form-item>
        <el-form-item label="模型名称" prop="modelName">
          <el-input v-model="editForm.modelName" placeholder="模型中文名称" />
        </el-form-item>
        <el-form-item label="模型大类">{{
          modelTypeLabel(editForm.modelType, editForm.modelFormat)
        }}</el-form-item>
        <el-form-item label="模型格式">{{ modelFormatLabel(editForm.modelFormat) }}</el-form-item>
        <el-form-item label="作用范围">{{
          editForm.scope === 'GLOBAL' ? '全局' : '项目级'
        }}</el-form-item>
        <el-form-item v-if="editSupportsGpu" label="执行设备">
          <el-radio-group v-model="editForm.executionProvider">
            <el-radio value="CPU">CPU（默认）</el-radio>
            <el-radio value="CUDA">GPU（CUDA）</el-radio>
          </el-radio-group>
          <div
            class="runtime-hint"
            :class="{
              'runtime-hint-error':
                editUsesCuda && !runtimeCapabilities.cudaAvailable,
            }"
          >
            {{ cudaRuntimeHint }}
          </div>
        </el-form-item>
        <template v-if="editSupportsGpu && editUsesCuda">
          <el-form-item label="GPU 设备号">
            <el-input-number
              v-model="editForm.cudaDeviceId"
              :min="0"
              :step="1"
              :precision="0"
            />
          </el-form-item>
          <el-form-item label="显存上限">
            <el-input-number
              v-model="editForm.cudaGpuMemLimitMb"
              :min="0"
              :step="1024"
              :precision="0"
            />
            <span class="runtime-unit">MB，0 表示不显式限制</span>
          </el-form-item>
          <el-form-item label="显存扩展策略">
            <el-select
              v-model="editForm.cudaArenaExtendStrategy"
              style="width: 260px"
            >
              <el-option label="按 2 的幂次扩展" value="kNextPowerOfTwo" />
              <el-option label="按实际申请量扩展" value="kSameAsRequested" />
            </el-select>
          </el-form-item>
          <el-form-item label="cuDNN 算法">
            <el-select
              v-model="editForm.cudaCudnnConvAlgoSearch"
              style="width: 260px"
            >
              <el-option label="EXHAUSTIVE（精确搜索）" value="EXHAUSTIVE" />
              <el-option label="HEURISTIC（启发式）" value="HEURISTIC" />
              <el-option label="DEFAULT（默认算法）" value="DEFAULT" />
            </el-select>
          </el-form-item>
          <el-form-item label="默认 CUDA 流">
            <el-switch
              v-model="editForm.cudaDoCopyInDefaultStream"
              active-text="启用"
              inactive-text="停用"
            />
          </el-form-item>
        </template>
        <el-form-item v-if="['ONNX', 'PYTHON_PACKAGE'].includes(editForm.modelFormat)" label="启动预加载">
          <el-switch
            v-model="editForm.preloadOnStartup"
            :active-value="1"
            :inactive-value="0"
            active-text="是"
            inactive-text="否"
          />
        </el-form-item>
        <el-form-item label="执行超时">
          <el-input-number
            v-model="editForm.executionTimeoutMs"
            :min="100"
            :max="1800000"
            :step="1000"
          />
          <span style="margin-left: 8px; color: var(--tianshu-text-tertiary)">毫秒</span>
        </el-form-item>
        <el-form-item label="目标类别">
          <el-input
            v-model="editForm.targetCategories"
            placeholder="分类模型的目标变量类别数，如 2"
          />
        </el-form-item>
        <el-form-item label="模型版本">
          <el-input
            v-model="editForm.modelVersion"
            placeholder="模型自身版本号"
          />
        </el-form-item>
        <el-form-item label="描述">
          <el-input
            v-model="editForm.description"
            type="textarea"
            :rows="3"
            placeholder="模型描述信息"
          />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="editLoading" @click="closeConfigurationDialog('editVisible')">取消</el-button>
          <el-button v-permission="'model:edit'"
            size="small"
            type="primary"
            @click="handleDoEdit"
            :loading="editLoading"
            >保存</el-button
          >
        </div>
      </template>
    </el-dialog>
    <model-impact-dialog
      v-if="pendingModel.id"
      v-model="impactVisible"
      :model-id="pendingModel.id"
      :action="pendingImpactAction"
      @confirmed="handleImpactConfirmed"
    />
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeRule } from '@/utils/reservedContentCode'
import PageHelp from '@/components/common/PageHelp.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import ModelFieldCount from './ModelFieldCount.vue'
import SftpDialog from '@/components/sftp/SftpDialog.vue'
import PythonUploadFields from '@/components/model/PythonUploadFields.vue'
import PythonEnvironmentList from './PythonEnvironmentList.vue'
import { createPythonConfigForm, isPythonPackageFile, modelFormatLabel, pythonConfigJson, pythonFileAccept } from '@/utils/pythonModel'
import GovernancePublishAction from '@/components/GovernancePublishAction.vue'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import governanceWorkspaceMixin from '@/mixins/governanceWorkspaceMixin'
import configurationDialogsMixin from '@/mixins/configurationDialogsMixin'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import { markRaw } from 'vue'
import {
  DocumentAdd,
  FolderOpened,
  Upload as ElIconUpload2,
} from '@element-plus/icons-vue'
import * as api from '@/api/model'
import { hasPermission } from '@/security/permissionState'
import { listProjects } from '@/api/project'
import {
  clearPageState,
  restorePageState,
  savePageState,
} from '@/utils/pageStateCache'
import ModuleCallLog from '@/components/common/ModuleCallLog.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import ModelImpactDialog from '@/components/model/ModelImpactDialog.vue'
import { projectPageStateKey, routeProjectId } from '@/utils/projectContext'
import {
  ONNX_TASKS,
  createOnnxConfig,
  createOnnxRuntimeConfig,
  onnxRuntimePayload,
  parseOnnxModelConfig,
} from '@/constants/onnxTasks'

import { modelTypeLabel } from './modelType'
import { loadPythonRows } from './pythonRuntime'

const createUploadForm = () => ({
  projectId: '',
  scope: 'PROJECT',
  modelCode: '',
  modelName: '',
  modelType: '',
  description: '',
  changeLog: '',
  onnxTaskType: 'GENERIC',
  onnxConfig: {},
  python: createPythonConfigForm(),
  preloadOnStartup: 0,
  executionTimeoutMs: 120000,
  ...createOnnxRuntimeConfig(),
})

const createEditForm = () => ({
  id: null,
  modelCode: '',
  modelName: '',
  modelType: '',
  modelFormat: '',
  scope: '',
  targetCategories: '',
  modelVersion: '',
  description: '',
  status: 1,
  preloadOnStartup: 0,
  executionTimeoutMs: 120000,
  onnxTaskType: '',
  originalModelConfig: {},
  ...createOnnxRuntimeConfig(),
})

export default {
  mixins: [pageTabState('activeTab', ['list', 'logs', 'python-environments']), governanceWorkspaceMixin, configurationDialogsMixin([
    { visible: 'uploadVisible', draft: vm => ({ form: vm.uploadForm, fileName: vm.selectedFileName, fileSource: vm.fileSource, sftpPath: vm.sftpPath }), busy: vm => vm.uploading },
    { visible: 'editVisible', draft: vm => vm.editForm, busy: vm => vm.editLoading },
    { visible: 'toGlobalVisible', draft: vm => vm.toGlobalForm, busy: vm => vm.toGlobalLoading },
  ])],
  data() {
    return {
      tableColumnOrders: { modelColumns: null },
      modelColumns: [
        { key: 'scope', label: '作用范围' },
        { key: 'projectName', label: '项目名称' },
        { key: 'modelCode', label: '模型编码' },
        { key: 'modelName', label: '模型名称' },
        { key: 'modelType', label: '模型大类' },
        { key: 'modelFormat', label: '模型格式' },
        { key: 'provider', label: '配置设备' },
        { key: 'runtime', label: '实际运行状态' },
        { key: 'preload', label: '启动预加载' },
        { key: 'timeout', label: '执行超时' },
        { key: 'fieldCount', label: '字段数' },
        { key: 'currentVersion', label: '设计版本' },
        { key: 'publishedVersion', label: '发布版本' },
        { key: 'status', label: '状态' },
      ],
      loading: false,
      pendingModel: {},
      pendingImpactAction: 'DELETE',
      impactVisible: false,
      activeTab: 'list',
      models: [],
      pythonRows: {},
      listRequestId: 0,
      total: 0,
      projects: [],
      projectList: [],
      contextProjectId: null,
      filteredProjectCodes: [],
      filteredProjectNames: [],
      qp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        projectId: '',
        scope: '',
        modelType: '',
        modelFormat: '',
        modelCode: '',
        modelName: '',
        projectCode: '',
        projectName: '',
      },
      allModelCodes: [],
      allModelNames: [],
      filteredModelCodes: [],
      filteredModelNames: [],
      // 上传
      uploadVisible: false,
      uploading: false,
      uploadProgress: 0,
      onnxTasks: ONNX_TASKS,
      runtimeCapabilities: {
        onnxRuntimeVersion: '',
        availableProviders: [],
        cudaAvailable: false,
        cudaError: '',
        cpuFallbackEnabled: true,
        activeCpuFallbackCount: 0,
        modelRuntimeStates: [],
      },
      runtimeCapabilitiesLoadError: '',
      runtimeCapabilitiesRequestId: 0,
      uploadForm: createUploadForm(),
      uploadRules: {
        projectId: [{ required: true, message: '请选择所属项目', trigger: 'change' }],
        modelCode: [
          reservedCodeRule,
          {
            required: true,
            message: '请输入模型编码',
            trigger: 'blur',
          },
          {
            validator: (rule, value, callback) => {
              if (!value) {
                callback()
                return
              }
              const pid =
                this.uploadForm.scope === 'PROJECT'
                  ? this.uploadForm.projectId || undefined
                  : undefined
              api
                .checkModelCode(
                  value.trim(),
                  this.uploadForm.scope,
                  pid,
                  undefined
                )
                .then((res) => {
                  if (res.data === true) {
                    callback(
                      new Error(
                        '该模型编码已存在，请更换编码'
                      )
                    )
                  } else {
                    callback()
                  }
                })
                .catch(() => callback())
            },
            trigger: 'blur',
          },
        ],
        modelName: [
          { required: true, message: '请输入模型名称', trigger: 'blur' },
        ],
        modelType: [],
      },
      fileList: [],
      fileSource: 'LOCAL',
      sftpPath: '',
      selectedFile: null,
      selectedFileName: '',
      // 转为全局模型
      toGlobalVisible: false,
      toGlobalLoading: false,
      toGlobalModelInfo: { id: null, modelCode: '', modelName: '' },
      toGlobalForm: { modelCode: '' },
      toGlobalRules: {
        modelCode: [
          reservedCodeRule,
          {
            required: true,
            message: '请填写新的全局模型编码',
            trigger: 'blur',
          },
          {
            validator: (rule, value, callback) => {
              if (!value) {
                callback()
                return
              }
              api
                .checkModelCode(
                  value.trim(),
                  'GLOBAL',
                  undefined,
                  this.toGlobalModelInfo.id || undefined
                )
                .then((res) => {
                  if (res.data === true) {
                    callback(new Error('该模型编码已存在，请更换编码'))
                  } else {
                    callback()
                  }
                })
                .catch(() => callback())
            },
            trigger: 'blur',
          },
        ],
      },
      // 编辑模型
      editVisible: false,
      editLoading: false,
      editForm: createEditForm(),
      editRules: {
        modelName: [
          { required: true, message: '请输入模型名称', trigger: 'blur' },
        ],
      },
      ElIconUpload2: markRaw(ElIconUpload2),
      FolderOpened: markRaw(FolderOpened),
    }
  },
  components: { SftpDialog, ModelFieldCount, PageHelp, DismissibleGuidance, ProjectResourceSelect, GovernancePublishAction, GovernanceWorkspaceToolbar,
    PythonUploadFields, PythonEnvironmentList,
    GovernanceResourceStatus,
    TableColumnSettings,
    ModuleCallLog,
    RemoteFilterSelect,
    ProjectFilterSelect,
    ModelImpactDialog,
    DocumentAdd,
  },
  name: 'ModelList',
  watch: {
    uploadVisible(open) {
      if (!open) { this.uploadForm.python = createPythonConfigForm(); this.clearSelectedFile(); this.sftpPath = '' }
    },
  },
  computed: {
    canManagePython() { return hasPermission('model:python-code') },
    supportedModelAccept() { return this.canManagePython ? '.onnx,.pmml,' + pythonFileAccept : '.onnx,.pmml' },
    supportedModelFormats() { return this.supportedModelAccept.split(',').join(', ') },
    isPythonFile() { return isPythonPackageFile(this.fileSource === 'SFTP' ? this.sftpPath : this.selectedFileName) },
    isOnnxFile() {
      const name =
        this.fileSource === 'SFTP' ? this.sftpPath : (this.selectedFile?.name || this.selectedFileName)
      return !!(name && name.toLowerCase().endsWith('.onnx'))
    },
    uploadSupportsGpu() {
      const task = this.onnxTasks.find(
        (item) => item.value === this.uploadForm.onnxTaskType
      )
      return this.isOnnxFile && !!(task && task.supportsGpu)
    },
    editSupportsGpu() {
      const task = this.onnxTasks.find(
        (item) => item.value === this.editForm.onnxTaskType
      )
      return (
        this.editForm.modelFormat === 'ONNX' &&
        !!(task && task.supportsGpu)
      )
    },
    uploadUsesCuda() {
      return this.uploadForm.executionProvider === 'CUDA'
    },
    editUsesCuda() {
      return this.editForm.executionProvider === 'CUDA'
    },
    cudaRuntimeHint() {
      const activeFallbackCount =
        Number(this.runtimeCapabilities.activeCpuFallbackCount) || 0
      if (activeFallbackCount > 0) {
        return (
          '当前服务已有 ' +
          activeFallbackCount +
          ' 个模型的 CUDA 运行配置已自动回退 CPU，正在通过 CPU 执行；' +
          '其他 GPU 模型初始化或推理失败时也会自动回退 CPU，首次回退可能增加耗时；修复 GPU 环境后请重启服务。'
        )
      }
      if (this.runtimeCapabilities.cudaAvailable) {
        return (
          '当前服务已检测到 CUDA Execution Provider（ONNX Runtime ' +
          (this.runtimeCapabilities.onnxRuntimeVersion || '-') +
          '）。GPU 初始化或推理失败时将自动回退 CPU；首次回退可能增加耗时，修复 GPU 环境后请重启服务。'
        )
      }
      return (
        '当前服务 CUDA 环境不可用：' +
        (this.runtimeCapabilities.cudaError ||
          '请检查 CUDA、cuDNN 与 ONNX Runtime GPU 依赖') +
        '。模型运行时将自动回退 CPU；首次回退可能增加耗时，修复 GPU 环境后请重启服务。'
      )
    },
  },
  created() {
    this.contextProjectId = routeProjectId(
      this.$route,
      this.$store && this.$store.state.currentProject
    )
    this.restoreCachedState()
    if (this.contextProjectId) this.qp.projectId = this.contextProjectId
    this.loadProjects()
  },
  mounted() {
    this.load()
  },
  beforeUnmount() { this.listRequestId++ },
  methods: {
    modelFormatLabel,
    operationColumnWidth(labels) {
      return getOperationColumnWidth(labels)
    },
    restoreCachedState() {
      const state = restorePageState(projectPageStateKey('ModelList', this.contextProjectId))
      if (state.qp) this.qp = { ...this.qp, ...state.qp }
    },
    saveCachedState() {
      savePageState(projectPageStateKey('ModelList', this.contextProjectId), { qp: this.qp })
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
    fetchModelCodeOptions({ query, pageNum, pageSize }) {
      return api.listModels({
        ...this.qp,
        pageNum,
        pageSize,
        modelCode: query || '',
      })
    },
    fetchModelNameOptions({ query, pageNum, pageSize }) {
      return api.listModels({
        ...this.qp,
        pageNum,
        pageSize,
        modelName: query || '',
      })
    },
    queryProjectName(query) {
      const q = (query || '').toLowerCase()
      this.filteredProjectNames = q
        ? this.projectList
            .filter(
              (p) => p.projectName && p.projectName.toLowerCase().includes(q)
            )
            .slice(0, 20)
        : this.projectList.slice(0, 20)
    },
    queryProjectCode(query) {
      const q = (query || '').toLowerCase()
      this.filteredProjectCodes = q
        ? this.projectList
            .filter(
              (p) => p.projectCode && p.projectCode.toLowerCase().includes(q)
            )
            .slice(0, 20)
        : this.projectList.slice(0, 20)
    },
    queryModelCode(q) {
      const query = (q || '').toLowerCase()
      this.filteredModelCodes = query
        ? this.allModelCodes
            .filter((c) => c && c.toLowerCase().includes(query))
            .slice(0, 20)
        : this.allModelCodes.slice(0, 20)
    },
    queryModelName(q) {
      const query = (q || '').toLowerCase()
      this.filteredModelNames = query
        ? this.allModelNames
            .filter((n) => n && n.toLowerCase().includes(query))
            .slice(0, 20)
        : this.allModelNames.slice(0, 20)
    },
    async load() {
      const requestId = ++this.listRequestId
      const isCurrent = () => requestId === this.listRequestId
      const capabilities = this.loadRuntimeCapabilities()
      this.loading = true
      try {
        this.saveCachedState()
        const params = { ...this.qp }
        Object.keys(params).forEach((k) => {
          if (!params[k]) delete params[k]
        })
        const res = await api.listModels(params)
        if (!isCurrent()) return
        const data = res.data || {}
        this.models = data.records || []
        this.pythonRows = loadPythonRows(this.models, isCurrent)
        this.total = data.total || 0
        const codeSet = new Set(),
          nameSet = new Set()
        ;(data.records || []).forEach((r) => {
          if (r.modelCode) codeSet.add(r.modelCode)
          if (r.modelName) nameSet.add(r.modelName)
        })
        this.allModelCodes = Array.from(codeSet)
        this.allModelNames = Array.from(nameSet)
        this.filteredModelCodes = this.allModelCodes.slice(0, 20)
        this.filteredModelNames = this.allModelNames.slice(0, 20)
      } catch (err) {
        if (isCurrent()) this.$message.error('加载模型列表失败')
      } finally {
        if (isCurrent()) this.loading = false
      }
      await capabilities
    },
    handleQuery() {
      this.qp.pageNum = 1
      this.load()
    },
    resetQuery() {
      this.qp = {
        pageNum: 1,
        pageSize: this.qp.pageSize,
        projectId: this.contextProjectId || '',
        scope: '',
        modelType: '',
        modelFormat: '',
        modelCode: '',
        modelName: '',
        projectCode: '',
        projectName: '',
      }
      clearPageState(projectPageStateKey('ModelList', this.contextProjectId))
      this.load()
    },
    modelTypeLabel,
    modelProjectName(row) {
      return row && row.scope === 'GLOBAL'
        ? '—'
        : (row && row.projectName) || '—'
    },
    modelExecutionProvider(row) {
      return createOnnxRuntimeConfig(
        parseOnnxModelConfig(row && row.modelConfig)
      ).executionProvider
    },
    modelRuntimeState(row) {
      if (!row || row.modelFormat !== 'ONNX') return null
      const states = Array.isArray(this.runtimeCapabilities.modelRuntimeStates)
        ? this.runtimeCapabilities.modelRuntimeStates
        : []
      const matched = states.find(
        (state) => String(state.modelId) === String(row.id)
      )
      if (matched) return matched
      return {
        modelId: row.id,
        configuredProvider: this.modelExecutionProvider(row),
        effectiveProvider: null,
        state: 'UNKNOWN',
        reason:
          this.runtimeCapabilitiesLoadError || '服务端未返回该模型的运行状态',
      }
    },
    modelRuntimeStateLabel(row) {
      if (!row || row.modelFormat !== 'ONNX') return '—'
      const state = this.modelRuntimeState(row).state
      return (
        {
          CPU: 'CPU',
          CUDA: 'CUDA',
          CPU_FALLBACK: '已回退 CPU',
          NOT_INITIALIZED: '尚未初始化',
          UNKNOWN: '状态未知',
        }[state] || '状态未知'
      )
    },
    modelRuntimeStateType(row) {
      const state = this.modelRuntimeState(row)
      return (
        {
          CPU: 'info',
          CUDA: 'success',
          CPU_FALLBACK: 'warning',
          NOT_INITIALIZED: 'info',
          UNKNOWN: 'danger',
        }[(state && state.state) || 'UNKNOWN'] || 'danger'
      )
    },
    modelRuntimeStateReason(row) {
      const state = this.modelRuntimeState(row)
      if (!state) return ''
      const parts = []
      const configured =
        state.configuredProvider || this.modelExecutionProvider(row)
      if (configured) parts.push('配置设备：' + configured)
      if (state.effectiveProvider)
        parts.push('实际设备：' + state.effectiveProvider)
      if (state.state === 'NOT_INITIALIZED')
        parts.push('尚未创建运行会话，首次执行后更新')
      if (state.reason) parts.push(state.reason)
      return parts.join('；')
    },
    async loadRuntimeCapabilities() {
      const requestId = ++this.runtimeCapabilitiesRequestId
      try {
        const res = await api.getRuntimeCapabilities()
        if (requestId !== this.runtimeCapabilitiesRequestId) return
        const capabilities = res.data || {}
        this.runtimeCapabilities = {
          onnxRuntimeVersion: '',
          availableProviders: [],
          cudaAvailable: false,
          cudaError: '',
          cpuFallbackEnabled: true,
          activeCpuFallbackCount: 0,
          ...capabilities,
          modelRuntimeStates: Array.isArray(capabilities.modelRuntimeStates)
            ? capabilities.modelRuntimeStates
            : [],
        }
        this.runtimeCapabilitiesLoadError = ''
      } catch (e) {
        if (requestId !== this.runtimeCapabilitiesRequestId) return
        this.runtimeCapabilities = {
          onnxRuntimeVersion: '',
          availableProviders: [],
          cudaAvailable: false,
          cudaError: e.message || '运行时能力查询失败',
          cpuFallbackEnabled: true,
          activeCpuFallbackCount: 0,
          modelRuntimeStates: [],
        }
        this.runtimeCapabilitiesLoadError =
          e.message || '运行时能力查询失败'
      }
    },

    handleUpload() {
      this.fileSource = 'LOCAL'
      this.sftpPath = ''
      this.uploadForm = createUploadForm()
      if (this.contextProjectId) {
        this.uploadForm.scope = 'PROJECT'
        this.uploadForm.projectId = this.contextProjectId
      }
      this.uploadProgress = 0
      this.clearSelectedFile()
      this.uploadVisible = true
      this.$nextTick(() => {
        if (this.$refs.uploadForm) this.$refs.uploadForm.clearValidate()
      })
    },
    clearSelectedFile() {
      this.fileList = []
      this.selectedFile = null
      this.selectedFileName = ''
    },
    handleFileChange(file, files) {
      if (this.uploading) return
      const fileName = file.name || (file.raw && file.raw.name) || ''
      const lowerName = fileName.toLowerCase()
      if (!lowerName.endsWith('.onnx') && !lowerName.endsWith('.pmml') && !(this.canManagePython && isPythonPackageFile(lowerName))) {
        this.clearSelectedFile()
        if (this.$refs.upload && this.$refs.upload.clearFiles)
          this.$refs.upload.clearFiles()
        this.$message.error('请选择支持的模型文件：' + this.supportedModelAccept)
        return
      }
      this.selectedFile = file.raw
      this.selectedFileName = fileName
      this.fileList = files.slice(-1)
      if (!this.isOnnxFile) {
        this.uploadForm.onnxTaskType = 'GENERIC'
        this.uploadForm.onnxConfig = {}
      }
    },
    onOnnxTaskChange(taskType) {
      this.uploadForm.onnxTaskType = taskType
      this.uploadForm.onnxConfig = createOnnxConfig(taskType)
    },
    async handleDoUpload() {
      if (this.uploading) return
      this.uploading = true
      try {
        const valid = await new Promise(resolve => this.$refs.uploadForm.validate(resolve))
        if (!valid) return
        if (this.fileSource === 'SFTP' ? !this.sftpPath : !this.selectedFile) {
          this.$message.warning('请选择模型文件')
          return
        }
        if (this.uploadForm.scope === 'PROJECT' && !this.uploadForm.projectId) {
          this.$message.warning('请选择所属项目')
          return
        }
        if (this.isOnnxFile && !this.uploadForm.onnxTaskType) {
          this.$message.warning('请选择 ONNX 推理任务')
          return
        }
        this.uploadProgress = 0
          const formData = new FormData()
          if (this.fileSource === 'SFTP') formData.append('sftpPath', this.sftpPath)
          else formData.append('file', this.selectedFile)
          if (this.isPythonFile) {
            if (!this.canManagePython) throw new Error('当前账号缺少 Python 代码管理权限')
            formData.append('pythonConfig', pythonConfigJson(this.uploadForm.python))
          }
          // 修复: projectId 为 null 时不添加到 FormData，避免被转成字符串 "null" 导致后端 Long 类型转换失败
          if (this.uploadForm.scope !== 'GLOBAL' && this.uploadForm.projectId) {
            formData.append('projectId', this.uploadForm.projectId)
          }
          formData.append('scope', this.uploadForm.scope)
          formData.append('modelCode', this.uploadForm.modelCode)
          formData.append('modelName', this.uploadForm.modelName)
          if (this.isPythonFile) formData.append('modelType', 'PYTHON')
          else if (this.uploadForm.modelType) formData.append('modelType', this.uploadForm.modelType)
          formData.append('description', this.uploadForm.description || '')
          formData.append('changeLog', this.uploadForm.changeLog || '')
          formData.append('preloadOnStartup', this.uploadForm.preloadOnStartup)
          formData.append(
            'executionTimeoutMs',
            this.uploadForm.executionTimeoutMs
          )
          if (this.isOnnxFile) {
            formData.append('onnxTaskType', this.uploadForm.onnxTaskType)
            formData.append(
              'onnxConfig',
              JSON.stringify({
                ...(this.uploadForm.onnxConfig || {}),
                ...onnxRuntimePayload(this.uploadForm),
              })
            )
          }
          const response = await api.uploadModel(formData, (event) => {
            if (event && event.total)
              this.uploadProgress = Math.round(
                (event.loaded * 100) / event.total
              )
          })
          this.uploadVisible = false
          await completeResourceChange(this, response, () => this.load())
          const draft = response?.data
          if (draft?.resourceId && draft.id && hasPermission('model:edit', this.uploadForm)) {
            await this.$router.push({ path: '/model/' + draft.resourceId })
          }
        } catch (e) {
          this.$message.error(e.message || '上传失败')
        } finally {
          this.uploading = false
        }
    },

    handleDelete(row) {
      this.openImpact(row, 'DELETE')
    },
    openImpact(row, action) {
      this.pendingModel = row
      this.pendingImpactAction = action
      this.impactVisible = true
    },
    async handleImpactConfirmed({ impactToken }) {
      try {
        const response = await api.deleteModel(this.pendingModel.id, impactToken)
        this.impactVisible = false
        await completeResourceChange(this, response, () => this.load())
      } catch (error) {
        this.$message.error(error.message || '模型操作失败')
      }
    },
    handleEdit(row) {
      const originalModelConfig = parseOnnxModelConfig(row.modelConfig)
      this.editForm = {
        id: row.id,
        modelCode: row.modelCode,
        modelName: row.modelName,
        modelType: row.modelType,
        modelFormat: row.modelFormat,
        scope: row.scope,
        targetCategories: row.targetCategories || '',
        modelVersion: row.modelVersion || '',
        description: row.description || '',
        status: row.status == null ? 1 : row.status,
        preloadOnStartup: row.preloadOnStartup === 1 ? 1 : 0,
        executionTimeoutMs: row.executionTimeoutMs || 120000,
        onnxTaskType: originalModelConfig.onnxTaskType || '',
        originalModelConfig,
        ...createOnnxRuntimeConfig(originalModelConfig),
      }
      this.editVisible = true
      this.$nextTick(() => {
        if (this.$refs.editForm) this.$refs.editForm.clearValidate()
      })
    },
    async handleDoEdit() {
      if (this.editLoading) return
      if (this.finishUnchangedEdit('editVisible', this.editForm.id)) return
      this.editLoading = true
      try {
        const valid = await new Promise(resolve => this.$refs.editForm.validate(resolve))
        if (!valid) return
          const payload = {
            id: this.editForm.id,
            modelName: this.editForm.modelName,
            description: this.editForm.description,
            targetCategories: this.editForm.targetCategories || null,
            modelVersion: this.editForm.modelVersion || null,
            preloadOnStartup: this.editForm.preloadOnStartup,
            executionTimeoutMs: this.editForm.executionTimeoutMs,
          }
          if (this.editSupportsGpu) {
            payload.modelConfig = JSON.stringify({
              ...this.editForm.originalModelConfig,
              ...onnxRuntimePayload(this.editForm),
            })
          }
          const response = await api.updateModel(payload)
          this.editVisible = false
          await completeResourceChange(this, response, () => this.load())
        } catch (e) {
          this.$message.error(e.message || '保存失败')
        } finally {
          this.editLoading = false
        }
    },
    handleToGlobal(row) {
      this.toGlobalModelInfo = {
        id: row.id,
        modelCode: row.modelCode,
        modelName: row.modelName,
      }
      this.toGlobalForm.modelCode = ''
      this.toGlobalVisible = true
      this.$nextTick(() => {
        if (this.$refs.toGlobalForm) this.$refs.toGlobalForm.clearValidate()
      })
    },
    async handleDoToGlobal() {
      if (this.toGlobalLoading) return
      this.toGlobalLoading = true
      try {
        const valid = await new Promise(resolve => this.$refs.toGlobalForm.validate(resolve))
        if (!valid) return
          const response = await api.toGlobalModel(
            this.toGlobalModelInfo.id,
            this.toGlobalForm.modelCode.trim()
          )
          this.$message.success('已创建转全局审批，请完成审批后生效')
          this.toGlobalVisible = false
          if (response.data && response.data.id)
            this.$router.push('/approval/' + response.data.id)
        } catch (e) {
          this.$message.error(e.message || '转换失败')
        } finally {
          this.toGlobalLoading = false
        }
    },
  },
}
</script>

<style scoped>
.python-environment {
  display: block;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.model-file-field {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
  width: 100%;
  min-width: 0;
}
.model-file-upload :deep(.el-upload),
.model-file-upload :deep(.el-upload-dragger) {
  width: 100%;
}
.model-file-upload :deep(.el-upload-dragger) {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 16px;
  text-align: left;
  background: var(--tianshu-bg-soft);
}
.model-file-upload :deep(.el-upload:focus-visible .el-upload-dragger),
.model-file-upload :deep(.el-upload-dragger.is-dragover) {
  border-color: var(--el-color-primary);
  background: var(--tianshu-primary-soft-bg);
}
.model-file-icon {
  flex: none;
  width: 32px;
  height: 32px;
  border-radius: 6px;
  font-size: 20px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-muted);
}
@container workspace-dialog (max-width: 420px) {
  .model-file-upload :deep(.el-upload-dragger) {
    gap: 8px;
    padding-inline: 8px;
  }
  .model-file-icon {
    width: 24px;
    height: 24px;
    font-size: 18px;
  }
}
.model-file-prompt {
  min-width: 0;
  overflow-wrap: anywhere;
  line-height: 1.5;
  color: var(--tianshu-text-secondary);
}
.model-file-prompt strong {
  color: var(--tianshu-primary-text);
}
.model-file-prompt small,
.model-file-hint {
  display: block;
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tianshu-text-secondary);
}
.tab-filter-row {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.tab-empty {
  text-align: center;
  padding: 48px 0;
  color: var(--tianshu-text-tertiary);
  font-size: 14px;
}
.runtime-hint {
  margin-top: 4px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  line-height: 1.5;
}
.runtime-hint-error {
  color: var(--tianshu-warning-text);
}
.runtime-unit {
  margin-left: 8px;
  color: var(--tianshu-text-tertiary);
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
