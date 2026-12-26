<template>
  <div
    class="source-selector"
    role="radiogroup"
    aria-label="字段取值方式"
  >
    <button
      v-for="item in items"
      :key="item.value"
      type="button"
      class="source-option"
      :class="{ 'is-active': modelValue === item.value }"
      :disabled="disabled && modelValue !== item.value"
      :aria-pressed="modelValue === item.value"
      @click="select(item.value)"
    >
      <span class="source-option__title">
        {{ item.label }}
        <small v-if="countFor(item.value) !== null">
          {{ countFor(item.value) }} 个可用
        </small>
      </span>
      <span class="source-option__help">{{ item.help }}</span>
    </button>
  </div>
</template>

<script>
import { VARIABLE_SOURCE_OPTIONS } from '@/constants/variableSources'

export default {
  name: 'VariableSourceSelector',
  props: {
    modelValue: {
      type: String,
      default: 'INPUT',
    },
    disabled: {
      type: Boolean,
      default: false,
    },
    counts: {
      type: Object,
      default: () => ({}),
    },
  },
  emits: ['update:modelValue', 'change'],
  data() {
    return { items: VARIABLE_SOURCE_OPTIONS }
  },
  methods: {
    countFor(source) {
      if (!['API', 'DB', 'SFTP', 'LIST'].includes(source)) return null
      const value = Number(this.counts[source])
      return Number.isFinite(value) ? value : 0
    },
    select(value) {
      if (this.disabled && value !== this.modelValue) return
      this.$emit('update:modelValue', value)
      this.$emit('change', value)
    },
  },
}
</script>

<style scoped lang="scss">
.source-selector {
  container: source-selector / inline-size;
  display: grid;
  width: 100%;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.source-option {
  display: flex;
  min-width: 0;
  flex-direction: column;
  align-items: flex-start;
  padding: 10px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 8px;
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-text-primary);
  font: inherit;
  cursor: pointer;
  text-align: left;
}

.source-option:enabled:not(.is-active):hover {
  border-color: var(--tianshu-info-border);
  background: var(--tianshu-bg-hover);
}

.source-option.is-active {
  border-color: var(--el-color-primary);
  background: var(--tianshu-info-bg);
  color: var(--tianshu-primary-text);
}

.source-option:focus-visible {
  outline: 2px solid var(--tianshu-primary-text);
  outline-offset: 2px;
}

.source-option:disabled {
  cursor: not-allowed;
  opacity: 0.48;
}

.source-option__title {
  display: flex;
  width: 100%;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 6px;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.5;
}

.source-option__title::before {
  content: '';
  box-sizing: border-box;
  flex: 0 0 12px;
  height: 12px;
  border: 1px solid var(--tianshu-border);
  border-radius: 50%;
  background: var(--tianshu-bg-surface);
}

.is-active > .source-option__title::before {
  border: 4px solid var(--el-color-primary);
}

.source-option__title small {
  margin-inline-start: auto;
  color: var(--tianshu-info-text);
  font-size: 11px;
  font-weight: 500;
}

.source-option__help {
  margin-top: 4px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
  line-height: 1.5;
}

@container source-selector (width < 680px) {
  .source-option { grid-column: span 2; }
}

@container source-selector (width < 336px) {
  .source-option { grid-column: 1 / -1; }
}
</style>
