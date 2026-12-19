<template>
  <div class="ts-extensions" ref="root">
    <div class="ext-title">
      <div>
        <h3>{{ heading }}</h3>
        <small>{{ sub }}</small>
      </div>
      <button v-if="page !== 'list'" @click="back" :disabled="pending">
        <app-icon name="ArrowLeft" />返回列表
      </button>
      <button v-else class="primary" :disabled="locked || !s.extensionsEnabled" @click="start()">
        <app-icon name="Plus" />{{ action }}
      </button>
    </div>
    <div v-if="error || s.extensionError" role="alert" class="ext-alert">{{ error || s.extensionError }}</div>
    <template v-if="page === 'list'">
      <slot />
      <template v-if="kind === 'provider'">
        <div class="ext-card" v-for="group in systemGroups" :key="group.provider">
          <div>
            <strong>{{ group.provider }}</strong
            ><small>系统内置</small>
            <p>由天枢服务端管理</p>
          </div>
          <div class="ext-chips">
            <span v-for="m in group.items" :key="m.key">{{ m.name }}</span>
          </div>
          <input
            type="checkbox"
            role="switch"
            :aria-label="group.provider"
            :checked="group.items.some((m) => !draft.disabledModels.includes(m.key))"
            @change="systemToggle(group, $event.target.checked)"
          />
        </div>
      </template>
      <template v-if="kind === 'skill'">
        <div class="ext-row">
          <label><input type="checkbox" role="switch" v-model="draft.matchSkills" />自动匹配内置技能</label>
          <label><input type="checkbox" role="switch" v-model="draft.skills" />启用外部技能</label>
        </div>
        <input type="search" class="ts-kit-search" placeholder="搜索技能和业务关键词" v-model="guideSearch" />
        <div class="ext-card" v-for="item in shownSkills" :key="item.id">
          <div>
            <strong>{{ item.name }}</strong
            ><small>内置 · v1.0</small>
            <p>{{ item.description }}</p>
            <details v-if="item.guide">
              <summary>执行边界与用法</summary>
              <p>{{ item.guide }}</p>
            </details>
          </div>
          <input
            type="checkbox"
            role="switch"
            :aria-label="item.name"
            :checked="!draft.disabledSkills.includes('builtin/' + item.id)"
            @change="togglePref('disabledSkills', 'builtin/' + item.id, $event.target.checked)"
          />
        </div>
      </template>
      <template v-if="kind === 'mcp'">
        <div class="ext-card">
          <div>
            <strong>天枢 MCP</strong><small>内置 · {{ s.builtinTools.length }} 个可用工具</small>
            <p>
              {{
                s.mcpError ||
                (s.builtinTools.length
                  ? '可查询执行轨迹、配置依赖、测试与审批信息。是否需要确认由当前会话的授权模式决定。'
                  : '') ||
                '保存后按当前账户权限加载工具'
              }}
            </p>
          </div>
          <input type="checkbox" role="switch" aria-label="天枢 MCP" v-model="draft.builtinMcp" />
        </div>
        <details class="ext-help" v-if="s.builtinTools.length">
          <summary>查看可用工具与权限范围</summary>
          <input type="search" class="ts-kit-search" placeholder="按工具名称或用途搜索" v-model="guideSearch" />
          <p v-for="t in shownTools" :key="t.id">{{ t.label }} · {{ t.tool }} · {{ actionNames[t.mode] }}</p>
        </details>
        <div v-for="t in s.systemTools" :key="t.id" class="ext-card">
          <div>
            <strong>{{ t.id }}</strong
            ><small>系统配置</small>
            <p>{{ t.tool }}{{ t.oauth ? ' · OAuth' : '' }}</p>
          </div>
          <input
            type="checkbox"
            role="switch"
            :aria-label="t.id"
            :checked="!draft.disabledTools.includes(t.id)"
            @change="togglePref('disabledTools', t.id, $event.target.checked)"
          />
        </div>
      </template>
      <div v-for="row in rows" :key="row.id" class="ext-card">
        <div>
          <strong>{{ row.name }}</strong>
          <small>{{
            kind === 'skill'
              ? row.version
              : kind === 'mcp'
                ? isLocal(row.url)
                  ? '本机'
                  : '浏览器直连'
                : protocols[row.api]
          }}</small>
          <p>{{ row.description || row.url }}</p>
          <small v-if="kind === 'skill'">{{ row.source }}</small>
          <div v-else class="ext-chips">
            <span v-for="name in row.models || row.tools" :key="name">{{ name }}</span>
          </div>
        </div>
        <div class="ext-actions">
          <button v-if="kind !== 'skill'" :disabled="locked" @click="start(row)">编辑</button>
          <button :disabled="locked" class="danger" @click="removeId = row.id">
            {{ kind === 'skill' ? '卸载' : '移除' }}
          </button>
          <input
            type="checkbox"
            role="switch"
            :aria-label="row.name"
            :disabled="locked"
            :checked="row.enabled"
            @click.prevent="change(row)"
          />
        </div>
        <div class="ext-confirm" v-if="removeId === row.id">
          <span>确认移除「{{ row.name }}」？</span><button @click="removeId = ''">取消</button>
          <button class="danger" :disabled="locked" @click="discard(row)">确认移除</button>
        </div>
      </div>
      <div class="ext-help" v-if="kind === 'mcp'">
        <strong>连接这台电脑上的 MCP</strong>
        <p>直接填写 http://127.0.0.1:8000/mcp 等本机地址。由浏览器发起连接，需允许控制台来源和本地网络访问。</p>
        <p>使用 stdio 或服务不支持跨域时，下载桥接包并按 README 在本机启动。添加连接时选择 Bearer Token。</p>
        <button type="button" @click="bridge" :disabled="locked">
          <app-icon name="Download" />下载本机桥接包
        </button>
      </div>
      <p class="ext-help" v-if="kind === 'skill'">
        内置技能按问题匹配，发送前可移除。安装的技能需手动选择，完全访问模式下选择后发送即执行。
      </p>
      <p v-if="kind === 'provider'">个人连接独立保存。系统密钥仅供系统连接使用。</p>
    </template>
    <fieldset v-else-if="kind !== 'skill'" :disabled="locked" class="ext-fields">
      <template v-if="kind === 'provider'">
        <label
          >供应商模板
          <el-select v-model="preset" aria-label="供应商模板" :teleported="false" @change="applyPreset">
            <el-option v-for="p in presets" :key="p.name" :label="p.name" :value="p.name" />
          </el-select>
        </label>
        <label
          >接口协议<el-select v-model="form.api" aria-label="接口协议" :teleported="false" @change="resetTarget">
            <el-option v-for="(label, id) in protocols" :key="id" :label="label" :value="id" />
          </el-select></label
        >
      </template>
      <label>连接名称<input v-model.trim="form.name" maxlength="96" placeholder="填写可识别的名称" /></label>
      <label
        >{{ kind === 'provider' ? '基础地址 Base URL' : 'MCP 地址' }}
        <input
          v-model.trim="form.url"
          type="url"
          :placeholder="kind === 'provider' ? 'https://example.com/v1' : 'http://127.0.0.1:8000/mcp'"
          @input="resetTarget"
        />
      </label>
      <template v-if="kind === 'provider'">
        <label
          >API Key<input
            type="password"
            autocomplete="new-password"
            v-model.trim="secret"
            :disabled="form.clearSecret"
            :placeholder="form.hasSecret ? '留空保留原密钥' : '由供应商提供，可选'"
        /></label>
        <label v-if="form.hasSecret"
          ><input type="checkbox" v-model="form.clearSecret" @change="secret = ''" />清除已保存的密钥</label
        >
        <div class="ext-row">
          <strong>可用模型</strong>
          <button @click="discoverModels"><app-icon name="Refresh" />获取模型</button>
          <small v-if="options.length">已选 {{ form.models.length }} 个</small>
        </div>
        <div class="ext-row" @keydown.esc="clearModelQuery">
          <el-autocomplete
            ref="modelSearch"
            v-model="modelQuery"
            class="ext-model-search"
            aria-label="模型 ID"
            placeholder="搜索模型或输入新模型 ID"
            autocomplete="off"
            :fetch-suggestions="suggestModels"
            :debounce="0"
            :teleported="false"
            :disabled="locked"
            placement="top-start"
            popper-class="ext-model-options"
            highlight-first-item
            select-when-unmatched
            fit-input-width
            clearable
            @click="!modelSearch.suggestions.length && modelSearch.getData(modelQuery)"
            @select="appendModel($event.value)"
          >
            <template #default="{ item }">
              <span :title="item.value">{{ item.value }}</span>
              <app-icon v-if="form.models.includes(item.value)" name="Check" />
            </template>
          </el-autocomplete>
          <button :disabled="!modelQuery.trim()" @mousedown.prevent @click="appendModel(modelQuery)">
            添加模型
          </button>
        </div>
        <div class="ext-choices" ref="modelChoices" v-if="matching.length">
          <label v-for="name in matching" :key="name">
            <input type="checkbox" v-model="form.models" :value="name" />{{ name }}
          </label>
        </div>
        <small v-else-if="modelQuery.trim()">没有匹配的模型，可按 Enter 或点击“添加模型”补录完整 ID</small>
        <div class="ext-row">
          <strong>思考强度</strong>
          <small>仅勾选模型支持的档位，留空使用模型默认</small>
        </div>
        <div class="ext-row">
          <label v-for="level in levels" :key="level"
            ><input type="checkbox" v-model="form.efforts" :value="level" />{{ effortLabel(level) }}</label
          >
        </div>
        <label
          >最大输出 Token<input type="number" min="1" max="131072" v-model.number="form.maxTokens"
        /></label>
      </template>
      <template v-else>
        <div class="ext-help">
          {{
            isLocal(form.url)
              ? '本机直连 · 由当前浏览器访问本机服务，服务器无需连接你的电脑。'
              : '支持 Streamable HTTP。浏览器直接请求所填地址，请允许当前站点跨域访问。'
          }}
        </div>
        <label
          >认证方式<el-select v-model="form.auth" aria-label="认证方式" :teleported="false" @change="resetTarget">
            <el-option label="无需认证" value="none" />
            <el-option label="Bearer Token" value="bearer" />
            <el-option label="OAuth 2.0 · PKCE" value="oauth" />
          </el-select></label
        >
        <label v-if="form.auth === 'bearer'"
          >Bearer Token<input
            type="password"
            v-model.trim="secret"
            autocomplete="off"
            placeholder="仅用于本次发现，调用时重新输入"
        /></label>
        <template v-if="form.auth === 'oauth'">
          <label>Client ID<input v-model.trim="form.clientId" /></label>
          <label>授权范围<input v-model.trim="form.scope" placeholder="多个范围以空格分隔" /></label>
          <small>回调地址 {{ redirect }}</small>
          <button @click="discoverIssuer">发现授权服务</button>
          <small v-if="issuer">签发方 {{ issuer.issuer }}</small>
        </template>
        <button @click="discoverTools">{{ form.auth === 'oauth' ? '授权并发现工具' : '发现工具' }}</button>
        <div class="ext-choices" v-if="options.length">
          <label v-for="name in options" :key="name"
            ><input type="checkbox" v-model="form.tools" :value="name" />{{ name }}</label
          >
        </div>
        <small>仅列出显式声明只读的工具。请在发送前核对参数和目标模型。</small>
      </template>
      <div class="ext-end">
        <span role="status">{{ pending ? '正在处理…' : notice }}</span
        ><button class="primary" @click="save">保存连接</button>
      </div>
    </fieldset>
    <fieldset v-else class="ext-fields" :disabled="locked">
      <div class="ext-row">
        <button
          v-for="type in ['技能市场', 'GitHub', '本地文件']"
          :key="type"
          :class="{ primary: source === type }"
          @click="switchSource(type)"
        >
          {{ type }}
        </button>
      </div>
      <template v-if="source === '技能市场'">
        <input type="search" v-model.trim="filter" placeholder="搜索市场技能" />
        <div
          v-for="item in market.filter((r) => (r.name + r.title + r.description).includes(filter))"
          :key="item.name"
          class="ext-card"
        >
          <div>
            <strong>{{ item.title }}</strong
            ><small>{{ item.name }}</small>
            <p>{{ item.description }}</p>
          </div>
          <button :disabled="installed(item.name)" @click="inspect(item)">
            {{ installed(item.name) ? '已安装' : '查看并安装' }}
          </button>
        </div>
      </template>
      <template v-else-if="source === 'GitHub'">
        <input
          type="url"
          placeholder="GitHub 仓库、子目录、SKILL.md 或 ZIP 直链"
          v-model.trim="url"
          @input="preview = null"
        />
        <button @click="inspect()">读取技能</button>
      </template>
      <label v-else
        >本地安装<input type="file" accept=".md,.zip" @change="inspect(null, $event.target.files[0])"
      /></label>
      <small v-if="pending">正在处理…</small>
      <div v-if="preview" class="ext-preview">
        <strong>{{ preview.name }} · {{ preview.version }}</strong>
        <p>{{ preview.description }}</p>
        <small>{{ preview.source }} · SHA-256 {{ preview.digest }}</small>
        <details>
          <summary>查看技能正文</summary>
          <pre>{{ preview.body }}</pre>
        </details>
        <p>只安装 SKILL.md。包内其他资源及脚本不会安装，只有显式的 tianshu-js 计算段可在隔离环境执行。</p>
        <button class="primary" :disabled="installed(preview.name)" @click="install">
          {{ installed(preview.name) ? '已安装' : '确认安装' }}
        </button>
      </div>
    </fieldset>
  </div>
