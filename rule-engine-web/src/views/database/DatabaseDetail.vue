<template>
  <div class="uiue-list-page database-detail-page">
    <div class="detail-header uiue-detail-header">
      <div class="uiue-detail-header__title">
        <route-button size="small" class="uiue-detail-back" aria-label="返回" title="返回数据库列表" :to="backLocation()" :navigate="goBack"><app-icon name="Back" /></route-button>
        <div>
        <div class="detail-title">
          {{ isCreateMode ? '新建数据库数据源' : '编辑数据库数据源' }}
        </div>
        <div class="detail-meta">
          {{ form.datasourceName || '未命名数据源' }} /
          {{ form.datasourceCode || '待填写编码' }}
        </div>
        </div>
      </div>
      <div class="detail-actions uiue-detail-header__actions">
        <el-button v-permission="'database:test'"
          size="small"
          data-testid="test-database-connection"
          data-config-anchor="connection-test"
          :loading="connectionTesting"
          :disabled="!configurationReady || jdbcResolutionRequired"
          @click="handleTestDraft"
          >测试连接</el-button
        >
        <el-button
          v-permission="(form.id ? 'database:edit' : 'database:create')"
          size="small"
          type="primary"
          data-testid="save-database-datasource"
          data-config-anchor="save"
          :loading="saving"
          :disabled="!configurationReady || jdbcResolutionRequired"
          @click="handleSubmit"
          >保存</el-button
        >
      </div>
    </div>

    <div v-if="detailLoading" data-testid="database-detail-loading" role="status">正在加载数据库配置，请稍候…</div>
    <el-alert
      v-else-if="detailError"
      data-testid="database-detail-error"
      title="数据库配置加载失败"
      type="error"
      :closable="false"
      show-icon
    >
      <span>{{ detailError }}</span>
      <el-button size="small" data-testid="retry-database-detail" @click="loadDetail">重新加载</el-button>
    </el-alert>

    <el-alert
      v-if="configurationReady && jdbcResolutionRequired"
      type="warning"
      :closable="false"
      show-icon
      class="jdbc-resolution-alert"
      title="连接字段已修改，当前 JDBC URL 尚未确认"
      data-testid="jdbc-resolution-required"
    >
      <span>测试和保存前，请选择用当前字段生成并替换 URL，或保留自定义 URL 作为实际连接地址。</span>
      <div class="jdbc-url-preview">当前 JDBC URL：<code>{{ form.jdbcUrl }}</code></div>
      <div v-if="generatedJdbcUrl" class="jdbc-url-preview">按当前字段生成：<code>{{ generatedJdbcUrl }}</code></div>
      <div v-else>当前字段还不能生成 URL，请补全主机、端口和库名，或保留自定义 URL。</div>
      <div class="jdbc-resolution-actions">
        <el-button size="small" data-testid="replace-jdbc-url" :disabled="!generatedJdbcUrl" @click="generateJdbcUrl(true)">生成并替换URL</el-button>
        <el-button size="small" data-testid="keep-custom-jdbc-url" @click="keepCustomJdbcUrl">保留自定义URL</el-button>
      </div>
    </el-alert>

    <config-layer-guide
      guide-id="database-detail.steps"
      v-if="configurationReady"
      title="配置检查"
      description="按作用范围、连接参数、连接测试、保存草稿的顺序完成；高级连接池参数通常保持默认值。"
      aria-label="数据库数据源配置进度"
      test-id="database-config-progress"
      item-test-id-prefix="database-config-check"
      :items="configurationChecklist"
      show-progress
      interactive
      @select="goToChecklistItem"
    />

    <resource-preflight-panel
      v-if="configurationReady"
      resource-type="DATABASE"
      :resource-id="form.id"
      :config-signature="preflightConfigSignature"
    />

    <el-alert
      v-if="connectionTestStatus !== 'idle'"
      class="connection-test-status"
      :title="connectionTestOutdated ? '连接配置已变更，请重新测试' : connectionTestStatus === 'success' ? '连接测试成功' : '连接测试失败'"
      :description="connectionTestOutdated ? '上次测试对应修改前的配置，当前连接参数尚未验证。' : connectionTestMessage"
      :type="connectionTestOutdated ? 'warning' : connectionTestStatus === 'success' ? 'success' : 'error'"
      :closable="false"
      show-icon
    />

    <el-form
      v-if="!detailError"
      :disabled="!configurationReady || saving"
      :aria-busy="detailLoading"
      ref="form"
      :model="form"
      :rules="rules"
      label-width="120px"
      size="small"
      class="detail-form"
    >
      <el-row :gutter="12">
        <el-col :span="12">
          <el-form-item label="作用范围" data-config-anchor="scope">
            <el-select
              v-model="form.scope"
              style="width: 100%"
              @change="onScopeChange"
            >
              <el-option label="全局" value="GLOBAL" />
              <el-option label="项目级" value="PROJECT" />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item
            v-if="form.scope === 'PROJECT'"
            label="所属项目"
            prop="projectId"
          >
            <project-resource-select
              v-model="form.projectId"
              filterable
              placeholder="请选择项目"
              style="width: 100%"
             :projects="projects" />
          </el-form-item>
        </el-col>
      </el-row>
      <el-row :gutter="12">
        <el-col :span="12">
          <el-form-item label="数据源编码" prop="datasourceCode">
            <el-input
              v-model="form.datasourceCode"
              placeholder="如 customer_core_db"
            />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="数据源名称" prop="datasourceName">
            <el-input
              v-model="form.datasourceName"
              placeholder="如 客户核心库"
            />
          </el-form-item>
        </el-col>
      </el-row>
      <el-row :gutter="12">
        <el-col :span="8">
          <el-form-item label="数据库类型" data-config-anchor="connection">
            <el-select
              v-model="form.dbType"
              style="width: 100%"
              @change="onDbTypeChange"
            >
              <el-option
                v-for="item in dbTypeOptions"
                :key="item.value"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="16">
          <el-form-item label="驱动类">
            <el-input v-model="form.driverClassName" />
          </el-form-item>
        </el-col>
      </el-row>
      <el-form-item label="连接方式">
        <el-radio-group v-model="form.connectionMode">
          <el-radio-button value="DIRECT">直连</el-radio-button>
          <el-radio-button value="SSH_TUNNEL">SSH隧道</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-row :gutter="12">
        <el-col :span="14">
          <el-form-item label="数据库主机">
            <el-input
              v-model="form.host"
              placeholder="如 mysql.internal"
              @update:model-value="onJdbcPartChange"
            />
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="端口">
            <el-input-number
              v-model="form.port"
              :min="1"
              :max="65535"
              controls-position="right"
              style="width: 100%"
              :controls="false"
              @change="onJdbcPartChange"
            />
          </el-form-item>
        </el-col>
        <el-col :span="14">
          <el-form-item label="库名/服务名">
            <el-input
              v-model="form.databaseName"
              placeholder="如 rule_engine"
              @update:model-value="onJdbcPartChange"
            />
          </el-form-item>
        </el-col>
      </el-row>
      <el-form-item label="扩展参数">
        <el-input
          v-model="form.jdbcParams"
          placeholder="useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai，也可直接追加在JDBC URL后"
          @update:model-value="onJdbcPartChange"
        />
      </el-form-item>
      <el-form-item label="JDBC URL" prop="jdbcUrl">
        <el-input
          v-model="form.jdbcUrl"
          placeholder="jdbc:mysql://host:3306/db?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
          @update:model-value="onJdbcUrlChange"
        >
          <template v-slot:append>
            <el-button @click="generateJdbcUrl(true)">生成</el-button>
          </template>
        </el-input>
        <el-checkbox
          v-model="form.jdbcAutoBuild"
          class="jdbc-checkbox"
          @change="onJdbcAutoBuildChange"
          >按上方表单自动生成 JDBC URL</el-checkbox
        >
        <div class="field-help" data-testid="jdbc-mode-hint">{{ jdbcModeHint }}</div>
      </el-form-item>
      <el-row :gutter="12">
        <el-col :span="12">
          <el-form-item label="用户名">
            <el-input v-model="form.username" autocomplete="off" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="密码">
            <el-input
              v-model="form.password"
              :disabled="isCredentialCleared('password')"
              type="password"
              autocomplete="new-password"
              show-password
            />
            <div class="field-help">{{ credentialHint('password') }}</div>
            <el-checkbox v-if="hasStoredCredential('password') || isCredentialCleared('password')" :model-value="isCredentialCleared('password')" @change="setCredentialCleared('password', $event)">清除已存密码</el-checkbox>
          </el-form-item>
        </el-col>
      </el-row>
      <div v-if="form.connectionMode === 'SSH_TUNNEL'" class="form-section">
        <div class="section-title">SSH 隧道</div>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="SSH主机">
              <el-input v-model="form.sshHost" placeholder="堡垒机地址" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="SSH端口">
              <el-input-number
                v-model="form.sshPort"
                :min="1"
                :max="65535"
                controls-position="right"
                style="width: 100%"
                :controls="false"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="SSH用户">
              <el-input v-model="form.sshUsername" autocomplete="off" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="SSH密码">
              <el-input
                v-model="form.sshPassword"
                :disabled="isCredentialCleared('sshPassword')"
                type="password"
                autocomplete="new-password"
                show-password
              />
              <div class="field-help">{{ credentialHint('sshPassword') }}</div>
              <el-checkbox v-if="hasStoredCredential('sshPassword') || isCredentialCleared('sshPassword')" :model-value="isCredentialCleared('sshPassword')" @change="setCredentialCleared('sshPassword', $event)">清除已存 SSH 密码</el-checkbox>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="私钥口令">
              <el-input
                v-model="form.sshPassphrase"
                :disabled="isCredentialCleared('sshPassphrase')"
                type="password"
                autocomplete="new-password"
                show-password
              />
              <div class="field-help">{{ credentialHint('sshPassphrase') }}</div>
              <el-checkbox v-if="hasStoredCredential('sshPassphrase') || isCredentialCleared('sshPassphrase')" :model-value="isCredentialCleared('sshPassphrase')" @change="setCredentialCleared('sshPassphrase', $event)">清除已存私钥口令</el-checkbox>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="16">
            <el-form-item label="SSH私钥">
                <monaco-editor
                  v-model:value="form.sshPrivateKey"
                  :read-only="isCredentialCleared('sshPrivateKey')"
                  language="plaintext"
                  height="130px"
                  :options="{ minimap: { enabled: false }, wordWrap: 'on' }"
              />
                <div class="field-help">{{ credentialHint('sshPrivateKey') }}；密码和私钥二选一</div>
                <el-checkbox v-if="hasStoredCredential('sshPrivateKey') || isCredentialCleared('sshPrivateKey')" :model-value="isCredentialCleared('sshPrivateKey')" @change="setCredentialCleared('sshPrivateKey', $event)">清除已存私钥</el-checkbox>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="SSH超时">
              <el-input-number
                v-model="form.sshTimeoutMs"
                :min="1000"
                :step="1000"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
        </el-row>
      </div>
      <el-alert v-if="poolIssue" :title="poolIssue" type="warning" :closable="false" show-icon>
        <el-button link type="primary" @click="advancedPanels = ['advanced']">检查高级连接设置</el-button>
      </el-alert>
      <el-collapse v-model="advancedPanels" class="advanced-settings">
        <el-collapse-item title="高级连接设置（可选）" name="advanced">
          <el-row :gutter="12">
            <el-col :span="8">
              <el-form-item label="最大连接数">
                <el-input-number
                  v-model="form.maxPoolSize"
                  :min="1"
                  :max="100"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="最小空闲">
                <el-input-number
                  v-model="form.minIdle"
                  :min="0"
                  :max="100"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="连接超时">
                <el-input-number
                  v-model="form.connectionTimeoutMs"
                  :min="250"
                  :step="500"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="8">
              <el-form-item label="空闲超时">
                <el-input-number
                  v-model="form.idleTimeoutMs"
                  :min="10000"
                  :step="60000"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
          </el-row>
          <el-form-item label="校验 SQL">
            <monaco-editor
              v-model:value="form.validationQuery"
              language="sql"
              height="90px"
            />
            <div class="field-help">仅允许单条只读 SELECT 查询，例如 MySQL/PostgreSQL 使用 SELECT 1，Oracle 使用 SELECT 1 FROM DUAL。</div>
          </el-form-item>
        </el-collapse-item>
      </el-collapse>
      <el-form-item label="说明">
        <el-input v-model="form.description" type="textarea" :rows="2" />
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
    </el-form>
  </div>
