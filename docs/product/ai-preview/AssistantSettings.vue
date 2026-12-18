<template>
  <div class="cfg-wrap">
    <nav v-if="!editing" class="segments cfg-tabs" aria-label="配置分类">
      <button v-for="tab in tabs" :key="tab" :class="{ current: tab === u.configTab }" @click="change(tab)">
        {{ tab }}
      </button>
    </nav>
    <SkillInstaller v-if="editing && skillsTab" @back="back()" @saved="back" />
    <ConnectionEditor v-else-if="editing" :mcp="mcpTab" :item="editing.item" @back="back()" @saved="back" />
    <template v-else>
      <div v-if="notice" role="status" class="cfg-msg">{{ notice }}</div>
      <template v-if="u.configTab === '展示偏好'">
        <label v-for="(title, id) in prefs" :key="id" class="pref"
          >{{ title }}<input type="checkbox" v-model="u.settings[id]"
        /></label>
        <div class="cfg-note">对话和业务操作使用离线样例。更改只保留在当前页面，刷新后还原。</div>
      </template>
      <template v-else>
        <div class="cfg-bar">
          <div>
            <h3>{{ heading }}</h3>
            <small>{{ subtitle }}</small>
          </div>
          <button class="btn primary" @click="edit(null)">
            <AppIcon name="Plus" />{{ skillsTab ? '安装外部 Skill' : mcpTab ? '添加 MCP' : '添加连接' }}
          </button>
        </div>
        <template v-if="skillsTab">
          <div v-if="u.extensions.length" class="cfg-list">
            <article v-for="s in u.extensions" :key="s.name" class="cfg-item">
              <div class="cfg-line">
                <div class="cfg-copy">
                  <strong>{{ s.name }}</strong
                  ><span class="pill">外部</span><small>{{ s.version }}</small>
                  <p>{{ s.description }}</p>
                </div>
                <div class="cfg-buttons">
                  <button class="link" :disabled="!s.enabled || !!u.busy" @click="attach(s)">用于对话</button>
                  <button class="link" @click="remove = s">卸载</button>
                  <input
                    class="cfg-switch"
                    type="checkbox"
                    :aria-label="'启用 ' + s.name"
                    v-model="s.enabled"
                    @change="checkSkill(s)"
                  />
                </div>
              </div>
              <details>
                <summary>来源和说明</summary>
                <p>{{ s.source }} · {{ s.files }} 个文件</p>
                <code>{{ s.digest }}</code>
                <pre>{{ s.body }}</pre>
              </details>
            </article>
          </div>
          <div class="cfg-list">
            <article v-for="(name, i) in u.skills" :key="name" class="cfg-item cfg-line">
              <div class="cfg-copy">
                <strong>{{ name }}</strong
                ><small>内置 · v1.0</small>
                <p>{{ descriptions[i] }}</p>
              </div>
              <input type="checkbox" class="cfg-switch" :aria-label="'启用 ' + name" v-model="u.enabled[i]" />
            </article>
          </div>
          <p class="cfg-note">外部技能安装到本次预览，可从输入框选择。技能包中的脚本不会运行。</p>
        </template>
        <template v-else-if="mcpTab">
          <div class="cfg-list">
            <div class="cfg-item cfg-line">
              <div class="cfg-copy">
                <strong>天枢 MCP</strong><span class="pill">内置</span>
                <p>规则、模型、执行日志和评审分析 · 模拟工具</p>
              </div>
              <input type="checkbox" aria-label="启用天枢 MCP" class="cfg-switch" v-model="u.settings.mcp" />
            </div>
            <article v-for="s in u.servers" :key="s.id" class="cfg-item">
              <div class="cfg-line">
                <div class="cfg-copy">
                  <strong>{{ s.name }}</strong
                  ><small
                    >{{ s.type === 'stdio' ? 'stdio' : 'Streamable HTTP'
                    }}{{ s.auth === 'oauth' ? ' · OAuth 2.0' : s.auth === 'bearer' ? ' · Bearer' : '' }} ·
                    {{ s.status }}</small
                  >
                  <p>{{ s.type === 'stdio' ? s.command : s.url }}</p>
                </div>
                <div class="cfg-buttons">
                  <button class="link" @click="edit(s)">编辑</button>
                  <button class="link" @click="remove = s">移除</button>
                  <input
                    v-if="s.type !== 'stdio'"
                    type="checkbox"
                    :aria-label="'启用 ' + s.name"
                    class="cfg-switch"
                    v-model="s.enabled"
                  />
                </div>
              </div>
              <details v-if="s.tools.length">
                <summary>查看工具目录</summary>
                <div class="cfg-tags">
                  <span v-for="t in s.tools" :key="t">{{ t }}</span>
                </div>
              </details>
            </article>
          </div>
          <div class="cfg-note">
            <strong>本机服务怎么接入？</strong>
            <p>
              已启动的 HTTP 服务可填完整地址，如
              http://127.0.0.1:8000/mcp。当前预览在浏览器里测试，受跨域和本地网络权限限制。
            </p>
            <p>
              stdio 需要 DSH 启动。部署到远程服务器后，localhost 指向服务器或容器。外部 MCP
              在原型中仅发现工具，不调用。
            </p>
          </div>
        </template>
        <template v-else>
          <label class="cfg-default"
            ><span>当前对话模型</span>
            <select v-model="u.modelKey" aria-label="当前对话模型">
              <optgroup v-for="group in groupModels(u.models)" :key="group.provider" :label="group.provider">
                <option v-for="m in group.items" :key="m.key" :value="m.key">{{ m.name }}</option>
              </optgroup>
            </select>
          </label>
          <div class="cfg-list">
            <article v-for="p in u.providers" :key="p.id" class="cfg-item cfg-provider">
              <div class="cfg-line">
                <div class="cfg-copy">
                  <strong>{{ p.name }}</strong
                  ><small>{{ p.status }} · {{ p.selected.length }} 个模型</small>
                  <p>{{ p.url }}</p>
                </div>
                <div class="cfg-buttons">
                  <button class="link" @click="edit(p)">编辑</button>
                  <button class="link" :disabled="u.providers.length === 1" @click="remove = p">移除</button>
                  <button
                    role="switch"
                    :aria-checked="p.enabled"
                    :aria-label="'启用 ' + p.name"
                    class="cfg-switch"
                    :disabled="p.enabled && u.providers.filter((v) => v.enabled).length === 1"
                    @click="toggleProvider(p)"
                  ></button>
                </div>
              </div>
              <div class="cfg-tags">
                <span v-for="id in p.selected" :key="id">{{ id }}</span>
              </div>
            </article>
          </div>
          <p class="cfg-note">
            可接入多个地址，每个地址可选多个模型。切换从下一条消息生效，历史回复保留原名称。原型只读取目录，对话仍为模拟。
          </p>
        </template>
        <div v-if="remove" class="cfg-remove" role="alert">
          <span>确认{{ skillsTab ? '卸载' : '移除' }}「{{ remove.name }}」？</span>
          <div class="row">
            <button class="btn" @click="remove = null">取消</button>
            <button class="btn danger" @click="confirmRemoval">确认{{ skillsTab ? '卸载' : '移除' }}</button>
          </div>
        </div>
      </template>
    </template>
  </div>
