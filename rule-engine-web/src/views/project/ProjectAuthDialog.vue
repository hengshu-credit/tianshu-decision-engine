<template>
  <el-dialog
    class="project-auth-dialog"
    :title="institution ? '全局项目鉴权' : '项目调用鉴权'"
    :model-value="visible"
    width="1180px"
    transition="el-fade-in-linear"
    append-to-body
    @close="$emit('update:visible', false)"
  >
    <div v-if="!institution" class="project-context">
      <div>
        <div class="project-name">
          {{ project.projectName || '未命名项目' }}
        </div>
        <div class="project-code">{{ project.projectCode }}</div>
      </div>
      <div class="project-help">
        可为外部调用方生成临时 Token。有效时长和冗余时长由所选鉴权配置决定。
      </div>
    </div>
    <p v-else class="project-help">可为同一机构配置多组凭据。每条凭据可调用全局规则和分流实验，项目访问范围由该凭据单独授权。</p>

    <el-tabs v-model="activeTab" class="auth-tabs" @tab-click="onTabClick">
      <el-tab-pane label="鉴权配置" name="auth">
        <div class="section-toolbar">
          <div class="section-copy">
            列表仅显示脱敏值，完整账号、密码和密钥可随时再次查看。
          </div>
          <el-button
            v-permission="authPermission('create')"
            type="primary"
            size="small"
            :icon="ElIconPlus"
            @click="openCreateAuth"
            >新增鉴权</el-button
          >
        </div>
        <el-table show-overflow-tooltip height="100%"
          :aria-busy="authLoading"
          :data="authList"
          border
          size="small"
          empty-text="暂无鉴权配置"
        >
          <el-table-column v-if="institution" prop="institutionName" label="机构名称" min-width="130" />
          <el-table-column v-if="institution" label="项目访问范围" min-width="145">
            <template #default="{ row }">{{ accessSummary(row) }}</template>
          </el-table-column>
          <el-table-column v-if="institution" label="管理归属项目" min-width="130">
            <template #default="{ row }">{{ row.managementProjectName || (row.managementProjectId ? '项目 #' + row.managementProjectId : '未关联') }}</template>
          </el-table-column>
          <el-table-column
            prop="authCode"
            label="鉴权编码"
            min-width="135"
            show-overflow-tooltip
          />
          <el-table-column
            prop="authName"
            label="名称"
            min-width="120"
            show-overflow-tooltip
          />
          <el-table-column label="鉴权方式" min-width="110">
            <template v-slot="{ row }">{{
              authTypeLabel(row.authType)
            }}</template>
          </el-table-column>
          <el-table-column label="账号 / Access Key" min-width="145">
            <template v-slot="{ row }"
              ><code>{{ row.identifierMasked || '—' }}</code></template
            >
          </el-table-column>
          <el-table-column label="密码 / 密钥" min-width="145">
            <template v-slot="{ row }"
              ><code>{{ row.secretMasked || '—' }}</code></template
            >
          </el-table-column>
          <el-table-column label="Token 时效" min-width="130">
            <template v-slot="{ row }">
              <div>{{ formatDuration(row.tokenTtlSeconds) }}</div>
              <div class="table-secondary">
                冗余 {{ formatDuration(row.tokenGraceSeconds) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column label="SFTP 登录" min-width="96">
            <template #default="{ row }">{{ row.sftpEnabled ? '已开通' : '未开通' }}</template>
          </el-table-column>
          <el-table-column
            label="访问策略"
            min-width="190"
            show-overflow-tooltip
          >
            <template v-slot="{ row }">{{
              policySummary(row.accessPolicyJson)
            }}</template>
          </el-table-column>
          <el-table-column label="状态" width="74" align="center">
            <template v-slot="{ row }">
              <el-tag
                :type="row.status === 1 ? 'success' : 'info'"
                size="small"
                >{{ row.status === 1 ? '启用' : '停用' }}</el-tag
              >
            </template>
          </el-table-column>
          <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(institution ? ['账单', '完整值', '编辑', '重置密钥', '停用', '删除'] : ['账单', '完整值', '编辑', '重置密钥', '生成临时 Token', 'Token 记录', '停用', '删除'])" align="center" fixed="right">
            <template v-slot="{ row }">
              <div v-if="!institution || mayManageAccess(row)" class="auth-row-actions">
                <route-button v-permission="{ code: 'billing:view', projectId: institution ? 0 : project.id }"
                  link size="small" type="primary" title="查看调用与账单"
                  :to="{ path: '/billing', query: { authId: String(row.id) } }"
                  :navigate="() => openBilling(row)">账单</route-button>
                <el-button
                  link
                  size="small"
                  type="primary"
                  @click="viewFullAuth(row)"
                  v-permission="authPermission('reveal')"
                  >完整值</el-button
                >
                <el-button
                  v-if="row.authType !== 'LEGACY_TOKEN'"
                  v-permission="authPermission('edit')"
                  link
                  size="small"
                  type="warning"
                  @click="openEditAuth(row)"
                  >编辑</el-button
                >
                <el-button
                  v-if="
                    row.authType === 'API_KEY' || row.authType === 'HMAC_SHA256'
                  "
                  v-permission="authPermission('rotate')"
                  link
                  size="small"
                  type="warning"
                  @click="regenerateAuth(row)"
                  >重置密钥</el-button
                >
                <el-button
                  v-if="row.authType === 'LEGACY_TOKEN'"
                  v-permission="authPermission('rotate')"
                  link
                  size="small"
                  type="warning"
                  @click="regenerateLegacyToken(row)"
                  >重置令牌</el-button
                >
                <el-button
                  v-if="!institution"
                  v-permission="authPermission('issue')"
                  link
                  size="small"
                  type="primary"
                  :loading="issuingAuth?.id === row.id"
                  :disabled="!canIssueToken(row)"
                  @click="issueToken(row)"
                >生成临时 Token</el-button>
                <el-button
                  link
                  size="small"
                  type="info"
                  v-if="!institution"
                  @click="openTokens(row)"
                  >Token 记录</el-button
                >
                <el-button
                  v-permission="authPermission('status')"
                  link
                  size="small"
                  :type="row.status === 1 ? 'warning' : 'success'"
                  @click="toggleAuth(row)"
                  >{{
                  row.status === 1 ? '停用' : '启用'
                }}</el-button>
                <el-button v-if="row.authType !== 'LEGACY_TOKEN'" v-permission="authPermission('delete')"
                  link size="small" type="danger" @click="deleteAuth(row)">删除</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane v-if="!institution" label="临时 Token" name="tokens">
        <div class="section-toolbar token-toolbar">
          <el-select
            v-model="selectedAuthId"
            aria-label="选择鉴权配置"
            placeholder="选择鉴权配置"
            filterable
            @change="selectTokenAuth"
          >
            <el-option v-for="auth in authList" :key="auth.id" :value="auth.id"
              :label="auth.authName + '（' + auth.authCode + '）'" />
          </el-select>
          <div>
            <el-button size="small" :disabled="!selectedAuth" @click="loadTokens">刷新</el-button>
            <el-button
              v-permission="authPermission('issue')"
              size="small"
              type="primary"
              :loading="!!selectedAuth && issuingAuth?.id === selectedAuth.id"
              :disabled="!canIssueToken(selectedAuth)"
              @click="issueToken(selectedAuth)"
            >生成临时 Token</el-button>
          </div>
        </div>
        <el-table show-overflow-tooltip height="100%"
          v-if="selectedAuth"
          :aria-busy="tokenLoading"
          :data="tokenList"
          border
          size="small"
          empty-text="该鉴权尚未签发临时 Token"
        >
          <el-table-column
            prop="tokenCode"
            label="Token 编码"
            min-width="210"
            show-overflow-tooltip
          />
          <el-table-column label="Token" min-width="155"
            ><template v-slot="{ row }"
              ><code>{{ row.tokenMasked }}</code></template
            ></el-table-column
          >
          <el-table-column prop="issuedTime" label="签发时间" min-width="155" />
          <el-table-column prop="expireTime" label="正常截止" min-width="155" />
          <el-table-column
            prop="graceExpireTime"
            label="冗余截止"
            min-width="155"
          />
          <el-table-column label="状态" width="82" align="center">
            <template v-slot="{ row }"
              ><el-tag :type="tokenStatus(row).type" size="small">{{
                tokenStatus(row).label
              }}</el-tag></template
            >
          </el-table-column>
          <el-table-column fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['完整值', '撤销'])" align="center">
            <template v-slot="{ row }">
              <el-button
                link
                size="small"
                type="primary"
                @click="viewFullToken(row)"
                v-permission="authPermission('reveal')"
                >完整值</el-button
              >
              <el-button
                v-if="row.status === 1"
                v-permission="authPermission('revoke')"
                class="btn-delete"
                link
                size="small"
                type="danger"
                @click="revokeToken(row)"
                >撤销</el-button
              >
            </template>
          </el-table-column>
        </el-table>
        <p v-else class="token-empty">请选择鉴权配置查看临时 Token 记录</p>
        <el-pagination
          v-if="selectedAuth"
          class="dialog-pagination"
          :current-page="tokenQuery.pageNum"
          :page-size="tokenQuery.pageSize"
          :total="tokenTotal"
          layout="total,prev,pager,next"
          @current-change="onTokenPageChange"
        />
      </el-tab-pane>

      <el-tab-pane v-if="canViewAuthLogs" label="访问审计" name="logs">
        <el-form
          :inline="true"
          size="small"
          class="log-filter"
          @keyup.enter="queryAccessLogs"
        >
          <el-form-item label="鉴权方式">
            <el-select
              v-model="logQuery.authType"
              clearable
              placeholder="全部"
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
              v-model="logQuery.authCode"
              clearable
              placeholder="如 BASIC_MAIN"
          /></el-form-item>
          <el-form-item label="Token 编码"
            ><el-input
              v-model="logQuery.tokenCode"
              clearable
              placeholder="如 TOKEN_..."
          /></el-form-item>
          <el-form-item label="结果">
            <el-select
              v-model="logQuery.success"
              clearable
              placeholder="全部"
              style="width: 100px"
            >
              <el-option label="成功" :value="1" /><el-option
                label="失败"
                :value="0"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="访问日期">
            <el-date-picker
              v-model="logDateRange"
              type="daterange"
              value-format="YYYY-MM-DD"
              range-separator="至"
              start-placeholder="开始日期"
              end-placeholder="结束日期"
            />
          </el-form-item>
          <el-form-item
            ><el-button type="primary" @click="queryAccessLogs">查询</el-button
            ><el-button @click="resetAccessLogs">重置</el-button></el-form-item
          >
        </el-form>
        <el-table show-overflow-tooltip height="100%"
          :aria-busy="logLoading"
          :data="accessLogs"
          border
          size="small"
          empty-text="暂无访问记录"
        >
          <el-table-column prop="createTime" label="访问时间" min-width="155" />
          <el-table-column
            prop="authCode"
            label="鉴权编码"
            min-width="125"
            show-overflow-tooltip
          />
          <el-table-column prop="authType" label="方式" min-width="105"
            ><template v-slot="{ row }">{{
              authTypeLabel(row.authType)
            }}</template></el-table-column
          >
          <el-table-column
            prop="tokenCode"
            label="Token 编码"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column
            prop="requestMethod"
            label="方法"
            width="70"
            align="center"
          />
          <el-table-column
            prop="requestUri"
            label="请求路径"
            min-width="220"
            show-overflow-tooltip
          />
          <el-table-column label="结果" width="72" align="center"
            ><template v-slot="{ row }"
              ><el-tag
                :type="row.success === 1 ? 'success' : 'danger'"
                size="small"
                >{{ row.success === 1 ? '成功' : '失败' }}</el-tag
              ></template
            ></el-table-column
          >
          <el-table-column
            prop="failureReason"
            label="失败原因"
            min-width="150"
            show-overflow-tooltip
          />
        </el-table>
        <el-pagination
          class="dialog-pagination"
          :current-page="logQuery.pageNum"
          :page-size="logQuery.pageSize"
          :total="logTotal"
          layout="total,prev,pager,next"
          @current-change="onLogPageChange"
        />
      </el-tab-pane>
    </el-tabs>

    <template v-slot:footer>
      <span
        ><el-button
          size="small"
          type="primary"
          @click="$emit('update:visible', false)"
          >关闭</el-button
        ></span
      >
    </template>

    <el-dialog
      :title="authForm.id ? '编辑鉴权' : '新增鉴权'"
      v-model="authFormVisible"
      width="900px"
      append-to-body
    >
      <el-form
        ref="authForm"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="authForm"
        :rules="authRules"
        :disabled="savingAuth"
        label-width="120px"
        size="small"
      >
        <template v-if="institution">
          <el-form-item v-if="institutions.length" label="所属机构">
            <el-select v-model="authForm.institutionId" :disabled="!!authForm.id" clearable filterable
              placeholder="选择已有机构，或留空新建机构" style="width: 100%">
              <el-option v-for="org in institutions" :key="org.id" :value="org.id" :label="org.name" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="!authForm.institutionId" label="新机构名称" prop="institutionName">
            <el-input v-model="authForm.institutionName" maxlength="128" placeholder="填写机构名称" />
          </el-form-item>
          <el-form-item label="管理归属项目">
            <project-resource-select v-model="authForm.managementProjectId" :disabled="!!authForm.id"
              clearable :placeholder="authForm.id ? '未关联项目' : '可选，搜索项目名称或编码'" aria-label="管理归属项目" />
          </el-form-item>
          <p class="form-section-help">管理归属用于标识这条凭据归哪个项目管理。可访问的项目请在下方授权。</p>
          <el-form-item label="项目访问范围">
            <el-select v-model="authForm.projectAccessMode" aria-label="项目访问范围">
              <el-option label="仅全局" value="GLOBAL_ONLY" />
              <el-option label="全局及指定项目" value="SELECTED" />
              <el-option label="全局及全部项目" value="ALL" :disabled="!canGrantAllProjects" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="authForm.projectAccessMode === 'SELECTED'" label="授权项目" prop="accessProjectIds">
            <project-resource-select v-model="authForm.accessProjectIds" multiple required-permission="project-auth:grant"
              placeholder="搜索并选择一个或多个项目" aria-label="授权项目" />
          </el-form-item>
        </template>
        <el-form-item label="鉴权编码" prop="authCode"
          ><el-input
            v-model="authForm.authCode"
            :disabled="!!authForm.id"
            placeholder="稳定编码，创建后不可修改"
        /></el-form-item>
        <el-form-item label="显示名称" prop="authName"
          ><el-input v-model="authForm.authName" placeholder="如 合作方主账号"
        /></el-form-item>
        <el-form-item label="鉴权方式" prop="authType">
          <el-select
            v-model="authForm.authType"
            :disabled="!!authForm.id"
            style="width: 100%"
            @change="clearTypeCredentials"
          >
            <el-option label="账号密码（Basic）" value="BASIC" />
            <el-option label="API Key" value="API_KEY" />
            <el-option label="HMAC-SHA256" value="HMAC_SHA256" />
          </el-select>
        </el-form-item>
        <template v-if="authForm.authType === 'BASIC'">
          <el-form-item label="账号" prop="identifier"
            ><el-input v-model="authForm.identifier" :disabled="!!authForm.id && !canRotateCredential" autocomplete="off" :placeholder="authForm.id ? '留空保留原账号' : '请输入账号'"
          /></el-form-item>
          <el-form-item label="密码" prop="secret"
            ><el-input
              v-model="authForm.secret" :disabled="!!authForm.id && !canRotateCredential"
              show-password
              autocomplete="new-password"
              :placeholder="authForm.id ? '留空保留原密码' : '请输入密码'"
          /></el-form-item>
        </template>
        <template v-else-if="authForm.authType === 'API_KEY'">
          <el-form-item label="传递位置" prop="placement"
            ><el-select v-model="authForm.placement" style="width: 100%"
              ><el-option label="请求头 Header" value="HEADER" /><el-option
                label="查询参数 Query"
                value="QUERY" /></el-select
          ></el-form-item>
          <el-form-item label="参数名" prop="parameterName"
            ><el-input
              v-model="authForm.parameterName"
              placeholder="X-Rule-Api-Key"
          /></el-form-item>
          <el-form-item label="API Key"
            ><el-input
              v-model="authForm.secret" :disabled="!!authForm.id && !canRotateCredential"
              show-password
              :placeholder="credentialPlaceholder"
          /></el-form-item>
        </template>
        <template v-else-if="authForm.authType === 'HMAC_SHA256'">
          <el-form-item label="Access Key"
            ><el-input
              v-model="authForm.identifier" :disabled="!!authForm.id && !canRotateCredential"
              :placeholder="credentialPlaceholder"
          /></el-form-item>
          <el-form-item label="Secret"
            ><el-input
              v-model="authForm.secret" :disabled="!!authForm.id && !canRotateCredential"
              show-password
              :placeholder="credentialPlaceholder"
          /></el-form-item>
        </template>
        <div class="form-section">
          <div class="form-section-title">SFTP 登录</div>
          <el-form-item label="开通 SFTP">
            <el-switch v-model="authForm.sftpEnabled" aria-label="开通 SFTP" />
          </el-form-item>
          <p v-if="authForm.sftpEnabled" class="form-section-help">{{ sftpHelp }}</p>
        </div>
        <div class="form-section">
          <div class="form-section-title">临时 Token 生命周期</div>
          <el-form-item label="有效时长（秒）"
            ><el-input-number
              v-model="authForm.tokenTtlSeconds"
              :min="1"
              :max="604800"
              controls-position="right"
          /></el-form-item>
          <el-form-item label="冗余时长（秒）"
            ><el-input-number
              v-model="authForm.tokenGraceSeconds"
              :min="0"
              :max="86400"
              controls-position="right"
          /></el-form-item>
        </div>
        <div class="form-section">
          <div class="form-section-title">入口白名单</div>
          <div class="form-section-help">
            白名单保护该鉴权下的所有受保护接口。IP 支持单个地址和
            CIDR；反向代理场景只信任服务端配置的可信代理。
          </div>
          <el-row :gutter="12">
            <el-col :span="12">
              <el-form-item label="IP / CIDR">
                <el-input
                  v-model="authPolicy.ipWhitelistText"
                  type="textarea"
                  :rows="4"
                  placeholder="每行一个，如 10.0.0.0/8"
                />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="Host">
                <el-input
                  v-model="authPolicy.hostWhitelistText"
                  type="textarea"
                  :rows="4"
                  placeholder="每行一个，如 api.example.com 或 *.example.com"
                />
              </el-form-item>
            </el-col>
          </el-row>
        </div>
        <div class="form-section">
          <div class="form-section-title">业务执行保护</div>
          <div class="form-section-help">
            QPS、并发和总超时只作用于开放规则执行与同步执行；令牌签发、规则同步和日志上报不受这些执行阈值影响。0
            表示不限制。
          </div>
          <el-row :gutter="12">
            <el-col :span="8"
              ><el-form-item label="QPS"
                ><el-input-number
                  v-model="authPolicy.qps"
                  :min="0"
                  :max="100000"
                  controls-position="right"
                  style="width: 100%" /></el-form-item
            ></el-col>
            <el-col :span="8"
              ><el-form-item label="突发容量"
                ><el-input-number
                  v-model="authPolicy.burst"
                  :min="0"
                  :max="1000000"
                  controls-position="right"
                  style="width: 100%" /></el-form-item
            ></el-col>
            <el-col :span="8"
              ><el-form-item label="最大并发"
                ><el-input-number
                  v-model="authPolicy.maxConcurrent"
                  :min="0"
                  :max="10000"
                  controls-position="right"
                  style="width: 100%" /></el-form-item
            ></el-col>
          </el-row>
          <el-row :gutter="12">
            <el-col :span="12"
              ><el-form-item label="总超时(ms)"
                ><el-input-number
                  v-model="authPolicy.requestTimeoutMs"
                  :min="0"
                  :max="600000"
                  :step="100"
                  controls-position="right"
                  style="width: 100%" /></el-form-item
            ></el-col>
            <el-col :span="12"
              ><el-form-item label="异步访问日志"
                ><el-switch
                  v-model="authForm.asyncAccessLogEnabled"
                  :active-value="1"
                  :inactive-value="0"
                  active-text="开启"
                  inactive-text="同步写入" /></el-form-item
            ></el-col>
          </el-row>
        </div>
        <el-form-item label="状态"
          ><el-switch
            v-model="authForm.status" :disabled="!!authForm.id && !canChangeStatus"
            :active-value="1"
            :inactive-value="0"
            active-text="启用"
            inactive-text="停用"
        /></el-form-item>
      </el-form>
      <template v-slot:footer>
        <span
          ><el-button size="small" @click="authFormVisible = false"
            >取消</el-button
          ><el-button
            v-permission="authPermission(authForm.id ? 'edit' : 'create')"
            size="small"
            type="primary"
            :loading="savingAuth"
            @click="submitAuth"
            >保存</el-button
          ></span
        >
      </template>
    </el-dialog>

    <el-dialog
      title="完整鉴权值"
      v-model="fullDialogVisible"
      width="560px"
      append-to-body
    >
      <el-alert
        title="完整值来自加密存储，请仅在受控环境查看和复制。"
        type="warning"
        :closable="false"
        show-icon
      />
      <div v-if="fullCredential.identifier" class="secret-row">
        <span class="secret-label">账号 / Access Key</span
        ><code>{{ fullCredential.identifier }}</code
        ><el-button link @click="copyValue(fullCredential.identifier)"
          >复制</el-button
        >
      </div>
      <div v-if="fullCredential.sftpEnabled && fullCredential.sftpLogin" class="secret-row">
        <span class="secret-label">SFTP 登录名</span><code>{{ fullCredential.sftpLogin }}</code>
        <el-button link @click="copyValue(fullCredential.sftpLogin)">复制</el-button>
      </div>
      <div class="secret-row">
        <span class="secret-label">令牌 / 密钥</span
        ><code>{{ fullCredential.secret || '—' }}</code
        ><el-button
          v-if="fullCredential.secret"
          link
          @click="copyValue(fullCredential.secret)"
          >复制</el-button
        >
      </div>
      <template v-slot:footer>
        <span
          ><el-button
            size="small"
            type="primary"
            @click="fullDialogVisible = false"
            >关闭</el-button
          ></span
        >
      </template>
    </el-dialog>

    <el-dialog
      title="完整临时 Token"
      v-model="fullTokenDialogVisible"
      width="620px"
      append-to-body
    >
      <div v-if="fullToken" class="section-copy token-details">
        <div>鉴权编码 <code>{{ fullToken.authCode }}</code></div>
        <div>有效至 {{ fullToken.expireTime }}，冗余截止 {{ fullToken.graceExpireTime }}</div>
        <div>调用时使用 Authorization: Bearer &lt;Token&gt;，开放接口还需传入 X-Auth-Code。</div>
      </div>
      <div v-if="fullToken" class="token-code-block">
        <code>{{ fullToken.accessToken }}</code>
      </div>
      <template v-slot:footer>
        <span
          ><el-button size="small" :disabled="!fullToken" @click="copyValue(fullToken.accessToken)"
            >复制</el-button
          ><el-button
            size="small"
            type="primary"
            @click="fullTokenDialogVisible = false"
            >关闭</el-button
          ></span
        >
      </template>
    </el-dialog>
  </el-dialog>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { reservedCodeRule } from '@/utils/reservedContentCode'
import { markRaw } from 'vue'
import { Plus as ElIconPlus } from '@element-plus/icons-vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import { hasPermission, hasUnrestrictedPermissions } from '@/security/permissionState'
import { normalizeProjectId } from '@/utils/projectContext'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import {
  listInstitutionAuths, createInstitutionAuth, updateInstitutionAuth, deleteInstitutionAuth,
  updateInstitutionAuthStatus, getInstitutionAuthFull, regenerateInstitutionAuthSecret,
} from '@/api/institutionAuth'
import {
  listProjectAuths,
  createProjectAuth,
  updateProjectAuth,
  updateProjectAuthStatus,
  getProjectAuthFull,
  deleteProjectAuth,
  regenerateProjectAuthSecret,
  listProjectAuthTokens,
  issueProjectAuthToken,
  getProjectAuthTokenFull,
  revokeProjectAuthToken,
  listProjectAuthAccessLogs,
  getFullToken,
  regenerateToken,
} from '@/api/project'

export default {
  data() {
    const validateBasicField = (rule, value, callback) => {
      if (!this.authForm.id && this.authForm.authType === 'BASIC' && !String(value || '').trim()) {
        callback(
          new Error(rule.field === 'identifier' ? '请输入账号' : '请输入密码')
        )
        return
      }
      callback()
    }
    const validateApiParameter = (rule, value, callback) => {
      if (this.authForm.authType === 'API_KEY' && !String(value || '').trim()) {
        callback(new Error('请输入 API Key 参数名'))
        return
      }
      callback()
    }
    return {
      activeTab: 'auth',
      dialogGeneration: 0,
      authLoading: false,
      authList: [],
      authFormVisible: false,
      savingAuth: false,
      authForm: this.emptyAuthForm(),
      authPolicy: this.emptyAccessPolicy(),
      authRules: {
        accessProjectIds: [{ type: 'array', required: true, min: 1, message: '请至少选择一个授权项目', trigger: 'change' }],
        institutionName: [{ required: true, whitespace: true, message: '请填写机构名称', trigger: 'blur' }],
        authCode: [
          { ...reservedCodeRule, validator: (rule, value, callback) => this.authForm.id ? callback() : reservedCodeRule.validator(rule, value, callback) },
          { required: true, message: '请输入鉴权编码', trigger: 'blur' },
        ],
        authName: [
          { required: true, message: '请输入显示名称', trigger: 'blur' },
        ],
        authType: [
          { required: true, message: '请选择鉴权方式', trigger: 'change' },
        ],
        identifier: [{ validator: validateBasicField, trigger: 'blur' }],
        secret: [{ validator: validateBasicField, trigger: 'blur' }],
        placement: [
          {
            required: true,
            message: '请选择 API Key 传递位置',
            trigger: 'change',
          },
        ],
        parameterName: [{ validator: validateApiParameter, trigger: 'blur' }],
      },
      fullDialogVisible: false,
      fullCredential: {},
      selectedAuthId: null,
      issuingAuth: null,
      tokenListRequest: 0,
      tokenLoading: false,
      tokenList: [],
      tokenTotal: 0,
      tokenQuery: { pageNum: 1, pageSize: DEFAULT_TABLE_PAGE_SIZE },
      fullTokenDialogVisible: false,
      fullToken: null,
      logLoading: false,
      accessLogs: [],
      logTotal: 0,
      logDateRange: [],
      logQuery: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        authType: '',
        authCode: '',
        tokenCode: '',
        success: '',
      },
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
  name: 'ProjectAuthDialog',
  components: { ProjectResourceSelect },
  props: {
    visible: { type: Boolean, default: false },
    project: { type: Object, default: () => ({}) },
    institution: { type: Boolean, default: false },
  },
  computed: {
    canRotateCredential() { return hasPermission(this.authPermission('rotate')) },
    canChangeStatus() { return hasPermission(this.authPermission('status')) },
    canViewAuthLogs() { return !this.institution && hasPermission(this.authPermission('logs')) },
    canGrantAllProjects() { return hasUnrestrictedPermissions('project-auth:grant') },
    authApi() {
      if (this.institution) return {
        list: listInstitutionAuths, create: createInstitutionAuth, update: updateInstitutionAuth,
        remove: deleteInstitutionAuth, setStatus: updateInstitutionAuthStatus, full: getInstitutionAuthFull, regenerate: regenerateInstitutionAuthSecret,
      }
      const projectId = this.project.id
      return {
        list: () => listProjectAuths(projectId),
        create: data => createProjectAuth(projectId, data),
        update: (id, data) => updateProjectAuth(projectId, id, data),
        remove: id => deleteProjectAuth(projectId, id),
        setStatus: (id, status) => updateProjectAuthStatus(projectId, id, status),
        full: id => getProjectAuthFull(projectId, id),
        regenerate: id => regenerateProjectAuthSecret(projectId, id),
      }
    },
    institutions() {
      const byId = new Map()
      for (const row of this.authList) {
        if (row.institutionId) byId.set(row.institutionId, { id: row.institutionId, name: row.institutionName })
      }
      return Array.from(byId.values())
    },
    credentialPlaceholder() { return this.authForm.id ? '留空保留原值' : '新建时留空则自动生成' },
    sftpHelp() {
      if (this.authForm.authType === 'HMAC_SHA256') return '使用本配置的 Access Key 作为 SFTP 登录名，Secret 作为密码。'
      if (this.authForm.authType === 'BASIC') return '使用本配置的账号与密码直接登录 SFTP。'
      return '使用 SFTP 登录名和本配置的 API Key 直接登录。保存后可在「完整值」中查看登录名。'
    },
    selectedAuth() {
      return this.authList.find(auth => auth.id === this.selectedAuthId)
    },
  },
  watch: {
    authFormVisible(value) {
      if (!value) this.authForm = this.emptyAuthForm()
    },
    fullDialogVisible(value) {
      if (!value) this.fullCredential = {}
    },
    fullTokenDialogVisible(value) {
      if (!value) this.fullToken = null
    },
    visible: {
      deep: true,
      immediate: true,

      handler(value) {
        this.dialogGeneration++
        if (value && (this.institution || this.project.id)) {
          this.selectedAuthId = null
          this.authList = []
          this.tokenList = []
          this.tokenTotal = 0
          this.activeTab = 'auth'
          this.loadAuths()
        } else {
          this.authFormVisible = false
          this.fullDialogVisible = false
          this.fullCredential = {}
          this.tokenListRequest++
          this.tokenLoading = false
          this.issuingAuth = null
          this.fullTokenDialogVisible = false
          this.fullToken = null
        }
      },
    },
  },
  beforeUnmount() { this.dialogGeneration++ },
  methods: {
    openBilling(row) {
      this.$emit('update:visible', false)
      return this.$router.push({ path: '/billing', query: { authId: String(row.id) } })
    },
    authPermission(action) {
      return this.institution ? { code: 'institution-auth:' + action, scope: 'GLOBAL' }
        : { code: 'project-auth:' + action, scope: 'PROJECT', projectId: this.project.id }
    },
    async deleteAuth(row) {
      try {
        await this.$confirm('删除后，此鉴权及其签发的临时令牌将立即失效。', '删除鉴权', { type: 'warning' })
      } catch { return }
      await this.authApi.remove(row.id)
      this.$message.success('鉴权已删除')
      await this.loadAuths()
    },
    accessSummary(row) {
      if (row.projectAccessMode == null || row.projectAccessMode === 'GLOBAL_ONLY') return '仅全局'
      if (row.projectAccessMode === 'ALL') return '全局及全部项目'
      if (row.projectAccessMode === 'SELECTED' && Array.isArray(row.accessProjectIds)) {
        return row.accessProjectIds.length ? '全局及指定项目（' + row.accessProjectIds.map(id => '#' + id).join('、') + '）' : '仅全局（指定项目已清空）'
      }
      return '项目访问范围无效'
    },
    mayManageAccess(row) {
      if (row.projectAccessMode == null || row.projectAccessMode === 'GLOBAL_ONLY') return true
      if (row.projectAccessMode === 'ALL') return this.canGrantAllProjects
      const ids = row.accessProjectIds
      if (row.projectAccessMode !== 'SELECTED' || !Array.isArray(ids)) return false
      return ids.every(id => normalizeProjectId(id) != null && hasPermission('project-auth:grant', { scope: 'PROJECT', projectId: id }))
    },
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    emptyAuthForm() {
      return {
        id: null,
        ...(this.institution ? { institutionId: null, institutionName: '', managementProjectId: null, projectAccessMode: 'GLOBAL_ONLY', accessProjectIds: [] } : {}),
        sftpEnabled: false,
        authCode: '',
        authName: '',
        authType: 'BASIC',
        identifier: '',
        secret: '',
        placement: 'HEADER',
        parameterName: 'X-Rule-Api-Key',
        tokenTtlSeconds: 7200,
        tokenGraceSeconds: 600,
        asyncAccessLogEnabled: 1,
        status: 1,
      }
    },
    emptyAccessPolicy() {
      return {
        ipWhitelistText: '',
        hostWhitelistText: '',
        qps: 0,
        burst: 0,
        maxConcurrent: 0,
        requestTimeoutMs: 0,
      }
    },
    async loadAuths() {
      const generation = this.dialogGeneration
      this.authLoading = true
      try {
        const projectId = this.project.id
        const res = await this.authApi.list()
        if (this.visible && generation === this.dialogGeneration && projectId === this.project.id) this.authList = res.data || []
      } finally {
        this.authLoading = false
      }
    },
    onTabClick(tab) {
      const name =
        tab && (tab.paneName ?? tab.name ?? (tab.props && tab.props.name))
      if (name === 'logs') this.loadAccessLogs()
      if (name === 'tokens' && this.selectedAuth) this.loadTokens()
    },
    openCreateAuth() {
      this.authForm = this.emptyAuthForm()
      this.authPolicy = this.emptyAccessPolicy()
      this.authFormVisible = true
    },
    clearTypeCredentials() {
      this.authForm.identifier = ''
      this.authForm.secret = ''
      this.$refs.authForm?.clearValidate(['identifier', 'secret'])
    },
    openEditAuth(row) {
      const form = this.emptyAuthForm()
      for (const field of Object.keys(form)) {
        if (field !== 'identifier' && field !== 'secret' && row[field] != null) form[field] = row[field]
      }
      this.authForm = form
      if (this.institution) this.authForm.accessProjectIds = [...(row.accessProjectIds || [])]
      this.authPolicy = this.parseAccessPolicy(row.accessPolicyJson)
      this.authFormVisible = true
    },
    submitAuth() {
      this.$refs.authForm.validate(async (valid) => {
        if (!valid || this.savingAuth) return
        if (this.institution && this.authForm.id) {
          const original = this.authList.find(row => String(row.id) === String(this.authForm.id))
          if (!original || !this.mayManageAccess(original)) {
            this.$message.error('当前账户不能管理这条凭据的已有项目授权')
            return
          }
        }
        let payload
        try {
          payload = this.buildAuthPayload()
        } catch (e) {
          this.$message.error(e.message)
          return
        }
        this.savingAuth = true
        try {
          if (this.authForm.id) {
            await this.authApi.update(this.authForm.id, payload)
          } else {
            await this.authApi.create(payload)
          }
          this.$message.success('鉴权配置已保存')
          this.authFormVisible = false
          await this.loadAuths()
        } finally {
          this.savingAuth = false
        }
      })
    },
    parseAccessPolicy(value) {
      let policy = {}
      try {
        policy =
          typeof value === 'string' && value.trim()
            ? JSON.parse(value)
            : value || {}
      } catch (e) {
        policy = {}
      }
      return {
        ...this.emptyAccessPolicy(),
        qps: Number(policy.qps || 0),
        burst: Number(policy.burst || 0),
        maxConcurrent: Number(policy.maxConcurrent || 0),
        requestTimeoutMs: Number(policy.requestTimeoutMs || 0),
        ipWhitelistText: (policy.ipWhitelist || []).join('\n'),
        hostWhitelistText: (policy.hostWhitelist || []).join('\n'),
      }
    },
    policyItems(value) {
      const seen = {}
      return String(value || '')
        .split(/[\n,]/)
        .map((item) => item.trim())
        .filter((item) => {
          if (!item || seen[item]) return false
          seen[item] = true
          return true
        })
    },
    buildAuthPayload() {
      const policy = {
        ipWhitelist: this.policyItems(this.authPolicy.ipWhitelistText),
        hostWhitelist: this.policyItems(this.authPolicy.hostWhitelistText),
        qps: Number(this.authPolicy.qps || 0),
        burst: Number(this.authPolicy.burst || 0),
        maxConcurrent: Number(this.authPolicy.maxConcurrent || 0),
        requestTimeoutMs: Number(this.authPolicy.requestTimeoutMs || 0),
      }
      this.validateAccessPolicy(policy)
      const payload = { ...this.authForm, accessPolicyJson: JSON.stringify(policy) }
      if (payload.institutionId) delete payload.institutionName
      if (this.institution && !payload.institutionId && !payload.institutionName?.trim()) {
        throw new Error('请选择所属机构或填写新机构名称')
      }
      if (this.institution) {
        if (payload.projectAccessMode === 'SELECTED' && !payload.accessProjectIds?.length) {
          throw new Error('请至少选择一个授权项目')
        }
        if (!this.mayManageAccess(payload)) throw new Error('当前账户不能授予该项目访问范围')
        payload.accessProjectIds = payload.projectAccessMode === 'SELECTED'
          ? Array.from(new Set(payload.accessProjectIds.map(normalizeProjectId))) : []
      }
      if (payload.id || !payload.managementProjectId) delete payload.managementProjectId
      return payload
    },
    validateAccessPolicy(policy) {
      if (policy.ipWhitelist.length > 256)
        throw new Error('IP 白名单最多 256 项')
      if (policy.hostWhitelist.length > 256)
        throw new Error('Host 白名单最多 256 项')
      policy.ipWhitelist.forEach((value) => {
        if (!this.isValidIpOrCidr(value))
          throw new Error('IP 白名单格式不合法：' + value)
      })
      policy.hostWhitelist.forEach((value) => {
        if (!this.isValidHostPattern(value))
          throw new Error('Host 白名单格式不合法：' + value)
      })
      if (policy.qps > 0 && policy.burst > 0 && policy.burst < policy.qps) {
        throw new Error('突发容量不能小于 QPS')
      }
      if (policy.requestTimeoutMs > 0 && policy.requestTimeoutMs < 100) {
        throw new Error('总超时必须为 0 或不少于 100ms')
      }
    },
    isValidIpOrCidr(value) {
      const parts = String(value || '').split('/')
      if (parts.length > 2 || !parts[0]) return false
      const address = parts[0]
      const ipv4 = address.split('.')
      let maxPrefix = 128
      let valid = false
      if (ipv4.length === 4) {
        valid = ipv4.every(
          (item) =>
            /^\d{1,3}$/.test(item) && Number(item) >= 0 && Number(item) <= 255
        )
        maxPrefix = 32
      } else if (address.includes(':') && /^[0-9A-Fa-f:.]+$/.test(address)) {
        try {
          const parsed = new URL('http://[' + address + ']/')
          valid =
            parsed.hostname.startsWith('[') && parsed.hostname.endsWith(']')
        } catch (e) {
          valid = false
        }
      }
      if (!valid || parts.length === 1) return valid
      return (
        /^\d+$/.test(parts[1]) &&
        Number(parts[1]) >= 0 &&
        Number(parts[1]) <= maxPrefix
      )
    },
    isValidHostPattern(value) {
      let host = String(value || '').trim()
      if (host.startsWith('*.')) host = host.slice(2)
      if (
        !host ||
        host.length > 253 ||
        host.includes('://') ||
        host.includes('/') ||
        host.includes(':')
      )
        return false
      return host
        .split('.')
        .every((label) =>
          /^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$/.test(label)
        )
    },
    policySummary(value) {
      const policy = this.parseAccessPolicy(value)
      const parts = []
      const ipCount = this.policyItems(policy.ipWhitelistText).length
      const hostCount = this.policyItems(policy.hostWhitelistText).length
      if (ipCount || hostCount)
        parts.push('白名单 ' + (ipCount + hostCount) + ' 项')
      if (policy.qps) parts.push('QPS ' + policy.qps)
      if (policy.maxConcurrent) parts.push('并发 ' + policy.maxConcurrent)
      if (policy.requestTimeoutMs)
        parts.push('超时 ' + policy.requestTimeoutMs + 'ms')
      return parts.length ? parts.join(' / ') : '未限制'
    },
    async toggleAuth(row) {
      const status = row.status === 1 ? 0 : 1
      await this.authApi.setStatus(row.id, status)
      this.$message.success(status === 1 ? '鉴权已启用' : '鉴权已停用')
      await this.loadAuths()
    },
    async viewFullAuth(row) {
      const generation = this.dialogGeneration
      if (row.authType === 'LEGACY_TOKEN') {
        const res = await getFullToken(this.project.id)
        if (generation !== this.dialogGeneration) return
        this.fullCredential = { identifier: '', secret: res.data || '' }
        this.fullDialogVisible = true
        return
      }
      const res = await this.authApi.full(row.id)
      if (generation !== this.dialogGeneration) return
      this.fullCredential = res.data || {}
      this.fullDialogVisible = true
    },
    async regenerateLegacyToken() {
      try {
        await this.$confirm(
          '重置后原兼容令牌立即失效，确认继续吗？',
          '重置兼容令牌',
          { type: 'warning' }
        )
        const res = await regenerateToken(this.project.id)
        this.fullCredential = { identifier: '', secret: res.data || '' }
        this.fullDialogVisible = true
        this.$message.success('兼容令牌已重置，请立即更新调用方配置')
        await this.loadAuths()
      } catch (e) {
        // 用户取消重置时不需要提示。
      }
    },
    async regenerateAuth(row) {
      const generation = this.dialogGeneration
      try {
        await this.$confirm(
          '重置后原 API Key 或 HMAC Secret 立即失效，已签发的临时 Token 不受影响。确认继续吗？',
          '重置鉴权密钥',
          { type: 'warning' }
        )
        if (generation !== this.dialogGeneration) return
        const res = await this.authApi.regenerate(row.id)
        if (generation !== this.dialogGeneration) return
        this.fullCredential = res.data || {}
        this.fullDialogVisible = true
        this.$message.success('密钥已重置，请立即更新调用方配置')
        await this.loadAuths()
      } catch (e) {
        // 用户取消重置时不需要提示。
      }
    },
    async openTokens(row) {
      this.selectedAuthId = row.id
      this.activeTab = 'tokens'
      await this.selectTokenAuth()
    },
    async selectTokenAuth() {
      this.tokenQuery.pageNum = 1
      this.tokenList = []
      this.tokenTotal = 0
      await this.loadTokens()
    },
    async loadTokens() {
      if (!this.selectedAuth) return
      const request = ++this.tokenListRequest
      this.tokenLoading = true
      try {
        const res = await listProjectAuthTokens(
          this.project.id,
          this.selectedAuth.id,
          this.tokenQuery
        )
        const data = res.data || {}
        if (request !== this.tokenListRequest) return
        this.tokenList = data.records || []
        this.tokenTotal = data.total || 0
      } finally {
        if (request === this.tokenListRequest) this.tokenLoading = false
      }
    },
    onTokenPageChange(page) {
      this.tokenQuery.pageNum = page
      this.loadTokens()
    },
    canIssueToken(auth) {
      return auth?.status === 1 && this.project.status !== 0 && this.issuingAuth === null
    },
    async issueToken(auth) {
      if (!this.canIssueToken(auth)) return
      const projectId = this.project.id
      this.issuingAuth = auth
      try {
        const res = await issueProjectAuthToken(projectId, auth.id)
        if (!this.visible || this.project.id !== projectId || this.issuingAuth !== auth) return
        this.fullToken = { ...res.data, authCode: auth.authCode }
        this.fullTokenDialogVisible = true
        if (this.activeTab === 'tokens' && this.selectedAuthId === auth.id) {
          this.tokenQuery.pageNum = 1
          await this.loadTokens()
        }
      } finally {
        if (this.issuingAuth === auth) this.issuingAuth = null
      }
    },
    async viewFullToken(row) {
      const auth = this.selectedAuth
      const res = await getProjectAuthTokenFull(
        this.project.id,
        this.selectedAuth.id,
        row.id
      )
      if (!this.visible || this.selectedAuth !== auth) return
      this.fullToken = { ...res.data, authCode: auth.authCode }
      this.fullTokenDialogVisible = true
    },
    async revokeToken(row) {
      try {
        await this.$confirm(
          '撤销后该 Token 立即失效，确认继续吗？',
          '撤销临时 Token',
          { type: 'warning' }
        )
        await revokeProjectAuthToken(
          this.project.id,
          this.selectedAuth.id,
          row.id
        )
        this.$message.success('Token 已撤销')
        await this.loadTokens()
      } catch (e) {
        // 用户取消撤销时不需要提示。
      }
    },
    queryAccessLogs() {
      this.logQuery.pageNum = 1
      this.loadAccessLogs()
    },
    resetAccessLogs() {
      this.logDateRange = []
      this.logQuery = {
        pageNum: 1,
        pageSize: this.logQuery.pageSize,
        authType: '',
        authCode: '',
        tokenCode: '',
        success: '',
      }
      this.loadAccessLogs()
    },
    async loadAccessLogs() {
      this.logLoading = true
      try {
        const params = { ...this.logQuery }
        if (this.logDateRange && this.logDateRange.length === 2) {
          params.beginTime = this.logDateRange[0]
          params.endTime = this.logDateRange[1]
        }
        Object.keys(params).forEach((key) => {
          if (
            params[key] === '' ||
            params[key] === null ||
            params[key] === undefined
          )
            delete params[key]
        })
        const res = await listProjectAuthAccessLogs(this.project.id, params)
        const data = res.data || {}
        this.accessLogs = data.records || []
        this.logTotal = data.total || 0
      } finally {
        this.logLoading = false
      }
    },
    onLogPageChange(page) {
      this.logQuery.pageNum = page
      this.loadAccessLogs()
    },
    authTypeLabel(type) {
      return (
        {
          LEGACY_TOKEN: '兼容令牌',
          BASIC: '账号密码',
          API_KEY: 'API Key',
          HMAC_SHA256: 'HMAC-SHA256',
        }[type] ||
        type ||
        '—'
      )
    },
    formatDuration(seconds) {
      const value = Number(seconds || 0)
      if (value === 0) return '0 秒'
      if (value % 3600 === 0) return value / 3600 + ' 小时'
      if (value % 60 === 0) return value / 60 + ' 分钟'
      return value + ' 秒'
    },
    tokenStatus(row) {
      if (row.status !== 1) return { label: '已撤销', type: 'info' }
      const now = Date.now()
      if (row.graceExpireTime && now > new Date(row.graceExpireTime).getTime())
        return { label: '已失效', type: 'info' }
      if (row.expireTime && now > new Date(row.expireTime).getTime())
        return { label: '冗余期', type: 'warning' }
      return { label: '有效', type: 'success' }
    },
    async copyValue(value) {
      if (navigator.clipboard?.writeText) {
        try {
          await navigator.clipboard.writeText(value)
          this.$message.success('已复制到剪贴板')
          return
        } catch {
          // 浏览器禁止 Clipboard API 时尝试兼容方式。
        }
      }
      const input = document.createElement('textarea')
      input.value = value
      document.body.appendChild(input)
      input.select()
      try {
        if (document.execCommand('copy')) this.$message.success('已复制到剪贴板')
        else this.$message.warning('请选中完整值并手动复制')
      } finally {
        input.remove()
      }
    },
  },
  emits: ['update:visible'],
}
</script>

<style lang="scss">
// 居中的弹窗保持外框稳定。列表占用可用空间，缩到放不下筛选栏时仅正文纵向滚动。
.el-dialog.project-auth-dialog {
  height: min(640px, calc(100dvh - 64px));

  > .el-dialog__body {
    display: flex;
    flex-direction: column;
  }
}
</style>

<style lang="scss" scoped>
.auth-tabs {
  flex: 1 0 auto;
  min-width: 0;

  :deep(.el-tabs__content) {
    display: flex;
    flex: 1 0 auto;
    overflow: visible;
  }

  .el-tab-pane {
    display: flex;
    flex: 1;
    flex-direction: column;
    min-width: 0;
  }

  .el-table {
    flex: 1 0 144px;
    min-height: 144px;
  }
}
.token-empty {
  display: grid;
  flex: 1 0 96px;
  place-items: center;
  margin: 0;
  color: var(--tianshu-text-tertiary);
  text-align: center;
}
.project-context {
  display: flex;
  flex: none;
  justify-content: space-between;
  align-items: center;
  gap: 24px;
  overflow-wrap: anywhere;
  padding: 12px 16px;
  margin-bottom: 16px;
  border: 1px solid var(--tianshu-info-border);
  border-left: 4px solid var(--el-color-primary);
  border-radius: 4px;
  background: var(--tianshu-info-bg);
}
.project-name,
.section-title,
.form-section-title {
  color: var(--tianshu-text-primary);
  font-weight: 700;
}
.project-code,
.project-help,
.section-copy,
.table-secondary {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.5;
}
.project-code,
code {
  font-family: Menlo, Monaco, Consolas, monospace;
}
.project-help {
  max-width: 560px;
}
.section-toolbar {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  margin-bottom: 12px;
}
.auth-row-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 2px 0;
  line-height: 1;
}
.auth-row-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
.token-toolbar .el-select {
  width: min(320px, 100%);
}
.token-details {
  margin-bottom: 12px;
}
.dialog-pagination {
  margin-top: 16px;
  text-align: right;
}
.log-filter {
  padding: 12px 12px 0;
  margin-bottom: 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  background: var(--tianshu-bg-soft);
}
.form-section {
  padding: 12px 12px 0;
  margin-bottom: 16px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
}
.form-section-title {
  margin-bottom: 12px;
}
.form-section-help {
  margin: -4px 0 12px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.6;
}
.secret-row {
  display: grid;
  grid-template-columns: 130px minmax(0, 1fr) 48px;
  align-items: start;
  gap: 12px;
  padding: 12px 0;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.secret-label {
  color: var(--tianshu-text-tertiary);
}
.secret-row code,
.token-code-block code {
  color: var(--tianshu-text-primary);
  word-break: break-all;
  line-height: 1.6;
}
.token-code-block {
  padding: 16px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 4px;
  background: var(--tianshu-bg-soft);
}
@container workspace-dialog (max-width: 960px) {
  .project-context {
    align-items: flex-start;
    flex-direction: column;
    gap: 8px;
  }
  // 弹窗可独立于视口缩窄，宽操作列随表格横向滚动，避免遮挡鉴权信息。
  .auth-tabs :deep(.el-table tr .el-table-fixed-column--right) {
    position: relative !important;
    inset-inline: auto !important;
    z-index: auto;
    &::before { display: none; }
  }
}
@container workspace-dialog (max-width: 560px) {
  .log-filter :deep(.el-form-item) {
    display: flex;
    flex-wrap: wrap;
    margin-right: 0;
  }
  .log-filter :deep(.el-form-item__label) {
    width: 80px;
    justify-content: flex-start;
  }
  .log-filter :deep(.el-form-item__content) {
    flex: 1 1 184px;
  }
  .log-filter :deep(.el-range-editor) {
    width: 100%;
    min-width: 0;
    padding-inline: 4px;
  }
  .dialog-pagination {
    display: flex;
    flex-wrap: wrap;
    row-gap: 4px;
    :deep(.el-pager) { min-width: 0; overflow-x: auto; }
  }
}
</style>
