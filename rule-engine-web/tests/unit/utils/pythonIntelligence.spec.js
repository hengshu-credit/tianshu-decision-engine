import { describe, expect, test } from 'vitest'
import { pythonCompletions, pythonHover, pythonOutline, pythonSignatureHelp } from '@/utils/pythonIntelligence'

function context(text) {
  const offset = text.indexOf('|')
  const source = text.replace('|', '')
  const linePrefix = source.slice(0, offset).split('\n').at(-1)
  const position = { lineNumber: source.slice(0, offset).split('\n').length, column: linePrefix.length + 1 }
  const model = { getValue: () => source, getOffsetAt: () => offset, getVersionId: () => 1,
    onDidChangeContent() {}, getWordUntilPosition: () => ({ startColumn: linePrefix.replace(/\w*$/, '').length + 1 }) }
  return { model, position, linePrefix }
}

describe('Python 模型文件代码提示', () => {
  test('大纲能定位带装饰器的入口、类和方法，跳过注释和字符串', () => {
    const { model } = context('# def nope():\n"😀 class Ignore:"\nclass Scorer:\n    def predict(self): pass\n@model\ndef 评分(): pass\n|')
    model.getPositionAt = offset => {
      const lines = model.getValue().slice(0, offset).split('\n')
      return { lineNumber: lines.length, column: lines.at(-1).length + 1 }
    }
    expect(pythonOutline(model)).toMatchObject([
      { name: 'Scorer', kind: 'Class', lineNumber: 3, column: 7 },
      { name: 'predict', kind: 'Function', lineNumber: 4, column: 9 },
      { name: '评分', kind: 'Function', lineNumber: 6, column: 5 },
    ])
  })

  test('当前文件的函数、参数与说明来自代码结构，忽略字符串和注释', () => {
    const source = '# def fake():\ntext = "def another():"\ndef score(价格: float, factors=(1, 2)):\n    """按价格计算得分"""\n    return 价格\n'
    const suggestions = pythonCompletions(context(source + 'sc|'))
    expect(suggestions.find(item => item.label === 'score')).toMatchObject({ documentation: '按价格计算得分' })
    expect(suggestions.map(item => item.label)).not.toContain('fake')
    expect(suggestions.map(item => item.label)).not.toContain('another')
    expect(pythonHover(context(source + 'sc|ore(1)')).contents[0].value).toContain('score(价格: float, factors=(1, 2))')
    expect(pythonSignatureHelp(context(source + 'score(round(3.25, 1), |)'))).toMatchObject({
      activeParameter: 1, parameters: [{ label: '价格: float' }, { label: 'factors=(1, 2)' }],
    })
    expect(pythonHover(context('sc|ore(1)'))).toBeNull()
  })

  test('天枢接口、内置函数和点号提示区分上下文', () => {
    const labels = source => pythonCompletions(context(source)).map(item => item.label)
    expect(labels('tianshu.|')).toEqual(expect.arrayContaining(['field', 'model', 'resource']))
    expect(labels('tianshu.|')).not.toContain('len')
    expect(labels('data.|')).toContain('get')
    expect(labels('def predict(inputs):\n    return inp|')).toContain('inputs')
    expect(pythonHover(context('@mo|del()')).contents[1].value).toContain('PAYLOAD')
    expect(pythonHover(context('value = |len(values)'))?.contents[1].value).toContain('长度')
    expect(pythonHover(context('other.mo|del()'))).toBeNull()
    expect(pythonHover(context('# le|n()'))).toBeNull()
    expect(pythonSignatureHelp(context('round(sum([1, 2]), |)')).activeParameter).toBe(1)
    expect(pythonSignatureHelp(context('data.get("a,b", |)')).activeParameter).toBe(1)
  })

  test('完整替换含连字符的片段前缀，不把个人片段当作占位符模板', () => {
    const items = pythonCompletions(context('  my-s|'), [{ label: 'my-score', code: '# $0', snippet: false, kind: 'SNIPPET' }])
    expect(items.find(item => item.label === 'my-score')).toMatchObject({
      insertText: '# $0', snippet: false, range: { startColumn: 3, endColumn: 7 },
    })
  })

  test('已打开文件改名后，补全目录随内容变更，旧函数不再出现', () => {
    const ctx = context('def previous(x):\n    return x\n' + '# 注释\n'.repeat(1000) + '|')
    let change
    ctx.model.onDidChangeContent = listener => { change = listener }
    const source = ctx.model.getValue()
    expect(pythonCompletions(ctx).some(item => item.label === 'previous')).toBe(true)
    ctx.model.getVersionId = () => 2
    ctx.model.getValue = () => source.replace('previous', 'estimate')
    change({ changes: [{ rangeOffset: 4, rangeLength: 8, text: 'estimate' }] })
    const names = pythonCompletions(ctx).map(item => item.label)
    expect(names).toContain('estimate')
    expect(names).not.toContain('previous')
  })
})
