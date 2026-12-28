import { describe, expect, it } from 'vitest'
import { compareResourceCase, parseCaseChecks, sameCaseInput, parseCaseInput } from '@/utils/resourceTestCases'
import { parseExactJson } from '@/utils/exactJson'

describe('资源测试用例的业务预期', () => {
  it('输入按 JSON 值比较，保留大整数、小数和数组顺序', () => {
    expect(sameCaseInput('{"a":1,"b":[2,3]}', '{"b":[2,3],"a":1.00}')).toBe(true)
    expect(sameCaseInput('{"b":[2,3]}', '{"b":[3,2]}')).toBe(false)
    expect(sameCaseInput('{"id":9007199254740993}', '{"id":9007199254740992}')).toBe(false)
    expect(() => parseCaseInput('{"x":1,"x":2}')).toThrow('重复字段')
    expect(() => parseCaseInput('[]')).toThrow('JSON 对象')
  })
  it('断言路径支持数组下标和空值，按十进制原文比较区间', () => {
    const checks = parseCaseChecks('[{"path":["a.b",0],"op":"eq","value":null},{"path":["n"],"op":"between","value":[9007199254740993,9007199254740994]}]')
    expect(compareResourceCase(parseExactJson('{"a.b":[null],"n":9007199254740993}'), checks)).toBe(true)
    expect(compareResourceCase(parseExactJson('{"a.b":[null],"n":9007199254740992}'), checks)).toBe(false)
    expect(compareResourceCase(parseExactJson('{"a.b":[],"n":9007199254740993}'), checks)).toBe(false)
  })
  it.each(['[]', '[{"path":[],"op":"eq","value":true}]', '[{"path":["a"],"op":"eq"}]',
    '[{"path":[1.5],"op":"eq","value":true}]', '[{"path":["a"],"op":"between","value":[2,1]}]',
    '[{"path":["a"],"op":"between","value":[1,"2"]}]', '[{"path":["a"],"op":"unknown"}]'])('拒绝无效断言 %s', raw => {
    expect(() => parseCaseChecks(raw)).toThrow()
  })
  it('区分查得、未查得、显式空值和缺少字段', () => {
    const checks = [{ path: ['body', 'found'], op: 'eq', value: true }, { path: ['body', 'income'], op: 'eq', value: null }]
    expect(compareResourceCase({ body: { income: null, found: true } }, checks)).toBe(true)
    expect(compareResourceCase({ body: { found: true } }, checks)).toBe(false)
    expect(compareResourceCase({ body: { income: null, found: false } }, checks)).toBe(false)
    expect(compareResourceCase({ success: false, body: { found: true, income: null } }, checks)).toBe(false)
  })
  it('验证报告路径和自然月边界', () => {
    const checks = [{ path: ['path'], op: 'reportPath' }, { path: ['days'], op: 'between', value: [365, 366] }]
    const path = '/reports/' + 'a'.repeat(32) + '.json'
    expect(compareResourceCase({ path, days: 366 }, checks)).toBe(true)
    expect(compareResourceCase({ path, days: 367 }, checks)).toBe(false)
    expect(compareResourceCase({ path: '/reports/other.json', days: 365 }, checks)).toBe(false)
    expect(compareResourceCase({ path, days: 365 }, [])).toBe(false)
  })
})
