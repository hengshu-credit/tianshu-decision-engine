import { describe, expect, it } from 'vitest'
import * as editor from '@/utils/pythonEditor'
import { pythonConfigJson, createPythonConfigForm, pythonField } from '@/utils/pythonModel'

describe('Python 契约与代码生成', () => {
  const config = {
    entrypoint: { kind: 'FUNCTION', target: 'scoring.core:calculate', inputMode: 'PARAMETERS' },
    inputSchema: { type: 'object', properties: { 'order/number': { type: 'integer', minimum: 1 } }, required: ['order/number'] },
    outputSchema: { type: 'object', properties: { result: { type: ['integer','null'] } } },
    fieldCatalog: [{ direction: 'INPUT', publicPath: '/order~1number', nativePath: '/oid', aliases: ['order_id'] }],
  }
  it('从已确认契约生成别名和约束，不把部署端变量绑定写入源码', () => {
    expect(pythonField(config, 'INPUT', 'order/number')).toMatchObject({ required: true, types: ['integer'], nativePath: '/oid' })
    expect(editor.pythonAdapter(config.entrypoint, config, ['input'])).toContain('"oid": field(int, alias="order/number", aliases=["order_id"], required=True, ge=1)')
    expect(editor.pythonAdapter(config.entrypoint, config, ['input'])).not.toContain('sourceOperand')
  })
  it('保存到草稿的普通片段展开合法默认值，没有 Monaco 占位符', () => {
    const snippet = editor.pythonSnippets.find(item => item.label === 'ts-model')
    expect(editor.plainPythonSnippet(snippet.code)).toContain('float(data["score"])')
    expect(editor.plainPythonSnippet(snippet.code)).not.toMatch(/\$[0-9{]/)
    expect(() => editor.pythonAdapter({ target: 'a\nimport b:f' })).toThrow()
  })
  it('可空、可省略及预期结果 null 在序列化时保留不同语义', () => {
    const form = { ...createPythonConfigForm(), environmentVersionId: '0'.repeat(64), target: 'm:score',
      warmupJson: '[{"input":{},"expected":null},{"input":{"v":null},"expected":false}]' }
    expect(JSON.parse(pythonConfigJson(form)).warmupCases).toEqual([{ input: {}, expected: null }, { input: { v: null }, expected: false }])
    for (const warmupJson of ['[]', '', '  ', undefined]) {
      expect(JSON.parse(pythonConfigJson({ ...form, warmupJson })).warmupCases).toEqual([])
    }
    for (const warmupJson of ['{}', '[{}]', '[{"input":{}}]', '[{"expected":1}]']) {
      expect(() => pythonConfigJson({ ...form, warmupJson })).toThrow('验分用例')
    }
  })
})
