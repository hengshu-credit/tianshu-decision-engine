<template>
  <el-dialog v-model="visible" :title="title" width="520px" :close-on-click-modal="false"
    :close-on-press-escape="!loading" :show-close="!loading">
    <el-form label-position="top" @submit.prevent>
      <el-form-item label="审批单号">{{ request?.requestNo }}</el-form-item>
      <latest-version-checkbox v-if="action === 'submit' && canChooseLatest(request)" v-model="setLatest" :disabled="loading" />
      <el-alert v-else-if="['submit', 'approve'].includes(action) && isOverwrite(request)" type="warning" :closable="false" :title="overwriteImpact()" />
      <el-alert v-else-if="request?.publishMode === 'NEW_FIXED'" type="info" :closable="false" title="首次发布会成为生产最新版。已有生产版本时，新增独立版本并保留现有生产指向。" />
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
import LatestVersionCheckbox from '@/components/common/LatestVersionCheckbox.vue'
import { canChooseLatest, isOverwrite, overwriteImpact, publicationOptions, submissionArgs } from '@/utils/versionPublication'
import { ElMessage } from 'element-plus'
import { approveGovernanceRequest, cancelGovernanceRequest, rejectGovernanceRequest, submitGovernanceRequest } from '@/api/governance'
import { isNewContentRequest } from '@/utils/governanceWorkspace'
import { cancelLabel, isPythonPublication } from './approvalActions'

export default {
  name: 'ApprovalActionDialog',
  components: { LatestVersionCheckbox },
  emits: ['completed', 'refresh'],
  data() {
    return { request: null, setLatest: true, action: '', comment: '', visible: false, loading: false }
  },
  computed: {
    title() {
      if (this.action === 'cancel') return cancelLabel(this.request)
      if (this.action === 'approve' && this.request?.publishMode === 'NEW_FIXED') return '通过并发布独立版本'
      if (this.action === 'approve' && isPythonPublication(this.request)) return '同意并准备候选版本'
      return { submit: '提交审批', approve: '通过并立即生效', reject: '驳回申请' }[this.action] || ''
    },
  },
  deactivated() { this.visible = false },
  methods: {
    canChooseLatest, isOverwrite, overwriteImpact,
    open(request, action) {
      if (this.loading) return
      this.request = request
      this.setLatest = request.publishMode !== 'NEW_FIXED'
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
      const { id } = this.request
      this.loading = true
      try {
        const actions = { approve: approveGovernanceRequest, reject: rejectGovernanceRequest, cancel: cancelGovernanceRequest }
        const response = this.action === 'submit'
          ? await submitGovernanceRequest(...submissionArgs(this.request, comment, publicationOptions(this.request, this.setLatest)))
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
        } else if (this.action === 'approve' && this.request?.publishMode === 'NEW_FIXED') {
          ElMessage.success('版本已发布，首次发布的资源已生效，已有生产版本的资源保持原指向')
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
