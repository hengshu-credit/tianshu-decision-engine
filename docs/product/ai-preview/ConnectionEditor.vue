<template>
  <div class="cfg-form">
    <div class="cfg-back">
      <button class="link" @click="emit('back')"><AppIcon name="Back" />返回列表</button>
      <strong>{{ (item ? '编辑' : '添加') + (mcp ? ' MCP 服务' : '模型连接') }}</strong>
    </div>
    <fieldset class="form-fields" :disabled="busy">
      <div class="field-pair">
        <label class="field"
          >连接名称<input
            v-model="form.name"
            maxlength="60"
            :placeholder="mcp ? '如：本机文档检索' : '如：研发环境'"
        /></label>
        <label v-if="mcp" class="field"
          >传输方式
          <select v-model="form.type" aria-label="传输方式" @change="transport">
            <option value="http">Streamable HTTP</option>
            <option value="stdio">stdio · 本地进程</option>
          </select>
        </label>
        <label v-else class="field"
          >供应商 / 接口类型
          <select v-model="form.type" aria-label="供应商 / 接口类型" @change="provider">
            <option v-for="p in providers" :key="p.type" :value="p.type">{{ p.name }}</option>
          </select>
        </label>
      </div>
      <template v-if="stdio">
        <label class="field"
          >启动程序<input v-model="form.command" placeholder="例如 node 或受信可执行文件的路径"
        /></label>
        <label class="field"
          >启动参数（每行一个，不填密钥）<textarea
            v-model="form.args"
            rows="4"
            placeholder="例如 /opt/mcp/server.js"
          ></textarea>
        </label>
        <p class="cfg-note">
          stdio 由 DSH 所在主机启动子进程，不能通过网页接管已运行的进程。这里只保存配置，不执行命令。若已有 HTTP
          地址，请选择 Streamable HTTP。
        </p>
      </template>
      <template v-else>
        <label class="field"
          >{{ mcp ? 'MCP 服务地址' : 'API 基础地址（base_url）' }}
          <input
            v-model="form.url"
            type="url"
            :placeholder="mcp ? 'http://127.0.0.1:8000/mcp' : 'https://gateway.example.com/v1'"
            @input="resetEndpoint"
          />
        </label>
        <small v-if="mcp" class="cfg-help"
          >填写完整端点，包含服务提供的路径。<button class="link" @click="localExample">
            填入本机示例
          </button></small
        >
        <small v-else class="cfg-help"
          >保留服务商要求的版本前缀，例如 /v1。{{
            urlHint ? '模型列表请求为 ' + urlHint : '不要附加 /chat/completions 等具体接口。'
          }}</small
        >
        <div class="field-pair">
          <label v-if="mcp" class="field"
            >认证方式
            <select aria-label="认证方式" v-model="form.auth" @change="resetEndpoint">
              <option value="none">无需认证</option>
              <option value="bearer">Bearer Token</option>
              <option value="oauth">OAuth 2.0 · 授权码 + PKCE</option>
            </select>
          </label>
          <label v-else class="field"
            >API Key（仅本次获取列表）
            <input
              type="password"
              autocomplete="new-password"
              v-model="secret"
              @input="credentialsChanged"
              placeholder="无鉴权服务可留空"
            />
          </label>
          <label class="field"
            >超时（秒）<input v-model.number="form.timeout" type="number" min="1" max="120"
          /></label>
        </div>
        <label v-if="mcp && form.auth === 'bearer'" class="field"
          >Bearer Token（仅本次测试）
          <input
            type="password"
            autocomplete="new-password"
            v-model="secret"
            @input="credentialsChanged"
            placeholder="只填写令牌，不含 Bearer 前缀"
          />
        </label>
        <template v-if="oauth">
          <div class="field-pair">
            <label class="field"
              >Client ID<input
                v-model.trim="form.clientId"
                @input="credentialsChanged"
                placeholder="预注册的公共客户端 ID"
                autocomplete="off"
            /></label>
            <label class="field"
              >权限范围（Scope）<input
                v-model="form.scope"
                @input="credentialsChanged"
                placeholder="多个权限以空格分隔，可留空"
            /></label>
          </div>
          <div class="cfg-note">
            <strong>OAuth 回调地址</strong>
            <code class="oauth-uri">{{ redirect || localOrigin + '/oauth-callback.html' }}</code>
            <p v-if="!redirect">
              当前是文件预览，可先配置。实际授权请双击同目录的
              <b>start-oauth-preview.cmd</b>，在打开的本地页面中进行。
            </p>
            <p>在服务端注册上方地址，选择公共客户端。无需填写客户端密钥。授权仅用于本次工具发现。</p>
          </div>
          <div class="row wrapping">
            <button class="btn" @click="discover">发现授权服务</button>
            <small>读取 MCP 资源与授权服务器元数据。</small>
          </div>
          <div v-if="metadata" class="cfg-note">
            <b>请核对授权服务</b>
            <p>签发方 {{ metadata.issuer }}</p>
            <p>授权端点 {{ metadata.authorization }}</p>
            <p>令牌端点 {{ metadata.token }}</p>
            <p v-if="metadata.scopes.length">可申请范围 {{ metadata.scopes.join(' ') }}</p>
          </div>
        </template>
        <div v-if="loopback" class="cfg-note local-hint">
          <b>本机地址</b> · 此处由当前浏览器访问。远程部署后，服务端的 localhost 指向运行时所在主机或容器。
        </div>
        <div class="probe-box">
          <div class="row wrapping">
            <button class="btn" :disabled="oauth && (!metadata || !redirect || !form.clientId)" @click="probe">
              <AppIcon name="Refresh" />{{
                busy ? '正在连接…' : oauth ? '授权并发现工具' : mcp ? '测试连接并发现工具' : '获取模型列表'
              }}
            </button>
            <small>{{ mcp ? '仅读取工具目录，不执行工具。' : '仅读取模型目录，不发送对话。' }}</small>
          </div>
          <small>点击后直接访问所填地址。请核对地址，仅用测试凭据。密钥不保存、不回显。</small>
        </div>
        <p class="cfg-msg" role="status" v-if="message">{{ message }}</p>
        <p class="cfg-error" role="alert" v-if="problem">{{ problem }}</p>
        <div v-if="mcp && form.tools.length" class="cfg-tags">
          <span v-for="name in form.tools" :key="name">{{ name }}</span>
        </div>
        <div v-if="!mcp" class="model-picker">
          <div class="spread">
            <strong>可用模型</strong><small>已选 {{ form.selected.length }} / {{ form.choices.length }}</small>
          </div>
          <div v-if="form.choices.length" class="choice-list">
            <input
              v-if="form.choices.length > 6"
              v-model="search"
              type="search"
              aria-label="筛选模型"
              placeholder="按模型名称搜索"
            />
            <label class="cfg-check" v-for="id in filtered" :key="id"
              ><input type="checkbox" v-model="form.selected" :value="id" />{{ id }}</label
            >
            <small v-if="!filtered.length">未找到匹配项</small>
          </div>
          <div class="row add-model">
            <input
              v-model="manual"
              aria-label="手动输入模型 ID"
              placeholder="手动输入模型 ID，按回车添加"
              @keydown.enter.prevent="addModel"
            />
            <button class="btn" @click="addModel">添加模型</button>
          </div>
          <small>接口未提供列表时可手动添加。仅勾选的模型会出现在对话选择器中。</small>
          <details class="cfg-advanced">
            <summary>高级参数</summary>
            <div class="field-pair">
              <label class="field"
                >温度（temperature）<input
                  type="number"
                  min="0"
                  max="2"
                  step="0.1"
                  v-model.number="form.temperature"
                  placeholder="沿用模型默认值"
              /></label>
              <label class="field"
                >最大输出 Token<input
                  type="number"
                  min="1"
                  v-model.number="form.maxTokens"
                  placeholder="沿用模型默认值"
              /></label>
            </div>
            <label class="cfg-check"><input type="checkbox" v-model="form.stream" />流式回复</label>
            <small>仅用于预览配置。正式请求按目标模型支持的参数和上限发送。</small>
          </details>
        </div>
      </template>
    </fieldset>
    <p v-if="error" role="alert" class="cfg-error">{{ error }}</p>
    <div class="cfg-actions">
      <button v-if="busy" class="btn" @click="abort">停止连接</button>
      <button class="btn" @click="emit('back')">取消</button>
      <button class="btn primary" :disabled="busy" @click="save">
        {{ stdio ? '保存启动配置' : mcp ? '保存服务' : '保存连接' }}
      </button>
    </div>
  </div>
