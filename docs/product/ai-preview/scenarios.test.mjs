import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { readCatalog, themes } from './scenarios.mjs'

const source = readFileSync(new URL('../2026-12-17-tianshu-ai-scenarios.md', import.meta.url), 'utf8')
const catalog = readCatalog(source)
const tasks = catalog.flatMap((g) => g.items)

test('目录逐条读取原始清单，分组、优先级与演示入口一致', () => {
  assert.equal(catalog.length, 16)
  assert.equal(tasks.length, 64)
  assert.equal(new Set(tasks.map((t) => t.id)).size, tasks.length)
  assert.equal(new Set(tasks.map((t) => t.label)).size, tasks.length)
  for (const g of catalog) {
    assert.ok(g.icon)
    assert.equal(Object.values(themes).filter((ids) => ids.includes(g.id)).length, 1)
    assert.equal(g.items.length, 4)
    for (const t of g.items) {
      assert.ok(t.question && t.source && t.result && t.priority)
      assert.ok(
        source.includes(
          '| ' +
            t.id +
            ' | ' +
            t.label +
            ' | ' +
            t.question +
            ' | ' +
            t.source +
            ' | ' +
            t.result +
            ' | ' +
            t.priority +
            ' |',
        ),
      )
    }
  }
  assert.deepEqual(
    tasks.filter((t) => t.demo).map((t) => t.id),
    ['A01', 'B01', 'C01', 'D01', 'G01', 'H02', 'M01', 'N01', 'P01', 'P02'],
  )
})
test('规划中的外数、账单和稳定性任务带有数据边界', () => {
  const find = (id) => tasks.find((t) => t.id === id)
  assert.match(find('I04').result, /缺表现标签/)
  assert.match(find('K02').result, /缓存/)
  assert.match(find('L01').result, /客户应收与供应商成本/)
  assert.ok(!find('L01').demo)
})
