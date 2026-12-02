<template>
  <div class="uiue-list-page transfer-page">
    <dismissible-guidance tag="p" guide-id="transfer.intro" label="离线配置迁移说明">按血缘导出配置，上传到其他环境后预检冲突并确认导入。名单记录、日志和账单不会进入配置包。</dismissible-guidance>

    <el-tabs v-model="activeTab" class="transfer-tabs" @tab-change="onTabChange">
      <el-tab-pane label="配置迁移" name="transfer">
    <section class="transfer-grid">
      <article class="transfer-card export-card">
        <div class="card-heading">
          <div>
            <span class="card-kicker">EXPORT</span>
            <h2>导出配置</h2>
          </div>
          <div class="export-badges">
            <el-tag size="small" type="info" effect="plain">配置包即时生成</el-tag>
            <el-tag size="small" type="info">按血缘带出上游</el-tag>
          </div>
        </div>
        <p class="card-help">按名称或编码搜索要迁移的资源，可添加多个。系统会按血缘一并导出所依赖的配置。</p>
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
        <div class="card-actions">
          <el-button size="small" :disabled="exporting" @click="addRoot">添加根资源</el-button>
          <el-button v-permission="'transfer:export'" type="primary" :loading="exporting" @click="exportPackage">生成并下载配置包</el-button>
        </div>
        <transfer-activity :activity="exportActivity" :active="pageActive" />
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

      <article class="transfer-card">
        <div class="card-heading">
          <div>
            <span class="card-kicker">IMPORT</span>
            <h2>导入配置</h2>
          </div>
          <el-tag size="small" type="warning">先预检再写入</el-tag>
        </div>
        <el-upload drag :auto-upload="false" :show-file-list="false" accept=".zip" :disabled="applying" :on-change="selectFile">
          <div class="upload-copy">
            <strong>{{ importFile ? importFile.name : '拖入配置包，或点击选择 ZIP' }}</strong>
            <span>选择离线配置包，或选择以 .project-set.zip 结尾的项目合集</span>
          </div>
        </el-upload>
        <el-checkbox v-model="options.updateFunctions" :disabled="!importFile || applying">更新已有函数方法</el-checkbox>
        <el-checkbox v-model="options.skipTestCases" :disabled="!importFile || applying">跳过包内固定用例，保留目标环境用例</el-checkbox>
        <section v-if="!isProjectSet && inventory.length>1" class="import-options">
          <div v-for="member in inventory" :key="member.code" class="set-target-row">
            <strong>{{ member.name || member.code }} · {{ member.code }}</strong>
            <el-checkbox :model-value="skippedProjects.includes(member.code)" @change="value=>skipProject(member.code,value)">跳过项目</el-checkbox>
            <el-checkbox :model-value="Object.hasOwn(setTargetsDraft,member.code)" @change="value=>setMemberUpdate(member.code,value)">更新已有项目</el-checkbox>
            <project-resource-select v-if="Object.hasOwn(setTargetsDraft,member.code)" v-model="setTargetsDraft[member.code]" required-permission="transfer:import" placeholder="选择目标项目" />
            <template v-else-if="!skippedProjects.includes(member.code)"><el-input v-model="memberCodesDraft[member.code]" :placeholder="member.code" aria-label="新项目编码" />
              <el-input v-model="memberNamesDraft[member.code]" :placeholder="member.name || member.code" aria-label="新项目名称" /></template>
          </div>
        </section>
        <div v-if="importFile" class="import-field global-target">
          <label>独立全局内容去向</label>
          <el-select v-model="globalMode" aria-label="独立全局内容去向">
            <el-option label="保留在全局" value="GLOBAL" /><el-option label="已有项目" value="EXISTING" />
            <el-option label="新建项目" value="NEW" /><el-option label="跳过" value="SKIP" />
          </el-select>
          <project-resource-select v-if="globalMode==='EXISTING'" v-model="globalTarget" required-permission="transfer:import" aria-label="全局内容目标项目" />
          <template v-if="globalMode==='NEW'"><el-input v-model="globalCode" placeholder="目标项目编码" /><el-input v-model="globalName" placeholder="目标项目名称" /></template>
        </div>
        <section v-if="isProjectSet" class="import-options">
          <p>先预检以识别合集成员。每个成员默认新建项目，也可选择已有项目进行更新。</p>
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
            <span v-if="project.resources != null">{{ project.resources }} 个资源 · {{ project.settings }} 项附属配置 · {{ project.exampleRecords || 0 }} 条预置名单记录</span>
            <span v-if="project.installationBound"> · 已配置本安装凭据</span>
            <details v-if="project.issues?.length && !setResult.applied" :open="project.issues.some(issue => issue.includes('权限'))" class="set-issues">
              <summary>查看预检问题（{{ project.issues.length }} 项）</summary>
              <ul><li v-for="[message, count] in project.issueCounts" :key="message">{{ message }}<span v-if="count > 1">（{{ count }} 项）</span></li></ul>
            </details>
            <p v-if="project.functionUpdates?.length">更新已有函数方法：{{ project.functionUpdates.join('、') }}</p>
            <el-alert v-if="project.overwriteWarnings?.length && !setResult.applied" title="共享函数覆盖冲突"
              type="warning" show-icon :closable="false">
              <ul><li v-for="warning in project.overwriteWarnings" :key="warning">{{ warning }}</li></ul>
            </el-alert>
            <transfer-skipped-resources v-if="setResult?.applied" title="实际跳过的资源" :rows="project.skippedResources || []" />
            <p v-if="setResult && !project.installationBound && !setResult.applied && !Object.hasOwn(setTargetsDraft, project.code) && project.lineage?.resources?.some(item => ['DATABASE', 'SFTP', 'EXTERNAL_DATASOURCE'].includes(item.resourceType))">新建项目尚未关联本安装的凭据。可先导入草稿，配置目标连接后再验证发布。</p>
            <p v-if="project.overwriteCandidates?.length && !setResult.applied">待确认覆盖 {{ project.overwriteCandidates.length }} 项，可在导入时逐项选择。</p>
            <details v-else-if="project.resourceUpdates?.length" class="set-resource-updates" open>
              <summary>{{ setResult.applied ? '预检更新清单' : '将更新的资源' }}（{{ project.resourceUpdates.length }} 项）</summary>
              <p>规则会按目标依赖重新编译，结果与生效版本一致时复用原版本。</p>
              <ul><li v-for="item in project.resourceUpdates" :key="item">{{ item }}</li></ul>
            </details>
          </div>
          <p v-if="setTargetIssue" role="alert" class="root-error">{{ setTargetIssue }}</p>
          <el-checkbox v-if="setResult?.publicationCount && !setResult.applied" v-model="restoreAfterImport" :disabled="applying">执行固定用例并恢复源端已发布的规则和实验（{{ setResult.publicationCount }} 项）</el-checkbox>
          <p v-if="setResult?.publicationCount && !setResult.applied && restoreAfterImport">回归使用目标环境的外数和名单，可能发生调用费用和名单写入。</p>
          <p v-if="setResult?.applied" role="status">项目合集已导入</p>
          <el-alert v-if="previewError" :title="previewError" type="error" :closable="false" />
          <div class="card-actions">
            <el-button v-permission="'transfer:import'" :loading="previewing" :disabled="inspecting || applying || !!setTargetIssue" @click="reviewSet(false)">预检项目合集</el-button>
            <el-button v-if="!setResult?.applied" v-permission="'transfer:import'" type="primary" :loading="applying" :disabled="!setResult?.ready || previewing" @click="planSupported ? openResourceReview() : reviewSet(true)">{{ planSupported ? '核对导入资源' : '导入项目合集' }}</el-button>
            <el-button v-else-if="activationIndex < (setResult.steps?.length || 0)" v-permission="'transfer:import'" type="primary" :loading="applying" @click="resumeActivation">继续验证发布</el-button>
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
            <div class="import-field import-field--project">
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
            <el-checkbox v-show="options.targetScope === 'PROJECT'" v-model="options.createProject" class="create-project-toggle">导入时新建项目</el-checkbox>
          </div>
          <div class="project-create-fields" :class="{ 'is-enabled': options.targetScope === 'PROJECT' && options.createProject }">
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
            <el-checkbox v-model="options.publishRules">导入并发布规则</el-checkbox>
            <el-select v-model="options.variablePolicy" aria-label="变量同码策略" placeholder="变量同码策略">
              <el-option label="同编码同类型复用" value="REUSE" />
              <el-option label="新建并追加后缀" value="SUFFIX" />
            </el-select>
            <el-select v-model="options.resourcePolicy" aria-label="资源冲突策略" placeholder="资源冲突策略">
              <el-option label="新建并追加后缀" value="SUFFIX" />
              <el-option label="复用相同配置" value="REUSE" />
              <el-option label="覆盖已有配置" value="OVERWRITE" />
            </el-select>
            <el-input v-model="options.suffix" aria-label="新建后缀" placeholder="新建后缀，如 _dev" />
          </div>
        </el-form>
        <p class="import-hint">项目级导入请选择目标项目，或勾选“导入时新建项目”；全局导入会把项目级资源转换为全局范围。修改文件或选项后需重新预览冲突。</p>
        <el-alert v-if="preview?.modelScanIssue" :title="preview.modelScanIssue" type="error" :closable="false" />
        <p v-if="options.publishRules && preview?.ruleCaseCount" class="import-hint">
          所选规则携带 {{ preview.ruleCaseCount }} 个固定用例。确认后先导入草稿和用例，再逐条回归、审批发布。回归可能调用已配置的外部服务。
        </p>
        <el-alert v-if="previewError" :title="previewError" type="error" :closable="false" />
        <div class="card-actions">
          <el-button v-permission="'transfer:import'" :disabled="!importFile || applying || inspecting" :loading="previewing" @click="previewPackage">预览冲突</el-button>
          <el-button v-if="pendingPublication" v-permission="'transfer:import'" type="primary" :loading="applying" @click="resumeActivation">继续验证发布</el-button>
          <el-button v-else v-permission="'transfer:import'" type="primary" :disabled="!hasCurrentPreview || applying" :loading="applying" @click="planSupported ? openResourceReview() : applyPackage()">{{ planSupported ? '核对导入资源' : '确认导入' }}</el-button>
        </div>
        </template>
        <transfer-activity :activity="importActivity" :active="pageActive" :has-result="!!importResult && !importActivity?.preview" @show-result="resultVisible = true" />
      </article>
    </section>

    <section v-if="previewLineageRoots.length" class="transfer-card offline-lineage-panel">
      <div class="offline-lineage-toolbar">
        <div class="lineage-heading">
          <strong>配置包血缘</strong>
          <span>血缘来自离线包清单，不依赖目标环境现有配置。</span>
        </div>
        <el-select v-if="isProjectSet" :model-value="selectedLineageProject" size="small" aria-label="选择血缘项目" @update:model-value="selectLineageProject">
          <el-option v-for="project in setResult.projects" :key="project.code" :label="project.code" :value="project.code" />
        </el-select>
        <el-select v-model="selectedLineageRoot" filterable size="small" aria-label="选择血缘起点">
          <el-option v-for="root in previewLineageRoots" :key="root.key" :label="root.label" :value="root.key" />
        </el-select>
      </div>
      <lineage-graph v-if="offlineLineageGraph" embedded package-only :initial-graph="offlineLineageGraph" />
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
          <div v-for="item in preview.resources" :key="item.key" class="resource-review-row">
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
            <el-select
              v-if="item.reviewable && item.resourceType !== 'PROJECT'"
              v-model="resourceActionsDraft[item.key]"
              size="small"
              class="resource-action-select"
              aria-label="迁移处理方式"
              @change="explicitActionKeys.add(item.key)"
            >
              <el-option v-for="action in resourceActionOptions(item)" :key="action.value" :label="action.label" :value="action.value" />
            </el-select>
          </div>
        </el-checkbox-group>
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
      <el-table v-if="previewDifferences.length" :data="previewDifferences" size="small" class="transfer-table">
        <el-table-column prop="resourceType" label="资源类型" width="150" />
        <el-table-column prop="resourceCode" label="编码" min-width="180" />
        <el-table-column prop="conflictType" label="冲突" width="180" />
        <el-table-column prop="recommendedAction" label="建议" width="150" />
        <el-table-column prop="message" label="处理说明" min-width="260" />
      </el-table>
      <el-alert v-if="preview.warnings?.length" type="warning" :closable="false" title="导入包存在提示" class="preview-warning">
        <template #default><ul><li v-for="warning in preview.warnings" :key="warning">{{ warning }}</li></ul></template>
      </el-alert>
      <div v-if="previewFunctionJars.length" class="preview-warning">
        <strong>随包函数扩展</strong>
        <ul><li v-for="jar in previewFunctionJars" :key="jar"><code>{{ jar }}</code></li></ul>
      </div>
      <el-alert v-if="preview.resources?.some(item => item.requiredEnvironmentFields?.length)" type="info" :closable="false" title="目标环境需要补充配置" class="preview-warning">
        请在目标环境配置外数和数据库凭据。Java 扩展随包携带时须与执行节点已部署的 JAR 摘要一致；Spring Bean 须由目标应用提供。
      </el-alert>
    </section>

      </el-tab-pane>
      <el-tab-pane lazy label="迁移日志" name="logs">
        <section class="transfer-card transfer-log-card">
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

    <transfer-import-review ref="resourceReview" :busy="applying" @submit="submitReview" @search="item=>searchAssociationCandidates(item,true)" />
    <el-alert v-if="planReceipt" type="success" :closable="false" :title="planReceipt.planStatus==='PENDING' ? '迁移方案已提交，等待审批' : '已找到对应迁移方案，可查看审批与执行结果'">
      <el-button link @click="$router.push('/approval/' + planReceipt.approvalRequestId)">查看审批申请 {{ planReceipt.approvalRequestId }}</el-button>
    </el-alert>
    <transfer-overwrite-dialog v-if="overwriteReview" :title="overwriteReview.title" :message="overwriteReview.message"
      :rows="overwriteReview.rows" :projects="overwriteReview.projects" :project-set="isProjectSet"
      @cancel="finishOverwriteReview()" @confirm="finishOverwriteReview" />
    <el-dialog v-if="pageActive" v-model="resultVisible" title="导入结果" width="620px">
      <el-alert type="success" :closable="false" title="配置已导入">
        {{ pendingPublication ? '配置已保存，规则发布尚未完成，可继续验证发布。' : appliedOptions?.publishRules ? '规则已按所选策略发布。' : '规则保存为目标环境草稿。' }}其他资源已通过治理流程导入生效；复用、覆盖和新建明细见下方结果。
      </el-alert>
      <transfer-skipped-resources title="实际跳过的资源" :rows="skippedResources" />
      <details :open="!skippedResources.length">
        <summary>完整导入结果</summary>
        <pre class="result-json">{{ JSON.stringify(importResult, null, 2) }}</pre>
      </details>
    </el-dialog>
    <el-dialog v-if="pageActive" v-model="logDetailVisible" title="迁移日志详情" width="900px">
      <el-alert v-if="logDetail" :description="logDetail.errorMessage || undefined" :type="logDetail.status === 'SUCCESS' ? 'success' : 'warning'" :closable="false" :title="`${logDetail.operationType === 'EXPORT' ? '导出' : '导入'} · ${logDetail.status}`" />
      <pre v-if="logDetail" class="result-json">{{ logDetail.contentJson || '{}' }}</pre>
      <section class="log-lineage-section">
        <div class="inline-lineage-toolbar"><strong>本次迁移血缘</strong><span v-if="!logLineageLoading && !logLineage?.nodes?.length">日志中没有可用血缘，缺失内容已跳过。</span></div>
        <lineage-graph v-if="logLineage?.nodes?.length" embedded :initial-graph="logLineage" />
        <div v-else-if="logLineageLoading" class="lineage-loading">正在生成血缘图…</div>
      </section>
    </el-dialog>
  </div>
