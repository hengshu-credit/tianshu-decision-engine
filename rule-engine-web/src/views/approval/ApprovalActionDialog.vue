<template>
  <el-dialog v-model="visible" :title="title" width="520px" :close-on-click-modal="false"
    :close-on-press-escape="!loading" :show-close="!loading">
    <el-form label-position="top" @submit.prevent>
      <el-form-item label="审批单号">{{ request?.requestNo }}</el-form-item>
      <el-form-item :label="action === 'reject' ? '驳回原因' : '操作说明'" :required="action === 'reject'">
        <el-input v-model="comment" type="textarea" :rows="4" :disabled="loading"
          :placeholder="action === 'reject' ? '请说明需要修改的具体内容' : '填写本次操作说明（可选）'" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button :disabled="loading" @click="visible = false">取消</el-button>
      <el-button :type="action === 'reject' ? 'danger' : 'primary'" :loading="loading" @click="confirm">确认</el-button>
    </template>
  </el-dialog>
</template>

<script>
import { ElMessage } from 'element-plus'
import { approveGovernanceRequest, cancelGovernanceRequest, rejectGovernanceRequest, submitGovernanceRequest } from '@/api/governance'
import { isNewContentRequest } from '@/utils/governanceWorkspace'
import { cancelLabel, isPythonPublication } from './approvalActions'

export default {
  name: 'ApprovalActionDialog',
  emits: ['completed', 'refresh'],
  data() {
    return { request: null, action: '', comment: '', visible: false, loading: false }
  },
  computed: {
    title() {
      if (this.action === 'cancel') return cancelLabel(this.request)
      if (this.action === 'approve' && isPythonPublication(this.request)) return '同意并准备候选版本'
      return { submit: '提交审批', approve: '通过并立即生效', reject: '驳回申请' }[this.action] || ''
    },
  },
  deactivated() { this.visible = false },
  methods: {
    open(request, action) {
      if (this.loading) return
      this.request = request
      this.action = action
      this.comment = ''
      this.visible = true
    },
    async confirm() {
      if (!this.visible || this.loading) return
      const comment = this.comment.trim()
      if (this.action === 'reject' && !comment) {
        ElMessage.warning('请填写驳回原因')
        return
      }
      const { id, snapshotDigest } = this.request
      this.loading = true
      try {
        const actions = { approve: approveGovernanceRequest, reject: rejectGovernanceRequest, cancel: cancelGovernanceRequest }
        const response = this.action === 'submit'
          ? await submitGovernanceRequest(id, comment, snapshotDigest)
          : await actions[this.action](id, comment)
        const stillOpen = this.visible
        this.visible = false
        if (response.data?.status === 'CONFLICT') {
          ElMessage.warning('审批内容或依赖已变化，已生成可编辑草稿，请重新提交审批')
          this.$emit('refresh')
          return
        }
        if (this.action === 'reject') {
          ElMessage.success(isNewContentRequest(this.request) ? '已驳回，新增草稿可继续编辑或删除' : '已驳回，资源继续使用当前生效版本')
        } else if (this.action === 'approve' && response.data?.status === 'PENDING') {
          ElMessage.success('审核决定已记录，正在等待候选版本就绪')
        } else {
          ElMessage.success({ submit: '已提交审批', approve: '已通过并生效', cancel: '已取消申请' }[this.action])
        }
        if (stillOpen) this.$emit('completed', this.action, response.data)
      } catch (error) {
        if (error?.response?.status === 409) this.$emit('refresh')
        if (!error?.requestErrorNotified) ElMessage.error(error?.message || '审批操作失败，请重试')
      } finally {
        this.loading = false
      }
    },
  },
}
</script>
