<template>
  <aside class="assistant">
    <Teleport defer to="#preview-workbench-head" :disabled="!full">
      <header class="chat-head spread" :inert="!!u.picking">
        <strong class="row"
          ><span class="mark"><SparkIcon /></span>天枢助手</strong
        >
        <div class="row icons">
          <button title="新建会话" @click="u.newChat"><AppIcon name="Plus" /></button>
          <button title="历史会话" @click="u.dialog = '历史会话'"><AppIcon name="Search" /></button>
          <button title="配置助手" @click="u.dialog = '配置助手'"><AppIcon name="Setting" /></button>
          <button :title="full ? '返回天枢页面' : '在工作台打开'" @click="full ? u.toggle() : u.workspace()">
            <AppIcon :name="full ? 'Back' : 'FullScreen'" />
          </button>
          <button v-if="!full" title="收起助手" @click="u.side = false"><AppIcon name="Close" /></button>
        </div>
      </header>
    </Teleport>
    <ScenarioBrowser v-if="!u.current.messages.length" :key="u.sid" :inert="!!u.picking" :compact="!full"
      :name="u.engineRoute" :path="paths[u.engineRoute]" :title="u.engineName"
      :selected="u.current.elements.at(-1)" @choose="ask" />
    <div v-else ref="scroller" class="chat-scroll" :inert="!!u.picking">
      <article v-for="m in u.current.messages" :key="m.id" class="exchange">
        <div class="bubble">
          <div v-if="m.elements?.length" class="element-list sent-elements">
            <span v-for="element in m.elements" :key="element.key" class="ref" :title="element.source">
              <AppIcon name="Aim" />{{ element.label }}
            </span>
          </div>
          <small v-if="m.skillRef" class="skill-ref">引用 /{{ m.skillRef }} · 仅预览</small>{{ m.text }}
        </div>
        <div class="botName row">
          <SparkIcon /><strong>{{ m.mode === 'Debug' ? '排障助手' : '天枢助手' }}</strong
          ><small>{{ m.model }}</small>
        </div>
        <div v-if="m.status === 'stopped'">
          本次任务已停止，画布未修改。<button class="link" @click="u.send(m.text, m.mode)">重新执行</button>
        </div>
        <template v-else>
          <details
            v-if="u.settings.summary && (m.summary || m.status === 'running')"
            :open="m.status === 'running' || !u.settings.autoFold"
          >
            <summary>
              <AppIcon name="MagicStick" />{{ m.status === 'running' ? '正在分析' : '思考摘要'
              }}<small>{{ m.status === 'running' ? '模拟执行' : (m.elapsed || '1.8') + ' 秒' }}</small
              ><AppIcon name="ArrowDown" />
            </summary>
            <p>{{ m.summary || '根据引用的演示数据检查输入、适用范围和可用工具。' }}</p>
          </details>
          <details v-if="u.settings.process && m.steps.length" :open="m.status === 'running'">
            <summary>
              <AppIcon name="Finished" />{{ m.status === 'running' ? '执行中' : '执行完成'
              }}<small>{{ m.status === 'running' ? m.progress + '/' : '' }}{{ m.steps.length }} 步</small
              ><AppIcon name="ArrowDown" />
            </summary>
            <section class="steps">
              <small>{{
                m.kind === 'navigate' ? '页面操作 · App Use' : (m.skill || '节点解释') + ' · 天枢 MCP'
              }}</small>
              <div v-for="(step, i) in m.steps" :key="step">
                <AppIcon :name="m.status !== 'running' || i < m.progress ? 'CircleCheck' : 'Clock'" />{{ step }}
                <code>{{ m.tools[i] }}</code>
              </div>
            </section>
          </details>
          <div v-if="m.status === 'running'" class="row wait">
            <b>{{ u.busy?.paused ? '已暂停' : '正在处理…' }}</b>
            <button class="btn" @click="u.busy.paused = !u.busy.paused">
              {{ u.busy?.paused ? '继续' : '暂停' }}
            </button>
            <button class="btn" @click="u.stop">停止</button>
          </div>
          <template v-else>
            <RichReply class="answer" :text="m.answer" />
            <template v-if="m.kind === 'compare'">
              <section class="proposal">
                <div class="spread">
                  <strong class="row"><AppIcon name="Share" />准入分数判断</strong
                  ><span class="pill">历史样例对比</span>
                </div>
                <div class="spread former">
                  <span>对比阈值</span
                  ><strong
                    >{{ u.report.base }} <AppIcon name="Right" /> <em>{{ u.report.goal }} 分</em></strong
                  >
                </div>
                <ImpactChart :stats="u.report" />
                <div class="pair">
                  <button class="link" @click="u.dialog = '变更明细'">
                    查看 {{ u.report.changed.length }} 笔变更明细 <AppIcon name="ArrowRight" />
                  </button>
                  <button class="link" @click="u.review"><AppIcon name="Document" />评审表</button>
                </div>
                <div class="row decision">
                  <button class="btn" @click="u.openEngine('test')">去规则测试</button>
                  <button class="btn primary" @click="u.openEngine('condition')">
                    <AppIcon name="Position" />去设计器调整
                  </button>
                </div>
              </section>
            </template>
            <template v-else-if="m.kind === 'plan'">
              <ol>
                <li v-for="p in m.plan" :key="p">{{ p }}</li>
              </ol>
              <button v-if="m.status === 'ready'" class="btn primary" :disabled="!!u.busy" @click="u.runPlan(m)">
                确认计划并执行
              </button>
              <small v-else>已确认执行</small>
            </template>
            <button v-else-if="m.kind === 'report'" class="btn" @click="u.review">打开评审表</button>
            <button v-else-if="m.kind === 'blocked'" class="btn" @click="u.dialog = '配置助手'">检查配置</button>
            <button v-else-if="m.target" class="btn" @click="u.openEngine(m.target)">
              <AppIcon name="Position" />{{ u.destinations[m.target] }}
            </button>
            <div v-if="u.settings.usage && m.steps.length" class="usage">
              模拟用量 · {{ m.steps.length * 432 }} tokens · ¥{{ (m.steps.length * 0.004).toFixed(3) }}
            </div>
          </template>
        </template>
      </article>
    </div>
    <div class="composer">
      <div v-if="u.busy && u.busy.sid !== u.sid" class="row">
        <button class="link" @click="u.switchTo(u.sessions.find((s) => s.id === u.busy.sid))">
          查看进行中的任务
        </button>
      </div>
      <div v-else-if="full || u.current.messages.length" class="prompts" :inert="!!u.picking">
        <button v-for="q in quick" :key="q" :disabled="!!u.busy" @click="quickSend(q)">{{ q }}</button>
      </div>
      <div v-if="showCommands" class="preview-commands">
        <button type="button" v-for="[name, action] in menu" :key="name" @click="runCommand(name, action)">
          <b>{{ name }}</b><span>{{ u.destinations[action] }}</span>
        </button>
      </div>
      <div class="inputBox">
        <div class="row context">
          <button class="ref" :disabled="!!u.picking" @click="u.attached = !u.attached">
            <AppIcon :name="u.attached ? 'Connection' : 'Plus'" />{{ u.attached ? u.ctx : '引用当前页面' }}
            <AppIcon v-if="u.attached" name="Close" />
          </button>
          <button class="ref" :disabled="!!u.picking" @click="commandOpen = !commandOpen">/ 命令</button>
          <button class="ref" :disabled="!!u.picking" @click="showFiles">
            <AppIcon name="Files" />Office / PDF
          </button>
          <button
            class="ref pick-trigger"
            :class="{ active: u.picking }"
            :aria-pressed="!!u.picking"
            :disabled="!!u.busy || u.engineBusy"
            :title="u.picking ? '取消点选（Esc）' : '在天枢页面点选元素'"
            @click="u.picking ? u.finishPick() : u.pickElement()"
          >
            <svg
              viewBox="0 0 20 20"
              fill="none"
              stroke="currentColor"
              stroke-width="1.7"
              stroke-linecap="round"
              stroke-linejoin="round"
              aria-hidden="true"
            >
              <path stroke-dasharray="2 3" d="M3 17V3h14v11" />
              <path d="M8 8l2 9 2.25-4.75L17 10zM12.5 12.5 18 18" /></svg
            >{{ u.picking ? '取消点选' : '点选元素' }}
          </button>
          <select
            v-if="u.extensions.some((s) => s.enabled)"
            v-model="u.attachedSkill"
            aria-label="外部技能"
            :disabled="!!u.picking"
            class="skill-picker"
          >
            <option value="">选择 Skill</option>
            <option v-for="s in u.extensions.filter((s) => s.enabled)" :key="s.name" :value="s.name">
              /{{ s.name }}
            </option>
          </select>
        </div>
        <div class="element-list" :inert="!!u.picking" v-if="u.current.elements.length">
          <button
            v-for="(element, i) in u.current.elements"
            :key="element.key"
            class="ref element-chip"
            :title="element.source + ' · 移除引用'"
            :aria-label="'移除引用 ' + element.label"
            @click="u.current.elements.splice(i, 1)"
          >
            <AppIcon name="Aim" /><span>{{ element.label }}</span
            ><AppIcon name="Close" />
          </button>
        </div>
        <textarea
          v-model="u.current.input"
          :disabled="!!u.picking"
          rows="2"
          maxlength="800"
          placeholder="输入问题，或让助手定位到天枢页面…"
          @keydown.esc.stop="commandOpen=false; if (u.current.input === '/') u.current.input=''"
          @keydown.enter.exact="enter"
        ></textarea>
        <div class="spread">
          <div class="row pickers" :inert="!!u.picking">
            <select v-model="u.current.mode" aria-label="工作模式">
              <option v-for="mode in ['Ask', 'Plan', 'Agent', 'Debug']" :key="mode">{{ mode }}</option>
            </select>
            <ModelControls :models="u.models" :model-key="u.modelKey" :effort="u.effort"
              :disabled="!!u.busy || !!u.picking" @model="u.modelKey = $event" @effort="u.effort = $event" />
          </div>
          <button v-if="u.busy" title="停止任务" class="send" @click="u.stop"><span class="stop"></span></button>
          <button
            v-else
            class="send"
            title="发送"
            :disabled="!u.current.input.trim() || !!u.picking"
            @click="u.send()"
          >
            <AppIcon name="Promotion" aria-hidden="true" />发送
          </button>
        </div>
      </div>

    </div>
    <dialog v-if="filesVisible" ref="filesDialog" class="preview-files" :class="{ 'with-pdf':pdf }"
      @close="filesVisible = false; pdf = null">
      <header class="spread">
        <strong>Office / PDF</strong><button aria-label="关闭文件" @click="filesDialog.close()"><AppIcon name="Close"/></button>
      </header>
      <PdfPreview v-if="pdf" :name="pdf.name" :file="pdf" />
      <section v-else>
        <h3>预览本地 PDF</h3>
        <p>文件在本机查看，可翻页、缩放和下载。</p>
        <input type="file" accept=".pdf" aria-label="选择 PDF" @change="pickPdf" />
        <h3>在天枢控制台编辑 Office 文档</h3>
        <p>登录后在 AI 工作台选择「Office」，即可新建、生成和编辑 Excel、Word、PPT，或从个人 SFTP 打开文件。本离线原型不连接账户和文档网关。</p>
      </section>
    </dialog>
  </aside>
