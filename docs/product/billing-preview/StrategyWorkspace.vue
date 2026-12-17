<template>
  <section class="uiue-list-page strategy-page" aria-label="调用策略编辑">
    <div class="strategy-header">
      <div class="line">
        <el-button class="uiue-detail-back" aria-label="返回列表" @click="$emit('close')"
          ><AppIcon name="ArrowLeft"
        /></el-button>
        <strong>{{ title }}</strong>
        <el-tag effect="plain">{{ current ? '当前 V' + current.version : '新建策略' }}</el-tag>
      </div>
      <div class="line strategy-actions">
        <el-button @click="$emit('close')">取消</el-button>
        <el-button @click="$emit('save', true)">保存草稿</el-button>
        <el-button type="primary" @click="$emit('save', false)">提交审批</el-button>
      </div>
    </div>
    <div class="strategy-columns">
      <aside class="strategy-target">
        <h3>适用范围</h3>
        <el-form label-position="top">
          <el-form-item label="作用范围">
            <el-select
              v-model="pick.scope"
              aria-label="作用范围"
              :disabled="pick.locked"
              @change="$emit('select')"
            >
              <el-option
                v-for="(name, i) in scopes"
                :key="i"
                :label="name"
                :value="i"
                :disabled="!!bound?.projectId && i === 2"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="pick.scope !== 2" label="所属项目">
            <el-select
              v-model="pick.projectId"
              aria-label="所属项目"
              :disabled="pick.locked || !!bound?.projectId"
              @change="selectProject"
            >
              <el-option
                v-for="project in projects"
                :key="project.id"
                :label="fullName(project)"
                :value="project.id"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="pick.scope < 3" label="鉴权账户">
            <el-select
              v-model="pick.authId"
              aria-label="选择鉴权账户"
              filterable
              :disabled="pick.locked"
              @change="$emit('select')"
            >
              <el-option
                v-for="account in state.accounts"
                :key="account.id"
                :label="fullName(account)"
                :value="account.id"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="[0, 3].includes(pick.scope)" label="规则接口">
            <el-select
              v-model="pick.apiId"
              aria-label="规则接口"
              :disabled="pick.locked"
              @change="$emit('select')"
            >
              <el-option v-for="api in endpoints" :key="api.id" :label="fullName(api)" :value="api.id" />
            </el-select>
          </el-form-item>
        </el-form>
        <div class="impact">
          <b>{{ current ? '已载入现有策略' : '当前范围尚未配置策略' }}</b>
          <span v-if="current">{{ fullName(current) }}</span>
          <span>{{ pick.scope >= 3 ? '本范围内所有账户共享限额。' : '仅对所选鉴权账户生效。' }}{{ impact }}</span>
          <small v-if="!pick.locked">切换范围可分别填写，送审时只提交当前范围。</small>
        </div>
      </aside>
      <div class="strategy-body">
        <div class="line between">
          <h3>计价与限额</h3>
          <el-switch v-model="rule.enabled" active-text="允许调用" inactive-text="停用" />
        </div>
        <RuleEditor v-model="rule" :state="state" :binding="!!bound" />
        <el-form label-position="top" class="change-form">
          <el-form-item label="变更说明"
            ><el-input v-model="comment" maxlength="300" placeholder="可选，说明本次调整的原因"
          /></el-form-item>
        </el-form>
      </div>
    </div>
  </section>
</template>
<script setup>
import { computed } from 'vue'
import { scopes, projects, apis, fullName, byId, ruleKey } from './model.mjs'
import RuleEditor from './RuleEditor.vue'
const props = defineProps({ state: Object, impact: String, title: String })
const rule = defineModel({ type: Object, required: true })
const pick = defineModel('pick', { type: Object, required: true })
const comment = defineModel('comment', { type: String, default: '' })
const emit = defineEmits(['select', 'close', 'save'])
const bound = computed(() => byId(props.state.plans, pick.value.planId))
const current = computed(() => props.state.rules.find((r) => ruleKey(r) === ruleKey(rule.value)))
const endpoints = computed(() => apis.filter((a) => a.projectId === pick.value.projectId))
function selectProject() {
  pick.value.apiId = endpoints.value[0].id
  emit('select')
}
</script>
<style scoped>
.strategy-page {
  height: 100%;
  overflow: auto;
  container: strategy-page / inline-size;
  padding-top: 0;
}
.strategy-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 16px 0;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-bg-surface);
  position: sticky;
  top: 0;
  z-index: 4;
}
.strategy-header strong {
  font-size: 17px;
}
.strategy-actions {
  margin-left: auto;
  gap: 8px;
}
.strategy-actions .el-button {
  margin: 0;
}
.strategy-columns {
  display: grid;
  grid-template-columns: minmax(248px, 26%) minmax(0, 1fr);
  gap: 32px;
  align-items: start;
  max-width: 1350px;
  margin: 0 auto;
  padding: 24px 0;
}
.strategy-target {
  min-width: 0;
  padding: 18px;
  background: var(--tianshu-bg-soft);
  border-radius: 6px;
  position: sticky;
  top: 86px;
}
.strategy-body {
  container: strategy-body / inline-size;
  min-width: 0;
}
.strategy-body > .line {
  margin-bottom: 16px;
}
h3 {
  font-size: 15px;
  margin: 0;
}
.strategy-target h3 {
  margin-bottom: 16px;
}
.impact {
  display: grid;
  gap: 6px;
  overflow-wrap: anywhere;
  line-height: 1.7;
  font-size: 13px;
  color: var(--tianshu-text-secondary);
  border-top: 1px solid var(--tianshu-border-subtle);
  padding-top: 14px;
}
.impact b {
  color: var(--tianshu-primary-text);
}
.change-form {
  margin-top: 18px;
}
.strategy-page :deep(.el-input-number),
.strategy-page :deep(.el-date-editor) {
  width: 100%;
  min-width: 0;
  max-width: 100%;
}
.strategy-page :deep(.el-form-item),
.strategy-page :deep(.el-form-item__content) {
  min-width: 0;
}
@container strategy-body (max-width:600px) {
  .strategy-body :deep(.grid-form) {
    grid-template-columns: minmax(0, 1fr);
  }
}
@container strategy-page (max-width:810px) {
  .strategy-columns {
    grid-template-columns: minmax(0, 1fr);
    gap: 20px;
    padding-top: 14px;
  }
  .strategy-target {
    position: static;
    padding: 14px;
  }
  .strategy-target .el-form {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(220px, 100%), 1fr));
    gap: 0 14px;
  }
  .strategy-header {
    padding: 12px 0;
  }
}
@container strategy-page (max-width:440px) {
  .strategy-actions {
    gap: 5px;
  }
  .strategy-actions .el-button {
    padding-inline: 7px;
  }
}
</style>
