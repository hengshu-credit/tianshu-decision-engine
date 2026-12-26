<template>
  <div class="uiue-list-page account-page management-list-page">

    <section class="content-card management-table-region">
      <page-help tabs>
        <dismissible-guidance tag="p" guide-id="accounts.intro" label="账户管理说明">通过角色批量授权，并可对单个账户设置额外允许或明确拒绝。</dismissible-guidance>
      </page-help>
      <el-tabs class="management-table-region" v-model="activeTab">
        <el-tab-pane v-if="canViewAccounts" class="management-table-region" label="账户" name="accounts">
          <account-list-toolbar keyword-placeholder="用户名、显示名称或邮箱" :roles="canLoadRoleOptions ? roles : null" @query="accountQuery = $event">
            <table-column-settings v-model="tableColumnOrders.accountColumns" :columns="accountColumns" storage-key="tianshu:table-columns:account-management-accounts" />
            <el-button v-permission="'account:manage'" type="primary" size="small" @click="openAccountDialog()">新增账户</el-button>
          </account-list-toolbar>
          <el-table class="management-table" show-overflow-tooltip :aria-busy="loading" :data="filteredAccounts" row-key="id">
            <template v-for="columnKey in (tableColumnOrders.accountColumns || accountColumns.map(column => column.key))" :key="columnKey">
            <el-table-column v-if="columnKey === 'account'" label="账户" min-width="180">
              <template #default="{ row }">
                <div class="identity-cell">
                  <span class="identity-avatar">{{
                    accountInitial(row)
                  }}</span>
                  <span>
                    <strong>{{ row.displayName || row.username }}</strong>
                    <small>{{ row.username }}</small>
                  </span>
                </div>
              </template>
            </el-table-column>
            <el-table-column v-if="columnKey === 'email'" label="邮箱" min-width="220">
              <template #default="{ row }">
                <div class="email-cell">
                  <span>{{ row.email || '未设置' }}</span>
                  <el-tag v-if="row.email" :type="row.emailVerifiedAt ? 'success' : 'warning'" effect="plain" size="small">
                    {{ row.emailVerifiedAt ? '已验证' : '未验证' }}
                  </el-tag>
                </div>
              </template>
            </el-table-column>
            <el-table-column v-if="columnKey === 'roles'" label="角色" min-width="220">
              <template #default="{ row }">
                <div class="tag-list">
                  <el-tag
                    v-for="code in row.roleCodes"
                    :key="code"
                    type="info"
                    effect="plain"
                  >
                    {{ roleName(code) }}
                  </el-tag>
                  <span v-if="!row.roleCodes || !row.roleCodes.length" class="muted">
                    未分配角色
                  </span>
                </div>
              </template>
            </el-table-column>
            <el-table-column v-if="columnKey === 'permissions'" label="最终权限" width="110" align="right">
              <template #default="{ row }">
                <strong>{{ (row.effectivePermissions || []).length }}</strong>
                <span class="muted"> 项</span>
              </template>
            </el-table-column>
            <el-table-column v-if="columnKey === 'projectAccess'" label="可访问项目" min-width="180">
              <template #default="{ row }">
                <span>{{ row.projectAccessMode !== 'SELECTED' ? '全部项目' : ((row.projectIds || []).map(projectName).join('、') || '无项目') }}</span>
                <small class="scope-summary">{{ row.globalAccessible === false ? '全局不可访问' : row.globalEditable === false ? '全局只读' : '全局可编辑' }}</small>
              </template>
            </el-table-column>
            <el-table-column v-if="columnKey === 'status'" label="状态" width="90">
              <template #default="{ row }">
                <el-tag :type="row.status === 1 ? 'success' : 'info'">
                  {{ row.status === 1 ? '已启用' : '已停用' }}
                </el-tag>
              </template>
            </el-table-column>
            </template>
            <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['编辑', '权限调整', '重置密码', '停用', '启用'])" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-permission="'account:manage'"
                  link
                  data-action="edit"
                  type="primary"
                  @click="openAccountDialog(row)"
                >
                  编辑
                </el-button>
                <el-button
                  v-if="!isSuperAdmin(row) && !isSelf(row)" v-permission="'account:role-assign'"
                  link
                  data-action="configure"
                  type="primary"
                  @click="openPermissionDialog(row)"
                >
                  权限调整
                </el-button>
                <el-button
                  v-if="!isSuperAdmin(row) || isSelf(row)"
                  v-permission="passwordResetRequirement(row)"
                  link
                  data-action="reset"
                  @click="openPasswordDialog(row)"
                >
                  重置密码
                </el-button>
                <el-button
                  v-permission="'account:manage'"
                  link
                  :data-action="row.status === 1 ? 'disable' : 'publish'"
                  v-if="!isSuperAdmin(row)"
                  :type="row.status === 1 ? 'danger' : 'success'"
                  @click="toggleAccount(row)"
                >
                  {{ row.status === 1 ? '停用' : '启用' }}
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <el-tab-pane lazy v-if="canViewRoles" class="management-table-region" label="角色" name="roles">
          <account-list-toolbar keyword-placeholder="角色名称或编码" @query="roleQuery = $event">
            <table-column-settings v-model="tableColumnOrders.roleColumns" :columns="roleColumns" storage-key="tianshu:table-columns:account-management-roles" />
            <el-button v-permission="'role:manage'" type="primary" size="small" @click="openRoleDialog()">新增角色</el-button>
          </account-list-toolbar>
          <el-table class="management-table" show-overflow-tooltip :aria-busy="loading" :data="filteredRoles" row-key="id">
            <template v-for="columnKey in (tableColumnOrders.roleColumns || roleColumns.map(column => column.key))" :key="columnKey">
            <el-table-column v-if="columnKey === 'roleName'" prop="roleName" label="角色名称" min-width="180" />
            <el-table-column v-if="columnKey === 'roleCode'" prop="roleCode" label="角色编码" min-width="160" />
            <el-table-column v-if="columnKey === 'authorized'" label="已授权" width="110" align="right">
              <template #default="{ row }">
                <strong>{{ (row.permissionCodes || []).length }}</strong>
                <span class="muted"> 项</span>
              </template>
            </el-table-column>
            <el-table-column v-if="columnKey === 'memberCount'" prop="memberCount" label="成员" width="90" align="right" />
            <el-table-column v-if="columnKey === 'status'" label="状态" width="90">
              <template #default="{ row }">
                <el-tag :type="row.status === 1 ? 'success' : 'info'">
                  {{ row.status === 1 ? '已启用' : '已停用' }}
                </el-tag>
              </template>
            </el-table-column>
            </template>
            <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['配置权限', '停用', '启用'])" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="row.roleCode !== 'SUPER_ADMIN'" v-permission="'role:manage'"
                  link
                  data-action="configure"
                  type="primary"
                  @click="openRoleDialog(row)"
                >
                  配置权限
                </el-button>
                <el-button
                  v-if="row.roleCode !== 'SUPER_ADMIN'" v-permission="'role:manage'"
                  link
                  :data-action="row.status === 1 ? 'disable' : 'publish'"
                  :type="row.status === 1 ? 'danger' : 'success'"
                  @click="toggleRole(row)"
                >
                  {{ row.status === 1 ? '停用' : '启用' }}
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
        <el-tab-pane v-if="canViewLogs" class="management-table-region" label="操作日志" name="logs">
          <operation-logs v-if="activeTab === 'logs'" />
        </el-tab-pane>
      </el-tabs>
    </section>

    <el-dialog
      v-model="accountDialogVisible"
      :inert="accountSaving"
      :close-on-click-modal="false"
      :close-on-press-escape="!accountSaving"
      :show-close="!accountSaving"
      :before-close="done => closeConfigurationDialog('accountDialogVisible', done)"
      :title="accountForm.id ? '编辑账户' : '新增账户'"
      width="560px"
    >
      <el-form label-position="top">
        <el-form-item label="用户名">
          <el-input
            v-model="accountForm.username"
            data-testid="account-username-input"
            :disabled="Boolean(accountForm.id)"
          />
        </el-form-item>
        <el-form-item label="显示名称">
          <el-input v-model="accountForm.displayName" />
        </el-form-item>
        <el-form-item label="邮箱">
          <el-input v-model="accountForm.email" type="email" :disabled="!!accountForm.id && !canResetAccountPassword(accountForm)" placeholder="用于找回密码，可留空" />
          <small v-if="accountForm.id && canResetAccountPassword(accountForm)">更换后须由本人验证新邮箱，验证前不能通过邮件找回密码。</small>
        </el-form-item>
        <el-form-item v-if="!accountForm.id || canResetAccountPassword(accountForm)" :label="accountForm.id ? '新密码（留空不修改）' : '初始密码'">
          <el-input v-model="accountForm.password" type="password" autocomplete="new-password" show-password />
        </el-form-item>
        <el-form-item v-if="canManageSftpAccounts && !editingOtherAdministrator" label="SFTP 上传账户">
          <el-select v-model="sftpAction">
            <el-option :label="accountForm.id ? '保留当前设置' : '不开通'" value="keep" />
            <el-option :label="editedSftpMode ? '更改认证方式或凭据' : '开通 SFTP 登录'" value="enable" />
            <el-option v-if="accountForm.id" label="关闭 SFTP 登录" value="disable" />
          </el-select>
        </el-form-item>
        <sftp-credential-fields v-if="canManageSftpAccounts && sftpAction === 'enable'" v-model="credentials" :current-mode="editedSftpMode" />
        <sftp-password-change-fields v-if="showEditPasswordChoice" v-model="editPasswordChoice" />
        <el-form-item v-if="canEditAccountPermissions" label="角色">
          <el-select v-model="accountForm.roleIds" multiple clearable>
            <el-option
              v-for="role in enabledRoles"
              :key="role.id"
              :label="role.roleName"
              :value="role.id"
              :disabled="role.roleCode === 'SUPER_ADMIN'"
            />
          </el-select>
          <span class="muted">超级管理员为系统唯一身份，不能分配给其他账户。</span>
        </el-form-item>
        <account-scope-fields v-if="canEditAccountPermissions" :projects="projectOptions"
          v-model:project-access-mode="accountForm.projectAccessMode" v-model:project-ids="accountForm.projectIds"
          v-model:global-accessible="accountForm.globalAccessible" v-model:global-editable="accountForm.globalEditable" />
      </el-form>
      <template #footer>
        <el-button :disabled="accountSaving" @click="closeConfigurationDialog('accountDialogVisible')">取消</el-button>
        <el-button type="primary" :loading="accountSaving" @click="saveAccount">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="permissionDialogVisible"
      :inert="accountSaving"
      :close-on-click-modal="false"
      :close-on-press-escape="!accountSaving"
      :show-close="!accountSaving"
      :before-close="done => closeConfigurationDialog('permissionDialogVisible', done)"
      title="账户权限调整"
      width="920px"
    >
      <el-tabs v-model="permissionTab">
        <el-tab-pane label="配置授权" name="settings">
          <el-form label-position="top">
            <el-form-item label="所属角色">
              <el-select v-model="permissionRoleIds" multiple clearable>
                <el-option v-for="role in enabledRoles" :key="role.id" :label="role.roleName" :value="role.id"
                  :disabled="role.roleCode === 'SUPER_ADMIN'" />
              </el-select>
            </el-form-item>
            <account-scope-fields :projects="projectOptions"
              v-model:project-access-mode="permissionProjectAccessMode" v-model:project-ids="permissionProjectIds"
              v-model:global-accessible="permissionGlobalAccessible" v-model:global-editable="permissionGlobalEditable" />
            <div class="form-grid">
              <el-form-item label="配置权限范围">
                <el-select v-model="permissionScope" filterable aria-label="配置权限范围">
                  <el-option label="默认权限（继承角色）" value="DEFAULT" />
                  <el-option v-if="permissionProjectOptions.length" label="批量配置项目" value="BATCH" />
                  <el-option v-for="project in permissionProjectOptions" :key="project.id" :label="project.projectName + ' (' + project.projectCode + ')'" :value="String(project.id)" />
                </el-select>
              </el-form-item>
              <el-form-item label="权限模块">
                <el-select v-model="permissionGroup" clearable filterable placeholder="全部模块" aria-label="配置权限模块">
                  <el-option v-for="name in configurableGroups" :key="name" :label="name" :value="name" />
                </el-select>
              </el-form-item>
            </div>
            <el-form-item v-if="permissionScope === 'BATCH'" label="批量配置的项目">
              <el-select v-model="batchProjectIds" multiple clearable filterable placeholder="选择要同时调整的项目" aria-label="批量配置的项目">
                <el-option v-for="project in permissionProjectOptions" :key="project.id" :label="project.projectName + ' (' + project.projectCode + ')'" :value="String(project.id)" />
              </el-select>
            </el-form-item>
            <dismissible-guidance guide-id="accounts.project-access" label="项目权限提示">
              项目权限决定可访问的业务范围。跨账户查看记录需单独授权，并受模块及项目范围限制。
            </dismissible-guidance>
          </el-form>
          <el-button v-if="editingProjects.length === 1 && permissionScope !== 'BATCH'" link @click="resetProjectPermissions">此项目全部继承默认</el-button>
          <el-table :data="filteredPermissionRows" max-height="420" row-key="permissionCode">
            <el-table-column prop="permissionGroup" label="模块" width="124" />
            <el-table-column label="权限项" min-width="170">
              <template #default="{ row }">
                <strong>{{ row.permissionName }}</strong><small class="permission-code">{{ row.permissionCode }}</small>
              </template>
            </el-table-column>
            <el-table-column :label="permissionScope === 'DEFAULT' ? '角色继承' : '默认权限'" width="95">
              <template #default="{ row }">{{ row.inherited ? '已授权' : '未授权' }}</template>
            </el-table-column>
            <el-table-column label="授权调整" min-width="202">
              <template #default="{ row }">
                <template v-if="row.permissionCode === 'transfer:overwrite'">
                  <el-switch :model-value="row.effective === true" :disabled="!row.canImport" aria-label="允许迁移后切换生产版本"
                    @update:model-value="setOverride(row.permissionCode, $event ? 'ALLOW' : 'DENY')" />
                  <el-button link :disabled="!editingProjects.length && permissionScope === 'BATCH'" @click="setOverride(row.permissionCode, 'INHERIT')">继承</el-button>
                  <small>{{ { ALLOW: '单独允许', DENY: '明确拒绝', INHERIT: '继承' }[row.override] }}</small>
                </template>
                <el-radio-group v-else :model-value="row.override" size="small" :aria-label="row.permissionName"
                  :disabled="permissionScope === 'BATCH' && !editingProjects.length" @update:model-value="setOverride(row.permissionCode, $event)">
                  <el-radio-button value="INHERIT">继承</el-radio-button>
                  <el-radio-button value="ALLOW">允许</el-radio-button>
                  <el-radio-button value="DENY">拒绝</el-radio-button>
                </el-radio-group>
                <small v-if="row.override === 'MIXED'" class="permission-code">所选项目设置不同</small>
              </template>
            </el-table-column>
            <el-table-column label="配置结果" width="96">
              <template #default="{ row }">{{ row.effective == null ? '—' : row.effective ? '允许' : '拒绝' }}</template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
        <el-tab-pane label="实际权限预览" name="preview">
          <el-form label-position="top" class="form-grid">
            <el-form-item label="预览范围">
              <el-select v-model="previewScope" filterable aria-label="预览范围">
                <el-option label="全局内容" value="GLOBAL" />
                <el-option v-for="project in projectOptions" :key="project.id" :label="project.projectName + ' (' + project.projectCode + ')'" :value="String(project.id)" />
              </el-select>
            </el-form-item>
            <el-form-item label="预览模块">
              <el-select v-model="previewGroup" clearable filterable placeholder="全部模块" aria-label="预览模块">
                <el-option v-for="group in permissionGroups" :key="group.name" :label="group.name" :value="group.name" />
              </el-select>
            </el-form-item>
          </el-form>
          <el-table :data="previewRows" max-height="420" row-key="permissionCode">
            <el-table-column prop="permissionGroup" label="模块" width="140" />
            <el-table-column prop="permissionName" label="权限项" min-width="180" />
            <el-table-column prop="reason" label="依据" min-width="170" />
            <el-table-column label="实际权限" width="96">
              <template #default="{ row }"><el-tag :type="row.effective ? 'success' : 'info'">{{ row.effective ? '允许' : '拒绝' }}</el-tag></template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
      <template #footer>
        <el-button :disabled="accountSaving" @click="closeConfigurationDialog('permissionDialogVisible')">取消</el-button>
        <el-button type="primary" :loading="accountSaving" @click="savePermissions">保存调整</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="roleDialogVisible"
      :inert="accountSaving"
      :close-on-click-modal="false"
      :close-on-press-escape="!accountSaving"
      :show-close="!accountSaving"
      :before-close="done => closeConfigurationDialog('roleDialogVisible', done)"
      :title="roleForm.id ? '配置角色' : '新增角色'"
      width="760px"
    >
      <el-form label-position="top">
        <div class="form-grid">
          <el-form-item label="角色名称">
            <el-input v-model="roleForm.roleName" />
          </el-form-item>
          <el-form-item label="角色编码" :error="roleForm.systemRole === 1 ? '' : reservedCodeError(roleForm.roleCode)">
            <el-input v-model="roleForm.roleCode" :disabled="roleForm.systemRole === 1" />
          </el-form-item>
        </div>
        <el-form-item label="说明">
          <el-input v-model="roleForm.description" type="textarea" />
        </el-form-item>
      </el-form>
      <el-select v-model="roleGroup" clearable filterable placeholder="全部权限模块" aria-label="角色权限模块" class="role-filter">
        <el-option v-for="group in permissionGroups" :key="group.name" :label="group.name" :value="group.name" />
      </el-select>
      <div class="permission-groups">
        <section
          v-for="group in filteredRoleGroups"
          :key="group.name"
          class="permission-group"
        >
          <strong>{{ group.name }}</strong>
          <el-checkbox-group v-model="roleForm.permissionCodes" @change="updateRoleActions">
            <el-checkbox
              v-for="permission in group.items.filter(item => item.permissionCode !== 'transfer:overwrite')"
              :key="permission.permissionCode"
              :value="permission.permissionCode"
            >
              {{ permission.permissionName }}
            </el-checkbox>
          </el-checkbox-group>
          <el-switch v-if="roleForm.permissionCodes.includes('transfer:import') && group.items.some(item => item.permissionCode === 'transfer:overwrite')"
            aria-label="允许迁移后切换生产版本" active-text="允许迁移后切换生产版本"
            :model-value="roleForm.permissionCodes.includes('transfer:import') && roleForm.permissionCodes.includes('transfer:overwrite')"
            @update:model-value="setRoleOverwrite" />
        </section>
      </div>
      <template #footer>
        <el-button :disabled="accountSaving" @click="closeConfigurationDialog('roleDialogVisible')">取消</el-button>
        <el-button type="primary" :loading="accountSaving" @click="saveRole">保存角色</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="passwordDialogVisible" title="重置密码" width="460px" :inert="accountSaving" :close-on-click-modal="false" :close-on-press-escape="!accountSaving" :show-close="!accountSaving" :before-close="done => closeConfigurationDialog('passwordDialogVisible', done)">
      <el-alert
        title="保存后旧密码和既有登录会话立即失效，该账户需要重新登录。"
        type="warning"
        :closable="false"
      />
      <el-form label-position="top" class="password-form">
        <el-form-item label="新密码">
          <el-input v-model="newPassword" type="password" autocomplete="new-password" show-password />
        </el-form-item>
        <sftp-password-change-fields v-if="showResetPasswordChoice" v-model="resetPasswordChoice" />
      </el-form>
      <template #footer>
        <el-button :disabled="accountSaving" @click="closeConfigurationDialog('passwordDialogVisible')">取消</el-button>
        <el-button type="primary" :loading="accountSaving" @click="savePassword">确认重置</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script>
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeError } from '@/utils/reservedContentCode'
import PageHelp from '@/components/common/PageHelp.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import SftpCredentialFields from '@/components/auth/SftpCredentialFields.vue'
import SftpPasswordChangeFields from '@/components/auth/SftpPasswordChangeFields.vue'
import { hasSftpPassword, sftpChangeError, sftpChangePayload, sftpCredentialError, sftpCredentialPayload, sftpCredentials, sftpPasswordChange } from '@/utils/consoleSftpCredentials'
import { ElMessage, ElMessageBox } from 'element-plus'
import { allowsScope, getCurrentUser, hasPermission, isProjectPermission } from '@/security/permissionState'
import configurationDialogsMixin from '@/mixins/configurationDialogsMixin'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import OperationLogs from './OperationLogs.vue'
import AccountScopeFields from './AccountScopeFields.vue'
import AccountListToolbar from './AccountListToolbar.vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import {
  changeConsoleAccountStatus,
  changeConsoleRoleStatus,
  listConsoleAccounts,
  listConsoleProjectOptions,
  listConsolePermissions,
  listConsoleRoles,
  resetConsoleAccountPassword,
  saveConsoleAccount,
  saveConsoleAccountPermissions,
  saveConsoleRole
} from '@/api/consoleAccount'

