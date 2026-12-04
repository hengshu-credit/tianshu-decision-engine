<template>
  <el-form-item label="SFTP 认证方式">
    <el-select :model-value="draft.authMode" @update:model-value="draft = sftpCredentials($event)">
      <el-option v-for="(label, value) in sftpAuthModes" :key="value" :label="label" :value="value" />
    </el-select>
  </el-form-item>
  <el-form-item v-if="draft.authMode === 'PUBLIC_KEY'" label="上传方 SSH 公钥">
    <el-input v-model="draft.publicKey" type="textarea" :rows="3" autocomplete="off"
      :placeholder="currentMode === draft.authMode ? '留空保留现有公钥' : '填写单行 OpenSSH 公钥'" />
  </el-form-item>
  <el-form-item v-if="draft.authMode === 'INDEPENDENT_PASSWORD'" label="独立 SFTP 密码">
    <el-input v-model="draft.password" type="password" show-password autocomplete="new-password"
      :placeholder="currentMode === draft.authMode ? '留空保留现有 SFTP 密码' : '输入独立 SFTP 密码'" />
  </el-form-item>
</template>

<script setup>
import { sftpAuthModes, sftpCredentials } from '@/utils/consoleSftpCredentials'

const draft = defineModel({ type: Object, required: true })
defineProps({ currentMode: { type: String, default: null } })
</script>
