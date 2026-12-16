<template>
  <el-dialog v-model="visible" title="模型引用影响确认" width="680px">
    <div :aria-busy="loading" class="impact-body">
      <div v-if="loading" role="status">正在检查规则引用和已保存的模型副本…</div>
      <div v-else-if="error" role="alert">
        {{ error }}
        <el-button link type="primary" @click="loadImpact">重新分析</el-button>
      </div>
      <template v-else-if="summary">
        <section class="impact-summary">
          <h3>{{ operation }} · {{ summary.modelName }}</h3>
          <p v-if="summary.modelCode && summary.modelCode !== summary.modelName">{{ summary.modelCode }}</p>
          <p v-if="action === 'REPLACE'">新文件校验通过后会保存为草稿，审批通过后才会生效。</p>
          <p v-else-if="action === 'DELETE'">未发布的模型草稿会直接删除。已生效的模型会先生成删除审批草稿。</p>
          <p v-else>停用前，请先确认依赖此模型的规则已有替代方案。</p>
        </section>

        <section>
          <h4 v-if="summary.rules.length">{{ summary.rules.length }} 条规则的 {{ summary.revisionCount }} 个修订引用了此模型</h4>
          <h4 v-else>本次检查未发现引用此模型的规则修订</h4>
          <p v-if="summary.rules.length || summary.related.length">{{ reviewHint }}</p>
          <ul v-if="summary.rules.length" class="impact-list">
            <li v-for="rule in summary.rules" :key="rule.id">
              <route-button link type="primary" :to="'/rule/' + rule.id">{{ rule.name }}</route-button>
              <div class="revision-list">
                <span v-for="revision in rule.revisions" :key="revision.id">
                  修订 v{{ revision.number }} · {{ revision.state }}<template v-if="revision.count"> · {{ revision.count }} 处引用</template>
                </span>
              </div>
            </li>
          </ul>
          <details v-if="summary.related.length" class="related">
            <summary>另有 {{ summary.related.length }} 项下游关联</summary>
            <ul class="impact-list">
              <li v-for="node in summary.related" :key="node.id">{{ node.type }} · {{ node.name }}</li>
            </ul>
          </details>
        </section>

        <section>
          <h4 v-if="summary.artifactCount">{{ summary.artifactCount }} 份决策制品已保存模型副本</h4>
          <h4 v-else>本次检查未发现已保存的模型副本</h4>
          <template v-if="summary.artifactCount">
            <p>规则发布时，系统已将当时的模型一起保存。以下制品仍使用原版本，本次操作不会改写它们。</p>
            <ul class="impact-list">
              <li v-for="group in summary.versions" :key="group.version">
                <strong>{{ group.version }}</strong><span>制品 {{ group.ids }}</span>
              </li>
            </ul>
          </template>
        </section>

        <details class="technical" @toggle="showTechnical = $event.target.open">
          <summary>技术详情</summary>
          <div v-if="showTechnical">
            <p>系统用报告校验值（SHA-256）检查引用关系是否发生变化，无需手动比对。</p>
            <code>{{ analysis.impactDigest }}</code>
            <pre>{{ JSON.stringify(summary.report, null, 2) }}</pre>
          </div>
        </details>
      </template>
    </div>
    <template #footer>
      <div class="impact-footer">
        <el-checkbox v-if="summary" v-model="confirmed">我已核对引用关系，了解本次操作的影响</el-checkbox>
        <div class="uiue-action-group">
          <el-button @click="visible = false">取消</el-button>
          <el-button data-testid="confirm-impact" :type="action === 'DELETE' ? 'danger' : 'primary'"
            :disabled="!canConfirm" @click="confirm">{{ confirmLabel }}</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script>
import { analyzeModelImpact } from '@/api/model'
import { modelImpactSummary } from './modelImpact'