</template>

<script>
import { reservedCodeRule } from '@/utils/reservedContentCode'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import { hasPermission } from '@/security/permissionState'
import { editableResource } from '@/api/governance'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import ConfigLayerGuide from '@/components/common/ConfigLayerGuide.vue'
import workspaceTabTitleMixin from '@/mixins/workspaceTabTitleMixin'
import configurationDraftMixin from '@/mixins/configurationDraftMixin'
import credentialEditMixin from '@/mixins/credentialEditMixin'
import {
  createDbDatasource,
  getDbDatasource,
  testDbDatasourceDraft,
  updateDbDatasource,
} from '@/api/database'
import { listProjects } from '@/api/project'
import MonacoEditor from '@/components/MonacoEditor'
import ResourcePreflightPanel from '@/components/common/ResourcePreflightPanel.vue'
import { normalizeProjectId } from '@/utils/projectContext'

export default {
  name: 'DatabaseDetail',
  mixins: [credentialEditMixin, configurationDraftMixin(vm => ({ form: vm.form })), workspaceTabTitleMixin(vm => vm.form.datasourceName)],
  components: { ProjectResourceSelect, MonacoEditor, ResourcePreflightPanel, ConfigLayerGuide },
  data() {
    return {
      projects: [],
      detailLoading: false,
      detailLoaded: false,
      detailError: '',
      jdbcConfirmedPartsSignature: '',
      jdbcGenerationFailed: false,
      saving: false,
      connectionTesting: false,
      connectionTestStatus: 'idle',
      connectionTestMessage: '',
      connectionTestSignature: '',
      submissionSignature: '',
      advancedPanels: [],
      form: this.emptyForm(),
      rules: {
        datasourceCode: [
          reservedCodeRule,
          { required: true, message: '请输入数据源编码', trigger: 'blur' },
        ],
        datasourceName: [
          { required: true, message: '请输入数据源名称', trigger: 'blur' },
        ],
        jdbcUrl: [
          { required: true, message: '请输入 JDBC URL', trigger: 'blur' },
        ],
        projectId: [
          { required: true, message: '请选择所属项目', trigger: 'change' },
        ],
      },
      dbTypeOptions: [
        {
          label: 'MySQL',
          value: 'MYSQL',
          driver: 'com.mysql.cj.jdbc.Driver',
          validation: 'SELECT 1',
          port: 3306,
          params:
            'useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false',
        },
        {
          label: 'PostgreSQL',
          value: 'POSTGRESQL',
          driver: 'org.postgresql.Driver',
          validation: 'SELECT 1',
          port: 5432,
          params: 'sslmode=disable',
        },
        {
          label: 'Oracle',
          value: 'ORACLE',
          driver: 'oracle.jdbc.OracleDriver',
          validation: 'SELECT 1 FROM DUAL',
          port: 1521,
          params: '',
        },
        {
          label: 'SQL Server',
          value: 'SQLSERVER',
          driver: 'com.microsoft.sqlserver.jdbc.SQLServerDriver',
          validation: 'SELECT 1',
          port: 1433,
          params: 'encrypt=false;trustServerCertificate=true',
        },
        {
          label: '其他',
          value: 'OTHER',
          driver: '',
          validation: 'SELECT 1',
          port: 0,
          params: '',
        },
      ],
    }
  },
  computed: {
    poolIssue() {
      const { maxPoolSize = 5, minIdle = 1, connectionTimeoutMs } = this.form
      if ((maxPoolSize ?? 5) < 1) return '最大连接数至少为 1'
      if ((minIdle ?? 1) < 0 || (minIdle ?? 1) > (maxPoolSize ?? 5)) return '最小空闲连接数应在 0 和最大连接数之间'
      if (connectionTimeoutMs != null && connectionTimeoutMs < 250) return '连接超时至少为 250 毫秒'
      return ''
    },
    isCreateMode() {
      return !this.$route.params.id || this.$route.params.id === 'new'
    },
    configurationReady() {
      return this.isCreateMode || (this.detailLoaded && !this.detailLoading && !this.detailError)
    },
    generatedJdbcUrl() {
      return this.buildJdbcUrl(this.form)
    },
    jdbcResolutionRequired() {
      if (this.form.connectionMode === 'SSH_TUNNEL' || !String(this.form.jdbcUrl || '').trim()) return false
      return this.jdbcGenerationFailed || (!this.form.jdbcAutoBuild &&
        this.jdbcPartsSignature() !== this.jdbcConfirmedPartsSignature &&
        this.generatedJdbcUrl !== this.form.jdbcUrl)
    },
    jdbcModeHint() {
      if (this.form.connectionMode === 'SSH_TUNNEL') {
        return 'SSH 隧道以数据库主机和端口为转发目标，优先按结构化连接参数生成隧道 URL；当前 JDBC URL 不代表最终隧道地址。'
      }
      if (this.form.dbType === 'OTHER') return '此数据库类型不支持自动生成，请直接填写自定义 URL；实际连接以当前 JDBC URL 为准。'
      return this.form.jdbcAutoBuild
        ? '根据上方数据库类型、主机、端口、库名和扩展参数自动生成 JDBC URL。'
        : '自动生成已关闭，实际连接以当前 JDBC URL 为准；修改上方连接字段不会自动替换 URL。'
    },
    connectionTestOutdated() {
      return Boolean(this.connectionTestSignature) &&
        this.connectionTestSignature !== this.connectionConfigSignature()
    },
    configurationChecklist() {
      const scopeReady = this.isScopeConfigured()
      const connectionReady = this.isConnectionConfigured() && !this.jdbcResolutionRequired
      const testReady =
        connectionReady &&
        this.connectionTestStatus === 'success' &&
        this.connectionTestSignature === this.connectionConfigSignature()
      const submissionReady =
        Boolean(this.submissionSignature) &&
        this.submissionSignature === this.configurationFingerprint
      return [
        {
          key: 'scope',
          order: 1,
          label: '作用范围',
          help: scopeReady ? '已选择资源生效范围' : '选择全局或项目级，并指定项目',
          status: scopeReady ? 'READY' : 'PENDING',
          anchor: 'scope',
        },
        {
          key: 'connection',
          order: 2,
          label: '连接参数',
          help: this.jdbcResolutionRequired
            ? '连接字段已修改，请确认实际使用的 JDBC URL'
            : connectionReady
            ? '连接地址和连接方式已填写'
            : '填写连接地址，SSH 模式还需完成隧道参数',
          status: connectionReady ? 'READY' : 'PENDING',
          anchor: 'connection',
        },
        {
          key: 'connection-test',
          order: 3,
          label: '连接测试',
          help: testReady
            ? '连接和校验 SQL 已通过'
            : this.connectionTestOutdated
              ? '连接配置已变更，请重新测试'
              : this.connectionTestStatus === 'error'
              ? '上次测试失败，修改参数后重新测试'
              : '填写完成后测试连接',
          status: testReady ? 'READY' : 'PENDING',
          anchor: 'connection-test',
        },
        {
          key: 'submission',
          order: 4,
          label: '保存草稿',
          help: submissionReady ? '当前草稿已保存' : '完成前置检查后保存草稿',
          status: submissionReady ? 'READY' : 'PENDING',
          anchor: 'save',
        },
      ]
    },
    readyChecklistCount() {
      return this.configurationChecklist.filter((item) => item.status === 'READY')
        .length
    },
    preflightConfigSignature() {
      return this.form.id ? this.configurationSignature() : ''
    },
  },
  created() {
    if (this.isCreateMode) {
      this.form = this.emptyForm()
      if (this.$route.query.projectId)
        this.form.projectId = normalizeProjectId(this.$route.query.projectId)
      this.jdbcConfirmedPartsSignature = this.jdbcPartsSignature()
      this.markConfigurationSaved()
    } else {
      this.loadDetail()
    }
    this.loadProjects()
  },
  methods: {
    emptyForm() {
      return {
        id: null,
        scope: 'PROJECT',
        projectId: null,
        datasourceCode: '',
        datasourceName: '',
        dbType: 'MYSQL',
        connectionMode: 'DIRECT',
        host: '',
        port: 3306,
        databaseName: '',
        jdbcParams:
          'useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false',
        jdbcAutoBuild: true,
        driverClassName: 'com.mysql.cj.jdbc.Driver',
        jdbcUrl: '',
        username: '',
        password: '',
        clearCredentials: [],
        sshHost: '',
        sshPort: 22,
        sshUsername: '',
        sshPassword: '',
        sshPrivateKey: '',
        sshPassphrase: '',
        sshTimeoutMs: 10000,
        maxPoolSize: 5,
        minIdle: 1,
        connectionTimeoutMs: 3000,
        idleTimeoutMs: 600000,
        validationQuery: 'SELECT 1',
        description: '',
        status: 1,
      }
    },
    isScopeConfigured() {
      return (
        this.form.scope === 'GLOBAL' ||
        (this.form.scope === 'PROJECT' && Number(this.form.projectId) > 0)
      )
    },
    isConnectionConfigured() {
      const form = this.form
      const jdbcUrl = String(form.jdbcUrl || this.buildJdbcUrl(form) || '').trim()
      const host = String(form.host || '').trim()
      const databaseName = String(form.databaseName || '').trim()
      const endpointReady =
        Boolean(jdbcUrl) &&
        (form.connectionMode !== 'SSH_TUNNEL' ||
          (Boolean(host) && Number(form.port) > 0 && (form.dbType === 'OTHER' || Boolean(databaseName))))
      if (!endpointReady) return false
      if (form.connectionMode !== 'SSH_TUNNEL') return true
      return Boolean(
        String(form.sshHost || '').trim() &&
          String(form.sshUsername || '').trim() &&
          (String(form.sshPassword || '').trim() ||
            String(form.sshPrivateKey || '').trim() ||
            this.hasStoredCredential('sshPassword') || this.hasStoredCredential('sshPrivateKey'))
      )
    },
    connectionConfigSignature() {
      const form = this.form
      return JSON.stringify({
        dbType: form.dbType,
        connectionMode: form.connectionMode,
        host: form.host,
        port: form.port,
        databaseName: form.databaseName,
        jdbcParams: form.jdbcParams,
        jdbcUrl: form.jdbcUrl,
        driverClassName: form.driverClassName,
        username: form.username,
        password: form.password,
        clearCredentials: form.clearCredentials || [],
        sshHost: form.sshHost,
        sshPort: form.sshPort,
        sshUsername: form.sshUsername,
        sshPassword: form.sshPassword,
        sshPrivateKey: form.sshPrivateKey,
        sshPassphrase: form.sshPassphrase,
        sshTimeoutMs: form.sshTimeoutMs,
        maxPoolSize: form.maxPoolSize,
        minIdle: form.minIdle,
        connectionTimeoutMs: form.connectionTimeoutMs,
        idleTimeoutMs: form.idleTimeoutMs,
        validationQuery: form.validationQuery,
      })
    },
    configurationSignature() {
      const form = { ...this.form }
      delete form.jdbcAutoBuild
      return JSON.stringify(form)
    },
    goToChecklistItem(item) {
      if (!item || !item.anchor || !this.$el) return
      const target = this.$el.querySelector(
        `[data-config-anchor="${item.anchor}"]`
      )
      if (!target) return
      if (target.scrollIntoView)
        target.scrollIntoView({ behavior: 'smooth', block: 'start' })
      const focusTarget = target.matches && target.matches('input, textarea, button, [tabindex]')
        ? target
        : target.querySelector &&
          target.querySelector('input, textarea, button, [tabindex]')
      if (focusTarget && focusTarget.focus) focusTarget.focus({ preventScroll: true })
    },
    backLocation() {
      const projectId = normalizeProjectId(this.$route.query.projectId)
      return projectId ? { path: '/database', query: { projectId } } : '/database'
    },
    goBack() { this.$router.push(this.backLocation()) },
    async loadProjects() {
      try {
        const res = await listProjects({ pageNum: 1, pageSize: 500, status: 1 })
        this.projects = (res.data && res.data.records) || []
      } catch (e) {
        this.projects = []
      }
    },
    async loadDetail() {
      if (this.detailLoading || this.isCreateMode) return
      this.detailLoading = true
      this.detailLoaded = false
      this.detailError = ''
      try {
        const res = await getDbDatasource(this.$route.params.id)
        if (res.data?.id && hasPermission('database:edit')) res.data = await editableResource('DATABASE', res.data.id, res.data)
        const data = res && res.data ? res.data : res
        if (!data || !data.id) throw new Error('未找到数据库配置，请返回列表确认该数据源仍然存在。')
        this.form = this.normalizeLoadedForm({
          ...this.emptyForm(),
          ...data,
          jdbcAutoBuild: false,
        })
        this.jdbcConfirmedPartsSignature = this.jdbcPartsSignature()
        this.jdbcGenerationFailed = false
        this.detailLoaded = true
        this.markConfigurationSaved()
      } catch (error) {
        this.detailError = error.message || '无法读取数据库配置，请重新加载。'
      } finally {
        this.detailLoading = false
      }
    },
    onScopeChange(scope) {
      if (scope === 'GLOBAL') this.form.projectId = 0
      if (
        scope === 'PROJECT' &&
        (!this.form.projectId || this.form.projectId <= 0)
      )
        this.form.projectId = null
    },
    onDbTypeChange(value) {
      const option = this.dbTypeOptions.find((item) => item.value === value)
      if (!option) return
      if (option.driver) this.form.driverClassName = option.driver
      if (option.validation) this.form.validationQuery = option.validation
      if (option.port) this.form.port = option.port
      this.form.jdbcParams = option.params || ''
      this.onJdbcPartChange()
    },
    onJdbcPartChange() {
      if (this.form.jdbcAutoBuild) this.generateJdbcUrl(false)
    },
    jdbcPartsSignature() {
      const { dbType, host, port, databaseName, jdbcParams } = this.form
      return JSON.stringify({ dbType, host, port, databaseName, jdbcParams })
    },
    onJdbcUrlChange() {
      this.form.jdbcAutoBuild = false
      this.jdbcGenerationFailed = false
    },
    keepCustomJdbcUrl() {
      this.form.jdbcAutoBuild = false
      this.jdbcConfirmedPartsSignature = this.jdbcPartsSignature()
      this.jdbcGenerationFailed = false
    },
    onJdbcAutoBuildChange(enabled) {
      if (enabled) this.generateJdbcUrl(true)
    },
    generateJdbcUrl(showWarning) {
      const jdbcUrl = this.buildJdbcUrl(this.form)
      if (jdbcUrl) {
        this.form.jdbcUrl = jdbcUrl
        this.jdbcConfirmedPartsSignature = this.jdbcPartsSignature()
        this.jdbcGenerationFailed = false
        return true
      }
      this.jdbcGenerationFailed = true
      if (showWarning)
        this.$message.warning(this.form.dbType === 'OTHER' ? '此数据库类型不支持自动生成，请填写并保留自定义 JDBC URL' : '请先填写数据库主机、端口和库名/服务名')
      return false
    },
    buildJdbcUrl(form) {
      const host = (form.host || '').trim()
      const port = form.port
      const databaseName = (form.databaseName || '').trim()
      const params = (form.jdbcParams || '').trim()
      if (!host || !port) return ''
      if (form.dbType === 'MYSQL') {
        if (!databaseName) return ''
        return this.appendQuestionParams(
          `jdbc:mysql://${host}:${port}/${databaseName}`,
          params
        )
      }
      if (form.dbType === 'POSTGRESQL') {
        if (!databaseName) return ''
        return this.appendQuestionParams(
          `jdbc:postgresql://${host}:${port}/${databaseName}`,
          params
        )
      }
      if (form.dbType === 'ORACLE') {
        if (!databaseName) return ''
        return this.appendQuestionParams(
          `jdbc:oracle:thin:@//${host}:${port}/${databaseName}`,
          params
        )
      }
      if (form.dbType === 'SQLSERVER') {
        let url = `jdbc:sqlserver://${host}:${port}`
        if (databaseName) url += `;databaseName=${databaseName}`
        if (params) url += `;${params.replace(/^[?;]/, '')}`
        return url
      }
      return ''
    },
    appendQuestionParams(url, params) {
      if (!params) return url
      const normalized = params.replace(/^[?&]/, '')
      return `${url}${url.indexOf('?') >= 0 ? '&' : '?'}${normalized}`
    },
    normalizeForm(form) {
      const data = { ...form }
      if (data.scope === 'GLOBAL') data.projectId = 0
      if (!data.jdbcUrl) data.jdbcUrl = this.buildJdbcUrl(data)
      delete data.jdbcAutoBuild
      return data
    },
    normalizeLoadedForm(form) {
      const data = { ...form, clearCredentials: [] }
      if (
        data.scope === 'PROJECT' &&
        (!data.projectId || data.projectId <= 0)
      ) {
        data.projectId = null
      }
      return data
    },
    handleSubmit() {
      if (this.poolIssue) return this.showPoolIssue()
      if (!this.configurationReady || this.jdbcResolutionRequired || this.saving) return
      this.$refs.form.validate(async (valid) => {
        if (!valid || !this.configurationReady || this.jdbcResolutionRequired || this.saving) return
        if (this.skipUnchangedConfiguration(this.form.id)) return
        this.saving = true
        try {
          const data = this.normalizeForm(this.form)
          const submittedFingerprint = this.configurationFingerprint
          const response = this.isCreateMode
            ? await createDbDatasource(data)
            : await updateDbDatasource(data)
          const unchanged = submittedFingerprint === this.configurationFingerprint
          this.applySavedCredentialState(data)
          const createdId = !this.form.id && response.data?.resourceId
          if (createdId) this.form.id = createdId
          this.submissionSignature = unchanged ? this.configurationFingerprint : submittedFingerprint
          this.markConfigurationSaved(this.submissionSignature)
          await completeResourceChange(this, response)
          if (createdId) await this.$router.replace('/database/' + createdId)
        } finally {
          this.saving = false
        }
      })
    },
    showPoolIssue() {
      this.advancedPanels = ['advanced']
      this.$message.warning(this.poolIssue)
    },
    handleTestDraft() {
      if (this.poolIssue) return this.showPoolIssue()
      if (!this.configurationReady || this.jdbcResolutionRequired) return
      this.$refs.form.validate(async (valid) => {
        if (!valid || !this.configurationReady || this.jdbcResolutionRequired || this.connectionTesting) return
        const testedSignature = this.connectionConfigSignature()
        this.connectionTesting = true
        this.connectionTestStatus = 'idle'
        this.connectionTestMessage = ''
        this.connectionTestSignature = ''
        try {
          await testDbDatasourceDraft(this.normalizeForm(this.form))
          this.connectionTestStatus = 'success'
          this.connectionTestSignature = testedSignature
          this.connectionTestMessage = '数据库连接和校验 SQL 均已通过，可以继续保存草稿。'
          if (!this.connectionTestOutdated) this.$message.success('连接成功')
        } catch (e) {
          this.connectionTestStatus = 'error'
          this.connectionTestSignature = testedSignature
          this.connectionTestMessage = e.message || '请检查连接地址、账号、网络或校验 SQL。'
        } finally {
          this.connectionTesting = false
        }
      })
    },
  },
}
</script>