</template>
<script setup>
import { computed, inject, ref, reactive, onUnmounted } from 'vue'
import { callbackURL, localOrigin, discoverOAuth, oauthToken } from './oauth.mjs'
import {
  providers,
  endpoint,
  isLoopback,
  modelsURL,
  modelId,
  fetchModels,
  discoverTools,
  validateConnection,
} from './connections.mjs'
const props = defineProps({ mcp: Boolean, item: Object })
const emit = defineEmits(['back', 'saved'])
const u = inject('demo')
const list = props.mcp ? u.servers : u.providers
const form = reactive({
  name: '',
  type: props.mcp ? 'http' : 'compatible',
  url: '',
  timeout: 15,
  enabled: true,
  status: '未验证',
  auth: 'none',
  clientId: '',
  scope: '',
  command: '',
  stream: true,
  temperature: '',
  maxTokens: '',
  ...props.item,
  args: props.item?.args?.join('\n') || '',
  tools: [...(props.item?.tools || [])],
  choices: [...(props.item?.choices || [])],
  selected: [...(props.item?.selected || [])],
})
const secret = ref(''),
  manual = ref(''),
  search = ref(''),
  busy = ref(false),
  error = ref(''),
  problem = ref(''),
  message = ref('')
const stdio = computed(() => props.mcp && form.type === 'stdio')
const oauth = computed(() => props.mcp && !stdio.value && form.auth === 'oauth')
const redirect = callbackURL(window.location.href)
const metadata = ref(null)
const urlHint = computed(() => {
  try {
    return modelsURL(form)
  } catch {
    return ''
  }
})
const loopback = computed(() => {
  try {
    return isLoopback(endpoint(form.url).hostname)
  } catch {
    return false
  }
})
const filtered = computed(() =>
  form.choices.filter((id) => id.toLowerCase().includes(search.value.trim().toLowerCase())),
)
let controller
function credentialsChanged() {
  form.tools = []
  form.status = '未验证'
  error.value = problem.value = message.value = ''
}
function resetEndpoint() {
  credentialsChanged()
  metadata.value = null
  form.clientId = form.scope = ''
  secret.value = ''
  form.choices = []
  form.selected = []
  search.value = manual.value = ''
}
function transport() {
  resetEndpoint()
  form.url = ''
  form.auth = 'none'
  form.command = ''
  form.args = ''
  form.enabled = form.type === 'http'
}
function localExample() {
  resetEndpoint()
  form.url = 'http://127.0.0.1:8000/mcp'
}
function provider() {
  resetEndpoint()
  const choice = providers.find((p) => p.type === form.type)
  form.url = choice.url
  if (!form.name || providers.some((p) => p.name === form.name)) form.name = choice.name
}
function addModel() {
  try {
    const id = modelId(manual.value)
    if (!form.choices.includes(id)) form.choices.unshift(id)
    if (!form.selected.includes(id)) form.selected.push(id)
    form.status = '含手动配置'
    manual.value = search.value = error.value = ''
  } catch (e) {
    error.value = e.message
  }
}
function validateTimeout() {
  if (!Number.isInteger(form.timeout) || form.timeout < 1 || form.timeout > 120)
    throw Error('超时时间必须为 1 至 120 秒的整数。')
}
function abort() {
  controller?.abort()
}
async function discover() {
  if (busy.value) return
  credentialsChanged()
  metadata.value = null
  const current = new AbortController()
  controller = current
  busy.value = true
  let timeout
  try {
    validateTimeout()
    timeout = setTimeout(() => current.abort(), form.timeout * 1000)
    metadata.value = await discoverOAuth(form.url, current.signal)
  } catch (e) {
    problem.value = current.signal.aborted ? '发现超时或已取消。' : e.message
  } finally {
    clearTimeout(timeout)
    busy.value = false
  }
}
async function probe() {
  if (busy.value) return
  error.value = problem.value = message.value = ''
  busy.value = true
  const current = new AbortController()
  controller = current
  let timeout
  try {
    validateTimeout()
    let credential = secret.value.trim()
    if (oauth.value) {
      timeout = setTimeout(() => current.abort(), 180000)
      message.value = '等待 OAuth 授权，请在新窗口确认。'
      credential = await oauthToken(metadata.value, form, redirect, current.signal)
      clearTimeout(timeout)
      message.value = '已验证授权，正在读取工具目录。'
    }
    timeout = setTimeout(() => current.abort(), form.timeout * 1000)
    if (props.mcp) {
      form.tools = await discoverTools(form, credential, current.signal)
      form.status = '已发现 ' + form.tools.length + ' 个工具'
      message.value = '连接成功，' + form.status + '。'
    } else {
      const choices = await fetchModels(form, secret.value.trim(), current.signal)
      form.selected = form.selected.filter((id) => choices.includes(id))
      form.choices = choices
      search.value = ''
      form.status = '已读取目录'
      message.value = '已获取 ' + choices.length + ' 个模型，请勾选需要使用的名称。'
    }
  } catch (e) {
    form.status = '连接失败'
    message.value = ''
    form.tools = []
    problem.value = current.signal.aborted ? '连接超时或已取消，请重新发起。' : e.message
  } finally {
    clearTimeout(timeout)
    secret.value = ''
    busy.value = false
  }
}
function save() {
  try {
    if (!props.mcp && manual.value.trim()) throw Error('请先点击「添加模型」或清空未提交的模型 ID。')
    const value = validateConnection(form, list, props.mcp)
    const index = list.findIndex((it) => it.id === value.id)
    if (index === -1) list.push(value)
    else list.splice(index, 1, value)
    if (!props.mcp) u.syncModels()
    emit('saved', value.name + ' 已保存')
  } catch (e) {
    error.value = e.message
  }
}
onUnmounted(() => {
  controller?.abort()
  secret.value = ''
})
</script>
