<template>
  <div class="recipient-field">
    <div class="recipient-box" :class="{ invalid: error }" @click.self="editor.focus()">
      <div
        v-for="(token, i) in model"
        :key="token"
        class="recipient-chip"
        :class="{ invalid: !mailbox(token).valid }"
      >
        <button type="button" class="address" :title="token" :aria-label="'编辑 ' + token" @click="edit(i)">
          {{ token }}
        </button>
        <button type="button" class="remove-recipient" :aria-label="'删除 ' + token" @click="remove(i)">
          <AppIcon name="Close" />
        </button>
      </div>
      <input
        ref="editor"
        v-model="draft"
        autocomplete="off"
        spellcheck="false"
        inputmode="email"
        aria-label="收件人"
        :aria-invalid="!!error"
        :placeholder="model.length ? '添加收件人' : '输入或粘贴邮箱地址'"
        @input="emit('edit')"
        @keydown="keyDown"
        @paste="paste"
        @blur="commit"
      />
    </div>
    <div class="recipients-help">
      <span v-if="error" role="alert" class="invalid">{{ error }}</span>
      <span v-else>按回车添加，可用逗号、分号或换行批量粘贴。</span>
      <span>{{ model.length }} 位收件人</span>
    </div>
  </div>
</template>
<script setup>
import { computed, ref, nextTick } from 'vue'
import { mailbox, recipientError, recipientList } from './recipients.mjs'
const model = defineModel({ type: Array, required: true })
const emit = defineEmits(['edit'])
const editor = ref(null),
  draft = ref('')
const error = computed(() => recipientError(model.value, false))
function commit() {
  const pending = draft.value.trim()
  const result = pending ? recipientList([...model.value, pending]) : model.value
  if (pending) model.value = result
  draft.value = ''
  return result
}
function remove(i) {
  model.value = model.value.filter((_, index) => index !== i)
  editor.value.focus()
}
function edit(i) {
  const token = model.value[i]
  remove(i)
  draft.value = token
  nextTick(() => editor.value?.select())
}
function keyDown(event) {
  if (event.isComposing) return
  if (
    ['Enter', ',', '，', ';', '；', '、'].includes(event.key) ||
    (event.key === ' ' && mailbox(draft.value).valid)
  ) {
    event.preventDefault()
    event.stopPropagation()
    commit()
  } else if (event.key === 'Backspace' && !draft.value && model.value.length) {
    event.preventDefault()
    remove(model.value.length - 1)
  }
}
function paste(event) {
  const text = event.clipboardData?.getData('text/plain')
  if (!text) return
  event.preventDefault()
  const input = event.target
  draft.value = input.value.slice(0, input.selectionStart) + text + input.value.slice(input.selectionEnd)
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
