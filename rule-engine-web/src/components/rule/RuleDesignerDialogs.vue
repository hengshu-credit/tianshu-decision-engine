<template>
  <el-dialog :model-value="Boolean(choice)" :title="title" width="480px" :close-on-click-modal="false" append-to-body :before-close="cancel">
    <template v-if="choice">
      <template v-if="choice.kind === 'submitted'">
        <p>当前配置已提交发布审批，审批通过后才会生效。已有生效版本保持不变。</p>
      </template>
      <template v-else-if="choice.kind === 'publish'">
        <p>发布前测试可选，审批通过后才会发布。</p>
        <el-alert v-for="(warning, index) in choice.warnings || []" :key="index" type="warning" :title="warning.message" :closable="false" show-icon />
        <el-radio-group v-model="publishMode" aria-label="发布方式">
          <el-radio value="NEW">新增正式版本</el-radio>
          <el-radio value="OVERWRITE" :disabled="!choice.versions.length || choice.fixedOnly">覆盖已有版本</el-radio>
        </el-radio-group>
        <latest-version-checkbox v-if="publishMode === 'NEW'" v-model="setLatest"
          :required="!hasLatest && !choice.fixedOnly" :disabled="choice.fixedOnly" />
        <el-select v-if="publishMode === 'OVERWRITE'" v-model="targetVersionId" placeholder="选择覆盖版本" aria-label="覆盖版本">
          <el-option v-for="version in choice.versions" :key="String(version.bindingId)" :value="String(version.bindingId)" :label="`版本 v${version.version}`" />
        </el-select>
        <p v-if="publishMode === 'OVERWRITE' && targetVersionId" class="overwrite-impact">{{ impact }}</p>
        <el-input v-model="comment" type="textarea" placeholder="变更说明" aria-label="变更说明" />
      </template>
      <template v-else>
        <p>{{ choice.kind === 'switch' ? '当前配置有未保存修改，请选择保存后切换或直接放弃修改。' : '请选择如何保存当前配置。' }}</p>
        <el-radio-group v-model="saveMode" aria-label="草稿保存方式">
          <el-radio v-if="choice.canOverwrite" value="OVERWRITE">{{ choice.drafts ? '覆盖已有草稿' : '覆盖当前草稿' }}</el-radio>
          <el-radio value="NEW">{{ choice.canOverwrite ? '另存为新草稿' : '新增草稿' }}</el-radio>
        </el-radio-group>
        <el-select v-if="choice.drafts && saveMode === 'OVERWRITE'" v-model="draftId" placeholder="选择要覆盖的草稿" aria-label="覆盖草稿">
          <el-option v-for="draft in choice.drafts" :key="String(draft.id)" :value="String(draft.id)" :label="draft.label" />
        </el-select>
        <p v-if="!choice.canOverwrite">将创建独立草稿，保留原版本。</p>
      </template>
    </template>
    <template #footer>
      <template v-if="choice?.kind === 'submitted'">
        <el-button data-action="stay-designer" @click="resolve({ action: 'cancel' })">留在设计器</el-button>
        <el-button v-if="choice.approvalRequestId && choice.canViewApproval" type="primary" data-action="view-approval" @click="resolve({ action: 'approval' })">查看审批</el-button>
      </template>
      <template v-else>
        <el-button data-action="cancel-choice" @click="resolve({ action: 'cancel' })">取消</el-button>
        <el-button v-if="choice?.kind === 'switch'" data-action="discard-switch" @click="resolve({ action: 'discard' })">不保存直接切换</el-button>
        <el-button v-if="choice?.kind === 'publish'" type="primary" data-action="confirm-publish" :disabled="publishMode === 'OVERWRITE' && !targetVersionId" @click="confirmPublish">提交发布审批</el-button>
        <el-button v-else type="primary" data-action="confirm-save" :disabled="!!choice?.drafts && saveMode === 'OVERWRITE' && !draftId" @click="resolve({ action: 'save', saveMode, ...(choice.drafts && { draftId }) })">{{ choice?.kind === 'switch' ? '保存并切换' : '保存草稿' }}</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<script>
import LatestVersionCheckbox from '@/components/common/LatestVersionCheckbox.vue'
import { newVersionMode, overwriteImpact } from '@/utils/versionPublication'
/**
 * 承接 ruleDraftMixin.requestDesignerChoice，选择通过 resolve 事件返回。
 * saveMode 决定草稿如何保存，publishMode 决定审批后如何更新正式版本，两项独立选择。
 */
export default {
  name: 'RuleDesignerDialogs',
  components: { LatestVersionCheckbox },
  props: { choice: { type: Object, default: null } },
  emits: ['resolve'],
  data: () => ({ setLatest: true, draftId: '', saveMode: 'NEW', publishMode: 'NEW', targetVersionId: '', comment: '' }),
  computed: {
    impact() { return overwriteImpact(this.choice?.versions?.find(row => String(row.bindingId) === this.targetVersionId)) },
    hasLatest() {
      const versions = this.choice?.versions || []
      return versions.some(row => row.latest) || versions.length > 0 && !versions.some(row => 'latest' in row)
    },
    title() { return this.choice?.title || (this.choice?.kind === 'submitted' ? '已提交发布审批' : this.choice?.kind === 'publish' ? '发布规则' : this.choice?.kind === 'switch' ? '切换版本' : '保存草稿') },
  },
  watch: {
    choice: {
      immediate: true,
      /** 每次打开按当前草稿重置默认选择和说明，避免沿用上次操作的覆盖目标。 */
      handler(choice) {
        this.draftId = choice?.draftId || ''
        this.saveMode = choice?.canOverwrite && (!choice.drafts || this.draftId) ? 'OVERWRITE' : 'NEW'
        this.setLatest = choice?.publishMode !== 'NEW_FIXED' && !choice?.fixedOnly
        this.publishMode = choice?.publishMode === 'OVERWRITE' ? 'OVERWRITE' : 'NEW'
        this.targetVersionId = choice?.targetVersionId || ''
        this.comment = choice?.comment || ''
      },
    },
  },
  methods: {
    confirmPublish() {
      const overwrite = this.publishMode === 'OVERWRITE'
      this.resolve({ action: 'publish', publishMode: overwrite ? 'OVERWRITE' : newVersionMode(this.setLatest),
        targetVersionId: overwrite ? this.targetVersionId : '', comment: this.comment })
    },
    resolve(choice) { if (this.choice) this.$emit('resolve', choice) },
    /** 关闭按钮也须返回 cancel，释放正在等待用户选择的调用方，再完成弹窗关闭。 */
    cancel(done) { this.resolve({ action: 'cancel' }); done() },
  },
}
</script>

<style scoped>
p { color: var(--tianshu-text-primary); }
.overwrite-impact { margin: 0 0 12px; line-height: 1.6; color: var(--tianshu-text-secondary); }
.el-radio-group { display: flex; flex-wrap: wrap; gap: 12px; margin-bottom: 16px; }
.el-select { width: 100%; margin-bottom: 16px; }
</style>
