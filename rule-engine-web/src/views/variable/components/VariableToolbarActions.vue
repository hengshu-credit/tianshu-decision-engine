<template>
  <div class="uiue-btn-bar variable-toolbar-actions">
    <div class="btn-right">
      <table-column-settings
        v-if="columnSettingsColumns.length"
        :model-value="columnSettingsModelValue"
        :columns="columnSettingsColumns"
        :storage-key="columnSettingsStorageKey"
        @update:model-value="$emit('update:columnSettingsModelValue', $event)"
      />
      <governance-workspace-toolbar />
      <el-dropdown
        v-if="showBatchActions"
        v-permission="{ anyOf: ['variable:upload','object:upload','constant:upload'] }"
        trigger="click"
        @command="$emit('import', $event)"
      >
        <el-button size="small" type="primary" :icon="ElIconUpload2"
          >批量导入
          <el-icon class="el-icon--right"><el-icon-arrow-down /></el-icon
        ></el-button>
        <template v-slot:dropdown>
          <el-dropdown-menu>
            <el-dropdown-item v-if="hasPermission('variable:upload')" command="json-variable" :icon="ElIconTickets">导入 JSON 输入变量</el-dropdown-item>
            <el-dropdown-item v-if="hasPermission('object:upload')" :divided="hasPermission('variable:upload')" command="java-entity" :icon="ElIconDocument"
              >导入 Java 实体类</el-dropdown-item
            >
            <el-dropdown-item v-if="hasPermission('object:upload')" command="json-object" :icon="ElIconTickets"
              >导入 JSON 对象</el-dropdown-item
            >
            <el-dropdown-item v-if="hasPermission('object:upload')" command="ddl-table" :icon="ElIconSGrid"
              >导入 DDL 建表语句</el-dropdown-item
            >
            <el-dropdown-item v-if="hasPermission('constant:upload')" command="java-const" :icon="ElIconCoin" :divided="hasPermission('variable:upload') || hasPermission('object:upload')"
              >导入 Java 常量类</el-dropdown-item
            >
            <el-dropdown-item v-if="hasPermission('constant:upload')" command="json-const" :icon="ElIconPriceTag"
              >导入 JSON 常量</el-dropdown-item
            >
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button
        v-permission="createPermission"
        size="small"
        :icon="ElIconPlus"
        @click="$emit('create')"
        >{{ primaryCreateLabel }}</el-button
      >
    </div>
  </div>
</template>

<script>
import { markRaw } from 'vue'
import { hasPermission } from '@/security/permissionState'
import {
  ArrowDown as ElIconArrowDown,
  Coin as ElIconCoin,
  Document as ElIconDocument,
  Grid as ElIconSGrid,
  Plus as ElIconPlus,
  PriceTag as ElIconPriceTag,
  Tickets as ElIconTickets,
  Upload as ElIconUpload2,
} from '@element-plus/icons-vue'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'

export default {
  name: 'VariableToolbarActions',
  components: { GovernanceWorkspaceToolbar, ElIconArrowDown, TableColumnSettings },
  props: {
    createPermission: { type: String, default: 'variable:create' },
    primaryCreateLabel: {
      type: String,
      required: true,
    },
    showBatchActions: {
      type: Boolean,
      default: true,
    },
    columnSettingsColumns: {
      type: Array,
      default: () => [],
    },
    columnSettingsModelValue: {
      type: Array,
      default: () => [],
    },
    columnSettingsStorageKey: {
      type: String,
      default: 'tianshu:table-columns:variable-list',
    },
  },
  emits: ['import', 'create', 'update:columnSettingsModelValue'],
  methods: { hasPermission },
  data() {
    return {
      ElIconUpload2: markRaw(ElIconUpload2),
      ElIconDocument: markRaw(ElIconDocument),
      ElIconTickets: markRaw(ElIconTickets),
      ElIconSGrid: markRaw(ElIconSGrid),
      ElIconCoin: markRaw(ElIconCoin),
      ElIconPriceTag: markRaw(ElIconPriceTag),
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
}
</script>

<style scoped>
.variable-toolbar-actions {
  flex: 0 0 auto;
  margin: 0 0 0 auto;
}

</style>
