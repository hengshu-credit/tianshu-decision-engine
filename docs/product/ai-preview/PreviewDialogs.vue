<template>
  <dialog ref="box" :class="{ 'config-dialog': u.dialog === '配置助手' }" @cancel.prevent="close">
    <header class="spread">
      <h2>{{ u.dialog }}</h2>
      <button title="关闭弹窗" @click="close"><AppIcon name="Close" /></button>
    </header>
    <section>
      <template v-if="u.dialog === '变更明细'">
        <p>固定样例 · {{ u.report.base }} → {{ u.report.goal }} 分 · {{ u.report.changed.length }} 笔</p>
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>申请编号</th>
                <th>评分</th>
                <th>调整前</th>
                <th>调整后</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in u.report.changed" :key="row.id">
                <td>{{ row.id }}</td>
                <td>{{ row.score }}</td>
                <td>{{ row.outcomes[u.report.base] }}</td>
                <td>{{ row.outcomes[u.report.goal] }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="u.dialog === '历史会话'">
        <input type="search" v-model="query" placeholder="搜索会话标题、问题或回答" />
        <div class="sessions">
          <button
            v-for="s in u.sessions.filter((s) => [s.title,...s.messages.flatMap(m=>[m.text,m.answer])].some(v=>v?.toLowerCase().includes(query.trim().toLowerCase())))"
            :key="s.id"
            :class="{ chosen: u.sid === s.id }"
            @click="u.switchTo(s)"
          >
            <AppIcon name="ChatDotSquare" />{{ s.title }}
          </button>
        </div>
      </template>
      <AssistantSettings ref="settingsPanel" v-if="u.dialog === '配置助手'" />
      <template v-if="u.dialog === '策略评审表'">
        <h3>首贷准入策略 · {{ u.report.goal }} 分方案</h3>
        <ImpactChart :stats="u.report" />
        <table>
          <thead>
            <tr>
              <th>指标</th>
              <th>调整前</th>
              <th>调整后</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(key, i) in ['通过', '拒绝', '人工复核']" :key="key">
              <td>{{ key }}</td>
              <td>{{ u.report.before[i] }}</td>
              <td>{{ u.report.after[i] }}</td>
            </tr>
          </tbody>
        </table>
        <label>评审意见<textarea v-model="u.notes" rows="3" maxlength="300"></textarea></label>
        <small>导出含策略评审和 {{ u.report.changed.length }} 笔变更明细两张工作表。</small>
      </template>
      <p v-if="u.dialog === '还原演示'">将刷新离线原型并清除本次对话和临时编辑，确认继续吗？</p>
    </section>

    <footer v-if="!settingsPanel?.editing">
      <button class="btn" @click="close">{{ u.dialog === '配置助手' ? '完成' : '关闭' }}</button>
      <button v-if="u.dialog === '策略评审表'" class="btn primary" @click="u.download">导出 Excel</button>
      <button v-if="u.dialog === '变更明细'" class="btn primary" @click="u.review">生成评审表</button>
      <button v-if="u.dialog === '还原演示'" class="btn primary" @click="reset">确认还原</button>
    </footer>
  </dialog>
</template>
<script setup>
import { inject, onMounted, ref, watch } from 'vue'
import AssistantSettings from './AssistantSettings.vue'
import ImpactChart from './ImpactChart.vue'
const u = inject('demo')
const box = ref(),
  query = ref('')
const settingsPanel = ref(null)
onMounted(() => box.value.showModal())
watch(
  () => u.dialog,
  () => {
    box.value.querySelector('section').scrollTop = 0
  },
)
function close() {
  u.dialog = ''
}
function reset() {
  window.location.reload()
}
</script>