</template>
<script setup>
import { ref, computed, watch, onBeforeUnmount, nextTick } from 'vue'
import { saveExtension, toggleExtension, removeExtension } from '@/api/assistant'
import { assistant, refreshLibrary } from './session'
import { groupModels, effortLabel, effortLevels, matchingModels } from './modelOptions.mjs'
import { actionNames } from './engineGuide'
import { isLoopback, endpoint } from './http'
import { mcpRequest } from './mcp'
import { discoverOAuth, oauthToken } from './oauth'
import { market, presets, protocols } from './extensionCatalog'
const props = defineProps({ tab: String, draft: Object, busy: Boolean })
const emit = defineEmits(['editing', 'selectModel'])
const s = assistant()
const draft = computed(() => props.draft)
const kind = computed(() => ({ 对话模型: 'provider', Skills: 'skill', MCP: 'mcp' })[props.tab])
const page = ref('list'),
  pending = ref(false),
  error = ref(''),
  notice = ref(''),
  removeId = ref('')
const locked = computed(() => props.busy || pending.value || s.loading)
const guideSearch = ref('')
const shownSkills = computed(() =>
  s.builtins.filter((t) =>
    [t.name, t.description, ...(t.keywords || [])]
      .join(' ')
      .toLowerCase()
      .includes(guideSearch.value.trim().toLowerCase()),
  ),
)
const shownTools = computed(() =>
  s.builtinTools.filter((t) =>
    (t.label + t.tool).toLowerCase().includes(guideSearch.value.trim().toLowerCase()),
  ),
)
const rows = computed(() => s.entries.filter((e) => e.kind === kind.value))
const systemGroups = computed(() => groupModels(s.systemModels))
const action = computed(() => ({ provider: '添加连接', mcp: '添加 MCP', skill: '安装技能' })[kind.value])
const heading = computed(() =>
  page.value !== 'list' ? page.value : { provider: '模型连接', mcp: 'MCP 服务', skill: '技能库' }[kind.value],
)
const sub = computed(() =>
  page.value !== 'list'
    ? '仅对当前账户生效'
    : {
        provider: '管理供应商、基础地址与可用模型',
        skill: '内置 ' + s.builtins.length + ' 项 · 已安装 ' + rows.value.length + ' 项',
        mcp: '内置服务与外部连接分别管理',
      }[kind.value],
)
const preset = ref('自定义'),
  form = ref({}),
  secret = ref(''),
  modelQuery = ref(''),
  filter = ref(''),
  options = ref([])
