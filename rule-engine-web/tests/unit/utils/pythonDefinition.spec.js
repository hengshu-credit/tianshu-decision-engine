import { describe, expect, test } from 'vitest'
import { followPythonDefinition, pythonDefinitionLink } from '@/utils/pythonDefinition'

async function definition(code, sources = {}, current = 'entry.py') {
  const offset = code.indexOf('|')
  const text = code.replace('|', '')
  const model = {
    getValue: () => text, getOffsetAt: () => offset, getVersionId: () => 1, onDidChangeContent() {},
  }
  const hasFile = path => Object.hasOwn(sources, path)
  const link = pythonDefinitionLink(model, {}, current, hasFile)
  return link ? followPythonDefinition(link.target, path => sources[path], hasFile) : null
}

describe('Python 模型包函数定义', () => {
  test('同名局部函数优先，装饰器和异步函数定位到名称首字符', async () => {
    const code = 'def score(): pass\n\ndef run():\n    @log\n    async def score(): pass\n    return sc|ore()\n'
    expect(await definition(code)).toEqual({ path: 'entry.py', lineNumber: 5, column: 15 })
    expect(await definition(code.replace('|', '') + 'value = |score()')).toEqual({ path: 'entry.py', lineNumber: 1, column: 5 })
    expect(await definition('def 打分(x): pass\nscores = map(打|分, data)')).toMatchObject({ lineNumber: 1, column: 5 })
  })

  test.each([
    'def check(score): return sc|ore(1)', 'label = "sc|ore(1)"', '# sc|ore(1)',
    'def check():\n    score = callback\n    return sc|ore(1)',
    'def check(data): return data.sc|ore()', 'obj = factory()\nobj.sc|ore()',
    'for score in callbacks:\n    sc|ore(1)',
  ])('跳过被遮蔽的名字、非代码和无法确认的对象引用 %s', async reference => {
    expect(await definition('def score(x): pass\n' + reference)).toBeNull()
  })

  test.each([
    'from core.risk import score\nsc|ore(1)',
    'from core.risk import (other, score as fn,)\nfn|(1)',
    'from core.risk import sc|ore as fn',
    'import core.risk\ncore.risk.sc|ore(1)',
    'import core.risk, core.other\ncore.risk.sc|ore(1)',
    'import core.risk as risk, utils\nrisk.sc|ore(1)',
    'from core import risk as r\nr.sc|ore(1)',
  ])('按模块、成员和别名查找，忽略其他文件中的同名定义 %s', async code => {
    const files = { 'core/risk.py': '# 评分\r\n@model\r\ndef score(x): return x', 'utils.py': 'def score(x): pass' }
    expect(await definition(code, files)).toEqual({ path: 'core/risk.py', lineNumber: 3, column: 5 })
  })

  test('相对导入和包的二次导出按源文件目录解析', async () => {
    const files = {
      'core/tools/__init__.py': 'from .scores import calculate as score',
      'core/tools/scores.py': 'def calculate(x): return x',
    }
    expect(await definition('from ..tools import score\nsc|ore(x)', files, 'core/jobs/task.py'))
      .toEqual({ path: 'core/tools/scores.py', lineNumber: 1, column: 5 })
    expect(await definition('from . import scores as s\ns.calcu|late(x)', files, 'core/tools/view.py'))
      .toMatchObject({ path: 'core/tools/scores.py' })
    expect(await definition('from ...core.tools import score\nsc|ore(x)', files, 'core/jobs/task.py')).toBeNull()
  })

  test('静态可确定的类方法和实例方法', async () => {
    const model = 'class Scorer:\n    def score(self): pass\n'
    expect(await definition(model + '    def call(self): return self.sc|ore()')).toMatchObject({ lineNumber: 2, column: 9 })
    expect(await definition('from util import Scorer as S\ns = S()\ns.sc|ore()', { 'util.py': model }))
      .toEqual({ path: 'util.py', lineNumber: 2, column: 9 })
    expect(await definition('from util import Scorer\nScorer().sc|ore()', { 'util.py': model }))
      .toEqual({ path: 'util.py', lineNumber: 2, column: 9 })
  })

  test('不猜测外部库、循环导入和不明确的同名导入', async () => {
    expect(await definition('from other import calc\ncal|c(1)', { 'local.py': 'def calc(x): pass' })).toBeNull()
    expect(await definition('from a import calc\ncal|c(1)', {
      'a.py': 'from b import calc', 'b.py': 'from a import calc',
    })).toBeNull()
    expect(await definition('if cond:\n    from a import calc\nelse:\n    from b import calc\ncal|c(1)', {
      'a.py': 'def calc(x): pass', 'b.py': 'def calc(x): pass',
    })).toBeNull()
  })
})