export default {
  name: 'ModelImpactDialog',
  props: {
    modelValue: { type: Boolean, default: false },
    modelId: { type: [String, Number], required: true },
    action: { type: String, required: true },
    fromSftp: Boolean,
  },
  emits: ['update:modelValue', 'confirmed'],
  data() {
    return { loading: false, error: '', analysis: null, summary: null, confirmed: false, showTechnical: false, requestId: 0 }
  },
  computed: {
    visible: {
      get() { return this.modelValue },
      set(value) { this.$emit('update:modelValue', value) },
    },
    target() { return this.modelValue ? [this.modelId, this.action, this.fromSftp] : null },
    operation() { return { REPLACE: '替换模型文件', DELETE: '删除模型', OFFLINE: '停用模型' }[this.action] },
    confirmLabel() {
      if (this.action === 'REPLACE') return this.fromSftp ? '填写 SFTP 路径' : '选择新文件'
      return this.action === 'DELETE' ? '继续删除' : '继续停用'
    },
    reviewHint() {
      return this.action === 'REPLACE'
        ? '请核对新旧模型的输入和输出字段，并在发布前复测相关规则。'
        : '请先核对下游配置。仍有依赖时，系统可能阻止本次操作。'
    },
    canConfirm() { return this.modelValue && !this.loading && !!this.summary && this.confirmed },
  },
  watch: {
    target: { immediate: true, handler: 'loadImpact' },
  },
  beforeUnmount() { this.requestId++ },
  methods: {
    async loadImpact() {
      const requestId = ++this.requestId
      this.analysis = null
      this.summary = null
      this.confirmed = false
      this.showTechnical = false
      this.error = ''
      this.loading = this.modelValue
      if (!this.modelValue) return
      try {
        const { data } = await analyzeModelImpact(this.modelId, this.action)
        if (requestId !== this.requestId) return
        this.summary = modelImpactSummary(data, this.modelId, this.action)
        this.analysis = data
      } catch (error) {
        if (requestId === this.requestId) this.error = error.message || '引用分析失败，请重试。'
      } finally {
        if (requestId === this.requestId) this.loading = false
      }
    },
    confirm() {
      if (!this.canConfirm) return
      this.confirmed = false
      this.$emit('confirmed', { action: this.action, impactToken: this.analysis.analysisToken, analysis: this.analysis })
    },
  },
}
</script>

<style scoped>
.impact-body { display: grid; grid-template-columns: minmax(0, 1fr); gap: 18px; color: var(--tianshu-text-secondary); line-height: 1.6; overflow-wrap: anywhere; }
.impact-body h3, .impact-body h4 { margin: 0; color: var(--tianshu-text-primary); font-size: 14px; font-weight: 600; }
.impact-summary { padding: 12px 14px; border-radius: 8px; background: var(--tianshu-bg-soft); }
.impact-summary h3 { font-size: 16px; }
.impact-body p { margin: 4px 0 0; }
.impact-list { max-height: 180px; padding: 0; margin: 8px 0 0; list-style: none; overflow-y: auto; }
.impact-list li { display: flex; align-items: baseline; justify-content: space-between; flex-wrap: wrap; gap: 4px 16px; padding: 6px 0; }
.impact-list li + li { border-top: 1px solid var(--tianshu-border-subtle); }
.impact-list .el-button { max-width: 100%; height: auto; white-space: normal; text-align: left; line-height: inherit; }
.impact-list strong { color: var(--tianshu-text-primary); }
.revision-list { display: grid; gap: 4px; }
.related { margin-top: 8px; }
summary { cursor: pointer; color: var(--tianshu-primary-text); }
.technical { border-top: 1px solid var(--tianshu-border-subtle); padding-top: 12px; }
.technical code { font-size: 12px; user-select: text; }
.technical pre { max-height: 200px; margin: 8px 0 0; padding: 12px; overflow: auto; white-space: pre-wrap; border-radius: 6px; background: var(--tianshu-bg-muted); font-size: 12px; user-select: text; }
.impact-footer { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
.impact-footer .el-checkbox { min-width: 0; height: auto; white-space: normal; text-align: left; }
.impact-footer :deep(.el-checkbox__label) { line-height: 1.6; }
.impact-footer .uiue-action-group { margin-left: auto; }
</style>
