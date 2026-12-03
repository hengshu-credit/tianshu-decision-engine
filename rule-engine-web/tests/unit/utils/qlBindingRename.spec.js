import { usedScriptBindings, previewBindingRename } from '@/utils/qlScriptReferences'

const ref = { refCode: 'oldLimit', refType: 'VARIABLE', varId: '9007199254740993' }
test('只替换显式根绑定，保留字符串、注释、成员和局部声明的作用域', () => {
  const script = 'output = oldLimit + row.oldLimit; // oldLimit\nif (ok) { int oldLimit = 2; x = oldLimit; }\nlabel = "oldLimit"; return oldLimit;'
  const plan = previewBindingRename(script, [ref], ref, 'newLimit')
  expect(plan.error).toBe('')
  expect(plan.after).toBe(script.replace('output = oldLimit', 'output = newLimit').replace('return oldLimit', 'return newLimit'))
  expect(usedScriptBindings('return row.oldLimit; // oldLimit\ns = "oldLimit";', [ref])).toEqual([])
})
test('静态点路径和字符串下标保留各自写法，动态下标不推测字段身份', () => {
  const field = { ...ref, refCode: 'row.oldLimit' }
  expect(previewBindingRename('return row.oldLimit + row["oldLimit"];', [field], field, 'row.newLimit').after)
    .toBe('return row.newLimit + row["newLimit"];')
  expect(previewBindingRename('return row[key];', [field], field, 'row.newLimit').error).toBeTruthy()
  expect(usedScriptBindings('return row[key];', [field])).toEqual([field])
  expect(previewBindingRename('return oldLimit + newLimit;', [ref], ref, 'newLimit').error).toBeTruthy()
})

test('三元表达式值能改名，普通对象的静态键保留；跨独立绑定的前缀禁止自动替换', () => {
  const src = 'm = {oldLimit: 1}; return flag ? oldLimit : 5;'
  expect(previewBindingRename(src, [ref], ref, 'threshold').after).toBe('m = {oldLimit: 1}; return flag ? threshold : 5;')
  const child = { refCode: 'oldLimit.detail', refType: 'DATA_OBJECT', varId: 21 }
  expect(previewBindingRename('return oldLimit.detail + oldLimit;', [ref, child], ref, 'threshold').error).toBeTruthy()
})
