<template>
  <section class="ts-ai-right-sidebar-body ts-ai-project-body" role="tabpanel" aria-label="项目内容">
    <div v-if="!canReadBuiltin && !canReadExternal" class="ts-ai-right-empty">
      当前账户没有项目文件读取权限。
    </div>
    <SftpWorkspace
      v-else
      personal-initial-path="ai"
      personal-project-creation
      :project-id="projectId"
      :builtin-enabled="canReadBuiltin"
      :external-enabled="canReadExternal"
      context-menu
    />
  </section>
</template>

<script setup>
import SftpWorkspace from '@/views/sftp/SftpWorkspace.vue'

defineProps({
  projectId: { type: [Number, String], default: null },
  canReadBuiltin: Boolean,
  canReadExternal: Boolean,
})
</script>
