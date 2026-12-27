<template>
  <div class="uiue-list-page transfer-page">
    <dismissible-guidance tag="p" guide-id="transfer.intro" label="离线配置迁移说明">按血缘导出配置，导入时将原始 ZIP 和所选资源一并提交审批。名单记录、日志和账单不会进入配置包。</dismissible-guidance>

    <el-tabs v-model="activeTab" class="transfer-tabs" @tab-change="onTabChange">
      <el-tab-pane label="配置迁移" name="transfer">
    <section class="transfer-grid">
      <article class="transfer-card export-card">
        <div class="card-heading">
          <div>
            <span class="card-kicker">源环境</span>
            <h2>导出配置</h2>
          </div>
          <div class="export-badges">
            <el-tag size="small" type="info" effect="plain">配置包即时生成</el-tag>
            <el-tag size="small" type="info">{{ exportOnlySelected ? '仅所选资源' : '按血缘带出上游' }}</el-tag>
          </div>
        </div>
        <p class="card-help">按名称或编码选择资源和版本。迁移整个项目时，将资源类型切换为“项目”并保留上游依赖。</p>
        <div v-for="(root, index) in roots" :key="root.key" class="root-row">
          <el-select v-model="root.resourceType" size="small" class="root-type" :aria-label="`第 ${index + 1} 项资源类型`" :disabled="exporting" @change="onRootTypeChange(root)">
            <el-option v-for="type in resourceTypes" :key="type.value" :label="type.label" :value="type.value" />
          </el-select>
          <div class="root-resource">
            <remote-filter-select
              :key="`${root.key}:${root.resourceType}`"
              v-model:value="root.resourceId"
              :fetch-options="root.fetchOptions"
              option-label-key="label"
              option-value-key="id"
              :aria-label="`第 ${index + 1} 项导出资源`"
              placeholder="搜索资源名称或编码"
              size="small"
              :disabled="exporting"
              @change="onRootSelectionChange(root)"
            />
            <p v-if="root.loadError" class="root-error" role="alert">{{ root.loadError }}</p>
          </div>
          <resource-version-select v-if="root.resourceId" class="root-version" :resource-type="root.resourceType" :resource-id="root.resourceId" v-model="root.versionSelection" :disabled="exporting" @change="onRootVersionChange(root, $event)" />
          <el-button v-if="roots.length > 1" class="root-remove" link type="danger" :disabled="exporting" :aria-label="`移除第 ${index + 1} 项资源`" @click="removeRoot(index)">移除</el-button>
        </div>
        <el-alert v-if="exportError" :title="exportError" type="error" :closable="false" />
        <el-checkbox v-model="exportOnlySelected" :disabled="exporting">
          只迁移所选内容，不带出上游依赖
        </el-checkbox>
        <transfer-sftp-options :busy="exporting" :summary="sftpSummary" @change="sftpOptions = $event" @reading="readingBaseline = $event" />
        <el-checkbox v-permission="'transfer:export-credentials'" v-model="includeCredentials" :disabled="exporting">加密导出敏感信息</el-checkbox>
        <p class="import-hint">默认移除连接凭据。勾选后可逐项选择源值或替代值。Python 模型携带环境定义和依赖清单，不包含包源认证。</p>
        <div class="card-actions">
          <span class="selection-count">已选 {{ exportLineageRoots.length }} / {{ roots.length }} 项</span>
          <el-button size="small" :disabled="exporting" @click="addRoot">添加根资源</el-button>
          <el-button v-permission="'transfer:export'" type="primary" :loading="exporting" :disabled="readingBaseline" @click="exportPackage">{{ includeCredentials ? '配置敏感信息并导出' : '生成并下载配置包' }}</el-button>
        </div>
        <transfer-activity :activity="exportActivity" :active="pageActive" />
        <div v-if="exportActivity?.downloadId && !exporting" class="download-again">
          <span>原包在当前会话内约保留一天，无需重新生成。</span>
          <el-button v-permission="'transfer:export'" link type="primary" @click="downloadAgain">重新下载上次导出包</el-button>
        </div>
        <section v-if="selectedExportRoot" class="inline-lineage-panel">
          <div class="inline-lineage-toolbar">
            <strong>源环境当前血缘</strong>
            <el-select :model-value="selectedExportRoot.key" size="small" aria-label="选择导出内容血缘" style="width: 250px" @update:model-value="selectedExportRootKey = $event">
              <el-option v-for="item in exportLineageRoots" :key="item.key" :label="item.label" :value="item.key" />
            </el-select>
          </div>
          <p v-if="selectedExportRoot.versionSelection?.versionMode === 'FIXED'" class="card-help">图中版本来自源环境当前配置。生成配置包后，可在导入预检核对所选历史版本的依赖。</p>
          <p v-if="packageLineageOnly(selectedExportRoot)" class="card-help">请在配置包的导入预检中查看此类资源的依赖。</p>
          <p v-else-if="selectedExportRoot.lineageLoading" role="status">正在读取源环境血缘…</p>
          <el-alert v-else-if="selectedExportRoot.lineageError" :title="selectedExportRoot.lineageError" type="warning" :closable="false">
            <el-button link @click="loadExportLineage(selectedExportRoot)">重新加载血缘</el-button>
          </el-alert>
          <lineage-graph v-else-if="exportLineageGraph" embedded :initial-graph="exportLineageGraph" />
          <el-empty v-else description="该内容暂无可用血缘" />
        </section>
      </article>

      <article class="transfer-card import-card">
        <div class="card-heading">
          <div>
            <span class="card-kicker">目标环境</span>
            <h2>导入配置</h2>
          </div>
          <el-button link type="primary" @click="showApplications">查看我的申请</el-button>
        </div>
        <ol class="import-stages" aria-label="导入流程">
          <li v-for="(step, index) in ['上传配置包', '确认去向', '核对资源', '整包送审']" :key="step"
            :aria-current="index === importStep ? 'step' : undefined" :class="{ complete: index < importStep }">
            <span>{{ index < importStep ? '✓' : index + 1 }}</span>{{ step }}
          </li>
        </ol>
        <el-upload drag :auto-upload="false" :show-file-list="false" accept=".zip" :disabled="applying" :on-change="selectFile">
          <div class="upload-copy">
            <strong>{{ importFile ? importFile.name : '拖入配置包，或点击选择 ZIP' }}</strong>
            <span v-if="importFile">{{ transferSize(importFile.size) }} · {{ isProjectSet ? '项目合集' : '普通配置包' }} · 点击更换文件</span>
            <span v-else>普通 ZIP 或 .project-set.zip 项目合集，支持分块上传</span>
          </div>
        </el-upload>
        <transfer-activity :activity="importActivity" :active="pageActive" />
        <el-button v-if="inspectFailed" type="primary" link @click="inspectFile">重试上传与清单读取</el-button>
        <p v-if="importFile" class="import-hint">可在核对表中配置目标环境凭据，或解密选用包内凭据。SFTP 快照将按摘要复用或写入目标项目内置 SFTP。</p>
        <p v-if="pythonEnvironments.length" class="import-hint">
          {{ pythonEnvironments.some(env => !env.active) ? '部分 Python 环境尚未匹配。' : '已匹配可复用的 Python 环境。' }}
          在“核对导入资源”中可为模型选择已发布的环境或新建环境。
        </p>
        <p v-if="fileSnapshots.length" class="import-hint">
          SFTP 文件快照 · {{ fileSnapshots.length }} 项引用，{{ new Set(fileSnapshots.map(file => file.sha256)).size }} 份不同文件。
          复用已有变量时保留其原有文件。
        </p>
        <p v-if="inspecting" class="import-hint">读取清单期间可以先设置导入选项。</p>
        <el-alert v-if="planReceipt" type="success" :closable="false" :title="planReceipt.planStatus==='PENDING' ? '迁移方案已提交，等待审批' : '已找到对应迁移方案，可查看审批与执行结果'">
          <el-button v-if="planReceipt.planId || planReceipt.id" link @click="openPlan(planReceipt.planId || planReceipt.id)">查看送审清单</el-button>
          <route-button v-permission="'approval:view'" link :to="'/approval/' + planReceipt.approvalRequestId">查看审批申请 {{ planReceipt.approvalRequestId }}</route-button>
        </el-alert>
        <el-checkbox v-model="options.skipTestCases" :disabled="!importFile || applying">跳过包内固定用例，保留目标环境用例</el-checkbox>
        <section v-if="!isProjectSet && inventory.length>1 && options.targetScope === 'PROJECT'" class="import-options" :inert="applying">
          <div v-for="member in inventory" :key="member.code" class="set-target-row">
            <strong>{{ member.name || member.code }} · {{ member.code }}</strong>
            <el-checkbox :model-value="skippedProjects.includes(member.code)" @change="value=>skipProject(member.code,value)">跳过项目</el-checkbox>
            <el-checkbox :model-value="Object.hasOwn(setTargetsDraft,member.code)" @change="value=>setMemberUpdate(member.code,value)">更新已有项目</el-checkbox>
            <project-resource-select v-if="Object.hasOwn(setTargetsDraft,member.code)" v-model="setTargetsDraft[member.code]" required-permission="transfer:import" placeholder="选择目标项目" />
            <template v-else-if="!skippedProjects.includes(member.code)"><el-input v-model="memberCodesDraft[member.code]" :placeholder="member.code" aria-label="新项目编码" />
              <el-input v-model="memberNamesDraft[member.code]" :placeholder="member.name || member.code" aria-label="新项目名称" /></template>
          </div>
        </section>
        <div v-if="importFile" class="import-field global-target" :inert="applying">
          <label>独立全局内容去向</label>
          <el-select v-model="globalMode" aria-label="独立全局内容去向">
            <el-option label="保留在全局" value="GLOBAL" /><el-option label="已有项目" value="EXISTING" />
            <el-option label="新建项目" value="NEW" /><el-option label="跳过" value="SKIP" />
          </el-select>
          <project-resource-select v-if="globalMode==='EXISTING'" v-model="globalTarget" required-permission="transfer:import" aria-label="全局内容目标项目" />
          <template v-if="globalMode==='NEW'"><el-input v-model="globalCode" placeholder="目标项目编码" /><el-input v-model="globalName" placeholder="目标项目名称" /></template>
        </div>
        <section v-if="isProjectSet" class="import-options" :inert="applying">
          <p>每个成员默认新建项目。可逐项选择已有项目或跳过，修改后需重新预检。</p>
          <div v-for="project in setMembers" :key="project.code">
            <div class="set-target-row">
              <strong>{{ project.code }}</strong>
              <el-checkbox :model-value="skippedProjects.includes(project.code)" :aria-label="project.code + ' 跳过项目'"
                @change="value => { skippedProjects = value ? [...skippedProjects,project.code] : skippedProjects.filter(code=>code!==project.code) }">跳过项目</el-checkbox>
              <el-checkbox :model-value="Object.hasOwn(setTargetsDraft, project.code)" :disabled="applying"
                :aria-label="project.code + ' 更新已有项目'" @change="setMemberUpdate(project.code, $event)">更新已有项目</el-checkbox>
              <project-resource-select v-if="Object.hasOwn(setTargetsDraft, project.code)" v-model="setTargetsDraft[project.code]"
                :disabled="applying" required-permission="transfer:import" :aria-label="project.code + ' 目标项目'" placeholder="选择要更新的项目" />
              <template v-if="!skippedProjects.includes(project.code) && !Object.hasOwn(setTargetsDraft,project.code)">
                <el-input v-model="memberCodesDraft[project.code]" :aria-label="project.code + ' 新项目编码'" :placeholder="project.code" />
                <el-input v-model="memberNamesDraft[project.code]" :aria-label="project.code + ' 新项目名称'" placeholder="新项目名称" />
              </template>
            </div>
            <span v-if="project.resources != null">{{ project.resources }} 个资源 · {{ project.settings }} 项附属配置 · 名单仅迁移配置</span>
            <span v-if="project.installationBound"> · 已配置本安装凭据</span>
            <transfer-environment-review :resources="project.reviewRows" :project-name="memberNamesDraft[project.code] || project.code" />
            <details v-if="project.issues?.length && !setResult.applied" :open="project.issues.some(issue => issue.includes('权限'))" class="set-issues">
              <summary>查看预检问题（{{ project.issues.length }} 项）</summary>
              <ul><li v-for="[message, count] in project.issueCounts" :key="message">{{ message }}<span v-if="count > 1">（{{ count }} 项）</span></li></ul>
            </details>
            <transfer-skipped-resources v-if="setResult?.applied" title="实际跳过的资源" :rows="project.skippedResources || []" />
            <p v-if="setResult && !project.installationBound && !setResult.applied && !Object.hasOwn(setTargetsDraft, project.code) && project.lineage?.resources?.some(item => ['DATABASE', 'SFTP', 'EXTERNAL_DATASOURCE'].includes(item.resourceType))">新建项目尚未关联本安装的凭据。可先导入草稿，配置目标连接后再验证发布。</p>
            <details v-if="project.resourceUpdates?.length" class="set-resource-updates" open>
              <summary>{{ setResult.applied ? '预检更新清单' : '需对照的资源' }}（{{ project.resourceUpdates.length }} 项）</summary>
              <p>规则会按目标依赖重新编译，结果与已发布版本一致时复用，否则创建独立版本。</p>
              <ul><li v-for="item in project.resourceUpdates" :key="item">{{ item }}</li></ul>
            </details>
          </div>
          <p v-if="setTargetIssue" role="alert" class="root-error">{{ setTargetIssue }}</p>
          <el-alert v-if="previewError" :title="previewError" type="error" :closable="false" />
          <div class="card-actions">
            <el-button v-permission="'transfer:import'" :type="setReviewAvailable ? 'default' : 'primary'" :loading="previewing" :disabled="inspecting || inspectFailed || applying || !!setTargetIssue" @click="reviewSet()">预检项目合集</el-button>
            <el-button v-permission="'transfer:import'" :type="setReviewAvailable ? 'primary' : 'default'" :disabled="!setReviewAvailable || previewing || applying" @click="openResourceReview(true)">核对导入资源</el-button>
          </div>
        </section>
        <template v-else>
        <el-form :disabled="applying" class="import-options">
          <div class="import-options__target">
            <div class="import-field">
              <span class="import-field__label">目标范围</span>
              <el-select v-model="options.targetScope" aria-label="目标范围" placeholder="目标范围" @change="onTargetScopeChange">
                <el-option label="项目级" value="PROJECT" />
                <el-option label="全局" value="GLOBAL" />
              </el-select>
            </div>
            <div v-if="inventory.length < 2" class="import-field import-field--project">
              <span class="import-field__label">目标项目</span>
              <div class="project-target-slot">
                <remote-filter-select
                  v-show="options.targetScope === 'PROJECT' && !options.createProject"
                  v-model:value="options.targetProjectId"
                  :fetch-options="fetchTargetProjects"
                  option-label-key="label"
                  option-value-key="id"
                  aria-label="目标项目"
                  placeholder="搜索项目名称或编码"
                />
                <span v-show="options.targetScope === 'PROJECT' && options.createProject" class="project-target-state">导入时创建新项目</span>
                <span v-show="options.targetScope === 'GLOBAL'" class="project-target-state">全局范围，不绑定项目</span>
              </div>
            </div>
            <el-checkbox v-show="inventory.length < 2 && options.targetScope === 'PROJECT'" v-model="options.createProject" class="create-project-toggle">导入时新建项目</el-checkbox>
          </div>
          <div v-if="inventory.length < 2" class="project-create-fields" :class="{ 'is-enabled': options.targetScope === 'PROJECT' && options.createProject }">
            <div class="project-create-fields__heading">新建项目配置</div>
            <div v-show="options.targetScope === 'PROJECT' && options.createProject" class="project-create-fields__inputs">
              <el-form-item :error="reservedCodeError(options.projectCode)">
                <el-input v-model="options.projectCode" aria-label="新项目编码" placeholder="新项目编码（可覆盖源编码）" />
              </el-form-item>
              <el-input v-model="options.projectName" aria-label="新项目名称" placeholder="新项目名称（可覆盖源名称）" />
            </div>
            <span v-show="!(options.targetScope === 'PROJECT' && options.createProject)" class="project-create-fields__placeholder">开启“导入时新建项目”后，在此填写目标项目编码和名称。</span>
          </div>
          <div class="import-options__policies">
            <el-checkbox v-model="options.publishRules">规则默认发布独立版</el-checkbox>
            <div class="import-field">
              <span class="import-field__label">新建后缀</span>
              <el-input v-model="options.suffix" aria-label="新建后缀" placeholder="新建后缀，如 _dev" />
            </div>
          </div>
        </el-form>
        <p class="import-hint">修改去向后请重新预检。可在核对表中为每项资源选择生产目标、业务版本和交付方式。审批后发布独立版，已有资源需验证后再切换生产。</p>
        <el-alert v-if="preview?.modelScanIssue" :title="preview.modelScanIssue" type="error" :closable="false" />
        <p v-if="options.publishRules && preview?.ruleCaseCount" class="import-hint">
          所选规则携带 {{ preview.ruleCaseCount }} 个固定用例。用例按导入选项保留，发布时不会自动执行。需要回归时可在规则测试页运行。
        </p>
        <el-alert v-if="previewError" :title="previewError" type="error" :closable="false" />
        <div class="card-actions">
          <el-button v-permission="'transfer:import'" :type="canReview ? 'default' : 'primary'" :disabled="!importFile || applying || inspecting || inspectFailed" :loading="previewing" @click="previewPackage">预览冲突</el-button>
          <el-button v-permission="'transfer:import'" :type="canReview ? 'primary' : 'default'" :disabled="!canReview || applying || previewing" @click="openResourceReview(true)">核对导入资源</el-button>
        </div>
        </template>
      </article>
    </section>

    <section v-if="previewLineageRoots.length" class="transfer-card offline-lineage-panel">
      <div class="offline-lineage-toolbar">
        <div class="lineage-heading">
          <strong>配置包血缘</strong>
          <span>血缘来自离线包清单，不依赖目标环境现有配置。</span>
        </div>
        <el-button v-if="largeLineage" size="small" @click="lineageExpanded = !lineageExpanded">
          {{ lineageExpanded ? '收起血缘图' : '展开血缘图（' + previewLineageRoots.length + ' 项）' }}
        </el-button>
        <el-select v-if="isProjectSet" :model-value="selectedLineageProject" size="small" aria-label="选择血缘项目" @update:model-value="selectLineageProject">
          <el-option v-for="project in setResult.projects" :key="project.code" :label="project.code" :value="project.code" />
        </el-select>
        <el-select v-if="!largeLineage || lineageExpanded" v-model="selectedLineageRoot" filterable size="small" aria-label="选择血缘起点">
          <el-option v-for="root in previewLineageRoots" :key="root.key" :label="root.label" :value="root.key" />
        </el-select>
      </div>
      <lineage-graph v-if="(!largeLineage || lineageExpanded) && offlineLineageGraph" embedded package-only :initial-graph="offlineLineageGraph" />
    </section>

    <section v-if="preview" class="transfer-card preview-card">
      <div class="card-heading">
        <div>
          <span class="card-kicker">PREVIEW</span>
          <h2>导入预检</h2>
        </div>
        <el-tag :type="previewDifferences.length ? 'warning' : 'success'">
          {{ previewDifferences.length ? previewDifferences.length + ' 项差异待核对' : '配置比较完成' }}
        </el-tag>
      </div>
      <el-alert v-if="preview.permissionIssues?.length" type="warning" title="目标权限待补充" :closable="false">
        <ul><li v-for="issue in preview.permissionIssues" :key="issue">{{ issue }}</li></ul>
      </el-alert>
      <div class="preview-summary">
        <span>资源 {{ preview.resources?.length || 0 }} 个</span>
        <span>根节点 {{ preview.roots?.length || 0 }} 个</span>
        <span>名单数据：不包含</span>
        <span>包摘要：{{ preview.packageDigest }}</span>
      </div>
      <div v-if="preview.resources?.length" class="selected-resource-list">
        <div class="selected-resource-list__heading">
          <strong>选择要导入的内容</strong>
          <span>取消勾选的资源会转为外部关联，导入时需要在下方选择目标内容。</span>
        </div>
        <el-checkbox-group v-model="selectedResourceKeysDraft" class="selected-resource-list__items">
          <div v-for="item in resourcePageRows" :key="item.key" class="resource-review-row">
            <el-checkbox :value="item.key">
              {{ item.resourceCode || item.key }} · {{ item.resourceType }}
            </el-checkbox>
            <span v-if="item.pageSettingCount">附属配置 {{ item.pageSettingCount }} 项</span>
            <el-tag v-if="item.reused && item.targetId != null" size="small" type="success">
              {{ String(item.targetId) === '0' ? '映射到全局' : '复用目标 ID ' + item.targetId }}
            </el-tag>
            <template v-else>
              <el-tag v-if="item.recommendedAction === 'REUSE'" size="small" type="success">系统建议复用</el-tag>
              <span v-if="item.existingResourceKey" class="resource-reuse-target">目标候选：{{ item.existingResourceKey }}</span>
            </template>
          </div>
        </el-checkbox-group>
        <el-pagination v-if="preview.resources.length > reviewPageSize" v-model:current-page="resourcePage"
          :total="preview.resources.length" :page-size="reviewPageSize" :pager-count="5" size="small" layout="total, prev, pager, next" />
      </div>
      <transfer-association-panel
        :associations="preview.associations || []"
        :resource-bindings="resourceBindingsDraft"
        :field-bindings="fieldBindingsDraft"
        @update:resource-bindings="resourceBindingsDraft = $event"
        @update:field-bindings="fieldBindingsDraft = $event"
        @search="searchAssociationCandidates"
      />
      <section v-if="preview.versionAssociations?.length" class="version-associations">
        <h3>版本依赖映射</h3>
        <p>逐项选择目标环境已有的已发布版本及字段。版本号和数字 ID 相同不代表同一内容；选择后需重新预检。导入不会覆盖所选目标版本。</p>
        <div v-for="source in preview.versionAssociations" :key="source.referenceKey">
          <span v-if="source.includedLatest">跟随目标环境发布的最新版 · {{ source.ownerCode || source.includedLatest }}</span>
          <span v-else-if="source.includedModel">使用随包固定版本 · {{ source.label || source.ownerCode || source.refType }}</span>
          <transfer-version-binding-row v-else :source="source" :model-value="versionBindingsDraft[source.referenceKey] || {}" :disabled="applying || previewing" @update:model-value="versionBindingsDraft[source.referenceKey] = $event" />
        </div>
      </section>
      <el-table v-if="previewDifferences.length" :data="differencePageRows" size="small" class="transfer-table">
        <el-table-column prop="resourceType" label="资源类型" width="150" />
        <el-table-column prop="resourceCode" label="编码" min-width="180" />
        <el-table-column prop="conflictType" label="冲突" width="180" />
        <el-table-column label="建议" width="150">
          <template #default="{ row }">{{ row.conflictType === 'TYPE_CONFLICT' || row.conflictType === 'RULE_CODE_CONFLICT' ? '另行新增' : '在核对表中比对版本' }}</template>
        </el-table-column>
        <el-table-column label="处理说明" min-width="260">
          <template #default="{ row }">{{ conflictMessage(row) }}</template>
        </el-table-column>
      </el-table>
      <el-pagination v-if="previewDifferences.length > reviewPageSize" v-model:current-page="differencePage"
        :total="previewDifferences.length" :page-size="reviewPageSize" :pager-count="5" size="small" layout="total, prev, pager, next" />
      <el-alert v-if="preview.warnings?.length" type="warning" :closable="false" title="导入包存在提示" class="preview-warning">
        <template #default><ul><li v-for="warning in preview.warnings" :key="warning">{{ warning }}</li></ul></template>
      </el-alert>
      <div v-if="previewFunctionJars.length" class="preview-warning">
        <strong>随包函数扩展</strong>
        <ul><li v-for="jar in previewFunctionJars" :key="jar"><code>{{ jar }}</code></li></ul>
      </div>
      <transfer-environment-review :resources="preview.resources" />
    </section>

      </el-tab-pane>
      <el-tab-pane v-if="canManagePython" lazy label="Python 环境迁移" name="python">
        <transfer-python-environments />
      </el-tab-pane>
      <el-tab-pane lazy label="迁移日志" name="logs">
        <el-radio-group v-model="recordType" aria-label="迁移记录类型" class="record-tabs">
          <el-radio-button value="logs">操作日志</el-radio-button>
          <el-radio-button value="plans">我提交的导入包</el-radio-button>
        </el-radio-group>
        <transfer-plan-history v-if="recordType === 'plans' && activeTab === 'logs'" class="transfer-card" @open="openPlan" />
        <section v-if="recordType === 'logs'" class="transfer-card transfer-log-card">
          <div class="uiue-search-container uiue-filter-toolbar">
            <el-form inline size="small" @submit.prevent @keyup.enter="searchLogs">
              <el-form-item label="操作类型">
                <el-select v-model="logFilters.operationType" clearable placeholder="全部操作">
                  <el-option label="导入" value="IMPORT" /><el-option label="导出" value="EXPORT" />
                </el-select>
              </el-form-item>
              <el-form-item label="状态">
                <el-select v-model="logFilters.status" clearable placeholder="全部状态">
                  <el-option label="成功" value="SUCCESS" /><el-option label="失败" value="FAILED" />
                </el-select>
              </el-form-item>
              <el-form-item label="关键词" class="log-keyword">
                <remote-filter-select v-model:value="logFilters.keyword" allow-free-input
                  :fetch-options="fetchLogOptions" :option-fields="['operator', 'packageDigest', 'errorMessage']"
                  placeholder="操作人、包摘要、资源或日志内容" />
              </el-form-item>
              <el-form-item>
                <el-button type="primary" @click="searchLogs">查询</el-button>
                <el-button @click="resetLogFilters">重置</el-button>
              </el-form-item>
            </el-form>
            <div class="uiue-btn-bar"><div class="btn-right">
              <el-button size="small" :loading="logsLoading" @click="loadLogs">刷新</el-button>
            </div></div>
          </div>
          <el-alert v-if="logLoadError" :title="logLoadError" type="error" :closable="false" show-icon />
          <el-table :aria-busy="logsLoading" :data="logs" size="small" class="transfer-table"
            :empty-text="logLoadError || (logsLoading ? '正在加载…' : '暂无匹配的迁移日志')">
            <el-table-column prop="operationType" label="操作" width="100">
              <template #default="{ row }">{{ row.operationType === 'EXPORT' ? '导出' : '导入' }}</template>
            </el-table-column>
            <el-table-column prop="status" label="状态" width="100">
              <template #default="{ row }"><el-tag :type="row.status === 'SUCCESS' ? 'success' : 'danger'" size="small">{{ row.status === 'SUCCESS' ? '成功' : '失败' }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="operator" label="操作人" width="140" show-overflow-tooltip />
            <el-table-column prop="resourceCount" label="资源数量" width="100" />
            <el-table-column prop="packageDigest" label="包摘要" min-width="220" show-overflow-tooltip />
            <el-table-column prop="createTime" label="时间" width="180" />
            <el-table-column label="操作" width="80" fixed="right">
              <template #default="{ row }"><el-button link type="primary" size="small" @click="openLogDetail(row)">查看</el-button></template>
            </el-table-column>
          </el-table>
          <el-pagination :current-page="logPageNum" :page-size="logPageSize" :total="logTotal" size="small" layout="total, prev, pager, next" @current-change="changeLogPage" />
        </section>
      </el-tab-pane>
    </el-tabs>

    <transfer-environment-dialog ref="exportCredentials" @export="exportWithCredentials" />
    <transfer-import-review ref="resourceReview" :busy="applying || previewing" :activity="importActivity" :python-error="pythonError"
      @submit="submitReview" @search="searchAssociationCandidates" @recheck-python="recheckPython" />
    <el-dialog v-if="pageActive" v-model="planVisible" title="迁移申请详情" width="min(960px, 94vw)" destroy-on-close>
      <transfer-plan-receipt v-if="planVisible && planId" :id="planId" />
    </el-dialog>
    <el-dialog v-if="pageActive" v-model="logDetailVisible" title="迁移日志详情" width="900px">
      <el-alert v-if="logDetailError" type="warning" :title="logDetailError" :closable="false">
        <el-button link @click="openLogDetail({ id: selectedLogId })">重新加载日志与血缘</el-button>
      </el-alert>
      <el-alert v-if="logDetail" :description="logDetail.errorMessage || undefined" :type="logDetail.status === 'SUCCESS' ? 'success' : 'warning'" :closable="false" :title="`${logDetail.operationType === 'EXPORT' ? '导出' : '导入'} · ${logDetail.status}`" />
      <pre v-if="logDetail" class="result-json">{{ logDetail.contentJson || '{}' }}</pre>
      <section class="log-lineage-section">
        <div class="inline-lineage-toolbar"><strong>本次迁移血缘</strong><span v-if="!logDetailError && !logLineageLoading && !logLineage?.nodes?.length">日志中没有可用血缘，缺失内容已跳过。</span></div>
        <lineage-graph v-if="logLineage?.nodes?.length" embedded :initial-graph="logLineage" />
        <div v-else-if="logLineageLoading" class="lineage-loading">正在生成血缘图…</div>
      </section>
    </el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeError } from '@/utils/reservedContentCode'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import TransferVersionBindingRow from '@/components/transfer/TransferVersionBindingRow.vue'
