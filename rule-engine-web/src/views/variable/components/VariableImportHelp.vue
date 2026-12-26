<template>
  <div class="variable-import-help">
    <span>导入草稿经审批后生效。</span>
    <help-popover label="格式说明与示例" :width="460" v-slot="{ close }">
      <div class="import-example">
        <strong>{{ help.title }}</strong>
        <p>{{ help.description }}</p>
        <pre>{{ help.sample }}</pre>
        <p class="import-update-note">同一作用范围内，编码相同的资源按更新处理。导入数据对象时，系统会保留本次未提供的旧字段。</p>
        <div class="import-example-actions">
          <span v-if="disabled">仅供查看，不覆盖当前输入。</span>
          <el-button size="small" :disabled="disabled" @click="useExample(close)">填入示例</el-button>
        </div>
      </div>
    </help-popover>
  </div>
</template>

<script>
import HelpPopover from '@/components/common/HelpPopover.vue'

const IMPORT_HELP = {
  'json-variable': {
    title: 'JSON 输入变量',
    description: '每个顶层键生成一个输入变量，值用于推断类型并保存为固定示例。同编码的已有输入变量可更新，其他来源的变量会报告冲突。',
    sample: '{\n  "Applicant_ID": "A001",\n  "amount": 100.50,\n  "active": false\n}',
  },
  'java-entity': {
    title: 'Java 实体类',
    description: '粘贴实体类源码或上传 UTF-8 的 .java 文件。解析带访问修饰符的实例字段，保留类名、字段名及注释。支持基本类型、数组、List 和 Map；自定义类型需先导入并审批其数据对象。不会编译或执行 Java，record、继承字段及复杂泛型需改为明确的字段声明。',
    sample: 'public class RiskRequest {\n  private String User_ID;\n  private int age;\n  private String[] tags;\n}',
  },
  'json-object': {
    title: 'JSON 对象',
    description: '填写对象编码，并提供实际 JSON 对象样本。新对象将样本保存为整体示例。嵌套对象和对象数组保留层级；数组从首个非 null 元素推断结构，请使用字段完整的同类型样本。空数组不猜测元素类型，导入后可编辑；null 标量暂按字符串识别。',
    sample: '{\n  "User_ID": "U001",\n  "profile": { "age": 30 },\n  "apps": [{ "app_code": "A", "enabled": true }]\n}',
  },
  'ddl-table': {
    title: 'DDL 建表语句',
    description: '支持 MySQL 风格 CREATE TABLE，可粘贴多张表、一行多列或跨行列定义。表名和列名原样保留，COMMENT 用作名称，索引不生成字段。这里只解析结构，不连接数据库、不执行 DDL。',
    sample: "CREATE TABLE Risk_Request (\n  User_ID varchar(64) COMMENT '用户编号',\n  amount decimal(12,2) COMMENT '申请金额',\n  PRIMARY KEY (User_ID)\n);",
  },
  'java-const': {
    title: 'Java 常量类',
    description: '解析 static final 常量，支持字符串、布尔、十进制数值，以及字面量数组、List.of、Arrays.asList 和 Map.of。常量编码保持原样；不执行方法、变量计算或字符串拼接，请改用确定的字面量值。',
    sample: 'public class RiskLimits {\n  public static final int MAX_AGE = 65;\n  public static final String CHANNEL = "web";\n  public static final String[] CODES = {"A", "B"};\n}',
  },
  'json-const': {
    title: 'JSON 常量',
    description: 'JSON 顶层每个键生成一个常量。支持字符串、布尔、数值、数组（LIST）和对象（MAP）；嵌套内容作为完整常量值保留，不拆成子常量。允许空字符串，顶层 null 值会被拒绝。',
    sample: '{\n  "MAX_AGE": 65,\n  "ENABLED": true,\n  "CODES": ["A", "B"],\n  "LIMITS": { "max": 1000 }\n}',
  },
}

export default {
  name: 'VariableImportHelp',
  components: { HelpPopover },
  props: {
    mode: { type: String, required: true },
    disabled: { type: Boolean, default: false },
  },
  emits: ['use-example'],
  computed: {
    help() { return IMPORT_HELP[this.mode] },
  },
  methods: {
    useExample(close) {
      if (this.disabled) return
      this.$emit('use-example', this.help.sample)
      close()
    },
  },
}
</script>

<style scoped>
.variable-import-help,
.import-example-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--tianshu-text-secondary);
}
.variable-import-help {
  justify-content: space-between;
  margin-bottom: 12px;
}
.import-example {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 10px;
}
.import-example strong {
  color: var(--tianshu-text-primary);
  font-size: 14px;
  font-weight: 600;
}
.import-example p { margin: 0; }
.import-example pre {
  margin: 0;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--tianshu-bg-soft);
  color: var(--tianshu-text-primary);
  font: 12px/1.6 Menlo, Monaco, Consolas, monospace;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.import-update-note {
  font-size: 12px;
}
.import-example-actions { justify-content: flex-end; }
.import-example-actions span { margin-inline-end: auto; }
</style>
