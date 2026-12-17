<template>
  <div class="recipient-field">
    <div v-for="(label,key) in labels" :key="key" class="recipient-row">
      <span class="recipient-label">{{ label }}</span>
      <div class="recipient-box" :class="{ invalid: errors[key] }" @click.self="inputs[key]?.focus()">
        <div v-for="(token,i) in groups[key]" :key="token" class="recipient-chip" :class="{ invalid: !mailbox(token).valid }">
          <button type="button" class="address" :title="token" :aria-label="'编辑 ' + token" @click="edit(key,i)">
            {{ token }}
          </button>
          <button type="button" class="move-recipient" :title="moveLabel(key)" :aria-label="moveLabel(key) + ' ' + token" @click="move(key,i)">
            {{ key === 'cc' ? '↑' : '↓' }}
          </button>
          <button type="button" class="remove-recipient" :aria-label="'删除 ' + token" @click="remove(key,i)">
            <AppIcon name="Close" />
          </button>
        </div>
        <input
          :ref="node => inputs[key] = node"
          v-model="draft[key]"
          autocomplete="off"
          spellcheck="false"
          inputmode="email"
          :aria-label="label"
          :aria-invalid="!!errors[key]"
          :placeholder="groups[key].length ? '添加' + label : key === 'cc' ? '选填，可粘贴多个邮箱' : '输入或粘贴邮箱地址'"
          @input="emit('edit')"
          @keydown="keyDown(key,$event)"
          @paste="paste(key,$event)"
          @blur="commit"
        />
      </div>
    </div>
    <div class="recipients-help">
      <span v-if="error" role="alert" class="invalid">{{ error }}</span>
      <span v-else>按回车添加，可用逗号、分号或换行批量粘贴。用箭头移动地址。</span>
      <span>{{ groups.recipients.length }} 位收件人 · {{ groups.cc.length }} 位抄送</span>
    </div>
  </div>
</template>
<script setup>
import { computed, reactive, nextTick } from 'vue'
import { mailbox, recipientError } from './recipients'
import { recipientGroups } from './billingControl'

const recipients = defineModel({ type: Array, default: () => [] })
const cc = defineModel('cc', { type: Array, default: () => [] })
const emit = defineEmits(['edit'])
const labels = { recipients:'收件人', cc:'抄送' }
const inputs = {}
const draft = reactive({ recipients:'', cc:'' })
const groups = computed(() => recipientGroups({ recipients:recipients.value, cc:cc.value }))
const errors = computed(() => ({
  recipients:recipientError(groups.value.recipients, groups.value.cc.length > 0),
  cc:recipientError(groups.value.cc,false),
}))
const error = computed(() => errors.value.recipients || errors.value.cc ||
  (groups.value.recipients.length + groups.value.cc.length > 50 ? '收件人和抄送合计最多 50 位' : ''))
const moveLabel = key => key === 'cc' ? '移至收件人' : '移至抄送'
function update(value) {
  const next = recipientGroups(value)
  recipients.value = next.recipients
  cc.value = next.cc
  emit('edit')
  return next
}
function commit() {
  if (!draft.recipients.trim() && !draft.cc.trim()) return groups.value
  const next = update({
    recipients:[...groups.value.recipients,draft.recipients],
    cc:[...groups.value.cc,draft.cc],
  })
  draft.recipients = ''
  draft.cc = ''
  return next
}
function remove(key,i) {
  const values = groups.value
  update({ ...values, [key]:values[key].filter((_,index) => index !== i) })
  inputs[key]?.focus()
}
function edit(key,i) {
  const token = groups.value[key][i]
  remove(key,i)
  draft[key] = token
  nextTick(() => inputs[key]?.select())
}
function move(key,i) {
  const other = key === 'cc' ? 'recipients' : 'cc'
  const values = groups.value
  update({ [key]:values[key].filter((_,index) => index !== i), [other]:[...values[other], values[key][i]] })
}
function keyDown(key,event) {
  if (event.isComposing) return
  if (['Enter', ',', '，', ';', '；', '、'].includes(event.key) || (event.key === ' ' && mailbox(draft[key]).valid)) {
    event.preventDefault()
    event.stopPropagation()
    commit()
  } else if (event.key === 'Backspace' && !draft[key] && groups.value[key].length) {
    event.preventDefault()
    remove(key,groups.value[key].length - 1)
  }
}
function paste(key,event) {
  const text = event.clipboardData?.getData('text/plain')
  if (!text) return
  event.preventDefault()
  const input = event.target
  draft[key] = input.value.slice(0,input.selectionStart) + text + input.value.slice(input.selectionEnd)
  commit()
}
defineExpose({ commit })
</script>
<style scoped>
.recipient-field {
  width: 100%;
  min-width: 0;
  line-height: 1.5;
}
.recipient-row {
  display: grid;
  grid-template-columns: 62px minmax(0, 1fr);
  align-items: start;
}
.recipient-row + .recipient-row { margin-top: 8px; }
.recipient-label {
  line-height: 34px;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}
.recipient-chip .move-recipient { flex: none; margin-left: 4px; width: 22px; min-height: 24px; }
@container workspace-dialog (max-width:540px) {
  .recipient-row { grid-template-columns: minmax(0,1fr); gap: 5px; }
  .recipient-label { line-height: 1.45; }
}
.recipient-box {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  padding: 5px 8px;
  border: 1px solid var(--el-border-color);
  background: var(--el-fill-color-blank);
  border-radius: var(--el-border-radius-base);
  cursor: text;
}
.recipient-box:focus-within {
  border-color: var(--el-color-primary);
}
.recipient-box.invalid {
  border-color: var(--el-color-danger);
}
.recipient-box input {
  flex: 1 1 145px;
  min-width: 80px;
  max-width: 100%;
  padding: 0 2px;
  min-height: 24px;
  background: transparent;
  border: 0;
  color: var(--tianshu-text-primary);
  font: inherit;
  font-size: 13px;
  outline: none;
}
.recipient-box input::placeholder {
  color: var(--el-text-color-placeholder);
}
.recipient-chip {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
  padding-left: 10px;
  border-radius: 14px;
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
  border: 1px solid var(--el-color-primary-light-7);
}
.recipient-chip button {
  font: inherit;
  color: inherit;
  padding: 0;
  border: 0;
  background: none;
  cursor: pointer;
}
.recipient-chip .address {
  overflow-wrap: anywhere;
  min-width: 0;
  text-align: left;
  font-size: 13px;
  line-height: 1.5;
}
.recipient-chip .remove-recipient {
  display: grid;
  place-items: center;
  width: 24px;
  min-height: 24px;
  flex: none;
}
.recipient-chip button:hover {
  color: var(--el-color-primary);
}
.recipient-chip.invalid {
  background: var(--tianshu-danger-bg);
  border-color: var(--tianshu-danger-border);
}
.invalid {
  color: var(--tianshu-danger-text);
}
.recipients-help {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px 12px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  margin-top: 5px;
}
</style>
