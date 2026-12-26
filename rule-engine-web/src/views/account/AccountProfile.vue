<template>
  <div class="uiue-list-page account-profile-page">

    <section class="profile-grid">
      <div class="content-card">
        <div class="card-heading">
          <h2>个人资料</h2>
          <page-help>
            <dismissible-guidance tag="p" guide-id="profile.intro" label="个人设置说明">管理个人资料和控制台登录密码。</dismissible-guidance>
          </page-help>
          <span>登录名创建后不可修改</span>
        </div>
        <el-form :aria-busy="loading" :disabled="loading" label-position="top" :model="profile">
          <el-form-item label="用户名"><el-input :model-value="profile.username" disabled /></el-form-item>
          <el-form-item label="显示名称"><el-input v-model="profile.displayName" clearable /></el-form-item>
          <el-form-item label="注册邮箱">
            <div class="email-value">
              <el-input v-model="profile.email" type="email" clearable placeholder="用于验证和找回密码" />
              <el-tag :type="profile.emailVerifiedAt ? 'success' : 'warning'" effect="plain">
                {{ profile.emailVerifiedAt ? '已验证' : '未验证' }}
              </el-tag>
              <el-button v-if="profile.email && !profile.emailVerifiedAt" link :loading="resending" @click="resendVerification">重发验证邮件</el-button>
            </div>
          </el-form-item>
          <el-form-item label="账户状态"><el-tag type="success">{{ profile.registrationStatus === 'ACTIVE' ? '已激活' : '待验证' }}</el-tag></el-form-item>
          <el-button type="primary" :loading="savingProfile" @click="saveProfile">保存资料</el-button>
        </el-form>
      </div>

      <div class="content-card">
        <div class="card-heading"><h2>修改密码</h2><span>修改后需要重新登录</span></div>
        <el-alert v-if="!canChangePassword" title="当前账户无修改本人密码权限，请联系管理员。" type="info" :closable="false" />
        <el-form v-else ref="passwordForm" label-position="top" :model="passwordForm" :rules="passwordRules">
          <el-form-item label="当前密码" prop="currentPassword"><el-input v-model="passwordForm.currentPassword" type="password" show-password autocomplete="current-password" /></el-form-item>
          <el-form-item label="新密码" prop="password"><el-input v-model="passwordForm.password" type="password" show-password autocomplete="new-password" /></el-form-item>
          <el-form-item label="确认新密码" prop="confirmPassword"><el-input v-model="passwordForm.confirmPassword" type="password" show-password autocomplete="new-password" /></el-form-item>
          <sftp-password-change-fields v-if="showSftpChoice" v-model="sftpChoice" />
          <el-button type="primary" :disabled="!profileLoaded" :loading="changingPassword" @click="changePassword">修改密码</el-button>
          <el-button v-if="!loading && !profileLoaded" link @click="loadProfile">重新加载账户设置</el-button>
        </el-form>
      </div>
      <div class="content-card">
        <div class="card-heading"><h2>页面提示与引导</h2></div>
        <el-button :disabled="!hasHiddenGuidance" @click="restorePageGuidance">恢复已关闭的提示与引导</el-button>
      </div>
    </section>
  </div>
</template>

<script>
import PageHelp from '@/components/common/PageHelp.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import SftpPasswordChangeFields from '@/components/auth/SftpPasswordChangeFields.vue'
import { hasSftpPassword, sftpChangeError, sftpChangePayload, sftpPasswordChange } from '@/utils/consoleSftpCredentials'
import { hasHiddenGuidance, restoreGuidance } from '@/utils/pageGuidance'
import { ElMessage } from 'element-plus'
import { changeConsolePassword, getConsoleProfile, updateConsoleProfile, resendConsoleEmailVerification } from '@/api/auth'
import { clearCurrentUser, hasPermission } from '@/security/permissionState'

