import { contentReferenceParts } from './contentReference'
import { FIELD_PICKER_COLUMNS } from './fieldPickerPreferences'

export function fieldPickerRowColumns(node) {
  const parts = contentReferenceParts({
    ...node.item, varLabelText: node.name, varCode: node.code, varType: node.type,
    _refType: node.item?._refType || ({ object: 'DATA_OBJECT_ROOT', model: 'MODEL', function: 'FUNCTION', external: 'EXTERNAL_API', constant: 'CONSTANT' })[node.category] || 'VARIABLE',
    version: node.item?.version ?? node.version,
  })
  return FIELD_PICKER_COLUMNS.map(({ key }) => {
    const override = node.item?.pickerColumns?.[key]
    if (override != null && override !== '') return { key, text: String(override), title: String(override), override: true }
    const values = parts.filter(part => part.key === key)
    return {
      key, text: values.map(part => part.text).join(' · ') || '—',
      title: values.map(part => part.title).join(' · ') || '—', family: values[0]?.family,
    }
  })
}