const modelSearch = ref()
const modelChoices = ref()
const matching = computed(() => matchingModels(options.value, modelQuery.value))
const source = ref('技能市场'),
  preview = ref(null),
  url = ref(''),
  issuer = ref()
const redirect = new URL('ai-oauth-callback.html', location.href).href
const levels = computed(() => {
  try {
    if (new URL(form.value.url).hostname === 'api.deepseek.com') return ['off', 'low', 'high', 'max']
  } catch {
    /* 编辑中 */
  }
  return effortLevels
})
const lifetime = new AbortController()
const isLocal = (value) => {
  try {
    return isLoopback(new URL(value).hostname)
  } catch {
    return false
  }
}
const installed = (name) => rows.value.some((row) => row.name === name)
const root = ref()
function resetScroll() {
  nextTick(() => {
    if (root.value?.parentElement) root.value.parentElement.scrollTop = 0
  })
}
function back() {
  page.value = 'list'
  error.value = ''
  notice.value = ''
  removeId.value = ''
  secret.value = ''
  preview.value = null
  form.value = {}
  issuer.value = null
  emit('editing', false)
  resetScroll()
}
function start(row) {
  back()
  preset.value = '自定义'
  filter.value = ''
  modelQuery.value = ''
  url.value = ''
  source.value = '技能市场'
  form.value = row
    ? JSON.parse(JSON.stringify(row))
    : {
        name: '',
        url: '',
        api: 'openai-completions',
        enabled: true,
        models: [],
        maxTokens: 4096,
        efforts: [],
        tools: [],
        auth: 'none',
        clientId: '',
        scope: '',
      }
  options.value = [...(form.value.models || form.value.tools || [])]
  page.value = row ? '编辑连接' : action.value
  emit('editing', true)
}
onBeforeUnmount(() => {
  secret.value = ''
  lifetime.abort()
})
watch(() => props.tab, back)
function togglePref(key, id, enable) {
  const a = draft.value[key]
  if (enable && a.includes(id)) a.splice(a.indexOf(id), 1)
  if (!enable && !a.includes(id)) a.push(id)
}
function systemToggle(group, value) {
  for (const m of group.items) togglePref('disabledModels', m.key, value)
}
async function request(task) {
  if (locked.value) return
  error.value = ''
  notice.value = ''
  pending.value = true
  try {
    await task()
  } catch (e) {
    error.value = e.message || '请求未完成'
    resetScroll()
  } finally {
    pending.value = false
  }
}
async function sync() {
  if (lifetime.signal.aborted) return
  await refreshLibrary(s)
  if (!lifetime.signal.aborted) back()
}
function change(row) {
  request(async () => {
    await toggleExtension(row.id, !row.enabled)
    await sync()
  })
}
function discard(row) {
  request(async () => {
    await removeExtension(row.id)
    await sync()
  })
}
function resetModels() {
  options.value = []
  form.value.models = []
  form.value.efforts = []
  modelQuery.value = ''
}
function bridge() {
  request(async () => {
    const { downloadBridge } = await import('./bridgePackage')
    downloadBridge()
  })
}
function resetTarget() {
  secret.value = ''
  issuer.value = null
  notice.value = ''
  error.value = ''
  if (kind.value === 'provider') resetModels()
  else {
    form.value.tools = []
    options.value = []
  }
}
function applyPreset() {
  const p = presets.find((x) => x.name === preset.value)
  resetTarget()
  Object.assign(form.value, {
    url: p.url,
    name: p.url
      ? p.name + (systemGroups.value.some((group) => group.provider === p.name) ? ' · 个人' : '')
      : '',
    api: p.api,
    efforts: [...(p.efforts || [])],
  })
}
function suggestModels() {
  return matching.value.map((value) => ({ value }))
}
function clearModelQuery(event) {
  // 下拉展开时组件先处理 Esc。收起后清空搜索，避免直接关闭整个配置窗口。
  if (!modelQuery.value || event.isComposing) return
  event.preventDefault()
  modelQuery.value = ''
}
function appendModel(value) {
  const name = value.trim()
  if (!name) return
  if (name.length > 256 || /\s/.test(name)) {
    error.value = '模型 ID 不能包含空格，且最多 256 个字符'
    return
  }
  options.value = [name, ...options.value.filter((option) => option !== name)]
  if (!form.value.models.includes(name)) form.value.models.push(name)
  error.value = ''
  modelQuery.value = ''
  nextTick(() => {
    modelSearch.value?.close()
    if (modelChoices.value) modelChoices.value.scrollTop = 0
  })
}
function discoverModels() {
  request(async () => {
    const { data } = await saveExtension(
      { id: form.value.id, url: form.value.url, api: form.value.api, clearSecret: form.value.clearSecret },
      secret.value,
      true,
    )
    options.value = [...new Set([...form.value.models, ...data])]
    notice.value = '已获取 ' + data.length + ' 个模型'
    if (data.length === 1 && !form.value.models.length) form.value.models = [data[0]]
  })
}
const signal = () => AbortSignal.any([lifetime.signal, AbortSignal.timeout(20000)])
function discoverIssuer() {
  request(async () => {
    issuer.value = await discoverOAuth(form.value.url, signal())
  })
}
function discoverTools() {
  request(async () => {
    const cfg = form.value
    const token =
      cfg.auth === 'oauth'
        ? await oauthToken(
            issuer.value,
            cfg,
            redirect,
            AbortSignal.any([lifetime.signal, AbortSignal.timeout(180000)]),
          )
        : secret.value
    const tools = await mcpRequest(cfg, token, signal())
    options.value = tools.map((t) => t.name)
    cfg.tools = options.value.slice(0, 128)
    if (!options.value.length) throw Error('服务已连接，但没有声明只读的工具')
    notice.value = '已发现 ' + tools.length + ' 个只读工具'
  })
}
function save() {
  request(async () => {
    const cfg = form.value
    if (!cfg.name.trim()) throw Error('请填写连接名称')
    if (kind.value === 'mcp' && cfg.name.trim() === '天枢 MCP')
      throw Error('请为外部服务使用与内置服务不同的名称')
    if (kind.value === 'provider') {
      if (systemGroups.value.some((group) => group.provider.toLowerCase() === cfg.name.toLowerCase()))
        throw Error('该名称已被系统供应商使用，请换一个连接名称')
      // 搜索词可能只是 ID 的一部分，只有明确添加或勾选的模型才能保存。
      if (!cfg.models.length) throw Error('请至少添加或选择一个模型')
      if (!Number.isInteger(cfg.maxTokens) || cfg.maxTokens < 1 || cfg.maxTokens > 131072)
        throw Error('最大输出 Token 应为 1 至 131072 的整数')
    } else if (!cfg.tools.length) throw Error('请先发现并选择只读工具')
    const row = { ...cfg, kind: kind.value, url: endpoint(cfg.url).href }
    const { data: id } = await saveExtension(row, kind.value === 'provider' ? secret.value : '')
    await sync()
    if (kind.value === 'provider') {
      const first = s.personalModels.find((m) => m.id.startsWith('personal:' + id + ':'))
      if (first && (!draft.value.model || !s.models.some((m) => m.key === draft.value.model)))
        emit('selectModel', first.key)
    }
  })
}
function switchSource(value) {
  source.value = value
  preview.value = null
  error.value = ''
  filter.value = ''
}
function inspect(item, file) {
  request(async () => {
    preview.value = null
    const { inspectSkill, loadRemote } = await import('./skillPackage')
    if (item) {
      const raw = [
        '---',
        'name: ' + item.name,
        'description: ' + item.description,
        'version: "1.0"',
        '---',
        item.guide,
      ].join('\n')
      preview.value = await inspectSkill(new Blob([raw]), '天枢技能市场 · ' + item.title)
    } else if (file) preview.value = await inspectSkill(file, '本地 · ' + file.name)
    else preview.value = await loadRemote(url.value, signal())
    if (preview.value.manifest.length > 120000) throw Error('技能正文不能超过 12 万字符')
    await nextTick()
    root.value?.querySelector('.ext-preview')?.scrollIntoView({ block: 'nearest' })
  })
}
function install() {
  request(async () => {
    const { name, description, manifest, version, source } = preview.value
    await saveExtension({ kind: 'skill', name, description, version, manifest, source, enabled: true })
    await sync()
  })
}
</script>
<style scoped>
.ts-extensions {
  padding: 10px 2px 4px 0;
  overflow-wrap: anywhere;
  container: ext / inline-size;
}
.ts-extensions h3 {
  font-size: 16px;
  line-height: 1.6;
  margin: 0 0 2px;
}
.ext-title,
.ext-card,
.ext-actions,
.ext-row,
.ext-end,
.ext-confirm,
.ext-chips {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ext-title,
.ext-end,
.ext-confirm {
  justify-content: space-between;
}
.ext-title {
  margin-bottom: 12px;
}
.ext-title button {
  flex: none;
}
.ext-card,
.ext-preview {
  margin: 9px 0;
  padding: 13px 15px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 12px;
  background: var(--tianshu-bg-surface);
}
.ext-card > div:first-child {
  flex: 1;
  min-width: min(190px, 100%);
}
.ext-card strong {
  margin-right: 10px;
  font-size: 14px;
}
.ts-extensions .ext-card p {
  margin: 4px 0 0;
  line-height: 1.5;
}
.ext-chips {
  gap: 4px;
  margin-top: 6px;
}
.ext-chips span {
  color: var(--tianshu-primary-text);
  font-size: 12px;
  background: var(--tianshu-primary-soft-bg);
  border-radius: 5px;
  padding: 3px 6px;
  max-width: 100%;
}
.ext-actions {
  margin-left: auto;
  gap: 6px;
}
.ext-actions button {
  font-size: 13px;
  padding: 5px 7px;
  background: transparent;
  color: var(--tianshu-primary-text);
  border: 0;
}
.ext-actions button.danger,
.ext-alert {
  color: var(--tianshu-danger-text);
}
.ext-confirm {
  flex-basis: 100%;
  padding-top: 8px;
  border-top: 1px solid var(--tianshu-border-subtle);
}
.ext-confirm span {
  flex: 1;
  min-width: 112px;
}
.ts-extensions .ext-help,
.ext-alert {
  padding: 11px 13px;
  background: var(--tianshu-bg-muted);
  border-radius: 9px;
  font-size: 13px;
  line-height: 1.65;
  margin-block: 10px;
}
.ts-extensions label {
  border: 0;
  font-weight: 400;
  font-size: 13px;
  padding: 0;
  min-width: 0;
}
.ts-extensions .ext-row label,
.ts-extensions .ext-choices label {
  justify-content: flex-start;
  gap: 6px;
}
.ts-extensions input,
.ts-extensions select,
.ts-extensions button {
  box-sizing: border-box;
  min-width: 0;
  max-width: 100%;
  height: auto;
}
.ts-extensions .ext-card input[role='switch'],
.ts-extensions .ext-actions input[role='switch'] {
  appearance: none;
  width: 36px;
  height: 21px;
  background: var(--tianshu-border-strong);
  border: 0;
  border-radius: 12px;
  padding: 3px;
  margin: 0;
  cursor: pointer;
}
.ts-extensions input[role='switch']:checked {
  background: var(--el-color-primary);
}
.ext-card input[role='switch']::after {
  content: '';
  display: block;
  width: 15px;
  height: 15px;
  background: var(--tianshu-brand-foreground);
  border-radius: 50%;
}
.ext-card input[role='switch']:checked::after {
  transform: translateX(15px);
}
.ext-fields {
  display: grid;
  gap: 10px;
  padding: 0;
  border: none;
  margin: 0;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
}
.ext-fields input:not([type='checkbox']),
.ext-fields :deep(.el-select) {
  flex: 1;
  max-width: 100%;
  width: 100%;
}
.ext-fields :deep(.el-select__wrapper) {
  min-height: 36px;
  border-radius: 8px;
  background: var(--tianshu-bg-surface);
  box-shadow: 0 0 0 1px var(--tianshu-border) inset;
}
.ext-fields > label:not(:has(input[type='checkbox'])) {
  display: grid;
  grid-template-columns: 132px minmax(0, 1fr);
  gap: 10px;
}
.ext-fields > label:has(input[type='checkbox']) {
  justify-content: flex-start;
}
.ext-fields pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 180px;
  overflow: auto;
}
.ext-choices {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(226px, 100%), 1fr));
  gap: 8px;
  background: var(--tianshu-bg-muted);
  border-radius: 9px;
  padding: 12px;
  max-height: 185px;
  overflow: auto;
}
.ext-fields :deep(.ext-model-search) {
  min-width: 0;
  flex: 1;
}
.ext-fields :deep(.ext-model-search .el-input__wrapper) {
  min-height: 36px;
  border-radius: 8px;
}
.ext-fields :deep(.ext-model-search .el-input__inner) {
  padding: 0;
  border: none;
  background: transparent;
}
.ext-fields :deep(.ext-model-options .el-autocomplete-suggestion__wrap) {
  max-height: min(190px, 28dvh);
  overscroll-behavior: contain;
}
.ext-fields :deep(.ext-model-options li) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  white-space: normal;
  overflow-wrap: anywhere;
  line-height: 20px;
  padding: 7px 12px;
}
.ext-fields :deep(.ext-model-options .el-icon) {
  flex: none;
  color: var(--tianshu-primary-text);
}
.ext-end {
  position: sticky;
  bottom: 0;
  background: var(--tianshu-bg-surface);
  z-index: 1;
  padding: 12px 0 6px;
  border-top: 1px solid var(--tianshu-border-subtle);
}
.ext-help p {
  margin: 6px 0;
}
.ext-help button {
  margin-top: 5px;
}
.ext-fields > label {
  scroll-margin-bottom: 70px;
}
.ext-end span {
  font-size: 13px;
  color: var(--tianshu-text-secondary);
}
@container ext (max-width:445px) {
  .ext-fields > label:not(:has(input[type='checkbox'])) {
    grid-template-columns: minmax(0, 1fr);
  }
  .ext-card {
    padding: 10px;
  }
  .ext-title h3 {
    font-size: 15px;
  }
}
</style>
