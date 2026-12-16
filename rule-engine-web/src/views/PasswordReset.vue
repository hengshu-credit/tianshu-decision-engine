<template>
  <auth-page-shell title="设置新密码" subtitle="密码修改后需要重新登录">
    <div class="auth-back"><router-link to="/login">← 返回登录</router-link></div>
    <el-result v-if="completed" icon="success" title="密码已重置" sub-title="请使用新密码重新登录。">
      <template #extra><router-link to="/login" replace class="el-button el-button--primary">返回登录</router-link></template>
    </el-result>
    <el-form v-else ref="form" class="auth-form" :model="form" :rules="rules" label-position="top" @submit.prevent="submit">
      <el-form-item label="新密码" prop="password"><el-input v-model="form.password" type="password" autocomplete="new-password" show-password placeholder="至少8位" /></el-form-item>
      <el-form-item label="确认密码" prop="confirmPassword"><el-input v-model="form.confirmPassword" type="password" autocomplete="new-password" show-password placeholder="再次输入密码" /></el-form-item>
      <sftp-password-change-fields v-if="showSftpChoice" v-model="sftpChoice" />
      <el-button v-if="optionsState === 'error'" link @click="loadRecoveryOptions">重新验证重置链接</el-button>
      <el-button class="auth-btn" type="primary" :loading="loading" :disabled="optionsState === 'loading'" native-type="submit">确认修改密码</el-button>
    </el-form>
  </auth-page-shell>
</template>

<script>
import { ElButton, ElForm, ElFormItem, ElInput, ElResult, ElMessage } from 'element-plus'
import AuthPageShell from '@/components/auth/AuthPageShell.vue'
import SftpPasswordChangeFields from '@/components/auth/SftpPasswordChangeFields.vue'
import consoleRecoveryOptions from '@/mixins/consoleRecoveryOptions'
import { confirmConsolePasswordRecovery } from '@/api/auth'

export default {
  name: 'PasswordReset',
  mixins: [consoleRecoveryOptions('token')],
  components: { ElButton, ElForm, ElFormItem, ElInput, ElResult, AuthPageShell, SftpPasswordChangeFields },
  data() {
    const validateConfirm = (rule, value, callback) => value !== this.form.password ? callback(new Error('两次输入的密码不一致')) : callback()
    return { loading: false, completed: false, form: { password: '', confirmPassword: '' }, rules: { password: [{ required: true, message: '请输入新密码', trigger: 'blur' }, { min: 8, message: '密码不能少于8位', trigger: 'blur' }], confirmPassword: [{ required: true, message: '请确认密码', trigger: 'blur' }, { validator: validateConfirm, trigger: 'blur' }] } }
  },
  methods: {
    submit() {
      const token = this.$route.query.token
      if (!token) { ElMessage.error('重置链接无效'); return }
      this.$refs.form.validate(async valid => {
        if (!valid || this.loading) return
        this.loading = true
        try {
          const change = await this.recoverySftpPayload()
          if (!change || token !== this.recoveryCredential) return
          await confirmConsolePasswordRecovery({ token, password: this.form.password, ...change })
          this.form = { password: '', confirmPassword: '' }
          this.sftpChoice.password = ''
          this.completed = true
        } finally { this.loading = false }
      })
    },
  },
}
</script>

<style lang="scss" scoped>
.auth-back { margin-bottom: 18px; font-size: 13px; }
.auth-back a { color: var(--el-color-primary); text-decoration: none; }
.auth-form { margin-top: 20px; }
.auth-btn { width: 100%; height: 44px; margin-top: 6px; border-radius: 12px; }
:deep(.auth-form .el-form-item__label) { color: var(--tianshu-text-secondary); }
:deep(.auth-form .el-input__wrapper) { min-height: 44px; border-radius: 12px; background: var(--tianshu-bg-elevated); }
</style>
