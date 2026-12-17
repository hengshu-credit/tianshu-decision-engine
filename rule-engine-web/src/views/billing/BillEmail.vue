<template>
  <el-dialog
    v-model="visible"
    title="账单邮件预览"
    width="1040px"
    class="billing-control-dialog mail-composer"
    append-to-body
    :show-close="!sending"
    :close-on-press-escape="!sending"
    align-center
    draggable
    destroy-on-close
    :close-on-click-modal="false"
  >
    <template v-if="bill">
      <section class="envelope" aria-label="邮件信息" :inert="sending">
        <div class="envelope-row">
          <span class="envelope-label">发件人</span>
          <div class="sender">
            <b>{{ systemBrand.systemName }}</b> <el-tag size="small" effect="plain">系统通知邮箱</el-tag>
          </div>
        </div>
        <RecipientField ref="recipientField" v-model="recipients" v-model:cc="cc" @edit="confirm = false" />
        <el-alert v-if="cc.length" type="warning" show-icon :closable="false" :title="visibilityHint" />
        <div class="envelope-row">
          <label for="billSubject" class="envelope-label">主题</label>
          <el-input
            id="billSubject"
            v-model="subject"
            aria-label="邮件主题"
            maxlength="120"
            @input="confirm = false"
          />
        </div>
        <div class="envelope-row">
          <span class="envelope-label">附件</span>
          <div class="mail-file">
            <AppIcon name="Document" class="file-icon" />
            <div class="file-description">
              <b>{{ statement.name }}</b>
              <small
                >Excel · {{ (attachment.size / 1024).toFixed(1) }} KB ·
                {{ statement.sheets.map((s) => s.name).join('、') }}</small
              >
            </div>
            <el-button type="primary" link @click="download"><AppIcon name="Download" />下载</el-button>
          </div>
        </div>
      </section>
      <div v-if="bill.partial" class="warn">
        当前预览只覆盖部分账单，请选择完整账期并清除方案、策略或计费标准筛选后再发送。
      </div>
      <MailLetter :brand="systemBrand" :mail-preview="statement.preview" />
    </template>
    <template #footer>
      <div class="mail-bottom">
        <div class="mail-status" v-if="bill">
          <div v-if="confirm" class="warn" role="status">
            <strong v-if="cc.length">{{ visibilityHint }}</strong>
            <div>请确认向 {{ recipients.length }} 位收件人发送 · {{ recipients.join('；') }}</div>
            <div v-if="cc.length">抄送 {{ cc.length }} 位 · {{ cc.join('；') }}</div>
          </div>
          <div v-else>{{ bill.authName }} · {{ bill.billNo }}</div>
          <small v-if="!confirm">仅限已审批邮箱。{{ cc.length ? '发送前请核对所有地址。' : '未设置抄送时逐个发送，收件人彼此不可见。' }}</small>
        </div>
        <div class="line footer-buttons">
          <el-button :disabled="sending" @click="visible = false">关闭</el-button>
          <el-button type="primary" :disabled="bill?.partial" :loading="sending" @click="send">{{
            confirm ? (cc.length ? '确认群发' : '确认') : '发送'
          }}</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>
<script setup>
import { ref, shallowRef, onBeforeUnmount } from 'vue'
import { ElMessage } from 'element-plus'
import { systemBrand } from '@/system/systemBrand'
import MailLetter from '@/components/common/MailLetter.vue'
import { previewStatement, sendStatement } from '@/api/billingControl'
import RecipientField from './RecipientField.vue'
import { statementRequest, recipientGroups, deliveryAddresses } from './billingControl'

const visible = ref(false)
const bill = shallowRef(null)
const recipients = ref([])
const cc = ref([])
const visibilityHint = '带抄送时将合发一封邮件，发件人、收件人和抄送人可看到彼此的邮箱地址。'
const subject = ref('')
const confirm = ref(false)
const sending = ref(false)
const recipientField = ref(null)
const statement = shallowRef(null)
const attachment = shallowRef(null)
let sequence = 0
let request
onBeforeUnmount(() => { sequence++ })
async function open(row, filters) {
  const token = ++sequence
  request = statementRequest(row,filters)
  try {
    const { data } = await previewStatement(request)
    if (token !== sequence) return
    if (!data.digest || !data.requestId || !data.contentBase64) throw new Error('账单预览不完整，请重试')
    attachment.value = new Blob([Uint8Array.from(atob(data.contentBase64), c => c.charCodeAt(0))], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' })
    statement.value = data
    bill.value = { ...row, partial: data.partial ?? !!(filters.planId || filters.policyId || filters.standard || filters.status) }
    const defaults = recipientGroups(data)
    recipients.value = defaults.recipients
    cc.value = defaults.cc
    subject.value = data.subject
    confirm.value = false
    visible.value = true
  } catch (e) { if (!e.requestErrorNotified) ElMessage.error(e.message || '账单生成失败') }
}
function download() {
  const url = URL.createObjectURL(attachment.value)
  const link = document.createElement('a')
  link.href = url
  link.download = statement.value.name
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 10000)
}
async function send() {
  if (bill.value.partial || sending.value || !visible.value) return
  let addresses
  try {
    addresses = deliveryAddresses(recipientField.value.commit(),statement.value)
  } catch (error) { return ElMessage.warning(error.message) }
  if (!subject.value.trim()) return ElMessage.warning('请填写邮件主题')
  if (!confirm.value) { confirm.value = true; return }
  const { requestId,digest } = statement.value
  sending.value = true
  try {
    const { data } = await sendStatement({ ...request, requestId,digest, ...addresses, subject: subject.value })
    ElMessage.success('账单已发送至 ' + data.sent + ' 个邮箱')
    visible.value = false
  } catch (e) { if (!e.requestErrorNotified) ElMessage.error(e.message || '发送未确认，请核对投递状态') }
  finally { sending.value = false; confirm.value = false }
}
defineExpose({ open })
</script>
<style scoped>
.envelope {
  display: grid;
  gap: 12px;
  margin-bottom: 16px;
}
.envelope-row {
  display: grid;
  grid-template-columns: 62px minmax(0, 1fr);
  align-items: start;
}
.envelope-label {
  line-height: 34px;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}
.sender,
.mail-file,
.mail-bottom {
  display: flex;
  gap: 8px;
  align-items: center;
  min-width: 0;
  flex-wrap: wrap;
}
.sender {
  min-height: 34px;
  overflow-wrap: anywhere;
}
.sender > span,
.mail-file small,
.mail-status small {
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.mail-file {
  padding: 8px 12px;
  border-radius: 6px;
  border: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-bg-soft);
}
.file-icon {
  font-size: 22px;
  color: var(--tianshu-success-text);
}
.file-description {
  display: grid;
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}
.file-description b {
  font-size: 13px;
}
.mail-bottom {
  text-align: left;
  justify-content: space-between;
  gap: 8px 14px;
}
.mail-status {
  font-size: 13px;
  line-height: 1.55;
  min-width: 0;
  flex: 1 1 320px;
  overflow-wrap: anywhere;
  max-height: 112px;
  overflow-y: auto;
}
.mail-bottom .footer-buttons {
  margin-left: auto;
}
@container workspace-dialog (max-width:540px) {
  .envelope-row {
    grid-template-columns: minmax(0, 1fr);
    gap: 5px;
  }
  .envelope-label {
    line-height: 1.45;
  }
  .mail-file {
    padding: 8px;
  }
  .file-description {
    flex-basis: 70%;
  }
  .mail-status {
    max-height: 124px;
  }
}
</style>