import TransferEnvironmentReview from '@/components/transfer/TransferEnvironmentReview.vue'
import TransferPythonEnvironments from '@/components/transfer/TransferPythonEnvironments.vue'
import TransferSftpOptions from '@/components/transfer/TransferSftpOptions.vue'
import ResourceVersionSelect from '@/components/common/ResourceVersionSelect.vue'
import { ElMessage } from 'element-plus'
import { transferProjectSet, exportResourceTransfer, previewResourceTransfer, listTransferResources, listTransferResourceFields, listTransferLogs, getTransferLog, getTransferLogLineage } from '@/api/transfer'
import { getLineageGraph } from '@/api/lineage'
import { listProjects } from '@/api/project'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import { normalizeProjectId } from '@/utils/projectContext'
import LineageGraph from '@/views/lineage/LineageGraph.vue'
import TransferAssociationPanel from '@/components/transfer/TransferAssociationPanel.vue'
import { hasPermission } from '@/security/permissionState'
import { resourceViewPermission } from '@/security/pickerAccess'
import TransferActivity from '@/components/transfer/TransferActivity.vue'
import TransferPlanHistory from '@/components/transfer/TransferPlanHistory.vue'
import TransferPlanReceipt from '@/components/transfer/TransferPlanReceipt.vue'
import request from '@/api/request'
import TransferEnvironmentDialog from '@/components/transfer/TransferEnvironmentDialog.vue'
import TransferImportReview from '@/components/transfer/TransferImportReview.vue'
import TransferSkippedResources from '@/components/transfer/TransferSkippedResources.vue'
import { startActivity, endActivity, executeTransferTask, downloadTransfer, saveTransferDownload, transferSize } from '@/api/transferTask'

