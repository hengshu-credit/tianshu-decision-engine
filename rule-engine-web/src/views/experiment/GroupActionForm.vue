<template>
  <div class="group-action-form">
    <el-row :gutter="8">
      <el-col v-if="showType" :span="8">
        <div class="field-label">组类型</div>
        <el-select v-model="row.groupType" size="small" style="width: 100%">
          <el-option label="冠军组" value="CHAMPION" />
          <el-option label="挑战组" value="CHALLENGER" />
        </el-select>
      </el-col>
      <el-col :span="showType ? 8 : 12">
        <div class="field-label">组编码</div>
        <el-form-item :error="reservedCodeError(row.groupCode)"><el-input v-model="row.groupCode" size="small" /></el-form-item>
      </el-col>
      <el-col :span="showType ? 8 : 12">
        <div class="field-label">组名称</div>
        <el-input v-model="row.groupName" size="small" />
      </el-col>
    </el-row>
    <el-row :gutter="8" class="action-row">
      <el-col :span="showRatio ? 14 : 24">
        <div class="field-label">执行规则</div>
        <span v-if="ruleCatalogState === 'loading'" role="status">正在读取执行规则…</span>
        <span v-else-if="ruleCatalogState === 'error'" role="alert">
          执行规则目录读取失败 <el-button link size="small" @click="$emit('reload-rules')">重试</el-button>
        </span>
        <rule-execution-selector v-else
          :rule-id="row.ruleId"
          :rules="groupRules"
          @select="onRuleSelect"
        />
        <div v-if="ruleCatalogState === 'ready' && boundRule?.disabled" role="status">
          规则未发布或已停用，发布并启用后可执行。
          <el-button link size="small" @click="$emit('reload-rules')">刷新</el-button>
        </div>
        <div v-if="ruleCatalogState === 'ready' && row.ruleId == null && row.ruleCode" role="alert">
          原配置缺少规则 ID，请重新选择执行规则（{{ row.ruleCode }}）。
        </div>
      </el-col>
      <el-col v-if="showRatio" :span="10">
        <div class="field-label">比例%</div>
        <el-input-number
          v-model="row.trafficRatio"
          :min="0"
          :max="100"
          :precision="2"
          size="small"
          style="width: 100%"
        />
      </el-col>
    </el-row>
    <rule-call-version-select v-if="ruleCatalogState === 'ready' && boundRule && !boundRule.disabled"
      :rule-id="row.ruleId" :version-mode="row.versionMode || 'LATEST'" :version-binding-id="row.versionBindingId"
      @change="onVersionSelect" @fields="$emit('version-fields', $event)" />
    <div class="action-footer">
      <el-switch
        v-if="showInvoke"
        v-model="row.invokeExternalSource"
        :active-value="1"
        :inactive-value="0"
        active-text="调用API外数"
        inactive-text="不调用API外数"
      />
      <el-button
        link
        size="small"
        class="btn-delete"
        @click="$emit('remove')"
        >删除</el-button
      >
    </div>
  </div>
</template>

<script>
import { reservedCodeError } from '@/utils/reservedContentCode'
import RuleExecutionSelector from '@/components/common/RuleExecutionSelector.vue'
import RuleCallVersionSelect from '@/components/flow/RuleCallVersionSelect.vue'

export default {
  name: 'GroupActionForm',
  components: { RuleExecutionSelector, RuleCallVersionSelect },
  props: {
    row: { type: Object, required: true },
    rulesForProject: { type: Array, default: () => [] },
    ruleCatalogState: { type: String, default: 'ready' },
    showType: { type: Boolean, default: false },
    showRatio: { type: Boolean, default: false },
    showInvoke: { type: Boolean, default: false },
  },
  computed: {
    boundRule() { return this.rulesForProject.find(rule => String(rule.id) === String(this.row.ruleId)) },
    groupRules() { return this.rulesForProject.filter(rule => !rule.disabled || rule === this.boundRule) },
  },
  methods: {
    reservedCodeError,
    onRuleSelect(rule) {
      if (String(this.row.ruleId) !== String(rule?.id)) { this.row['versionMode'] = 'LATEST'; this.row['versionBindingId'] = null }
      this.row['ruleId'] = rule ? rule.id : null
      this.row['ruleCode'] = rule ? rule.ruleCode : ''
    },
    onVersionSelect(selection) { Object.assign(this.row, selection) },
  },
  emits: ['remove', 'version-fields', 'reload-rules'],
}
</script>

<style lang="scss" scoped>
.group-action-form {
  .field-label {
    color: var(--tianshu-text-primary);
    font-weight: 700;
    font-size: 12px;
    margin-bottom: 6px;
  }

  .action-row {
    margin-top: 8px;
  }

  .action-footer {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 8px;
    margin-top: 10px;
  }

  .btn-delete {
    color: var(--tianshu-danger-text);
    margin-left: auto;
  }
}
</style>
