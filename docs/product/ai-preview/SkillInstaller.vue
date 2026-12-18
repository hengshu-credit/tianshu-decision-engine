<template>
  <div class="cfg-form">
    <div class="cfg-back">
      <button class="link" @click="emit('back')"><AppIcon name="Back" />返回 Skills</button
      ><strong>安装外部 Skill</strong>
    </div>
    <div class="segments source-tabs">
      <button
        v-for="tab in ['本地文件', '链接安装', '粘贴内容']"
        :key="tab"
        :class="{ current: tab === mode }"
        @click="switchSource(tab)"
      >
        {{ tab }}
      </button>
    </div>
    <label v-if="mode === '本地文件'" class="file-zone">
      <AppIcon name="UploadFilled" /><strong>选择 SKILL.md 或单技能 ZIP</strong
      ><small>最多 5 MB，建议将引用资料和脚本一起打包。</small>
      <input type="file" aria-label="技能文件" accept=".md,.zip" @change="readFile" />
    </label>
    <template v-else-if="mode === '链接安装'">
      <label class="field"
        >技能来源地址<input
          v-model="address"
          @input="clear"
          placeholder="https://github.com/组织/仓库/blob/版本/技能/SKILL.md"
      /></label>
      <small>支持 GitHub 文件页、SKILL.md 或 ZIP 直链。读取地址会发起请求，建议使用固定版本。</small>
      <button class="btn" @click="inspect" :disabled="loading">读取技能</button>
    </template>
    <template v-else>
      <label class="field"
        >SKILL.md 内容<textarea
          rows="6"
          v-model="content"
          @input="clear"
          spellcheck="false"
          placeholder="粘贴包含 name、description 与使用说明的完整技能文件"
        ></textarea>
      </label>
      <div class="row wrapping">
        <button class="btn" @click="inspect">解析内容</button
        ><button class="link" @click="example">填入示例</button>
      </div>
    </template>
    <p class="cfg-msg" v-if="loading">正在读取技能…</p>
    <p v-if="error" role="alert" class="cfg-error">{{ error }}</p>
    <div v-if="preview" class="pkg-summary">
      <div class="spread">
        <strong>{{ preview.name }}</strong
        ><span class="pill">{{ preview.version }}</span>
      </div>
      <p>{{ preview.description }}</p>
      <div>声明工具 {{ preview.tools }}</div>
      <div>
        文件数 {{ preview.files }} · SHA-256
        <code :title="preview.digest">{{ preview.digest.slice(0, 16) }}…</code>
      </div>
      <details>
        <summary>查看技能说明</summary>
        <pre>{{ preview.body }}</pre>
      </details>
      <p v-if="duplicate" class="warn">已安装同名技能，请先移除旧版或更换名称。</p>
      <label class="cfg-check"
        ><input type="checkbox" v-model="trusted" />我已核对来源和说明，同意安装到本次预览</label
      >
    </div>
    <p class="cfg-note">只读取技能包和说明。安装后可在对话中选择，原型不会执行脚本或自动授予工具权限。</p>
    <div class="cfg-actions">
      <button class="btn" @click="emit('back')">取消</button
      ><button class="btn primary" :disabled="!preview || !trusted || duplicate || loading" @click="install">
        确认安装
      </button>
    </div>
  </div>
</template>
<script setup>
import { computed, ref, inject, onUnmounted } from 'vue'
import { inspectSkill, loadRemote } from './skillPackage.js'
const u = inject('demo')
const emit = defineEmits(['back', 'saved'])
const mode = ref('本地文件'),
  address = ref(''),
  content = ref(''),
  preview = ref(null),
  error = ref(''),
  trusted = ref(false),
  loading = ref(false)
const duplicate = computed(() => preview.value && u.extensions.some((s) => s.name === preview.value.name))
let request = 0,
  controller
function clear() {
  controller?.abort()
  request++
  loading.value = false
  preview.value = null
  error.value = ''
  trusted.value = false
}
function switchSource(tab) {
  clear()
  mode.value = tab
}
function example() {
  clear()
  content.value =
    '---\nname: release-review\ndescription: 汇总发布前需核对的规则依赖与回归结果。\nmetadata:\n  version: "1.0"\n---\n核对当前发布修订及依赖，列出尚未复验的固定用例。仅交付检查清单。'
}
function readFile(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (file) inspect(file)
}
async function inspect(file) {
  clear()
  const sequence = request
  loading.value = true
  controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), 15000)
  try {
    let result
    if (mode.value === '本地文件') result = await inspectSkill(file, file.name)
    else if (mode.value === '链接安装') result = await loadRemote(address.value, controller.signal)
    else result = await inspectSkill(new Blob([content.value]), '粘贴内容')
    if (sequence === request) preview.value = result
  } catch (e) {
    if (sequence === request) error.value = e.message || '解析失败，请检查技能文件。'
  } finally {
    clearTimeout(timeout)
    if (sequence === request) loading.value = false
  }
}
function install() {
  if (!preview.value || !trusted.value || duplicate.value) return
  u.extensions.unshift(preview.value)
  emit('saved', '已安装 ' + preview.value.name)
}
onUnmounted(clear)
</script>