const RESOURCE_TYPES = [
  { value: 'PROJECT', label: '项目' },
  { value: 'RULE', label: '规则' },
  { value: 'VARIABLE', label: '变量/常量' },
  { value: 'DATA_OBJECT', label: '数据对象' },
  { value: 'FUNCTION', label: '函数' },
  { value: 'DATABASE', label: '数据库' },
  { value: 'SFTP', label: 'SFTP 数据源' },
  { value: 'EXTERNAL_DATASOURCE', label: '外数数据源' },
  { value: 'EXTERNAL_API', label: '外数 API' },
  { value: 'LIST_LIBRARY', label: '名单配置' },
  { value: 'MODEL', label: '模型' },
  { value: 'EXPERIMENT', label: '分流实验' },
  { value: 'FIELD_VALIDATION', label: '字段校验规则' },
  { value: 'BILLING_CONFIG', label: '计费项' }
]

const emptyLogFilters = () => ({ operationType: '', status: '', keyword: '' })

const LINEAGE_TYPES = { DATABASE: 'DB', SFTP: 'SFTP', EXTERNAL_DATASOURCE: 'DATASOURCE', EXTERNAL_API: 'API', LIST_LIBRARY: 'LIST' }

const newRoot = (key, fetch) => ({
  key, resourceType: 'RULE', resourceId: '', versionSelection: { versionMode: 'LATEST', versionId: null },
  versionLabel: '最新版（当前生产）', loadError: '', requestId: 0, fetchOptions: params => fetch(key, params),
  lineageRequestId: 0, lineageGraph: null, lineageLoading: false, lineageError: '',
})

