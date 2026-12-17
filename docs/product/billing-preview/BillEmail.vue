<template>
  <el-dialog
    v-model="visible"
    title="账单邮件预览"
    width="1040px"
    class="billing-demo-dialog mail-composer"
    align-center
    draggable
    destroy-on-close
    :close-on-click-modal="false"
  >
    <template v-if="bill">
      <section class="envelope" aria-label="邮件信息">
        <div class="envelope-row">
          <span class="envelope-label">发件人</span>
          <div class="sender">
            <b>{{ systemBrand.systemName }}</b> <span>&lt;billing@example.com&gt;</span
            ><el-tag size="small" effect="plain">模拟发件</el-tag>
          </div>
        </div>
        <div class="envelope-row">
          <span class="envelope-label">收件人</span>
          <RecipientField
            ref="recipientField"
            v-model="recipients"
            @edit="confirm = false"
            @update:model-value="confirm = false"
          />
        </div>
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
        当前筛选只包含部分计费记录，请清除方案、策略或计费标准筛选后再发送完整账单。
      </div>
      <MailLetter :brand="systemBrand" :mail-preview="statement.preview" />
    </template>
    <template #footer>
      <div class="mail-bottom">
        <div class="mail-status" v-if="bill">
          <div v-if="confirm" class="warn" role="status">
            请确认向 {{ recipients.length }} 位收件人模拟发送 · {{ recipients.join('；')
            }}{{ sent.length ? '。该账单已有发送记录。' : '' }}
          </div>
          <div v-else>账单客户 {{ fullName(account) }} · {{ bill.billNo }}</div>
          <small v-if="sent.length"
            >上次模拟发送 {{ sent[0].stamp }} · {{ sent[0].recipients.length }} 位收件人</small
          >
          <small v-else>仅模拟发送，不会投递到外部邮箱。</small>
        </div>
        <div class="line footer-buttons">
          <el-button @click="visible = false">关闭</el-button>
          <el-button type="primary" :disabled="bill?.partial" @click="send">{{
            confirm ? '确认' : '发送'
          }}</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>
<script setup>
import { ref, computed, shallowRef } from 'vue'
import { ElMessage } from 'element-plus'
import { systemBrand } from '@/system/systemBrand'
import MailLetter from '@/components/common/MailLetter.vue'
import RecipientField from './RecipientField.vue'
import { recipientError, mailbox } from './recipients.mjs'
import { byId, fullName } from './model.mjs'
import { buildStatement } from './statement.mjs'
import { excelFile } from './workbook.js'

const props = defineProps({ state: Object })
const visible = ref(false),
  bill = shallowRef(null),
  recipients = ref([]),
  subject = ref(''),
  confirm = ref(false)
const recipientField = ref(null),
  statement = shallowRef(null),
  attachment = shallowRef(null)
const account = computed(() => byId(props.state.accounts, bill.value?.authId))
const sent = computed(() => props.state.mail.filter((m) => m.id === bill.value?.billNo))
function open(row, sending = false) {
  try {
    const a = byId(props.state.accounts, row.authId)
    const data = buildStatement(row, a)
    attachment.value = excelFile(data.sheets)
    statement.value = data
    bill.value = row
    recipients.value = [...a.recipients]
    subject.value = data.preview.title + ' · ' + a.name + ' · ' + row.itemName
    confirm.value = sending && !row.partial && recipients.value.length > 0
    visible.value = true
  } catch (error) {
    ElMessage.error('账单生成失败，' + error.message)
  }
}
function download() {
  const url = URL.createObjectURL(attachment.value)
  const link = document.createElement('a')
  link.href = url
  link.download = statement.value.name
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 10000)
}
function send() {
  if (bill.value.partial || !visible.value) return
  const list = recipientField.value.commit()
  const error = recipientError(list)
  if (error) return ElMessage.warning(error)
  if (!subject.value.trim()) return ElMessage.warning('请填写邮件主题')
  if (!confirm.value) {
    confirm.value = true
    return
  }
  props.state.mail.unshift({
    id: bill.value.billNo,
    authId: bill.value.authId,
    stamp: new Date().toLocaleTimeString('zh-CN'),
    recipients: list.map((v) => mailbox(v).address),
    subject: subject.value,
    amount: bill.value.total,
    attachmentName: statement.value.name,
    attachmentSize: attachment.value.size,
  })
  visible.value = false
  ElMessage.success('已记录模拟发送，未向外部投递')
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
    max-height: 72px;
  }
}
</style>