function filterDirectory(rows, { keyword = '', status, roleId }, fields) {
  return rows.filter(row =>
    (status == null || row.status === status) &&
    (roleId == null || row.roleIds?.includes(roleId)) &&
    (!keyword || fields.some(field => row[field]?.toLowerCase().includes(keyword))))
}

function projectAssignable(permission) {
  return permission.projectAssignable ?? isProjectPermission(permission.permissionCode)
}

function emptyAccountForm() {
  return {
    id: null,
    username: '',
    displayName: '',
    email: '',
    password: '',
    status: 1,
    roleIds: [],
    projectIds: [],
    projectAccessMode: 'ALL',
    globalAccessible: true,
    globalEditable: true
  }
}

function emptyRoleForm() {
  return {
    id: null,
    roleCode: '',
    roleName: '',
    description: '',
    status: 1,
    permissionCodes: []
  }
}

export default {
  mixins: [pageTabState('activeTab', vm => [vm.canViewAccounts && 'accounts', vm.canViewRoles && 'roles', vm.canViewLogs && 'logs'].filter(Boolean)), configurationDialogsMixin([
    { visible: 'accountDialogVisible', draft: vm => ({ form: vm.accountForm, sftpAction: vm.sftpAction, credentials: vm.sftpAction === 'enable' ? vm.credentials : null, change: vm.showEditPasswordChoice ? vm.editPasswordChoice : null }), busy: vm => vm.accountSaving },
    { visible: 'roleDialogVisible', draft: vm => vm.roleForm, busy: vm => vm.accountSaving },
    { visible: 'passwordDialogVisible', draft: vm => ({ password: vm.newPassword, change: vm.showResetPasswordChoice ? vm.resetPasswordChoice : null }), busy: vm => vm.accountSaving },
    { visible: 'permissionDialogVisible', draft: vm => ({ roles: vm.permissionRoleIds, projects: vm.permissionProjectIds, mode: vm.permissionProjectAccessMode, globalAccessible: vm.permissionGlobalAccessible, globalEditable: vm.permissionGlobalEditable, defaults: vm.overrideDraft, overrides: vm.projectOverrideDraft }), busy: vm => vm.accountSaving },
  ])],
  components: { PageHelp, DismissibleGuidance, TableColumnSettings, OperationLogs, AccountListToolbar, AccountScopeFields, SftpCredentialFields, SftpPasswordChangeFields },
  name: 'AccountManagement',
  data() {
    return {
      tableColumnOrders: { accountColumns: null, roleColumns: null },
      accountColumns: [
        { key: 'account', label: '账户' },
        { key: 'email', label: '邮箱' },
        { key: 'roles', label: '角色' },
        { key: 'permissions', label: '最终权限' },
        { key: 'projectAccess', label: '可访问项目' },
        { key: 'status', label: '状态' },
      ],
      roleColumns: [
        { key: 'roleName', label: '角色名称' },
        { key: 'roleCode', label: '角色编码' },
        { key: 'authorized', label: '已授权' },
        { key: 'memberCount', label: '成员' },
        { key: 'status', label: '状态' },
      ],
      activeTab: 'accounts',
      loading: false,
      accounts: [],
      roles: [],
      accountQuery: {},
      roleQuery: {},
      permissionCatalog: [],
      projectOptions: [],
      accountDialogVisible: false,
      sftpAction: 'keep',
      editedSftpMode: null,
      credentials: sftpCredentials(),
      editPasswordChoice: sftpPasswordChange(),
      resetPasswordChoice: sftpPasswordChange(),
      accountSaving: false,
      accountEditEpoch: 0,
      permissionDialogVisible: false,
      roleDialogVisible: false,
      passwordDialogVisible: false,
      accountForm: emptyAccountForm(),
      roleForm: emptyRoleForm(),
      selectedAccount: null,
      passwordAccount: null,
      newPassword: '',
      permissionRoleIds: [],
      permissionProjectIds: [],
      permissionProjectAccessMode: 'ALL',
      permissionGlobalAccessible: true,
      permissionGlobalEditable: true,
      permissionTab: 'settings',
      batchProjectIds: [],
      permissionGroup: '',
      roleGroup: '',
      previewGroup: '',
      previewScope: 'GLOBAL',
      permissionScope: 'DEFAULT',
      projectOverrideDraft: {},
      overrideDraft: {}
    }
  },
  computed: {
    filteredAccounts() {
      return filterDirectory(this.accounts, this.accountQuery, ['username', 'displayName', 'email'])
    },
    filteredRoles() {
      return filterDirectory(this.roles, this.roleQuery, ['roleName', 'roleCode'])
    },
    editingOtherAdministrator() {
      return !this.isSelf(this.accountForm) && this.isSuperAdmin(this.accounts.find(row => row.id === this.accountForm.id))
    },
    canEditAccountPermissions() {
      return this.canAssignPermissions && !this.isSelf(this.accountForm)
        && !this.isSuperAdmin(this.accounts.find(row => row.id === this.accountForm.id))
    },
    canAssignPermissions() { return hasPermission('account:role-assign') },
    canManageSftpAccounts() { return hasPermission('system:sftp-accounts') },
    showEditPasswordChoice() {
      return this.accountForm.password && this.sftpAction === 'keep' && hasSftpPassword(this.editedSftpMode)
        && this.canChooseSftpPassword(this.accountForm)
    },
    showResetPasswordChoice() {
      return this.newPassword && hasSftpPassword(this.passwordAccount?.sftpAuthMode)
        && this.canChooseSftpPassword(this.passwordAccount)
    },
    canResetPassword() { return hasPermission('account:password-reset') },
    canViewAccounts() {
      return hasPermission(['account:view', 'account:manage', 'account:role-assign', 'account:password-reset'])
    },
    canViewRoles() { return hasPermission(['role:view', 'role:manage']) },
    canLoadRoleOptions() { return this.canViewRoles || hasPermission(['account:manage', 'account:role-assign']) },
    canViewLogs() { return hasPermission('account:audit') },
    enabledRoles() {
      return this.roles.filter(role => role.status === 1)
    },
    inheritedPermissionCodes() {
      const selected = new Set(this.permissionRoleIds)
      const codes = new Set()
      this.roles.forEach(role => {
        if (!selected.has(role.id) || role.status !== 1) return
        ;(role.permissionCodes || []).forEach(code => codes.add(code))
      })
      return codes
    },
    editingProjects() {
      if (this.permissionScope === 'DEFAULT') return []
      const ids = this.permissionScope === 'BATCH' ? this.batchProjectIds : [this.permissionScope]
      return this.permissionProjectOptions.map(project => String(project.id)).filter(id => ids.includes(id))
    },
    permissionRows() {
      const isDefault = this.permissionScope === 'DEFAULT'
      const inheritedCodes = isDefault ? this.inheritedPermissionCodes : this.defaultPermissionCodes
      return this.permissionCatalog.filter(item => item.permissionCode !== 'transfer:view' && (isDefault || projectAssignable(item))).map(item => {
        const code = item.permissionCode
        const inherited = inheritedCodes.has(code)
        const settings = isDefault ? [this.overrideDraft[code]] : this.editingProjects.map(id => this.projectOverrideDraft[id]?.[code])
        const values = new Set(settings.map(value => value || 'INHERIT'))
        const override = values.size > 1 ? 'MIXED' : [...values][0]
        const permits = (value, base) => value === 'ALLOW' || (value !== 'DENY' && base)
        const scopes = isDefault ? [this.overrideDraft] : this.editingProjects.map(id => this.projectOverrideDraft[id] || {})
        const canImport = scopes.some(scope => permits(scope['transfer:import'], inheritedCodes.has('transfer:import')))
        const results = new Set(scopes.map(scope => permits(scope[code], inherited)
          && (code !== 'transfer:overwrite' || permits(scope['transfer:import'], inheritedCodes.has('transfer:import')))))
        return { ...item, inherited, override, canImport, effective: results.size === 1 ? [...results][0] : null }
      })
    },
    projectAssignableCodes() {
      return new Set(this.permissionCatalog.filter(projectAssignable).map(item => item.permissionCode))
    },
    configurableGroups() {
      return [...new Set(this.permissionRows.map(item => item.permissionGroup))]
    },
    filteredPermissionRows() {
      return this.permissionRows.filter(item => (item.permissionCode !== 'transfer:overwrite' || item.canImport)
        && (!this.permissionGroup || item.permissionGroup === this.permissionGroup))
    },
    filteredRoleGroups() {
      return this.permissionGroups.filter(group => !this.roleGroup || group.name === this.roleGroup)
    },
    previewRows() {
      const global = this.previewScope === 'GLOBAL'
      const resource = global ? { scope: 'GLOBAL' } : { projectId: this.previewScope }
      const snapshot = {
        defaultPermissions: [...this.defaultPermissionCodes], projectPermissionOverrides: this.projectOverrideDraft,
        projectIds: this.permissionProjectIds, projectAccessMode: this.permissionProjectAccessMode,
        globalAccessible: this.permissionGlobalAccessible, globalEditable: this.permissionGlobalEditable
      }
      return this.permissionCatalog.filter(item => (global || projectAssignable(item))
        && (!this.previewGroup || item.permissionGroup === this.previewGroup)).map(item => {
        const code = item.permissionCode
        const effective = allowsScope(snapshot, code, resource)
        const projectOverride = !global && this.projectOverrideDraft[this.previewScope]?.[code]
        let reason = this.inheritedPermissionCodes.has(code) ? '角色继承' : '未获默认授权'
        if (['ALLOW', 'DENY'].includes(this.overrideDraft[code])) reason = '账户默认调整'
        if (['ALLOW', 'DENY'].includes(projectOverride)) reason = '项目单独调整'
        if (!global && !this.permissionProjectOptions.some(project => String(project.id) === this.previewScope)) reason = '项目不在授权范围'
        if (code === 'transfer:view' && ['transfer:import', 'transfer:export'].some(action => allowsScope(snapshot, action, resource))) reason = '导入或导出授权'
        if (code === 'transfer:overwrite' && !effective && !allowsScope(snapshot, 'transfer:import', resource)) reason = '此范围未授予导入'
        if (global && !effective && this.defaultPermissionCodes.has(code)) {
          reason = !snapshot.globalAccessible ? '全局不可访问' : !snapshot.globalEditable ? '全局只读' : '授权条件未满足'
        }
        return { ...item, effective, reason }
      })
    },
    defaultPermissionCodes() {
      const codes = new Set(this.inheritedPermissionCodes)
      Object.entries(this.overrideDraft).forEach(([code, effect]) => {
        if (effect === 'ALLOW') codes.add(code)
        if (effect === 'DENY') codes.delete(code)
      })
      return codes
    },
    permissionProjectOptions() {
      return this.permissionProjectAccessMode === 'ALL' ? this.projectOptions : this.projectOptions.filter(project => this.permissionProjectIds.some(id => String(id) === String(project.id)))
    },
    permissionGroups() {
      const groups = new Map()
      this.permissionCatalog.filter(item => item.permissionCode !== 'transfer:view').forEach(permission => {
        const name = permission.permissionGroup || '其他'
        if (!groups.has(name)) groups.set(name, [])
        groups.get(name).push(permission)
      })
      return Array.from(groups.entries()).map(([name, items]) => ({
        name,
        items
      }))
    }
  },
  watch: {
    accountDialogVisible(open) {
      if (!open) {
        this.accountForm.password = ''
        this.credentials = sftpCredentials()
        this.editPasswordChoice = sftpPasswordChange()
      }
    },
    passwordDialogVisible(open) {
      if (!open) { this.newPassword = ''; this.resetPasswordChoice = sftpPasswordChange() }
    },
    sftpAction() { this.credentials = sftpCredentials(this.editedSftpMode) },
    permissionProjectOptions(options) {
      if (!['DEFAULT', 'BATCH'].includes(this.permissionScope) && !options.some(p => String(p.id) === this.permissionScope)) this.permissionScope = 'DEFAULT'
      if (!options.length && this.permissionScope === 'BATCH') this.permissionScope = 'DEFAULT'
      this.batchProjectIds = this.batchProjectIds.filter(id => options.some(p => String(p.id) === id))
    },
    configurableGroups(groups) {
      if (!groups.includes(this.permissionGroup)) this.permissionGroup = ''
    }
  },
  mounted() {
    if (!({ accounts: this.canViewAccounts, roles: this.canViewRoles, logs: this.canViewLogs })[this.activeTab]) this.activeTab = this.canViewAccounts ? 'accounts' : this.canViewRoles ? 'roles' : 'logs'
    this.loadData()
  },
  deactivated() {
    this.accountDialogVisible = false
    this.passwordDialogVisible = false
  },
  beforeUnmount() { this.accountEditEpoch++; this.newPassword = ''; this.accountForm.password = '' },
  methods: {
    reservedCodeError,
    isSelf(account) { return account?.id != null && String(account.id) === String(getCurrentUser()?.userId) },
    isSuperAdmin(account) { return account?.roleCodes?.includes('SUPER_ADMIN') === true },
    passwordResetRequirement(account) {
      return String(account.id) === String(getCurrentUser()?.userId)
        ? ['account:password-reset', 'account:password-change'] : 'account:password-reset'
    },
    canResetAccountPassword(account) {
      const target = this.accounts.find(row => row.id === account.id) || account
      if (this.isSuperAdmin(target) && !this.isSelf(target)) return false
      const requirement = this.passwordResetRequirement(account)
      return (Array.isArray(requirement) ? requirement : [requirement]).every(code => hasPermission(code))
    },
    canChooseSftpPassword(account) {
      return this.canResetAccountPassword(account) && (this.canManageSftpAccounts || String(account.id) === String(getCurrentUser()?.userId))
    },
    async runAccountSave(request, complete) {
      if (this.accountSaving) return
      this.accountSaving = true
      const epoch = this.accountEditEpoch
      try { const result = await request(); if (epoch === this.accountEditEpoch) await complete(result) }
      catch (error) { if (epoch === this.accountEditEpoch && !error.requestErrorNotified) ElMessage.error(error.message || '保存失败，请重试') }
      finally { if (epoch === this.accountEditEpoch) this.accountSaving = false }
    },
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    async loadData() {
      this.loading = true
      try {
        const [accounts, roles, permissions, projects] = await Promise.all([
          this.canViewAccounts ? listConsoleAccounts() : Promise.resolve({ data: [] }),
          this.canLoadRoleOptions ? listConsoleRoles() : Promise.resolve({ data: [] }),
          this.canLoadRoleOptions ? listConsolePermissions() : Promise.resolve({ data: [] }),
          hasPermission(['account:manage', 'account:role-assign']) ? listConsoleProjectOptions() : Promise.resolve({ data: [] })
        ])
        this.accounts = accounts.data || []
        this.roles = roles.data || []
        this.permissionCatalog = permissions.data || []
        this.projectOptions = projects.data || []
      } finally {
        this.loading = false
      }
    },
    accountInitial(account) {
      const value = (account && (account.displayName || account.username)) || 'U'
      return Array.from(value.trim())[0].toUpperCase()
    },
    projectName(id) {
      const project = this.projectOptions.find(item => item.id === id)
      return project ? project.projectName : '项目 #' + id
    },
    roleName(code) {
      const role = this.roles.find(item => item.roleCode === code)
      return role ? role.roleName : code
    },
    openAccountDialog(account) {
      this.sftpAction = 'keep'
      this.editedSftpMode = account?.sftpAuthMode || null
      this.credentials = sftpCredentials(this.editedSftpMode)
      this.editPasswordChoice = sftpPasswordChange(this.editedSftpMode)
      this.accountForm = account
        ? {
            id: account.id,
            username: account.username,
            displayName: account.displayName,
            email: account.email || '',
            password: '',
            status: account.status,
            roleIds: (account.roleIds || []).slice(),
            projectIds: (account.projectIds || []).slice(),
            projectAccessMode: account.projectAccessMode || 'ALL',
            globalAccessible: account.globalAccessible !== false,
            globalEditable: account.globalAccessible !== false && account.globalEditable !== false
          }
        : emptyAccountForm()
      this.accountDialogVisible = true
    },
    async saveAccount() {
      const payload = { ...this.accountForm }
      if (this.canManageSftpAccounts && this.sftpAction === 'enable') {
        const error = sftpCredentialError(this.credentials, this.editedSftpMode)
        if (error) return ElMessage.warning(error)
        const { authMode, password, publicKey } = sftpCredentialPayload(this.credentials)
        payload.sftpAuthMode = authMode
        if (password) payload.sftpPassword = password
        if (publicKey) payload.sftpPublicKey = publicKey
      } else if (this.canManageSftpAccounts && this.sftpAction === 'disable') payload.disableSftp = true
      else if (this.showEditPasswordChoice) {
        const error = sftpChangeError(this.editPasswordChoice)
        if (error) return ElMessage.warning(error)
        Object.assign(payload, sftpChangePayload(this.editPasswordChoice))
      }
      if (!this.canEditAccountPermissions) {
        for (const key of ['roleIds', 'permissionOverrides', 'projectIds', 'projectAccessMode', 'globalAccessible', 'globalEditable', 'projectPermissionOverrides']) delete payload[key]
      }
      if (payload.id && !this.canResetAccountPassword(payload)) {
        delete payload.password
        payload.email = this.accounts.find(row => String(row.id) === String(payload.id))?.email || ''
      }
      return this.runAccountSave(() => saveConsoleAccount(payload), async result => {
        this.accountDialogVisible = false
        this.accountForm.password = ''
        if (this.sftpAction === 'enable' && result?.data?.id) {
          const login = 'u' + result.data.id
          await this.$alert(`个人上传使用 ${login}，项目进件使用 ${login}-p项目ID。`, 'SFTP 账户已配置')
        } else ElMessage.success('账户已保存')
        await this.loadData()
      })
    },
    openPermissionDialog(account) {
      this.selectedAccount = account
      this.permissionRoleIds = (account.roleIds || []).slice()
      this.permissionProjectIds = (account.projectIds || []).slice()
      this.permissionProjectAccessMode = account.projectAccessMode || 'ALL'
      this.permissionGlobalAccessible = account.globalAccessible !== false
      this.permissionGlobalEditable = this.permissionGlobalAccessible && account.globalEditable !== false
      this.permissionTab = 'settings'
      this.previewScope = 'GLOBAL'
      this.previewGroup = ''
      this.permissionGroup = ''
      this.batchProjectIds = []
      this.permissionScope = 'DEFAULT'
      this.projectOverrideDraft = Object.fromEntries(Object.entries(account.projectPermissionOverrides || {}).map(([id, value]) => [id, { ...value }]))
      this.overrideDraft = { ...account.permissionOverrides }
      this.permissionDialogVisible = true
    },
    async savePermissions() {
      const overrides = {}
      Object.entries(this.overrideDraft).forEach(([code, effect]) => {
        if (effect !== 'INHERIT') overrides[code] = effect
      })
      return this.runAccountSave(() => saveConsoleAccountPermissions(this.selectedAccount.id, {
        roleIds: this.permissionRoleIds,
        projectIds: this.permissionProjectIds,
        projectAccessMode: this.permissionProjectAccessMode,
        globalAccessible: this.permissionGlobalAccessible,
        globalEditable: this.permissionGlobalEditable,
        projectPermissionOverrides: Object.fromEntries(Object.entries(this.projectOverrideDraft)
          .filter(([id]) => this.permissionProjectAccessMode === 'ALL' || this.permissionProjectIds.some(projectId => String(projectId) === id))
          .map(([id, values]) => [id, Object.fromEntries(Object.entries(values).filter(([code, effect]) => this.projectAssignableCodes.has(code) && effect !== 'INHERIT'))])
          .filter(([, values]) => Object.keys(values).length)),
        permissionOverrides: overrides
      }), async () => {
      this.permissionDialogVisible = false
      ElMessage.success('账户最终权限已更新')
      await this.loadData()
      })
    },
    setOverride(code, effect) {
      if (this.permissionScope === 'DEFAULT') {
        if (code === 'transfer:overwrite' && effect === 'ALLOW' && !this.defaultPermissionCodes.has('transfer:import')) return
        if (effect === 'INHERIT') delete this.overrideDraft[code]
        else this.overrideDraft[code] = effect
        if (code === 'transfer:import' && !this.defaultPermissionCodes.has(code) && this.overrideDraft['transfer:overwrite'] === 'ALLOW') {
          delete this.overrideDraft['transfer:overwrite']
        }
        return
      }
      if (!this.projectAssignableCodes.has(code)) return
      for (const id of this.editingProjects) {
        const overrides = this.projectOverrideDraft[id] || {}
        const permitsImport = () => overrides['transfer:import'] === 'ALLOW'
          || (overrides['transfer:import'] !== 'DENY' && this.defaultPermissionCodes.has('transfer:import'))
        if (code === 'transfer:overwrite' && !permitsImport()) continue
        if (effect === 'INHERIT') delete overrides[code]
        else overrides[code] = effect
        if (code === 'transfer:import' && !permitsImport() && overrides['transfer:overwrite'] === 'ALLOW') delete overrides['transfer:overwrite']
        if (Object.keys(overrides).length) this.projectOverrideDraft[id] = overrides
        else delete this.projectOverrideDraft[id]
      }
    },
    resetProjectPermissions() {
      if (this.editingProjects.length === 1) delete this.projectOverrideDraft[this.editingProjects[0]]
    },
    async toggleAccount(account) {
      const next = account.status === 1 ? 0 : 1
      await ElMessageBox.confirm(
        `确认${next === 1 ? '启用' : '停用'}账户“${account.displayName || account.username}”？`,
        '账户状态确认'
      )
      await changeConsoleAccountStatus(account.id, next)
      await this.loadData()
    },
    openPasswordDialog(account) {
      this.passwordAccount = account
      this.resetPasswordChoice = sftpPasswordChange(account.sftpAuthMode)
      this.newPassword = ''
      this.passwordDialogVisible = true
    },
    async savePassword() {
      const error = this.showResetPasswordChoice && sftpChangeError(this.resetPasswordChoice)
      if (error) return ElMessage.warning(error)
      return this.runAccountSave(() => resetConsoleAccountPassword(
        this.passwordAccount.id, this.newPassword, this.showResetPasswordChoice ? sftpChangePayload(this.resetPasswordChoice) : {}
      ), async () => {
      this.passwordDialogVisible = false
      this.newPassword = ''
      ElMessage.success('密码已重置')
      await this.loadData()
      })
    },
    setRoleOverwrite(enabled) {
      const codes = this.roleForm.permissionCodes.filter(code => code !== 'transfer:overwrite')
      if (enabled && codes.includes('transfer:import')) codes.push('transfer:overwrite')
      this.roleForm.permissionCodes = codes
    },
    updateRoleActions(codes) {
      if (!codes.includes('transfer:import') && codes.includes('transfer:overwrite')) this.setRoleOverwrite(false)
    },
    openRoleDialog(role) {
      this.roleGroup = ''
      this.roleForm = role
        ? {
            id: role.id,
            roleCode: role.roleCode,
            roleName: role.roleName,
            description: role.description || '',
            status: role.status,
            systemRole: role.systemRole,
            permissionCodes: (role.permissionCodes || []).slice()
          }
        : emptyRoleForm()
      this.roleDialogVisible = true
    },
    async saveRole() {
      const codeError = this.roleForm.systemRole === 1 ? '' : reservedCodeError(this.roleForm.roleCode)
      if (codeError) { this.$message.warning(codeError); return }
      return this.runAccountSave(() => saveConsoleRole(this.roleForm), async () => {
      this.roleDialogVisible = false
      ElMessage.success('角色已保存')
      await this.loadData()
      })
    },
    async toggleRole(role) {
      const next = role.status === 1 ? 0 : 1
      await ElMessageBox.confirm(
        `确认${next === 1 ? '启用' : '停用'}角色“${role.roleName}”？`,
        '角色状态确认'
      )
      await changeConsoleRoleStatus(role.id, next)
      await this.loadData()
    }
  }
}
</script>