export default {
  created() { if (this.activeTab === 'logs') this.loadLogs() },
  mixins: [pageTabState('activeTab', vm => vm.canManagePython ? ['transfer', 'python', 'logs'] : ['transfer', 'logs'])],
  name: 'OfflineTransfer',
  components: { TransferEnvironmentDialog, TransferPythonEnvironments, TransferSftpOptions, TransferPlanHistory, TransferPlanReceipt, TransferImportReview, TransferActivity, TransferSkippedResources, DismissibleGuidance, RemoteFilterSelect, ProjectResourceSelect, LineageGraph, TransferAssociationPanel, TransferVersionBindingRow, TransferEnvironmentReview, ResourceVersionSelect },
  data() {
    return {
      roots: [newRoot(1, this.fetchRootOptionsByKey)],
      nextRootKey: 2,
      exporting: false,
      includeCredentials: false,
      pendingExport: null,
      exportActivity: null,
      importActivity: null,
      pageActive: true,
      exportOnlySelected: false,
      sftpOptions: {},
      readingBaseline: false,
      sftpSummary: null,
      exportError: '',
      previewing: false,
      applying: false,
      importFile: null,
      setResult: null,
      inspecting: false, inventory: [], skippedProjects: [], memberCodesDraft: {}, memberNamesDraft: {}, globalMode: 'GLOBAL', globalTarget: null, globalCode: '', globalName: '', planReceipt: null,
      setMemberCodes: [],
      setTargetsDraft: Object.create(null),
      preview: null,
      previewFile: null,
      reviewedPreview: null,
      previewOptionsSignature: '',
      previewRequestId: 0,
      previewError: '',
      pythonError: '',
      resourcePage: 1,
      differencePage: 1,
      reviewPageSize: DEFAULT_TABLE_PAGE_SIZE,
      lineageExpanded: false,
      activeTab: 'transfer', recordType: 'logs', planId: null, planVisible: false,
      logs: [], logsLoading: false, logTotal: 0, logPageNum: 1, logPageSize: DEFAULT_TABLE_PAGE_SIZE,
      logFilters: emptyLogFilters(), appliedLogFilters: {}, logRequestId: 0, logLoadError: '',
      logDetail: null,
      logDetailRequestId: 0,
      logDetailError: '',
      selectedLogId: null,
      logDetailVisible: false,
      logLineage: null,
      logLineageLoading: false,
      selectedLineageRoot: '',
      selectedLineageProject: '',
      selectedExportRootKey: '',
      options: {
        targetScope: 'PROJECT', targetProjectId: '', createProject: false,
        projectCode: '', projectName: '', publishRules: false, skipTestCases: false, suffix: '_imported',
        selectedResourceKeys: [], resourceBindings: {}, fieldBindings: {}
      },
      selectedResourceKeysDraft: [],
      resourceBindingsDraft: {},
      fieldBindingsDraft: {},
      versionBindingsDraft: {},
    }
  },
  computed: {
    canManagePython() { return hasPermission('model:python-code') },
    attachmentRows() {
      const rows = this.isProjectSet ? (this.setResult?.projects || []).flatMap(item => item.reviewRows || []) : (this.preview?.resources || [])
      return rows.filter(item => item.selectedAction !== 'SKIP')
    },
    fileSnapshots() { return this.attachmentRows.map(item => item.sftpFile).filter(Boolean) },
    pythonEnvironments() {
      const unique = new Map()
      for (const { pythonEnvironment: env } of this.attachmentRows) {
        if (env) unique.set(env.envDigest + ':' + env.projectId, env)
      }
      return [...unique.values()]
    },
    requiresSetup() {
      return this.pythonEnvironments.some(env => !env.active)
        || this.attachmentRows.some(row => row.sftpFile && row.environmentChecks?.some(check => check.status === 'MISSING'))
    },
    inspectFailed() { return this.importActivity?.status === 'failed' && this.importActivity?.inspection },
    canReview() { return Boolean(this.reviewIsCurrent && this.hasCurrentReviewRows && !this.preview?.modelScanIssue) },
    importStep() {
      if (!this.importFile || this.inspecting || this.inspectFailed) return 0
      if (this.planReceipt) return 4
      if (this.applying) return 3
      return (this.isProjectSet ? this.setReviewAvailable : this.canReview) ? 2 : 1
    },
    scopeSignature() {
      const { targetScope, createProject, targetProjectId, projectCode } = this.options
      return JSON.stringify([targetScope, createProject, targetProjectId, projectCode, this.selectedSetTargets(), this.scopeDecisions()])
    },
    setMembers() {
      if (!this.setResult) return this.setMemberCodes.map(code => ({ code }))
      return this.setMemberCodes.map(code => {
        const project=this.setResult.projects.find(p=>p.code===code) || {code}
        const counts = new Map()
        for (const message of project.issues || []) counts.set(message, (counts.get(message) || 0) + 1)
        return { ...project, issueCounts: [...counts] }
      })
    },
    setTargetIssue() {
      if (this.globalMode === 'EXISTING' && !this.globalTarget) return '请选择独立全局内容的目标项目'
      if (this.globalMode === 'NEW' && !this.globalCode.trim()) return '请填写独立全局内容的目标项目编码'
      if (this.inventory.length && this.inventory.every(member => this.skippedProjects.includes(member.code))) return '请至少保留一个项目'
      const selected = new Set()
      for (const [code, value] of Object.entries(this.setTargetsDraft)) {
        if(this.skippedProjects.includes(code))continue
        const id = normalizeProjectId(value)
        if (!id) return `请选择 ${code} 要更新的目标项目`
        if (selected.has(id)) return '多个合集成员不能更新同一个目标项目'
        selected.add(id)
      }
      return ''
    },
    setReviewAvailable() { return this.setResult?.projects?.some(project => project.reviewRows?.length && !this.skippedProjects.includes(project.code)) },
    hasCurrentReviewRows() { return Boolean(this.preview?.resources?.length) },
    largeLineage() { return this.previewLineageRoots.length > 100 },
    resourcePageRows() {
      return this.preview.resources.slice((this.resourcePage - 1) * this.reviewPageSize, this.resourcePage * this.reviewPageSize)
    },
    differencePageRows() {
      return this.previewDifferences.slice((this.differencePage - 1) * this.reviewPageSize, this.differencePage * this.reviewPageSize)
    },
    reviewIsCurrent() { return this.importFile === this.previewFile && this.preview?.packageDigest && this.optionsSignature === this.previewOptionsSignature },
    isProjectSet() { return this.importFile?.name?.toLowerCase().endsWith('.project-set.zip') },
    resourceTypes() { return RESOURCE_TYPES.filter(item => hasPermission(resourceViewPermission(item.value))) },
    previewDifferences() {
      return (this.preview?.conflicts || []).filter(item => item.conflictType !== 'IDENTICAL' || item.recommendedAction !== 'REUSE')
    },
    optionsSignature() { return JSON.stringify(this.normalizedOptions()) },
    hasCurrentPreview() {
      return Boolean(this.preview && !this.previewing && this.importFile === this.previewFile
        && this.optionsSignature === this.previewOptionsSignature && !this.preview.permissionIssues?.length && !this.preview.missingFunctionLibraries?.length && !this.preview.modelScanIssue
        && !(this.preview.conflicts || []).some(row => ['FUNCTION_UPDATE_REQUIRED', 'FUNCTION_INCOMPATIBLE'].includes(row.conflictType))
        && (this.preview.versionAssociations || []).every(row => row.valid))
    },
    previewFunctionJars() {
      return [...new Set((this.preview?.resources || []).map(resource => resource.functionJar).filter(Boolean))]
    },
    lineagePreview() {
      if (!this.isProjectSet) return this.preview
      return this.setResult?.projects?.find(project => project.code === this.selectedLineageProject)?.lineage
    },
    previewLineageRoots() {
      const resources = this.lineagePreview?.resources || []
      return resources.map(item => ({ key: item.key, label: `${item.resourceCode || item.key} · ${item.resourceType}${this.resourceVersionLabel(item) ? ` · ${this.resourceVersionLabel(item)}` : ''}` }))
    },
    exportLineageRoots() {
      return this.roots.filter(item => item.resourceId).map(item => ({
        key: item.key,
        label: `${item.resourceType} · ${item.resourceId} · ${item.versionLabel || '最新版（当前生产）'}`,
      }))
    },
    selectedExportRoot() {
      return this.roots.find(root => root.resourceId && root.key === this.selectedExportRootKey)
        || this.roots.find(root => root.resourceId)
    },
    exportLineageGraph() {
      return this.selectedExportRoot?.lineageGraph || null
    },
    offlineLineageGraph() {
      if (!this.lineagePreview || !this.selectedLineageRoot) return null
      const resources = this.lineagePreview.resources || []
      const selected = resources.find(item => item.key === this.selectedLineageRoot)
      if (!selected) return null
      const typeMap = { PROJECT: 'PROJECT', RULE: 'RULE', VARIABLE: 'VARIABLE', DATA_OBJECT: 'DATA_OBJECT', FUNCTION: 'FUNCTION', DATABASE: 'DB', SFTP: 'SFTP', EXTERNAL_DATASOURCE: 'DATASOURCE', EXTERNAL_API: 'API', LIST_LIBRARY: 'LIST', MODEL: 'MODEL', EXPERIMENT: 'EXPERIMENT', RULE_VERSION: 'RULE' }
      const nodeMap = new Map(resources.map(item => [item.key, {
        id: item.key, type: typeMap[item.resourceType] || item.resourceType,
        label: item.resourceCode || item.key, code: item.resourceCode || item.key,
        refId: item.sourceResourceId,
        versionLabel: this.resourceVersionLabel(item),
      }]))
      const edges = resources.flatMap(item => (item.references || []).map(reference => ({
        from: reference.targetKey, to: item.key, label: reference.path || '依赖',
      })))
      const neighbors = new Map()
      const link = (from, to) => {
        if (!neighbors.has(from)) neighbors.set(from, [])
        neighbors.get(from).push(to)
      }
      for (const { from, to } of edges) { link(from, to); link(to, from) }
      const related = new Set([selected.key])
      for (const key of related) {
        for (const neighbor of neighbors.get(key) || []) related.add(neighbor)
      }
      return {
        startNode: nodeMap.get(selected.key),
        nodes: [...related].map(key => nodeMap.get(key)).filter(Boolean),
        edges: edges.filter(edge => related.has(edge.from) && related.has(edge.to)
          && nodeMap.has(edge.from) && nodeMap.has(edge.to)),
      }
    }
  },
  watch: {
    logDetailVisible(visible) { if (!visible) this.logDetailRequestId++ },
    recordType(value) { if (value === 'logs') this.loadLogs() },
    scopeSignature: { flush: 'sync', handler() {
      this.resetTargetBindings()
      this.invalidatePreview()
    } },
    optionsSignature() { this.planReceipt = null },
    setTargetsDraft: { deep: true, flush: 'sync', handler() { this.invalidatePreview() } },
    options: { deep: true, flush: 'sync', handler() { this.invalidatePreview() } },
  },
  activated() { this.pageActive = true },
  deactivated() {
    this.planVisible = false
    this.pageActive = false
    this.logDetailVisible = false
  },
  beforeUnmount() {
    this.exportActivity?.controller.abort()
    this.importActivity?.controller.abort()
    this.importFile = null
    this.invalidatePreview()
    this.logRequestId++
    this.logDetailRequestId++
  },
  methods: {
    reservedCodeError,
    transferSize,
    showApplications() {
      this.recordType = 'plans'
      this.activeTab = 'logs'
    },
    openPlan(id) { this.planId = id; this.planVisible = true },
    onTabChange(tab) { if (tab === 'logs' && this.recordType === 'logs') this.loadLogs() },
    logQuery(keyword) {
      return {
        operationType: this.logFilters.operationType || undefined,
        status: this.logFilters.status || undefined,
        keyword: keyword.trim() || undefined,
      }
    },
    fetchLogOptions({ query, pageNum, pageSize }) {
      return listTransferLogs({ ...this.logQuery(query), pageNum, pageSize, summaryOnly: true })
    },
    searchLogs() {
      this.appliedLogFilters = this.logQuery(this.logFilters.keyword)
      this.logPageNum = 1
      return this.loadLogs()
    },
    resetLogFilters() {
      this.logFilters = emptyLogFilters()
      return this.searchLogs()
    },
    changeLogPage(page) {
      if (page === this.logPageNum) return
      this.logPageNum = page
      return this.loadLogs()
    },
    async loadLogs() {
      const requestId = ++this.logRequestId
      this.logLoadError = ''
      this.logsLoading = true
      try {
        const response = await listTransferLogs({ ...this.appliedLogFilters, pageNum: this.logPageNum, pageSize: this.logPageSize, summaryOnly: true })
        if (requestId !== this.logRequestId) return
        const data = response.data || {}
        this.logs = data.records || []
        this.logTotal = data.total || 0
      } catch (error) {
        if (requestId !== this.logRequestId) return
        this.logLoadError = error.message || '迁移日志加载失败，请刷新重试'
        this.logs = []
        this.logTotal = 0
      } finally { if (requestId === this.logRequestId) this.logsLoading = false }
    },
    async openLogDetail(row) {
      const requestId = ++this.logDetailRequestId
      this.selectedLogId = row.id
      this.logDetailVisible = true
      this.logLineageLoading = true
      this.logDetail = null
      this.logLineage = null
      this.logDetailError = ''
      const [detail, lineage] = await Promise.allSettled([getTransferLog(row.id), getTransferLogLineage(row.id)])
      if (requestId !== this.logDetailRequestId || !this.logDetailVisible) return
      this.logLineageLoading = false
      if (detail.status !== 'fulfilled' || !detail.value?.data) {
        this.logDetailError = '迁移日志加载失败，请检查权限后重试'
        return
      }
      this.logDetail = detail.value.data
      if (lineage.status === 'fulfilled') this.logLineage = lineage.value?.data || null
      else this.logDetailError = '本次迁移血缘加载失败，仍可查看日志内容'
    },
    addRoot() { this.roots.push(newRoot(this.nextRootKey++, this.fetchRootOptionsByKey)) },
    removeRoot(index) { this.roots.splice(index, 1) },
    onRootTypeChange(root) {
      root.versionSelection = { versionMode: 'LATEST', versionId: null }
      root.versionLabel = '最新版（当前生产）'
      root.resourceId = ''
      root.loadError = ''
      root.requestId += 1
      this.exportError = ''
      this.loadExportLineage(root)
    },
    onRootSelectionChange(root) {
      root.versionSelection = { versionMode: 'LATEST', versionId: null }
      root.versionLabel = '最新版（当前生产）'
      this.exportError = ''
      if (root.resourceId && this.roots.some(other => other !== root && other.resourceType === root.resourceType
        && String(other.resourceId) === String(root.resourceId))) {
        root.resourceId = ''
        ElMessage.warning('该资源已添加，请选择其他资源')
      }
      if (root.resourceId) this.selectedExportRootKey = root.key
      return this.loadExportLineage(root)
    },
    packageLineageOnly(root) {
      return ['BILLING_CONFIG', 'FIELD_VALIDATION', 'EXPERIMENT'].includes(root.resourceType)
    },
    async loadExportLineage(root) {
      const requestId = ++root.lineageRequestId
      root.lineageGraph = null
      root.lineageError = ''
      root.lineageLoading = Boolean(root.resourceId) && !this.packageLineageOnly(root)
      if (!root.lineageLoading) return
      try {
        const response = await getLineageGraph({
          nodeType: LINEAGE_TYPES[root.resourceType] || root.resourceType,
          nodeId: root.resourceId,
          direction: 'ALL',
          maxDepth: 2,
        })
        if (requestId === root.lineageRequestId) root.lineageGraph = response.data?.startNode ? response.data : null
      } catch (error) {
        if (requestId === root.lineageRequestId) root.lineageError = error?.message || '源环境血缘读取失败'
      } finally {
        if (requestId === root.lineageRequestId) root.lineageLoading = false
      }
    },
    fetchRootOptionsByKey(key, params) {
      const root = this.roots.find(item => item.key === key)
      return root ? this.fetchRootOptions(root, params) : Promise.resolve({ records: [], total: 0 })
    },
    async fetchRootOptions(root, { query, pageNum, pageSize }) {
      const resourceType = root.resourceType
      const requestId = ++root.requestId
      root.loadError = ''
      try {
        const response = await listTransferResources({
          nodeType: LINEAGE_TYPES[resourceType] || resourceType, keyword: query, pageNum, pageSize
        })
        const data = response.data || {}
        const records = (data.records || []).map(item => {
          const scopeLabel = item.scope === 'GLOBAL' ? '全局'
            : item.projectName ? `${item.projectName}${item.projectCode ? ` / ${item.projectCode}` : ''}` : item.projectId ? `项目 ${item.projectId}` : '未绑定项目'
          return { id: item.id, label: resourceType === 'PROJECT' ? item.displayName : `${item.displayName} · ${scopeLabel}` }
        })
        return { ...data, records }
      } catch (error) {
        if (root.resourceType === resourceType && root.requestId === requestId) {
          root.loadError = '候选资源加载失败，请重新展开选择器或搜索重试'
        }
        throw error
      }
    },
    onRootVersionChange(root, selection) {
      if (!root || !selection) return
      root.versionLabel = selection.label || (selection.versionMode === 'LATEST' ? '最新版（当前生产）' : `指定 v${selection.version || selection.versionId}`)
    },
    resourceVersionLabel(item) {
      if (!item) return ''
      if (item.versionLabel) return item.versionLabel
      const version = item.sourceVersion ?? item.version ?? item.versionNo ?? item.configuration?.versionNo
      if (version == null) return ''
      return (item.sourceLatest === true ? '导出时最新 v' : '指定 v') + version
    },
    invalidatePreview() {
      this.resourcePage = this.differencePage = 1
      this.lineageExpanded = false
      this.planReceipt = null
      if (this.$refs.resourceReview) this.$refs.resourceReview.visible = false
      if (this.importActivity?.preview && this.importActivity.status === 'running') {
        this.importActivity.controller.abort()
        this.importActivity = null
      } else if ((this.preview || this.setResult) && this.importActivity?.preview && !this.importActivity.controller.signal.aborted) {
        endActivity(this.importActivity, 'warning', '导入选项已更改，请重新预检')
      }
      this.previewRequestId += 1
      this.preview = null
      this.reviewedPreview = null
      this.setResult = null
      this.previewFile = null
      this.previewOptionsSignature = ''
      this.previewError = ''
      this.pythonError = ''
      this.previewing = false
    },
    resetTargetBindings() {
      // 资源、字段和版本绑定仅适用于原去向。
      this.$refs.resourceReview?.resetPythonSelections?.()
      this.pythonError = ''
      this.resourceBindingsDraft = {}
      this.fieldBindingsDraft = {}
      this.versionBindingsDraft = {}
    },
    async selectFile(upload) {
      this.inspecting=false
      this.inventory = []
      this.memberCodesDraft = {}
      this.memberNamesDraft = {}
      this.skippedProjects = []
      this.planReceipt = null
      this.setResult = null
      this.setMemberCodes = []
      this.setTargetsDraft = Object.create(null)
      this.globalMode = 'GLOBAL'
      this.globalTarget = null
      this.globalCode = ''
      this.globalName = ''
      this.importActivity?.controller.abort()
      this.importActivity = null
      this.options.skipTestCases = false
      this.importFile = upload?.raw || null
      this.selectedLineageRoot = ''
      this.selectedLineageProject = ''
      this.selectedResourceKeysDraft = []
      this.resetTargetBindings()
      this.invalidatePreview()
      return this.inspectFile()
    },
    async inspectFile() {
      const file=this.importFile
      if (!file || this.inspecting || this.applying) return
      // 清单只依赖原包。编辑导入目标会使预检失效，但不应取消上传。
      const activity=startActivity('读取制品清单')
      activity.inspection = true
      this.importActivity=activity
      this.inspecting=true
      try {
        const response=await executeTransferTask({operation:this.isProjectSet?'SET_INSPECT':'INSPECT'},file,activity)
        if (file!==this.importFile || activity!==this.importActivity) return
        this.inventory=response.data?.members || []
        if(this.isProjectSet)this.setMemberCodes=this.inventory.map(member=>member.code)
        endActivity(activity,'success','项目清单已读取，请确认导入去向')
      } catch(error) {
        if(file===this.importFile && !activity.controller.signal.aborted) endActivity(activity,'failed',error.message)
      } finally { if(activity===this.importActivity)this.inspecting=false }
    },
    async fetchTargetProjects({ query, pageNum, pageSize }) {
      const response = await listProjects({ keyword: query, pageNum, pageSize })
      const data = response.data || {}
      return { ...data, records: (data.records || []).map(project => ({
        id: project.id, label: `${project.projectName} / ${project.projectCode}`
      })) }
    },
    onTargetScopeChange(scope) {
      if (scope !== 'GLOBAL') return
      this.options.createProject = false
      this.options.targetProjectId = ''
      this.options.projectCode = ''
      this.options.projectName = ''
    },
    async exportPackage() {
      if (this.exporting || this.readingBaseline) return
      this.exportError = ''
      const roots = this.roots.map(item => ({
        resourceType: item.resourceType, resourceId: item.resourceId,
        ...(item.versionSelection?.versionMode === 'FIXED'
          ? { versionMode: 'FIXED', versionId: item.versionSelection.versionId }
          : { versionMode: 'LATEST' }),
      }))
      if (!roots.length || roots.some(item => !/^[1-9]\d*$/.test(String(item.resourceId)) || BigInt(item.resourceId) > 9223372036854775807n)) {
        ElMessage.warning('请为每一行选择要导出的资源')
        return
      }
      if (new Set(roots.map(item => `${item.resourceType}:${item.resourceId}`)).size !== roots.length) {
        ElMessage.warning('导出资源重复，请移除重复项')
        return
      }
      this.sftpSummary = null
      const options = { includeDependencies: !this.exportOnlySelected, ...this.sftpOptions }
      if (!this.includeCredentials) return this.savePackage('导出配置', activity => exportResourceTransfer(roots, options, activity))
      this.exporting = true
      try {
        const { data } = await request({ url: '/rule/transfer/environment/export', method: 'post', data: { roots, ...options }, inlineError: true, timeout: 1800000 })
        if (!data?.length) { this.exportError = '所选内容没有可导出的连接凭据，请取消加密导出或调整资源范围'; return }
        this.pendingExport = { roots, options }
        this.$refs.exportCredentials.open(data, true)
      } catch (error) { this.exportError = error.message || '读取可导出字段失败' }
      finally { this.exporting = false }
    },
    exportWithCredentials(environment) {
      const { roots, options } = this.pendingExport
      this.pendingExport = null
      this.includeCredentials = false
      return this.savePackage('加密导出', activity => exportResourceTransfer(roots, { ...options, environment }, activity))
    },
    downloadAgain() {
      const { downloadId, downloadSize } = this.exportActivity || {}
      if (!downloadId || this.exporting) return
      this.exportError = ''
      return this.savePackage('重新下载', activity => downloadTransfer(downloadId, activity, downloadSize))
    },
    async savePackage(title, fetchPackage) {
      this.exporting = true
      const activity = this.exportActivity = startActivity(title)
      try {
        const response = await fetchPackage(activity)
        activity.controller.signal.throwIfAborted()
        if (activity.sftp) this.sftpSummary = activity.sftp
        const saved = saveTransferDownload(response, { onError: message => {
          if (activity !== this.exportActivity || activity.controller.signal.aborted) return
          this.exportError = message
          endActivity(activity, 'failed', message)
        } })
        endActivity(activity, 'success', saved.message ? `${transferSize(saved.size)} · ${saved.message}` : '导出完成，已开始下载配置包')
      } catch (error) {
        if (activity.controller.signal.aborted) return
        this.exportError = error.message || (activity.downloadId ? '下载失败，请重新下载原包' : '配置包生成失败，请重试')
        endActivity(activity, 'failed', this.exportError)
      } finally { this.exporting = false }
    },
    selectLineageProject(code) {
      this.lineageExpanded = false
      this.selectedLineageProject = code
      this.selectedLineageRoot = this.lineagePreview?.roots?.[0] || this.lineagePreview?.resources?.[0]?.key || ''
    },
    setMemberUpdate(code, update) {
      if (update) this.setTargetsDraft[code] = null
      else delete this.setTargetsDraft[code]
    },
    skipProject(code,value){this.skippedProjects=value?[...new Set([...this.skippedProjects,code])]:this.skippedProjects.filter(project=>project!==code)},
    scopeDecisions(rows=null){
      const projects={}
      if(this.isProjectSet || this.inventory.length>1 && this.options.targetScope === 'PROJECT')for(const member of this.inventory){
        const target=this.setTargetsDraft[member.code]
        projects[member.code]=this.skippedProjects.includes(member.code)?{mode:'SKIP'}:target
          ? {mode:'EXISTING',projectId:String(target)}
          : {mode:'NEW',code:this.memberCodesDraft[member.code] || member.code,name:this.memberNamesDraft[member.code] || member.name || member.code}
      }
      const global = { mode: this.globalMode }
      if (this.globalMode === 'EXISTING') global.projectId = this.globalTarget
      if (this.globalMode === 'NEW') Object.assign(global, { code: this.globalCode.trim(), name: this.globalName.trim() })
      return { projects, global, rows }
    },
    selectedSetTargets() {
      return Object.fromEntries(Object.entries(this.setTargetsDraft)
        .filter(([code, id]) => !this.skippedProjects.includes(code) && id)
        .map(([code, id]) => [code, String(normalizeProjectId(id))]))
    },
    openResourceReview(keep=false) {
      this.planReceipt = null
      const projects=this.isProjectSet ? (this.setResult?.projects || []) : [{code:'',reviewRows:this.preview?.resources || []}]
      const selected = new Set(this.selectedResourceKeysDraft)
      const rows=projects.filter(group=>!this.skippedProjects.includes(group.code)).flatMap(group=>(group.reviewRows || []).map(item=>{
        const typeLabel=RESOURCE_TYPES.find(t=>t.value===item.resourceType)?.label || item.resourceType
        const member=item.member || group.code, sourceCode=item.sourceProjectCode || member
        const global = String(item.destinationProjectId) === '0'
        const scopeLabel = global ? '全局' : item.destinationProjectId || item.destinationCode ? '项目' : item.scope === 'GLOBAL' ? '全局' : '项目'
        const copying = item.resourceType !== 'PROJECT' && (item.targetId != null || ['TYPE_CONFLICT', 'RULE_CODE_CONFLICT'].includes(item.conflictType))
        const suffix = this.isProjectSet ? '_imported' : this.options.suffix.trim() || '_imported'
        return {...item,initiallySelected:this.isProjectSet || selected.has(item.key),member,rowId:member+'|'+item.key,typeLabel,subtype:item.subtype || '—',
          ...(copying && { createCode: item.resourceCode + suffix, createName: (item.resourceName || item.resourceCode) + suffix }),
          ...(item.resourceType === 'PROJECT' && item.targetId == null && {
            createCode: item.destinationCode || this.memberCodesDraft[member] || this.options.projectCode || item.resourceCode,
            createName: item.destinationName || this.memberNamesDraft[member] || this.options.projectName || item.resourceName,
          }),
          bindings: this.isProjectSet ? null : { resourceBindings: this.resourceBindingsDraft, fieldBindings: this.fieldBindingsDraft, versionBindings: this.versionBindingsDraft },
          builtin:item.builtIn===true?'是':item.builtIn===false?'否':'待核对',projectCode:global ? '全局' : item.destinationCode || sourceCode || '全局',
          projectName:global ? '全局' : item.destinationName || item.sourceProjectName || sourceCode || '全局', scopeLabel,
          defaultDelivery:item.resourceType === 'RULE' && this.options.publishRules ? 'PUBLISH' : null,
          sourceVersion:item.sourceVersion || item.sourceBusinessVersion || '未声明',sourceLatest:item.sourceLatest==null?'未声明':item.sourceLatest?'是':'否',
          baselineVersion:item.targetVersion || null,comparison:item.conflictType === 'IDENTICAL' || item.reused && !item.conflictType ? '一致' : item.targetId ? '有差异' : '待新建',
          differences:item.differences || (item.changedFields || []).map(field=>({field,source:'有变更',target:'现有版本'}))}
      }))
      if (!rows.length) {
        this.previewError = '没有可送审的资源明细，请重新预检'
        return
      }
      // 仅返回同一轮预检时恢复表格，换包或重新预检不能复用旧目标和勾选。
      const source = this.isProjectSet ? this.setResult : this.preview
      this.$refs.resourceReview?.open?.(rows, keep && source === this.reviewedPreview)
      this.reviewedPreview = source
    },
    async submitReview(rows) {
      if (this.applying || !rows.length || !this.importFile) return
      this.planReceipt = null
      if (rows.some(row => !['NEW_VERSION', 'REUSE', 'CREATE'].includes(row.action))) {
        this.$refs.resourceReview?.fail?.([{ message: '迁移操作已失效，请重新预检并选择版本处理方式' }])
        return
      }
      const selected = new Set(rows.map(row => row.key))
      const unresolvedFunction = this.preview?.conflicts?.some(row => ['FUNCTION_UPDATE_REQUIRED', 'FUNCTION_INCOMPATIBLE'].includes(row.conflictType)
        && (!row.resourceKey || selected.has(row.resourceKey)))
      const invalidType = this.preview?.resources?.some(item => item.conflictType === 'TYPE_CONFLICT'
        && rows.some(row => row.key === item.key && row.action !== 'CREATE' && (!row.targetId || String(row.targetId) === String(item.targetId))))
      if (!(this.isProjectSet ? this.setResult?.digest : this.reviewIsCurrent) || this.preview?.modelScanIssue || unresolvedFunction || invalidType) {
        this.$refs.resourceReview?.fail?.([{ message: '导入目标或选项已变化，请重新预检' }])
        return
      }
      const requestId = this.previewRequestId
      const file=this.importFile, set=this.isProjectSet
      const decisions=this.scopeDecisions(rows)
      const options = set
        ? { setTargets: this.selectedSetTargets(), skipTestCases: this.options.skipTestCases, decisions }
        : { ...this.normalizedOptions(), decisions }
      if (!set) {
        // 核对表内的显式选择取代初次预检的关联建议，防止旧建议与逐行绑定冲突。
        for (const item of this.preview.resources || []) {
          for (const edge of item.associations || []) {
            delete options.resourceBindings[edge.targetKey]
            delete options.fieldBindings[edge.referenceKey]
          }
          for (const ref of item.versionAssociations || []) delete options.versionBindings[ref.referenceKey]
        }
      }
      this.applying=true
      const activity=this.importActivity=startActivity('提交迁移审批',true)
      try {
        const checked=await executeTransferTask({operation:set?'SET_PREVIEW':'PREVIEW',options},file,activity,62)
        if(file!==this.importFile || requestId!==this.previewRequestId)return
        const preview=checked.data || {}
        const issues=set ? (preview.projects || []).flatMap(project=>(project.issues || []).map(message=>{
          const row=(project.reviewRows || []).find(r=>message.includes('（'+r.key+'）') || message.includes(r.key+' ') || message.startsWith(r.resourceType+' · '+r.resourceCode+'：'))
          return row?{member:project.code,rowId:project.code+'|'+row.key,code:row.resourceCode,version:row.targetVersion,
            field:message.includes('权限')?'permission':message.includes('版本')?'association':'action',message}:{member:project.code,message}
        })) : [...(preview.problems || []), ...[...(preview.permissionIssues || []), ...(preview.missingPythonEnvironments || [])]
          .filter(message => !preview.problems?.some(issue => issue.message === message)).map(message => ({ message }))]
        if (preview.modelScanIssue) issues.push({ message: preview.modelScanIssue })
        if(issues.length || set && !preview.ready || !((set ? preview.digest : preview.packageDigest))){this.$refs.resourceReview?.fail?.(issues.length?issues:[{message:'请重新预检迁移方案'}]);endActivity(activity,'warning','请处理预检问题');return}
        if (!set && preview.packageDigest !== this.preview.packageDigest) throw new Error('预检摘要已变化，请重新核对原始 ZIP')
        const response=await executeTransferTask({operation:set?'SET_PLAN_SUBMIT':'PLAN_SUBMIT',digest:set?preview.digest:preview.packageDigest,options},file,activity)
        if (file !== this.importFile || requestId !== this.previewRequestId) return
        if(!response.data?.approvalRequestId)throw new Error('迁移审批申请未创建')
        this.planReceipt=response.data
        this.previewFile=null
        this.setResult=null
        this.$refs.resourceReview.visible=false
        endActivity(activity,'success','迁移审批申请已提交')
      }catch(error){
        if (file !== this.importFile || requestId !== this.previewRequestId) return
        this.previewError = error.message || '提交失败'
        this.$refs.resourceReview?.fail?.(error.issues || [{message:error.message || '迁移审批申请未创建'}])
        endActivity(activity,'failed',error.message || '提交失败')
      }finally{this.applying=false}
    },
    async reviewSet() {
      if (!this.isProjectSet || this.previewing || this.applying || this.setTargetIssue) return
      const file = this.importFile
      const requestId = this.previewRequestId
      const setTargets = this.selectedSetTargets()
      this.previewError = ''
      this.pythonError = ''
      this.planReceipt = null
      this.previewing = true
      this.reviewedPreview = null
      this.setResult = null
      const activity = this.importActivity = startActivity('预检项目合集', true)
      try {
        const response = this.inventory.length
          ? await executeTransferTask({ operation: 'SET_PREVIEW', options: { setTargets, skipTestCases: this.options.skipTestCases, decisions: this.scopeDecisions() } }, file, activity)
          : await transferProjectSet(file, null, activity, 98, setTargets, this.options.skipTestCases)
        if (file !== this.importFile || requestId !== this.previewRequestId) return
        if (!response.data?.digest || !Array.isArray(response.data.projects)) throw new Error('服务端未返回完整的项目合集预检结果')
        this.setResult = response.data
        this.setMemberCodes = (this.inventory.length ? this.inventory : this.setResult.projects).map(project => project.code)
        this.selectLineageProject(this.setMemberCodes[0])
        if (this.setReviewAvailable && !this.requiresSetup) this.openResourceReview()
        endActivity(activity, this.setResult.ready ? 'success' : 'warning', this.setResult.ready ? '预检通过，请核对整包送审内容' : '请处理预检问题')
      } catch (error) {
        if (file === this.importFile && !activity.controller.signal.aborted) {
          this.previewError = error.message || '项目合集预检失败'
          endActivity(activity, 'failed', this.previewError)
        }
      } finally {
        if (file === this.importFile && this.importActivity === activity) this.previewing = false
      }
    },
    async recheckPython() {
      if (this.applying || this.previewing || !this.importFile) return
      const file = this.importFile
      const requestId = this.previewRequestId
      const set = this.isProjectSet
      const options = set ? null : this.normalizedOptions()
      const signature = set ? '' : JSON.stringify(options)
      this.pythonError = ''
      this.previewing = true
      const activity = this.importActivity = startActivity('重新预检 Python 环境', true)
      try {
        if (set) {
          const setTargets = this.selectedSetTargets()
          const response = this.inventory.length
            ? await executeTransferTask({ operation: 'SET_PREVIEW', options: { setTargets, skipTestCases: this.options.skipTestCases, decisions: this.scopeDecisions() } }, file, activity)
            : await transferProjectSet(file, null, activity, 98, setTargets, this.options.skipTestCases)
          if (file !== this.importFile || requestId !== this.previewRequestId) return
          if (!response.data?.digest || !Array.isArray(response.data.projects)) throw new Error('服务端未返回完整的项目合集预检结果')
          this.setResult = response.data
          this.reviewedPreview = response.data
        } else {
          const response = await previewResourceTransfer(file, { ...options, decisions: this.scopeDecisions() }, activity)
          if (file !== this.importFile || requestId !== this.previewRequestId || signature !== this.optionsSignature) return
          if (!response.data?.packageDigest) throw new Error('预检未返回有效的配置包摘要，请重新预览冲突')
          this.preview = response.data
          this.previewFile = file
          this.previewOptionsSignature = this.optionsSignature
          this.reviewedPreview = response.data
        }
        this.openResourceReview(true)
        endActivity(activity, this.requiresSetup ? 'warning' : 'success', this.requiresSetup ? '请继续核对 Python 环境' : 'Python 环境已更新')
      } catch (error) {
        if (file === this.importFile && requestId === this.previewRequestId && !activity.controller.signal.aborted) {
          this.pythonError = error.message || '重新预检 Python 环境失败'
          endActivity(activity, 'failed', this.pythonError)
        }
      } finally {
        if (file === this.importFile && this.importActivity === activity) this.previewing = false
      }
    },
    async previewPackage() {
      if (this.applying || !this.importFile) return
      if (this.preview?.resources?.length && !this.selectedResourceKeysDraft.length) {
        ElMessage.warning('请至少选择一项要导入的内容')
        return
      }
      this.invalidatePreview()
      if (!this.validateTargetOptions()) return
      const requestId = this.previewRequestId
      const file = this.importFile
      const options = this.normalizedOptions()
      const signature = JSON.stringify(options)
      this.previewing = true
      const activity = this.importActivity = startActivity('预览冲突', true)
      try {
        const response = await previewResourceTransfer(file, { ...options, decisions: this.scopeDecisions() }, activity)
        if (requestId !== this.previewRequestId || file !== this.importFile) return
        if (signature !== this.optionsSignature) {
          endActivity(activity, 'warning', '导入选项已更改，请重新预览冲突')
          return
        }
        if (!response.data?.packageDigest) throw new Error('预检未返回有效的配置包摘要，请重新预览冲突')
        this.preview = response.data
        this.selectedResourceKeysDraft = (response.data.selectedResourceKeys
          || (response.data.resources || []).map((item) => item.key)).slice()
        this.resourceBindingsDraft = { ...(this.options.resourceBindings || {}), ...this.resourceBindingsDraft }
        for (const edge of this.preview.associations || []) {
          if (edge.sameCodeCandidateCount === 1 && edge.suggestedTargetId && this.resourceBindingsDraft[edge.targetKey] == null) {
            this.resourceBindingsDraft[edge.targetKey] = String(edge.suggestedTargetId)
          }
        }
        this.fieldBindingsDraft = { ...(this.options.fieldBindings || {}), ...this.fieldBindingsDraft }
        this.selectedLineageRoot = response.data.roots?.[0]
          || response.data.resources?.[0]?.key || ''
        this.previewFile = file
        // 服务端回填的资源选择和处理策略属于本次预检结果；后续手工修改仍使签名失效。
        this.previewOptionsSignature = this.optionsSignature
        if(this.hasCurrentReviewRows && !this.preview.modelScanIssue && !this.requiresSetup)this.openResourceReview()
        const count = this.previewDifferences.length
        endActivity(activity, this.preview.permissionIssues?.length || this.preview.modelScanIssue || count ? 'warning' : 'success',
          this.preview.permissionIssues?.[0] || this.preview.modelScanIssue || (count ? `预检完成，有 ${count} 项差异待核对` : '预检完成，请核对导入选项'))
      } catch (error) {
        if (requestId === this.previewRequestId) {
          this.previewError = error.message || '预检失败，请重新预览冲突'
          endActivity(activity, 'failed', this.previewError)
        }
      } finally {
        if (requestId === this.previewRequestId) this.previewing = false
      }
    },
    normalizedOptions() {
      const singleTarget = this.inventory.length < 2 && this.options.targetScope === 'PROJECT'
      const createProject = singleTarget && Boolean(this.options.createProject)
      return {
        targetScope: this.options.targetScope,
        skipTestCases: this.options.skipTestCases,
        suffix: this.options.suffix,
        createProject,
        targetProjectId: singleTarget && !createProject && this.options.targetProjectId
          ? this.options.targetProjectId : null,
        projectCode: createProject ? this.options.projectCode.trim() : null,
        projectName: createProject ? this.options.projectName.trim() : null,
        projectBindings: {},
        publishRules: Boolean(this.options.publishRules),
        selectedResourceKeys: this.selectedResourceKeysDraft.slice(),
        variablePolicy: 'REUSE', resourcePolicy: 'REUSE', resourceActions: {},
        resourceBindings: { ...this.resourceBindingsDraft },
        fieldBindings: { ...this.fieldBindingsDraft },
        versionBindings: { ...this.versionBindingsDraft },
      }
    },
    async searchAssociationCandidates(association, original) {
      if (!association) return
      const target = original || (this.preview?.associations || []).find(item => item.referenceKey === association.referenceKey)
      if (!target) return
      const query = (target.searchId || 0) + 1
      target.searchId = query
      target.fieldCandidates = []
      const targetResourceId = Object.hasOwn(association, 'targetResourceId')
        ? association.targetResourceId : this.resourceBindingsDraft[association.targetKey]
      try {
        const response = await listTransferResources({
          nodeType: LINEAGE_TYPES[association.targetResourceType] || association.targetResourceType,
          keyword: association.targetCode || '',
          pageNum: 1,
          pageSize: 50,
        })
        const data = response.data || {}
        const candidates = (data.records || []).map((item) => ({
          id: item.id,
          code: item.code || item.resourceCode,
          name: item.displayName || item.name,
          projectId: item.projectId,
          fields: item.fields || [],
        }))
        if (target.searchId !== query) return
        target.candidates = candidates
        if (target.childPath && targetResourceId) {
          const fieldsResponse = await listTransferResourceFields(association.targetResourceType, targetResourceId)
          if (target.searchId === query) target.fieldCandidates = fieldsResponse.data || []
        }
      } catch (error) {
        if (target.searchId === query) ElMessage.error(error.message || '加载关联候选失败')
      }
    },
    conflictMessage(row) {
      if (row.conflictType === 'TYPE_CONFLICT') return '同码目标类型不同，请选择其他兼容资源或另行新增'
      if (row.conflictType === 'RULE_CODE_CONFLICT') return '其他项目已使用此规则编码，请核对新增编码或选择目标项目中的资源'
      if (/覆盖/.test(row.message || '') || ['OVERWRITE', 'OVERWRITE_FIXED'].includes(row.recommendedAction))
        return '内容一致时复用已发布版本，否则新增独立版本。已有资源保持当前生产版'
      return row.message
    },
    validateTargetOptions() {
      if(this.globalMode==='EXISTING' && !this.globalTarget){ElMessage.warning('请选择独立全局内容的目标项目');return false}
      if(this.globalMode==='NEW' && !this.globalCode.trim()){ElMessage.warning('请填写独立全局内容的目标项目编码');return false}
      if(this.inventory.length>1 && !this.isProjectSet && this.options.targetScope === 'PROJECT'){
        if(this.setTargetIssue){ElMessage.warning(this.setTargetIssue);return false}
        return this.inventory.some(member=>!this.skippedProjects.includes(member.code))
      }
      if (this.options.targetScope === 'PROJECT' && this.options.createProject) {
        const error = reservedCodeError(this.options.projectCode)
        if (error) { this.$message.warning(error); return false }
      }
      if (this.options.targetScope === 'PROJECT' && !this.options.createProject
        && !/^[1-9]\d*$/.test(String(this.options.targetProjectId || ''))) {
        ElMessage.warning('项目级导入请选择目标项目，或勾选导入时新建项目')
        return false
      }
      if (this.options.targetScope === 'PROJECT' && this.options.createProject && !this.options.projectCode.trim()) {
        ElMessage.warning('新建项目请填写项目编码')
        return false
      }
      return true
    }
  }
}
</script>

