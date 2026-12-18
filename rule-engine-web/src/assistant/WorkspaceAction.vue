<template>
  <section class="workspace-action" :aria-label="label">
    <div class="actions">
      <strong>{{ label }}</strong>
      <span v-if="action.running" role="status">正在执行…</span>
      <span v-else-if="result" role="status">{{ browser ? '已完成' : '退出码 ' + result.exitCode }}</span>
      <span v-else-if="!action.started">待确认</span>
    </div>
    <template v-if="browser">
      <div>{{ task.url }}</div>
      <ol v-if="task.steps.length">
        <li v-for="(step, index) in task.steps" :key="index">
          {{ verbs[step.action] }} <code>{{ step.selector }}</code>
          <template v-if="step.action === 'fill'"> · {{ step.value }}</template>
        </li>
      </ol>
    </template>
    <pre v-else>{{ task.command }}</pre>
    <template v-if="!action.started && !archived">
      <small v-if="!enabled">当前模式或账户未授权此操作。</small>
      <small v-else-if="browser">使用配置来源的临时浏览器，可按当前授权读取、登录、修改和传输文件。请核对网址和操作。</small>
      <small v-else>每次使用新的离线容器，限时 20 秒。out/ 下的文件会经过扫描，有写权限时自动保存到个人 SFTP。</small>
      <div class="actions">
        <el-button type="primary" :disabled="!enabled || busy" @click="$emit('run')">确认执行一次</el-button>
        <el-button :disabled="busy" @click="$emit('cancel')">取消</el-button>
      </div>
    </template>
    <span v-if="action.error" role="alert">{{ action.error }}</span>
    <template v-if="result">
      <template v-if="browser">
        <strong>{{ result.title }}</strong>
        <small>{{ result.url }} · {{ result.requests }} 次请求 · 拦截或失败 {{ result.blocked }} 次</small>
        <a v-if="result.screenshot" :href="image" download="浏览器截图.jpg" title="下载截图">
          <img :src="image" alt="服务器浏览器执行后的截图" />
        </a>
        <details><summary>页面文字</summary><pre>{{ result.text }}</pre></details>
      </template>
      <template v-else>
        <pre v-if="result.stdout">{{ result.stdout }}</pre>
        <pre v-if="result.stderr" class="stderr">{{ result.stderr }}</pre>
      </template>
      <div class="actions" v-if="!archived">
        <el-button link type="primary" :disabled="busy" @click="quote">引用工具回执</el-button>
        <small>仅引用文字，不含截图和文件。发送前请确认内容可交给模型。</small>
      </div>
    </template>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import { workspaceLabels } from './workspaceTools'

const props = defineProps({ action: { type: Object, required: true }, enabled: Boolean, busy: Boolean, archived: Boolean })
const emit = defineEmits(['run', 'cancel', 'quote'])
const task = computed(() => props.action.task)
const result = computed(() => props.action.result)
const label = computed(() => workspaceLabels[task.value.kind])
const browser = computed(() => task.value.kind === 'browser')
const image = computed(() => 'data:image/jpeg;base64,' + result.value.screenshot)
const verbs = { click: '点击', fill: '填写', enter: '按回车', wait: '等待显示', scroll: '滚动到' }
function quote() {
  const { url, title, text, exitCode, stdout, stderr } = result.value
  emit('quote', { workspace: true, title: label.value, result: browser.value ? { url, title, text } : { exitCode, stdout, stderr } })
}
</script>

<style scoped>
.workspace-action {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
  padding: 16px;
  margin: 12px 0;
  border: 1px solid var(--tianshu-border);
  border-radius: 12px;
  overflow-wrap: anywhere;
}
.workspace-action small, .workspace-action span { color: var(--tianshu-text-secondary); }
.workspace-action pre {
  background: var(--tianshu-bg-muted);
  white-space: pre-wrap;
  overflow: auto;
  max-height: 36dvh;
  border-radius: 8px;
  margin: 0;
  padding: 12px;
}
.workspace-action img { display: block; width: 100%; max-width: 720px; border: 1px solid var(--tianshu-border); }
.workspace-action .stderr, .workspace-action [role=alert] { color: var(--el-color-danger); }
.workspace-action summary { cursor: pointer; }
</style>