</template>
<script setup>
import { computed, inject, ref, nextTick, watch, onMounted, defineAsyncComponent } from 'vue'
import RichReply from '@/assistant/RichReply.vue'
import ModelControls from '@/assistant/ModelControls.vue'
import ScenarioBrowser from '@/assistant/ScenarioBrowser.vue'
import ImpactChart from './ImpactChart.vue'
const u = inject('demo')
const PdfPreview = defineAsyncComponent(() => import('@/assistant/PdfPreview.vue'))
const filesDialog = ref()
const filesVisible = ref(false)
const pdf = ref()
async function showFiles() {
  filesVisible.value = true
  await nextTick()
  filesDialog.value.showModal()
}
function pickPdf(event) {
  const file = event.target.files[0]
  if (!file) return
  if (!/\.pdf$/i.test(file.name) || file.size > 10485760) return u.notify('请选择 10 MiB 以内的 PDF')
  pdf.value = file
}
const commandOpen = ref(false)
const actions = { '/rule':'designer', '/condition':'condition', '/model':'model', '/test':'test', '/log':'log', '/variable':'variable', '/lifecycle':'lifecycle' }
const menu = computed(()=> Object.entries(actions).filter(([key])=>commandOpen.value || (u.current.input.startsWith('/') && key.startsWith(u.current.input))))
const showCommands=computed(()=>menu.value.length && !u.picking)
function runCommand(name,action){
  commandOpen.value=false
  if (u.current.input.startsWith('/'))u.current.input=''
  u.openEngine(action)
}
watch(()=>u.current.id,()=>{commandOpen.value=false})
const scroller = ref()
const full = computed(() => u.page === '/ai')
const paths = {
  DecisionFlow: '/designer/flow', ModelDetail: '/model', ExecutionLog: '/log',
  RuleDetail: '/rule', VariableList: '/variable',
}
function ask(question) {
  u.current.input = question
  document.querySelector('.inputBox textarea')?.focus({ preventScroll: true })
}
const quick = computed(() =>
  u.current.mode === 'Debug' ? ['排查保存失败', '查看执行日志'] : ['解释节点', '规则测试', '定位阈值', '查看模型'],
)
function quickSend(q) {
  if (q === '定位阈值') u.openEngine('condition')
  else if (q === '查看模型') u.openEngine('model')
  else if (q === '规则测试') u.openEngine('test')
  else u.send(q)
}
function enter(e) {
  if (!e.isComposing) {
    e.preventDefault()
    u.send()
  }
}
onMounted(() => {
  if (scroller.value && (u.current.messages.length > 1 || window.innerHeight < 740))
    scroller.value.scrollTop = scroller.value.scrollHeight
})
watch(
  () => [u.current.id, u.current.messages.length, u.busy?.message.progress],
  async () => {
    await nextTick()
    if (scroller.value) scroller.value.scrollTop =
      u.current.example === 'rendering' && u.current.messages.length === 1 ? 0 : scroller.value.scrollHeight
  },
)
</script>
