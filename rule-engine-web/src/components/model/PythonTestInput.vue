<template>
  <section class="python-inputs" aria-label="Python 模型测试参数">
    <div v-for="(schema,name) in properties" :key="name" class="python-input">
      <strong>{{ schema.title || name }}</strong><small>{{ name }} · {{ schemaTypes(schema).join(' | ') }}</small>
      <el-select :model-value="rows[name]?.kind" :aria-label="name + ' 传值方式'" @update:model-value="choose(name, $event)">
        <el-option label="不传" value="omit" :disabled="required.includes(name)" />
        <el-option v-for="type in options(schema)" :key="type" :label="labels[type] || type" :value="type" />
      </el-select>
      <code-input v-if="['object','array','any'].includes(rows[name]?.kind)" :model-value="rows[name].text"
        :label="name + ' 测试值'" :height="128" @update:model-value="change(name, $event)" />
      <el-input v-else-if="rows[name] && !['omit','null'].includes(rows[name].kind)" :model-value="rows[name].text"
        :aria-label="name + ' 测试值'" @update:model-value="change(name, $event)" />
    </div>
    <el-empty v-if="!Object.keys(properties).length" description="可切换到 JSON 编辑填写完整请求" :image-size="48" />
    <span v-if="error" role="alert">{{ error }}</span>
  </section>
</template>

<script>
import CodeInput from '@/components/common/CodeInput.vue'
import { isExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { schemaTypes } from '@/utils/pythonModel'

export default {
  name: 'PythonTestInput',
  components: { CodeInput },
  props: { schema: { type: Object, default: () => ({}) }, value: { type: String, default: '{}' } },
  emits: ['update:value', 'invalid'],
  data() { return { rows: Object.create(null), base: Object.create(null), error: '', emitted: null,
    labels: { string: '字符串', integer: '整数', number: '数值', boolean: '布尔值', object: 'JSON 对象', array: 'JSON 数组', any: '任意 JSON 值', null: '显式 null' } } },
  computed: { properties() { return this.schema.properties || {} }, required() { return this.schema.required || [] } },
  watch: { value: { immediate: true, handler(value) { if (value !== this.emitted) this.load(value) } }, schema() { this.load(this.value) } },
  methods: {
    schemaTypes,
    options(schema) { return schemaTypes(schema) },
    load(value) {
      try {
        this.base = parseExactJson(value || '{}')
        this.rows = Object.create(null)
        for (const [name,schema] of Object.entries(this.properties)) {
          const value = this.base[name]
          const types = this.options(schema)
          const kind = value === undefined ? 'omit' : value === null ? 'null' : isExactNumber(value)
            ? (types.includes('integer') && /^-?\d+$/.test(String(value)) ? 'integer' : 'number') : Array.isArray(value) ? 'array' : typeof value
          this.rows[name] = { kind, text: value === undefined || value === null ? '' : typeof value === 'string' ? value : stringifyExactJson(value) }
        }
        this.error = ''; this.$emit('invalid', '')
      } catch (cause) { this.error = cause.message; this.$emit('invalid', this.error) }
    },
    choose(name, kind) {
      this.rows[name] = { kind, text: ({ boolean: 'false', object: '{}', array: '[]' })[kind] || '' }
      this.send()
    },
    change(name, value) { this.rows[name].text = value; this.send() },
    send() {
      const data = Object.assign(Object.create(null), this.base)
      try {
        for (const [name, row] of Object.entries(this.rows)) {
          if (row.kind === 'omit') { delete data[name]; continue }
          if (row.kind === 'null') data[name] = null
          else if (row.kind === 'string') data[name] = row.text
          else {
            let value
            try { value = parseExactJson(row.text) } catch { throw new Error('请为 ' + name + ' 输入有效的 ' + this.labels[row.kind]) }
            const matches = { any: true, integer: isExactNumber(value) && /^-?\d+$/.test(String(value)), number: isExactNumber(value),
              array: Array.isArray(value), object: value !== null && typeof value === 'object' && !Array.isArray(value) && !isExactNumber(value), boolean: typeof value === 'boolean' }
            if (!matches[row.kind]) throw new Error(name + ' 的值与所选类型不符')
            data[name] = value
          }
        }
        this.emitted = stringifyExactJson(data, 2); this.error = ''; this.$emit('invalid', ''); this.$emit('update:value', this.emitted)
      } catch (cause) { this.error = cause.message; this.$emit('invalid', this.error) }
    },
  },
}
</script>
<style scoped>
.python-inputs { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(200px, 100%), 1fr)); gap: 12px; padding: 8px; }
.python-input { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; align-content: start; min-width: 0; }
.python-input:has(.code-input) { grid-column: 1 / -1; }
.python-input small { color: var(--tianshu-text-secondary); }
.python-inputs [role=alert] { color: var(--tianshu-danger-text); }
</style>