<style lang="scss" scoped>
.database-detail-page {
  .detail-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
  }
  .detail-title {
    font-size: 20px;
    font-weight: 700;
    color: var(--tianshu-text-primary);
  }
  .detail-meta {
    color: var(--tianshu-text-tertiary);
    font-size: 13px;
    margin-top: 4px;
  }
  .detail-actions {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .connection-test-status {
    margin-bottom: 12px;
  }
  .jdbc-resolution-alert {
    margin-bottom: 12px;
  }
  .jdbc-url-preview {
    margin-top: 8px;
    code {
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
  }
  .jdbc-resolution-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    margin-top: 10px;
    .el-button + .el-button {
      margin-left: 0;
    }
  }
  .advanced-settings {
    margin: 4px 0 14px;
    border-top: 1px solid var(--tianshu-border-subtle);
    border-bottom: 1px solid var(--tianshu-border-subtle);
  }
  .field-help {
    margin-top: 4px;
    color: var(--tianshu-text-tertiary);
    font-size: 12px;
    line-height: 1.5;
  }
  .detail-form {
    background: var(--tianshu-bg-surface);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    padding: 16px;
  }
  .jdbc-checkbox {
    margin-top: 6px;
  }
  .form-section {
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    padding: 12px 12px 0;
    margin-bottom: 12px;
  }
  .section-title {
    color: var(--tianshu-text-secondary);
    font-weight: 700;
    margin-bottom: 10px;
  }
  .code-input :deep(textarea) {
    font-family: Menlo, Monaco, Consolas, monospace;
    font-size: 12px;
    line-height: 1.5;
  }
}
</style>
