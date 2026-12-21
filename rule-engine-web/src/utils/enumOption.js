export function normalizeEnumOption(option) {
  if (option == null || typeof option !== 'object') {
    return { optionValue: option, optionLabel: option == null ? '' : String(option) }
  }
  const optionValue = option.optionValue ?? option.value
  return {
    ...option,
    optionValue,
    optionLabel: option.optionLabel ?? option.label ?? (optionValue == null ? '' : String(optionValue)),
  }
}

export function resolveEnumOption(input, options = []) {
  const text = String(input ?? '').trim()
  if (!text) return null
  const normalized = options.map(normalizeEnumOption)
  return normalized.find(option => String(option.optionValue) === text || String(option.optionLabel) === text) || null
}