export default {
  components: { PageHelp, DismissibleGuidance, SftpPasswordChangeFields },
  name: 'AccountProfile',
  computed: {
    hasHiddenGuidance() { return hasHiddenGuidance.value },
    canChangePassword() { return hasPermission('account:password-change') },
    showSftpChoice() { return this.profileLoaded && this.passwordForm.password && hasSftpPassword(this.profile.sftpAuthMode) },
  },
  data() {
    const validateConfirm = (rule, value, callback) => value !== this.passwordForm.password ? callback(new Error('两次输入的密码不一致')) : callback()
    return {
      loading: false,
      profileLoaded: false,
      sftpChoice: sftpPasswordChange(),
      savingProfile: false,
      changingPassword: false,
      resending: false,
      profile: { username: '', displayName: '', email: '', emailVerifiedAt: null, registrationStatus: '' },
      passwordForm: { currentPassword: '', password: '', confirmPassword: '' },
      passwordRules: {
        currentPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
        password: [{ required: true, message: '请输入新密码', trigger: 'blur' }, { min: 8, message: '密码不能少于8位', trigger: 'blur' }],
        confirmPassword: [{ required: true, message: '请确认新密码', trigger: 'blur' }, { validator: validateConfirm, trigger: 'blur' }],
      },
    }
  },
  watch: {
    'profile.sftpAuthMode'(mode) { this.sftpChoice = sftpPasswordChange(mode) },
  },
  mounted() { this.loadProfile() },
  deactivated() {
    this.passwordForm = { currentPassword: '', password: '', confirmPassword: '' }
    this.sftpChoice = sftpPasswordChange(this.profile.sftpAuthMode)
  },
  methods: {
    restorePageGuidance() {
      restoreGuidance()
      ElMessage.success('已恢复当前浏览器中的页面提示与引导')
    },
    async resendVerification() {
      this.resending = true
      try { await resendConsoleEmailVerification(); ElMessage.success('验证邮件已发送') } finally { this.resending = false }
    },
    async loadProfile() {
      this.loading = true
      try {
        const response = await getConsoleProfile()
        this.profile = { ...this.profile, ...(response.data || {}) }
        this.profileLoaded = true
      } catch { this.profileLoaded = false } finally { this.loading = false }
    },
    async saveProfile() {
      this.savingProfile = true
      try { const response = await updateConsoleProfile({ displayName: this.profile.displayName, email: this.profile.email }); this.profile = { ...this.profile, ...(response.data || {}) }; ElMessage.success(this.profile.emailVerifiedAt ? '个人资料已保存' : '资料已保存，验证邮件已发送') } finally { this.savingProfile = false }
    },
    changePassword() {
      if (!this.canChangePassword || !this.profileLoaded || this.changingPassword) return
      this.$refs.passwordForm.validate(async valid => {
        if (!valid) return
        const error = this.showSftpChoice && sftpChangeError(this.sftpChoice)
        if (error) return ElMessage.warning(error)
        this.changingPassword = true
        try {
          await changeConsolePassword({ ...this.passwordForm, ...(this.showSftpChoice ? sftpChangePayload(this.sftpChoice) : {}) })
          clearCurrentUser()
          ElMessage.success('密码已修改，请重新登录')
          this.$router.replace('/login')
        } finally { this.changingPassword = false }
      })
    },
  },
}
</script>

<style lang="scss" scoped>
.account-profile-page { color: var(--tianshu-text-primary); }
.profile-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.content-card { padding: 20px 24px 24px; background: var(--tianshu-bg-surface); border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; box-shadow: 0 1px 2px rgba(15, 23, 42, .04); }
.card-heading { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 12px; margin-bottom: 20px; }
.card-heading h2 { margin: 0; font-size: 17px; }
.card-heading span { color: var(--tianshu-text-tertiary); font-size: 12px; }
.email-value { display: flex; align-items: center; gap: 8px; min-height: 32px; color: var(--tianshu-text-secondary); }
:deep(.el-input__wrapper) { min-height: 42px; border-radius: 10px; background: var(--tianshu-bg-elevated); }
@media (max-width: 900px) { .profile-grid { grid-template-columns: 1fr; } }
</style>
