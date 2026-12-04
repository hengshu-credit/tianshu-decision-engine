<template>
  <el-form-item label="SFTP 登录密码">
    <el-select :model-value="draft.action" @update:model-value="draft = { action: $event, password: '' }">
      <el-option label="同步新的控制台密码" value="FOLLOW" />
      <el-option label="保留当前 SFTP 密码" value="KEEP" />
      <el-option label="单独设置 SFTP 密码" value="INDEPENDENT" />
    </el-select>
  </el-form-item>
  <el-form-item v-if="draft.action === 'INDEPENDENT'" label="新的 SFTP 密码">
    <el-input v-model="draft.password" type="password" autocomplete="new-password" show-password />
  </el-form-item>
</template>

<script setup>
import { ElFormItem, ElSelect, ElOption, ElInput } from 'element-plus'
const draft = defineModel({ type: Object, required: true })
</script>