<style lang="scss" scoped>
.account-page {
  color: var(--tianshu-text-primary);
}
.content-card {
  padding: 16px 20px 24px;
  background: var(--tianshu-bg-surface);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}
.identity-cell {
  display: flex;
  align-items: center;
  gap: 12px;

  > span:last-child {
    display: flex;
    min-width: 0;
    flex-direction: column;
  }

  strong {
    color: var(--tianshu-text-primary);
    font-weight: 600;
    line-height: 20px;
  }

  small {
    color: var(--tianshu-text-disabled);
    line-height: 18px;
  }
}
.identity-avatar {
  display: inline-flex;
  width: 32px;
  height: 32px;
  align-items: center;
  justify-content: center;
  color: var(--tianshu-text-secondary);
  font-weight: 600;
  background: var(--tianshu-info-bg);
  border-radius: 50%;
}
.email-cell {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  color: var(--tianshu-text-secondary);
}
.tag-list {
  display: inline-flex;
  flex-wrap: nowrap;
  gap: 4px;
}
.muted {
  color: var(--tianshu-text-disabled);
  font-weight: 400;
}
.scope-summary {
  display: block;
  color: var(--tianshu-text-tertiary);
}
.role-filter { margin-bottom: 12px; }
.permission-code {
  display: block;
  margin-top: 2px;
  color: var(--tianshu-text-disabled);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}
.permission-groups {
  display: grid;
  max-height: 380px;
  overflow: auto;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.permission-group {
  padding: 16px;
  background: var(--tianshu-bg-soft);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;

  > strong {
    display: block;
    margin-bottom: 12px;
    color: var(--tianshu-text-secondary);
  }
}
.form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}
.password-form {
  margin-top: 16px;
}
@media (max-width: 900px) {
  .permission-groups,
  .form-grid {
    grid-template-columns: 1fr;
  }

}
</style>
