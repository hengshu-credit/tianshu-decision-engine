import { fieldTypeIcon } from '@/utils/fieldPicker'
import { contentSourceIcon, contentTypeTitle } from '@/utils/contentDisplay'
import { declaredContentType } from '@/constants/varTypes'
import { pickerVersionNumber, resourceVersionIdentity } from '@/utils/resourceVersion'

export function normalizeQlEditorReferences(references) {
  return references.map(reference => ({
    ...reference,
    varCode: reference.varCode || reference.refCode || reference.scriptName,
    varLabelText: reference.varLabelText || reference.varLabel || reference.refLabel?.label || reference.label,
    _varId: reference._varId ?? reference.id,
    _refType: reference._refType || reference.refType,
    _ref: reference._ref || reference,
  })).filter(reference => reference.varCode && reference._varId != null && reference._refType)
}

function versionKey(reference) {
  const identity = resourceVersionIdentity(reference)
  return identity ? `${identity.module}:${identity.ownerId}` : ''
}

function parseParams(value) {
  if (Array.isArray(value)) return value
  try {
    const parsed = JSON.parse(value || '[]')
    return Array.isArray(parsed) ? parsed : []
  } catch (error) {
    return []
  }
}

function completionPrefix(linePrefix) {
  const match = String(linePrefix || '').match(/[A-Za-z_$][\w$]*(?:\.[\w$]*)*$/)
  return match ? match[0] : ''
}

function referenceVersion(ref) {
  const version = pickerVersionNumber(ref) ?? ref?.modelVersion ?? ref?.objectVersion ?? ref?.varObj?.currentVersion
  return version == null ? '' : `v${version}`
}

export function buildQlCompletionItems(refs = [], functions = [], linePrefix = '') {
  const prefix = completionPrefix(linePrefix)
  const memberIndex = prefix.lastIndexOf('.')
  const memberRoot = memberIndex >= 0 ? prefix.slice(0, memberIndex + 1) : ''
  const typedValue = memberIndex >= 0 ? prefix.slice(memberIndex + 1) : prefix
  const referenceItems = refs
    .filter((ref) => ref && ref.refCode)
    .filter((ref) => {
      if (memberRoot) {
        const memberPath = ref.refCode.slice(memberRoot.length)
        return (
          ref.refCode.startsWith(memberRoot) &&
          (!typedValue ||
            memberPath.toLowerCase().startsWith(typedValue.toLowerCase()))
        )
      }
      return !typedValue || ref.refCode.toLowerCase().startsWith(typedValue.toLowerCase())
    })
    .map((ref) => {
      const label = memberRoot ? ref.refCode.slice(memberRoot.length) : ref.refCode
      const type = declaredContentType(ref)
      return {
        label,
        insertText: label,
        detail: `${ref.varLabel || ref.refCode} · ${type || '未声明'}`,
        documentation: `${ref.refCode}\n类型：${type || '未声明'}`,
        valueType: type,
        refCode: ref.refCode,
        referenceType: fieldTypeIcon(type),
        referenceDataType: contentTypeTitle(type).replace(' · ', ' / '),
        referenceContentType: contentSourceIcon({ kind: 'REFERENCE', refType: ref._refType || ref.refType || 'VARIABLE' }),
        referenceVersionKey: versionKey(ref),
        referenceName: ref.varLabel || ref.refCode,
        referenceVersion: referenceVersion(ref),
        kind: 'FIELD',
        stableReference:
          ref._varId != null && (ref._refType || ref.refType)
            ? {
                refCode: ref.refCode,
                varId: ref._varId,
                refType: ref._refType || ref.refType,
              }
            : null,
      }
    })

  if (memberRoot) return referenceItems
  const functionItems = functions
    .filter((func) => func && func.funcCode)
    .filter(
      (func) =>
        !typedValue ||
        func.funcCode.toLowerCase().startsWith(typedValue.toLowerCase())
    )
    .map((func) => {
      const params = parseParams(func.paramsJson)
      const type = declaredContentType(func)
      return {
        label: func.funcCode,
        insertText: `${func.funcCode}(${params
          .map((param, index) => `\${${index + 1}:${param.name || `arg${index + 1}`}}`)
          .join(', ')})`,
        detail: `${func.funcName || func.funcCode} · ${type || '未声明'}`,
        documentation: params
          .map((param) => `${param.name || '-'}: ${param.type || 'OBJECT'}`)
          .join('\n'),
        kind: 'FUNCTION',
        referenceType: fieldTypeIcon(type),
        referenceDataType: contentTypeTitle(type).replace(' · ', ' / '),
        referenceContentType: '方法',
        referenceVersionKey: versionKey({ _function: true, function: func }),
        referenceName: func.funcName || func.funcCode,
        referenceVersion: referenceVersion(func),
        snippet: true,
        stableReference: func.id == null ? null : {
          refCode: func.funcCode,
          varId: func.id,
          refType: 'FUNCTION',
        },
      }
    })
  return [...referenceItems, ...functionItems]
}

function isBoundary(character) {
  return !character || !/[\w$.]/.test(character)
}

export function buildQlHover(line, column, refs = []) {
  const source = String(line || '')
  const offset = Math.max(0, Number(column || 1) - 1)
  const matches = refs
    .filter((ref) => ref && ref.refCode)
    .flatMap((ref) => {
      const result = []
      let start = source.indexOf(ref.refCode)
      while (start >= 0) {
        const end = start + ref.refCode.length
        if (
          offset >= start &&
          offset <= end &&
          isBoundary(source[start - 1]) &&
          isBoundary(source[end])
        ) {
          result.push({ ref, start, end })
        }
        start = source.indexOf(ref.refCode, start + 1)
      }
      return result
    })
    .sort((left, right) => right.ref.refCode.length - left.ref.refCode.length)
  if (!matches.length) return null
  const ref = matches[0].ref
  return {
    refCode: ref.refCode,
    label: ref.varLabel || ref.refCode,
    valueType: declaredContentType(ref),
    refType: ref._refType || ref.refType || '',
  }
}

export function buildQlSignatureHelp(linePrefix, functions = []) {
  const source = String(linePrefix || '')
  const match = source.match(/([A-Za-z_$][\w$]*)\s*\(([^()]*)$/)
  if (!match) return null
  const func = functions.find((item) => item && item.funcCode === match[1])
  if (!func) return null
  const params = parseParams(func.paramsJson)
  const formattedParams = params.map((param, index) => ({
    label: `${param.name || `arg${index + 1}`}: ${param.type || 'OBJECT'}`,
    documentation: param.description || param.label || '',
  }))
  return {
    functionCode: func.funcCode,
    label: `${func.funcCode}(${formattedParams
      .map((param) => param.label)
      .join(', ')}): ${declaredContentType(func) || '未声明'}`,
    activeParameter: Math.min(
      Math.max(0, match[2].split(',').length - 1),
      Math.max(0, formattedParams.length - 1)
    ),
    parameters: formattedParams,
  }
}