</template>
<script setup>
import { computed, inject, ref, nextTick } from 'vue'
import { groupModels } from '@/assistant/modelOptions.mjs'
import ConnectionEditor from './ConnectionEditor.vue'
import SkillInstaller from './SkillInstaller.vue'
import './settings.css'
const u = inject('demo')
const tabs = ['展示偏好', '对话模型', 'Skills', 'MCP']
const prefs = {
  summary: '显示思考摘要',
  autoFold: '完成后自动折叠摘要',
  process: '显示执行过程与工具调用',
  usage: '显示模拟用量和费用',
}
const descriptions = [
  '比较调整前后的样本结果与通过率',
  '查看申请记录、执行路径和失败原因',
  '定位规则测试窗口，核对分支条件',
  '整理差异明细并导出 Excel',
]
const skillsTab = computed(() => u.configTab === 'Skills')
const mcpTab = computed(() => u.configTab === 'MCP')
const heading = computed(() => (skillsTab.value ? '技能库' : mcpTab.value ? 'MCP 服务' : '模型连接'))
const subtitle = computed(() =>
  skillsTab.value
    ? '内置 ' + u.skills.length + ' 项 · 外部 ' + u.extensions.length + ' 项'
    : mcpTab.value
      ? '各地址独立配置，可分别启停。'
      : '管理供应商、基础地址与可用模型。',
)
const notice = ref(''),
  editing = ref(null),
  remove = ref(null)
function top() {
  nextTick(() => {
    const panel = document.querySelector('.cfg-wrap')?.parentElement
    if (panel) panel.scrollTop = 0
  })
}
function change(tab) {
  u.configTab = tab
  notice.value = ''
  remove.value = null
  top()
}
function edit(item) {
  remove.value = null
  editing.value = { item }
  top()
}
function back(msg = '') {
  editing.value = null
  notice.value = msg
  top()
}
function toggleProvider(item) {
  item.enabled = !item.enabled
  u.syncModels()
}
function checkSkill(skill) {
  if (u.attachedSkill === skill.name && !skill.enabled) u.attachedSkill = ''
}
function attach(skill) {
  u.attachedSkill = skill.name
  u.dialog = ''
  u.workspace()
}
function confirmRemoval() {
  const target = remove.value
  const list = skillsTab.value ? u.extensions : mcpTab.value ? u.servers : u.providers
  const index = list.indexOf(target)
  if (index < 0) return
  if (list === u.providers && target.enabled && !list.some((p) => p.enabled && p.id !== target.id)) {
    notice.value = '请先启用另一个模型连接。'
    remove.value = null
    top()
    return
  }
  list.splice(index, 1)
  if (list === u.providers) u.syncModels()
  if (skillsTab.value && u.attachedSkill === target.name) u.attachedSkill = ''
  notice.value = target.name + ' 已移除'
  remove.value = null
  top()
}
defineExpose({ editing, back })
</script>