<style scoped>
.export-badges { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.transfer-page { padding-bottom: 36px; }
.record-tabs { margin-bottom: 12px; }
.transfer-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.2fr); gap: 16px; align-items: start; }
.import-card { container: import-card / inline-size; }
.import-card :deep(.el-checkbox) { height: auto; min-height: 32px; white-space: normal; }
.import-card :deep(.el-checkbox__label), .upload-copy { white-space: normal; overflow-wrap: anywhere; line-height: 1.5; }
.import-card :deep(.el-upload-dragger) { padding: 16px; }
.import-stages { display: flex; flex-wrap: wrap; gap: 8px 16px; padding: 0; margin: 16px 0; list-style: none; }
.import-stages li { display: flex; align-items: center; gap: 6px; font-size: 13px; color: var(--el-text-color-secondary); }
.import-stages li span { display: grid; place-items: center; width: 20px; height: 20px; border-radius: 50%; background: var(--el-fill-color); font-size: 12px; }
.import-stages [aria-current] { color: var(--el-color-primary); font-weight: 600; }
.import-stages [aria-current] span { background: var(--el-color-primary); color: var(--el-color-white); }
.import-stages .complete span { color: var(--el-color-success); background: var(--el-color-success-light-9); }
.download-again { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
.download-again span, .selection-count { color: var(--el-text-color-secondary); font-size: 12px; margin-right: auto; }
.global-target { margin-top: 12px; }
.transfer-card { min-width: 0; background: var(--el-bg-color-overlay); border: 1px solid var(--el-border-color-light); border-radius: 14px; padding: 20px; box-shadow: 0 8px 28px rgba(15, 23, 42, .05); }
.export-card { min-width: 0; container: export-card / inline-size; }
.export-card .card-heading, .export-card .card-actions, .export-card .inline-lineage-toolbar { flex-wrap: wrap; }
.export-card .inline-lineage-toolbar :deep(.el-select) { max-width: 100%; }
.export-card :deep(.el-checkbox) { height: auto; white-space: normal; }
.export-card :deep(.el-checkbox__label) { white-space: normal; line-height: 1.5; }
.transfer-tabs { margin-top: 4px; }
.transfer-tabs :deep(.el-tabs__content) { overflow: visible; }
.transfer-log-card { margin-top: 12px; }
.transfer-log-card .log-keyword { width: 320px; max-width: 100%; }
.transfer-log-card .el-form-item :deep(.el-select) { width: 120px; }
@media (max-width: 560px) {
  .transfer-log-card .el-form-item { width: 100%; }
  .transfer-log-card .el-form-item :deep(.el-select) { width: 100%; }
  .transfer-log-card .el-form-item :deep(.el-form-item__label) { width: 5em; justify-content: flex-start; }
}
.transfer-log-card .el-pagination { display: flex; justify-content: flex-end; margin-top: 14px; }
.card-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
.card-kicker { color: var(--el-color-primary); font-size: 11px; letter-spacing: .12em; font-weight: 700; }
.card-heading h2 { margin: 5px 0 0; font-size: 20px; }
.card-help { color: var(--el-text-color-secondary); line-height: 1.65; min-height: 52px; }
.root-row { display: flex; flex-wrap: wrap; gap: 12px; align-items: flex-start; margin: 12px 0; }
.root-type { flex: 0 1 160px; min-width: 0; max-width: 100%; }
.root-resource { flex: 1 1 240px; min-width: 0; }
.root-resource :deep(.el-select) { width: 100%; }
.root-version { flex: 0 1 220px; width: 220px; max-width: 100%; }
.root-remove { flex: none; align-self: center; margin-left: auto; }
.root-error { margin: 6px 0 0; color: var(--el-color-danger); font-size: 12px; line-height: 1.5; }
.card-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 8px; margin-top: 16px; }
.card-actions .el-button + .el-button { margin-left: 0; }
.upload-copy { display: flex; flex-direction: column; gap: 8px; color: var(--el-text-color-secondary); }
.upload-copy strong { color: var(--el-text-color-primary); }
.import-options { display: grid; gap: 12px; margin-top: 16px; }
.set-target-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; min-width: 0; }
.set-target-row strong { overflow-wrap: anywhere; }
.set-target-row :deep(.el-select) { flex: 1 1 190px; min-width: 0; }
.set-resource-updates ul, .set-issues ul { max-height: 14rem; overflow: auto; overflow-wrap: anywhere; }
.import-options__target { display: grid; grid-template-columns: minmax(140px, .7fr) minmax(220px, 1.3fr) auto; gap: 10px; align-items: end; }
.import-field { display: grid; min-width: 0; gap: 5px; }
.import-field__label, .project-create-fields__heading { color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.4; }
.project-target-slot { position: relative; min-width: 0; min-height: 32px; }
.project-target-slot > * { width: 100%; }
.project-target-state { display: flex; box-sizing: border-box; min-height: 32px; align-items: center; padding: 0 11px; border: 1px solid var(--el-border-color); border-radius: 4px; background: var(--el-fill-color-light); color: var(--el-text-color-secondary); font-size: 12px; }
.create-project-toggle { margin-bottom: 7px; white-space: nowrap; }
.project-create-fields { box-sizing: border-box; min-height: 82px; padding: 11px 12px; border: 1px solid var(--el-border-color-light); border-radius: 8px; background: var(--el-fill-color-extra-light); }
.project-create-fields.is-enabled { border-color: var(--el-color-primary-light-5); background: var(--tianshu-info-bg); }
.project-create-fields__inputs { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin-top: 7px; }
.project-create-fields__placeholder { display: block; margin-top: 7px; color: var(--el-text-color-placeholder); font-size: 12px; line-height: 1.5; }
.import-options__policies { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 10px; align-items: end; }
.import-options__policies .el-checkbox { white-space: nowrap; }
.preview-card { margin-top: 18px; }
.preview-summary { display: flex; flex-wrap: wrap; gap: 16px; padding: 16px 0; color: var(--el-text-color-secondary); font-size: 13px; }
.preview-summary span, .resource-review-row { min-width: 0; overflow-wrap: anywhere; }
.preview-card .el-pagination { margin-top: 12px; flex-wrap: wrap; justify-content: flex-end; }
.resource-review-row :deep(.el-checkbox) { height: auto; white-space: normal; max-width: 100%; }
.resource-review-row :deep(.el-checkbox__label) { white-space: normal; overflow-wrap: anywhere; }
.selected-resource-list { margin-top: 16px; padding: 12px; border: 1px solid var(--el-border-color-lighter); border-radius: 10px; background: var(--el-bg-color); }
.selected-resource-list__heading { display: flex; flex-wrap: wrap; gap: 8px; align-items: baseline; }
.selected-resource-list__heading span { color: var(--el-text-color-secondary); font-size: 12px; }
.selected-resource-list__items { display: grid; gap: 8px; margin-top: 8px; }
.resource-review-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.resource-reuse-target { color: var(--el-text-color-secondary); font-size: 12px; }
.inline-lineage-panel, .log-lineage-section { margin-top: 16px; padding: 12px; border: 1px solid var(--el-border-color-light); border-radius: 10px; background: var(--el-fill-color-extra-light); }
.inline-lineage-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px; color: var(--el-text-color-secondary); font-size: 12px; }
.inline-lineage-toolbar strong { color: var(--el-text-color-primary); font-size: 13px; }
.offline-lineage-panel { margin: 18px 0; padding: 12px; border: 1px solid var(--el-border-color-light); border-radius: 10px; background: var(--el-fill-color-extra-light); }
.offline-lineage-toolbar { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 14px; margin-bottom: 10px; }
.offline-lineage-toolbar .lineage-heading { display: grid; gap: 3px; min-width: 0; margin-inline-end: auto; }
.offline-lineage-toolbar .el-select { width: min(280px, 100%); }
.offline-lineage-toolbar strong { color: var(--el-text-color-primary); font-size: 13px; }
.offline-lineage-toolbar .lineage-heading span { color: var(--el-text-color-secondary); font-size: 12px; }
.offline-lineage-panel :deep(.lineage-page) { padding: 0; }
.offline-lineage-panel :deep(.lineage-graph-layout) { margin-top: 0; }
.preview-warning { margin-top: 16px; }
.import-hint { margin: 10px 0 0; color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.5; }
.preview-warning ul { margin: 0; padding-left: 18px; }
.result-json { max-height: 360px; overflow: auto; background: var(--el-fill-color-light); padding: 12px; border-radius: 8px; font-size: 12px; }
@media (max-width: 1040px) { .transfer-grid { grid-template-columns: 1fr; } }
@container import-card (max-width: 660px) { .import-options__target, .import-options__policies { grid-template-columns: repeat(2, minmax(0, 1fr)); } .create-project-toggle { grid-column: 1 / -1; margin-bottom: 0; } }
@container export-card (max-width: 460px) { .root-type, .root-resource, .root-version { flex-basis: 100%; width: 100%; } }
@container import-card (max-width: 400px) { .import-options__target, .project-create-fields__inputs, .import-options__policies { grid-template-columns: minmax(0, 1fr); } .create-project-toggle { grid-column: auto; } }
</style>
