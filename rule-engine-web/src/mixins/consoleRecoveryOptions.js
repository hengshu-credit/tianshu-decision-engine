import { ElMessage } from 'element-plus'
import { getConsoleRecoveryOptions } from '@/api/auth'
import { hasSftpPassword, sftpChangeError, sftpChangePayload, sftpPasswordChange } from '@/utils/consoleSftpCredentials'

// 仅在验证恢复凭证后显示账户的 SFTP 设置。凭证改变时丢弃过期响应。
export default function consoleRecoveryOptions(field) {
  return {
    data() {
      return { optionsState: 'idle', optionsEpoch: 0, sftpAuthMode: null, sftpChoice: sftpPasswordChange() }
    },
    computed: {
      recoveryCredential() { return field === 'token' ? this.$route.query.token : this.form.recoveryKey },
      showSftpChoice() { return this.form.password && hasSftpPassword(this.sftpAuthMode) },
    },
    watch: {
      recoveryCredential: {
        immediate: true, flush: 'sync',
        handler(value) {
          this.optionsEpoch++
          this.optionsState = 'idle'
          this.sftpAuthMode = null
          this.sftpChoice = sftpPasswordChange()
          if (field === 'token' && value) this.loadRecoveryOptions()
        },
      },
    },
    methods: {
      async loadRecoveryOptions() {
        if (!this.recoveryCredential || ['loading', 'ready'].includes(this.optionsState)) return
        const epoch = this.optionsEpoch
        this.optionsState = 'loading'
        try {
          const { data } = await getConsoleRecoveryOptions({ [field]: this.recoveryCredential })
          if (epoch !== this.optionsEpoch) return
          this.sftpAuthMode = data.sftpAuthMode
          this.sftpChoice = sftpPasswordChange(data.sftpAuthMode)
          this.optionsState = 'ready'
        } catch {
          if (epoch === this.optionsEpoch) this.optionsState = 'error'
        }
      },
      async recoverySftpPayload() {
        if (this.optionsState !== 'ready') {
          await this.loadRecoveryOptions()
          if (this.optionsState !== 'ready' || this.showSftpChoice) return null
        }
        const error = this.showSftpChoice && sftpChangeError(this.sftpChoice)
        if (error) { ElMessage.warning(error); return null }
        return this.showSftpChoice ? sftpChangePayload(this.sftpChoice) : {}
      },
    },
  }
}