</template>

<script>
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeError } from '@/utils/reservedContentCode'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import TransferVersionBindingRow from '@/components/transfer/TransferVersionBindingRow.vue'
import ResourceVersionSelect from '@/components/common/ResourceVersionSelect.vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { transferProjectSet, exportResourceTransfer, importResourceTransfer, previewResourceTransfer, listTransferResources, listTransferResourceFields, listTransferLogs, getTransferLog, getTransferLogLineage } from '@/api/transfer'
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
import TransferOverwriteDialog from '@/components/transfer/TransferOverwriteDialog.vue'
import TransferImportReview from '@/components/transfer/TransferImportReview.vue'
import TransferSkippedResources from '@/components/transfer/TransferSkippedResources.vue'
import { startActivity, recordAction, endActivity, executeTransferTask } from '@/api/transferTask'
import { restorePublishedStep } from '@/utils/restoreProjectSet'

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
  mixins: [pageTabState('activeTab', ['transfer', 'logs'])],
  name: 'OfflineTransfer',
  components: { TransferImportReview, TransferActivity, TransferOverwriteDialog, TransferSkippedResources, DismissibleGuidance, RemoteFilterSelect, ProjectResourceSelect, LineageGraph, TransferAssociationPanel, TransferVersionBindingRow, ResourceVersionSelect },
  data() {
    return {
      roots: [newRoot(1, this.fetchRootOptionsByKey)],
      nextRootKey: 2,
      exporting: false,
      exportActivity: null,
      importActivity: null,
      pageActive: true,
      exportOnlySelected: false,
      exportError: '',
      previewing: false,
      applying: false,
      overwriteReview: null,
      skippedResources: [],
      importFile: null,
      setResult: null, restoreAfterImport: true, activationIndex: 0,
      planSupported: false, inspecting: false, inventory: [], skippedProjects: [], memberCodesDraft: {}, memberNamesDraft: {}, globalMode: 'GLOBAL', globalTarget: null, globalCode: '', globalName: '', planReceipt: null,
      setMemberCodes: [],
      setTargetsDraft: Object.create(null),
      preview: null,
      previewFile: null,
      previewOptionsSignature: '',
      previewRequestId: 0,
      previewError: '',
      appliedOptions: null,
      importResult: null,
      resultVisible: false,
      activeTab: 'transfer',
      logs: [], logsLoading: false, logTotal: 0, logPageNum: 1, logPageSize: 20,
      logFilters: emptyLogFilters(), appliedLogFilters: {}, logRequestId: 0, logLoadError: '',
      logDetail: null,
      logDetailVisible: false,
      logLineage: null,
      logLineageLoading: false,
      selectedLineageRoot: '',
      selectedLineageProject: '',
      selectedExportRootKey: '',
      options: {
        targetScope: 'PROJECT', targetProjectId: '', createProject: false,
        projectCode: '', projectName: '', publishRules: false, updateFunctions: false, skipTestCases: false,
        variablePolicy: 'REUSE', resourcePolicy: 'SUFFIX', suffix: '_imported',
        selectedResourceKeys: [], resourceBindings: {}, fieldBindings: {}
      },
      selectedResourceKeysDraft: [],
      resourceActionsDraft: {},
      explicitActionKeys: new Set(),
      resourceBindingsDraft: {},
      fieldBindingsDraft: {},
      versionBindingsDraft: {},
    }
  },
  computed: {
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
    activationSteps() { return this.isProjectSet ? this.setResult?.steps || [] : this.importResult?.publicationSteps || [] },
    pendingPublication() { return this.activationIndex < this.activationSteps.length },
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
        && !(this.preview.resources || []).some(row => row.conflictType === 'TYPE_CONFLICT' && this.resourceActionsDraft[row.key] !== 'SUFFIX')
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
      const related = new Set([selected.key])
      const queue = [selected.key]
      while (queue.length) {
        const current = queue.shift()
        edges.forEach(edge => {
          if (edge.from === current && !related.has(edge.to)) { related.add(edge.to); queue.push(edge.to) }
          if (edge.to === current && !related.has(edge.from)) { related.add(edge.from); queue.push(edge.from) }
        })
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
    hasCurrentPreview(current) { if (!current && !this.isProjectSet) this.finishOverwriteReview() },
    setTargetsDraft: { deep: true, flush: 'sync', handler() { this.invalidatePreview() } },
    options: { deep: true, flush: 'sync', handler() { this.invalidatePreview() } },
    'options.variablePolicy': { flush: 'sync', handler() { this.clearSuggestedActions(true) } },
    'options.resourcePolicy': { flush: 'sync', handler() { this.clearSuggestedActions(false) } }
  },
  activated() { this.pageActive = true },
  deactivated() {
    this.finishOverwriteReview()
    this.pageActive = false
    this.resultVisible = false
    this.logDetailVisible = false
  },
  beforeUnmount() {
    this.exportActivity?.controller.abort()
    this.importActivity?.controller.abort()
    this.importFile = null
    this.invalidatePreview()
    this.logRequestId++
  },
  methods: {
    reservedCodeError,
    onTabChange(tab) { if (tab === 'logs') this.loadLogs() },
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
      this.logDetailVisible = true
      this.logLineageLoading = true
      try {
        const [detail, lineage] = await Promise.all([getTransferLog(row.id), getTransferLogLineage(row.id)])
        this.logDetail = detail.data || null
        this.logLineage = lineage.data || null
      } catch (error) {
        this.logDetail = null
        this.logLineage = null
      } finally {
        this.logLineageLoading = false
      }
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
      const version = item.version ?? item.versionNo ?? item.configuration?.versionNo
      return version == null ? '' : `指定 v${version}`
    },
    invalidatePreview() {
      this.finishOverwriteReview()
      if (this.importActivity?.preview && this.importActivity.status === 'running') {
        this.importActivity.controller.abort()
        this.importActivity = null
      } else if ((this.preview || this.setResult) && this.importActivity?.preview && !this.importActivity.controller.signal.aborted) {
        endActivity(this.importActivity, 'warning', '导入选项已更改，请重新预检')
      }
      this.previewRequestId += 1
      this.preview = null
      this.setResult = null
      this.previewFile = null
      this.previewOptionsSignature = ''
      this.previewError = ''
      this.previewing = false
    },
    clearSuggestedActions(variables) {
      // 切换默认策略时丢弃旧预检自动回填的建议，保留用户逐项指定的处理方式。
      for (const key of Object.keys(this.resourceActionsDraft)) {
        if (key.startsWith('VARIABLE:') === variables && !this.explicitActionKeys.has(key)) delete this.resourceActionsDraft[key]
      }
    },
    async selectFile(upload) {
      this.inspecting=false
      this.planSupported = false
      this.inventory = []
      this.memberCodesDraft = {}
      this.memberNamesDraft = {}
      this.skippedProjects = []
      this.planReceipt = null
      this.skippedResources = []
      this.resultVisible = false
      this.importResult = null
      this.setResult = null
      this.setMemberCodes = []
      this.setTargetsDraft = Object.create(null)
      this.activationIndex = 0
      this.importActivity?.controller.abort()
      this.importActivity = null
      this.restoreAfterImport = true
      this.options.skipTestCases = false
      this.options.updateFunctions = false
      this.importFile = upload?.raw || null
      this.selectedLineageRoot = ''
      this.selectedLineageProject = ''
      this.selectedResourceKeysDraft = []
      this.resourceActionsDraft = {}
      this.explicitActionKeys.clear()
      this.resourceBindingsDraft = {}
      this.fieldBindingsDraft = {}
      this.versionBindingsDraft = {}
      this.invalidatePreview()
      const file=this.importFile
      if (!file) return
      const activity=startActivity('读取制品清单',true)
      this.importActivity=activity
      this.inspecting=true
      try {
        const response=await executeTransferTask({operation:this.isProjectSet?'SET_INSPECT':'INSPECT'},file,activity)
        if (file!==this.importFile) return
        this.planSupported=Array.isArray(response.data?.members)
        this.inventory=response.data?.members || []
        if(this.isProjectSet)this.setMemberCodes=this.inventory.map(member=>member.code)
        endActivity(activity,'success','项目清单已读取，请确认导入去向')
      } catch(error) {
        if(file===this.importFile && !activity.controller.signal.aborted) endActivity(activity,'failed',error.message)
      } finally { if(file===this.importFile)this.inspecting=false }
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
      if (this.exporting) return
      this.exportError = ''
      const roots = this.roots.map(item => ({ resourceType: item.resourceType, resourceId: item.resourceId, ...(item.versionSelection?.versionMode === 'FIXED' ? { versionMode: 'FIXED', versionId: item.versionSelection.versionId } : {}) }))
      if (!roots.length || roots.some(item => !/^[1-9]\d*$/.test(String(item.resourceId)) || BigInt(item.resourceId) > 9223372036854775807n)) {
        ElMessage.warning('请为每一行选择要导出的资源')
        return
      }
      if (new Set(roots.map(item => `${item.resourceType}:${item.resourceId}`)).size !== roots.length) {
        ElMessage.warning('导出资源重复，请移除重复项')
        return
      }
      this.exporting = true
      const activity = this.exportActivity = startActivity('导出配置')
      try {
        const response = await exportResourceTransfer(roots, { includeDependencies: !this.exportOnlySelected }, activity)
        activity.controller.signal.throwIfAborted()
        const url = URL.createObjectURL(response.data)
        const anchor = document.createElement('a')
        anchor.href = url
        anchor.download = 'tianshu-resource-transfer.zip'
        anchor.click()
        URL.revokeObjectURL(url)
        endActivity(activity, 'success', '导出完成，已开始下载配置包')
      } catch (error) {
        if (activity.controller.signal.aborted) return
        this.exportError = error.message || '配置包生成失败，请重试'
        endActivity(activity, 'failed', this.exportError)
      } finally { this.exporting = false }
    },
    async resumeActivation() {
      if (this.applying) return
      this.applying = true
      this.previewError = ''
      const activity = this.importActivity = startActivity('继续验证发布', false, this.importActivity)
      try {
        await this.runActivation(activity, 0)
        endActivity(activity, 'success', this.isProjectSet ? `已恢复 ${this.activationIndex} 项发布状态` : `已完成 ${this.activationIndex} 项验证发布`)
        if (!this.isProjectSet) this.resultVisible = this.pageActive
      } catch (error) {
        if (activity.controller.signal.aborted) return
        this.previewError = '配置已导入，发布未完成：' + (error.message || '请核对失败步骤')
        endActivity(activity, 'failed', this.previewError)
      } finally { this.applying = false }
    },
    async runActivation(activity, start) {
      const steps = this.activationSteps
      for (; this.activationIndex < steps.length; this.activationIndex++) {
        const step = steps[this.activationIndex]
        const state = `验证发布 ${this.activationIndex + 1}/${steps.length} · ${step.code}`
        const percent = start + (99 - start) * this.activationIndex / steps.length
        recordAction(activity, percent, state)
        await restorePublishedStep(step, detail => recordAction(activity, percent, `${state} · ${detail}`))
      }
    },
    selectLineageProject(code) {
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
      if(this.isProjectSet || this.inventory.length>1)for(const member of this.inventory){
        const target=this.setTargetsDraft[member.code]
        projects[member.code]=this.skippedProjects.includes(member.code)?{mode:'SKIP'}:target
          ? {mode:'EXISTING',projectId:String(target)}
          : {mode:'NEW',code:this.memberCodesDraft[member.code] || member.code,name:this.memberNamesDraft[member.code] || member.name || member.code}
      }
      return {projects,global:{mode:this.globalMode,projectId:this.globalTarget,code:this.globalCode,name:this.globalName},rows}
    },
    openResourceReview(keep=false) {
      const projects=this.isProjectSet ? (this.setResult?.projects || []) : [{code:'',reviewRows:this.preview?.resources || []}]
      const rows=projects.filter(group=>!this.skippedProjects.includes(group.code)).flatMap(group=>(group.reviewRows || []).map(item=>{
        const typeLabel=RESOURCE_TYPES.find(t=>t.value===item.resourceType)?.label || item.resourceType
        const member=item.member || group.code, sourceCode=item.sourceProjectCode || member
        return {...item,member,rowId:member+'|'+item.key,typeLabel,subtype:item.subtype || '—',
          builtin:item.builtIn===true?'是':item.builtIn===false?'否':'待核对',projectCode:item.destinationCode || sourceCode || '全局',
          projectName:item.destinationName || item.sourceProjectName || sourceCode || '全局',scopeLabel:item.scope==='GLOBAL'?'全局':'项目',
          sourceVersion:item.sourceVersion || item.sourceBusinessVersion || '未声明',sourceLatest:item.sourceLatest==null?'未声明':item.sourceLatest?'是':'否',
          baselineVersion:item.targetVersion || null,comparison:item.reused?'一致':item.targetId?'有差异':'待新建',
          differences:item.differences || (item.changedFields || []).map(field=>({field,source:'有变更',target:'现有版本'}))}
      }))
      this.$refs.resourceReview?.open(rows,keep)
    },
    async submitReview(rows) {
      if(this.applying || !rows.length)return
      const file=this.importFile, set=this.isProjectSet
      const decisions=this.scopeDecisions(rows)
      const options=set ? {setTargets:Object.fromEntries(Object.entries(this.setTargetsDraft).filter(([code,id])=>!this.skippedProjects.includes(code) && id)),
        updateFunctions:this.options.updateFunctions,skipTestCases:this.options.skipTestCases,decisions}
        : {...this.normalizedOptions(),decisions}
      this.applying=true
      const activity=this.importActivity=startActivity('提交迁移审批',true)
      try {
        const checked=await executeTransferTask({operation:set?'SET_PREVIEW':'PREVIEW',options},file,activity,62)
        if(file!==this.importFile)return
        const preview=checked.data || {}
        const issues=set ? (preview.projects || []).flatMap(project=>(project.issues || []).map(message=>{
          const row=(project.reviewRows || []).find(r=>message.includes('（'+r.key+'）') || message.includes(r.key+' ') || message.startsWith(r.resourceType+' · '+r.resourceCode+'：'))
          return row?{member:project.code,rowId:project.code+'|'+row.key,code:row.resourceCode,version:row.targetVersion,
            field:message.includes('权限')?'permission':message.includes('版本')?'association':'action',message}:{member:project.code,message}
        })) : (preview.problems || (preview.permissionIssues || []).map(message=>({message})))
        if(issues.length || set && !preview.ready){this.$refs.resourceReview.fail(issues.length?issues:[{message:'请重新预检迁移方案'}]);endActivity(activity,'warning','请处理预检问题');return}
        const selectedTokens=group=>Object.fromEntries((group.overwriteCandidates || []).filter(c=>rows.some(r=>r.member===(group.code || '') && r.key===c.sourceKey
          && (r.action==='OVERWRITE' || r.action==='OVERWRITE_FIXED' || r.action==='NEW_VERSION' && r.latest))).map(c=>[c.sourceKey,c.token]))
        if(set)options.setOverwriteSelections=Object.fromEntries(preview.projects.map(p=>[p.code,selectedTokens(p)]))
        else options.overwriteSelection=selectedTokens(preview)
        const response=await executeTransferTask({operation:set?'SET_PLAN_SUBMIT':'PLAN_SUBMIT',digest:set?preview.digest:preview.packageDigest,options},file,activity)
        if(!response.data?.approvalRequestId)throw new Error('迁移审批申请未创建')
        this.planReceipt=response.data;this.$refs.resourceReview.visible=false
        endActivity(activity,'success','迁移审批申请已提交')
      }catch(error){
        this.$refs.resourceReview.fail(error.issues || [{message:error.message || '迁移审批申请未创建'}])
        endActivity(activity,'failed',error.message || '提交失败')
      }finally{this.applying=false}
    },
    async confirmOverwrite(title, message, projects) {
      const rows = projects.flatMap(project => (project.overwriteCandidates || []).map(item => ({
        ...item, member: project.code,
        typeLabel: RESOURCE_TYPES.find(type => type.value === item.resourceType)?.label || item.resourceType,
        targetId: item.targetKey.split(':').at(-1),
        projectLabel: String(item.targetProjectId) === '0' ? '全局' : `项目 ID ${item.targetProjectId}`,
      })))
      if (!rows.length) {
        await ElMessageBox.confirm(message, title, { type: 'warning' })
        return []
      }
      return new Promise(resolve => { this.overwriteReview = { title, message, rows, projects, resolve } })
    },
    finishOverwriteReview(rows = null) {
      if (!this.overwriteReview) return
      this.overwriteReview.resolve(rows)
      this.overwriteReview = null
    },
    async reviewSet(apply) {
      if (!this.isProjectSet || this.previewing || this.applying || this.setTargetIssue) return
      const file = this.importFile
      const digest = apply ? this.setResult?.digest : null
      const updateFunctions = this.options.updateFunctions
      const setTargets = Object.fromEntries(Object.entries(this.setTargetsDraft).map(([code, id]) => [code, String(normalizeProjectId(id))]))
      const requestId = this.previewRequestId
      if (apply && (!digest || !this.setResult.ready || this.setResult.applied)) return
      this.previewError = ''
      if (apply) this.applying = true
      else { this.previewing = true; this.setResult = null }
      let activity
      try {
        const restore = apply && this.restoreAfterImport && this.setResult?.publicationCount > 0
        let setOverwriteSelections
        if (apply) {
          const targets = this.setMemberCodes.map(code => Object.hasOwn(setTargets, code)
            ? `${code} 更新目标项目 ID ${setTargets[code]}` : `${code} 新建项目`).join('；')
          const hint = restore ? '将执行启用的固定用例并审批发布，回归会实际调用外数和名单。' : '本次导入的规则变更保存为草稿。'
          const projects = this.setResult.projects
          const hasCandidates = projects.some(project => project.overwriteCandidates?.length)
          const functionHint = updateFunctions && !hasCandidates ? '将更新预检列出的已有函数方法。' : ''
          const selection = await this.confirmOverwrite('确认导入项目合集', targets + '。' + hint + functionHint + '确认导入？', projects)
          if (!selection) return
          if (projects.some(project => Array.isArray(project.overwriteCandidates))) {
            setOverwriteSelections = Object.fromEntries(projects.map(project => [project.code, Object.create(null)]))
            for (const row of selection) setOverwriteSelections[row.member][row.sourceKey] = row.token
          }
        }
        if (file !== this.importFile || requestId !== this.previewRequestId) return
        activity = this.importActivity = startActivity(apply ? '导入项目合集' : '预检项目合集', !apply, apply ? this.importActivity : null)
        const response = !apply && this.inventory.length
          ? await executeTransferTask({operation:'SET_PREVIEW',options:{updateFunctions,setTargets,skipTestCases:this.options.skipTestCases,decisions:this.scopeDecisions()}},file,activity)
          : await transferProjectSet(file,digest,activity,restore?75:98,updateFunctions,setTargets,setOverwriteSelections,this.options.skipTestCases)
        activity.controller.signal.throwIfAborted()
        if (apply && response.data?.planStatus==='PENDING') {
          this.planReceipt=response.data
          endActivity(activity,'success','迁移审批申请已提交')
          return
        }
        if (!response.data?.digest || !Array.isArray(response.data.projects) || (apply && (response.data.applied !== true || response.data.digest !== digest))) {
          throw new Error(apply ? '服务端未确认合集导入结果，请重新预检并核对迁移日志' : '服务端未返回完整的项目合集预检结果')
        }
        this.setResult = response.data
        this.setMemberCodes = this.inventory.length ? this.inventory.map(p=>p.code) : this.setResult.projects.map(project => project.code)
        if (!apply) {
          this.selectLineageProject(this.setMemberCodes[0])
          if(this.planSupported && this.setResult.projects.some(project=>project.reviewRows?.length))this.openResourceReview()
        }
        this.activationIndex = 0
        if (restore) await this.runActivation(activity, 75)
        const conflicts = this.setResult.projects.reduce((total, project) => total + project.issues.length, 0)
        const message = apply ? (restore ? `项目合集已导入，已恢复 ${this.activationIndex} 项发布状态` : '项目合集已导入')
          : this.setResult.applied ? '预检完成，已找回原导入记录' : this.setResult.ready ? '预检通过，可以导入项目合集'
            : conflicts ? `预检完成，有 ${conflicts} 项问题待处理` : '合集尚未通过预检，请核对后重试'
        endActivity(activity, !apply && !this.setResult.applied && !this.setResult.ready ? 'warning' : 'success', message)
      } catch (error) {
        if (file === this.importFile && error !== 'cancel' && error !== 'close' && !activity?.controller.signal.aborted) {
          if (apply && this.setResult && !this.setResult.applied) this.setResult.ready = false
          this.previewError = (apply && this.setResult?.applied ? '配置已导入，发布未完成：' : '') + (error.message || '项目合集处理失败')
          endActivity(activity, 'failed', this.previewError)
        }
      } finally {
        if (!activity || (file === this.importFile && this.importActivity === activity)) {
          this.applying = false
          this.previewing = false
        }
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
        const response = this.inventory.length>1
          ? await executeTransferTask({operation:'PREVIEW',options:{...options,decisions:this.scopeDecisions()}},file,activity)
          : await previewResourceTransfer(file,options,activity)
        if (requestId !== this.previewRequestId || file !== this.importFile) return
        if (signature !== this.optionsSignature) {
          endActivity(activity, 'warning', '导入选项已更改，请重新预览冲突')
          return
        }
        if (!response.data?.packageDigest) throw new Error('预检未返回有效的配置包摘要，请重新预览冲突')
        this.preview = response.data
        this.selectedResourceKeysDraft = (response.data.selectedResourceKeys
          || (response.data.resources || []).map((item) => item.key)).slice()
        this.resourceActionsDraft = { ...this.resourceActionsDraft }
        const previewResources = response.data.resources || []
        previewResources.forEach((item) => {
          if (item.selectedAction) this.resourceActionsDraft[item.key] = item.selectedAction
        })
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
        if(this.planSupported && this.preview.resources?.length)this.openResourceReview()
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
    async applyPackage() {
      if (this.applying || this.pendingPublication) return
      if (this.preview?.resources?.length && !this.selectedResourceKeysDraft.length) {
        ElMessage.warning('请至少选择一项要导入的内容')
        return
      }
      if (!this.hasCurrentPreview) {
        ElMessage.warning('请先对当前文件和导入选项重新预览冲突')
        return
      }
      if (!this.validateTargetOptions()) return
      const file = this.importFile
      const options = this.normalizedOptions()
      const requestId = this.previewRequestId
      const projectHint = options.targetScope === 'GLOBAL' ? '全局范围'
        : options.createProject ? `新项目「${options.projectName || options.projectCode}」` : '所选项目'
      const verify = Boolean(options.publishRules)
      const ruleHint = verify ? `先保存草稿和 ${this.preview.ruleCaseCount || 0} 个包内固定用例。目标环境有启用用例时先回归，再审批发布。回归可能实际调用外数、写入名单`
        : '规则只创建目标环境草稿'
      this.applying = true
      try {
        const report = this.preview
        const functionHint = options.updateFunctions && !report.overwriteCandidates?.length ? '将更新预检列出的已有函数方法。' : ''
        const selection = await this.confirmOverwrite('确认导入', `确认导入到${projectHint}？普通资源将通过治理流程导入生效，${ruleHint}。${functionHint}`, [report])
        if (!selection) return
        if (Array.isArray(report.overwriteCandidates)) options.overwriteSelection = Object.fromEntries(selection.map(row => [row.sourceKey, row.token]))
        if (!this.hasCurrentPreview || requestId !== this.previewRequestId) {
          ElMessage.warning('导入配置已变化，请重新预览冲突')
          return
        }
        this.resultVisible = false
        this.importResult = null
        const activity = this.importActivity = startActivity('导入配置', false, this.importActivity)
        this.activationIndex = 0
        const response = verify ? await importResourceTransfer(file, options, activity, true)
          : await importResourceTransfer(file, options, activity)
        if(response.data?.planStatus==='PENDING') {
          this.planReceipt=response.data
          endActivity(activity,'success','迁移审批申请已提交')
          return
        }
        this.importResult = response.data
        activity.controller.signal.throwIfAborted()
        const codes = new Map((report.resources || []).map(row => [row.key, row.resourceCode]))
        this.skippedResources = (response.data.resources || []).filter(row => row.status === 'SKIPPED').map(row => ({
          sourceKey: row.sourceKey, resourceCode: codes.get(row.sourceKey), reason: row.message,
          selected: Object.hasOwn(options.overwriteSelection || {}, row.sourceKey),
        }))
        this.appliedOptions = options
        this.invalidatePreview()
        if (verify) await this.runActivation(activity, 75)
        endActivity(activity, 'success', this.activationIndex ? `配置已导入，已完成 ${this.activationIndex} 项验证发布` : '导入完成，已保存处理结果')
        this.resultVisible = this.pageActive
      } catch (error) {
        if (error === 'cancel' || error === 'close' || this.importActivity?.controller.signal.aborted) return
        this.invalidatePreview()
        this.previewError = this.importResult ? '配置已导入，发布未完成：' + (error.message || '请核对失败步骤') : error.message || '导入失败'
        endActivity(this.importActivity, 'failed', this.previewError)
        if (!error.requestErrorNotified) ElMessage.error(error.message || '导入失败，请核对目标环境后重新预览冲突')
      } finally { this.applying = false }
    },
    normalizedOptions() {
      const createProject = this.options.targetScope === 'PROJECT' && Boolean(this.options.createProject)
      return {
        ...this.options,
        createProject,
        targetProjectId: this.options.targetScope === 'PROJECT' && !createProject && this.options.targetProjectId
          ? this.options.targetProjectId : null,
        projectCode: createProject ? this.options.projectCode.trim() : null,
        projectName: createProject ? this.options.projectName.trim() : null,
        projectBindings: {},
        publishRules: Boolean(this.options.publishRules),
        selectedResourceKeys: this.selectedResourceKeysDraft.slice(),
        resourceActions: { ...this.resourceActionsDraft },
        resourceBindings: { ...this.resourceBindingsDraft },
        fieldBindings: { ...this.fieldBindingsDraft },
        versionBindings: { ...this.versionBindingsDraft },
      }
    },
    async searchAssociationCandidates(association,fromReview=false) {
      if (!association) return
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
        const target = fromReview ? association : (this.preview?.associations || []).find((item) => item.referenceKey === association.referenceKey)
        if (target) {
          target.candidates = candidates
          const targetResourceId = association.targetResourceId || this.resourceBindingsDraft[association.targetKey]
          if (target.childPath && targetResourceId) {
            const fieldsResponse = await listTransferResourceFields(association.targetResourceType,targetResourceId)
            target.fieldCandidates = fieldsResponse.data || []
          }
        }
      } catch (error) {
        ElMessage.error(error.message || '加载关联候选失败')
      }
    },
    resourceActionOptions(item) {
      if (item.sourceVersionMode === 'FIXED' && item.conflictType === 'FIXED_VERSION') return [
        { value: 'NEW_FIXED', label: '新建独立版本，保留生产版' },
        { value: 'OVERWRITE_FIXED', label: '覆盖生产同号版本' },
      ]
      if (item.conflictType === 'TYPE_CONFLICT') return [{ value: 'SUFFIX', label: '新建并追加后缀' }]
      return [
        { value: 'REUSE', label: '复用现有内容' },
        { value: 'OVERWRITE', label: '覆盖现有内容' },
        { value: 'SUFFIX', label: '新建并追加后缀' },
      ]
    },
    validateTargetOptions() {
      if(this.globalMode==='EXISTING' && !this.globalTarget){ElMessage.warning('请选择独立全局内容的目标项目');return false}
      if(this.globalMode==='NEW' && !this.globalCode.trim()){ElMessage.warning('请填写独立全局内容的目标项目编码');return false}
      if(this.inventory.length>1 && !this.isProjectSet){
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
.transfer-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px; }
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
.card-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 18px; }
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
.import-options__policies { display: grid; grid-template-columns: auto repeat(3, minmax(0, 1fr)); gap: 10px; align-items: center; }
.import-options__policies .el-checkbox { white-space: nowrap; }
.preview-card { margin-top: 18px; }
.preview-summary { display: flex; flex-wrap: wrap; gap: 16px; padding: 16px 0; color: var(--el-text-color-secondary); font-size: 13px; }
.selected-resource-list { margin-top: 16px; padding: 12px; border: 1px solid var(--el-border-color-lighter); border-radius: 10px; background: var(--el-bg-color); }
.selected-resource-list__heading { display: flex; flex-wrap: wrap; gap: 8px; align-items: baseline; }
.selected-resource-list__heading span { color: var(--el-text-color-secondary); font-size: 12px; }
.selected-resource-list__items { display: grid; gap: 8px; margin-top: 8px; }
.resource-review-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.resource-action-select { width: 150px; }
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
@media (max-width: 900px) { .transfer-grid { grid-template-columns: 1fr; } }
@media (max-width: 900px) { .import-options__target, .import-options__policies { grid-template-columns: 1fr 1fr; } .create-project-toggle { grid-column: 1 / -1; margin-bottom: 0; } .import-options__policies .el-checkbox { grid-column: 1 / -1; } }
@container export-card (max-width: 460px) { .root-type, .root-resource, .root-version { flex-basis: 100%; width: 100%; } }
@media (max-width: 560px) { .import-options__target, .project-create-fields__inputs, .import-options__policies { grid-template-columns: 1fr; } .create-project-toggle, .import-options__policies .el-checkbox { grid-column: auto; } }
</style>
