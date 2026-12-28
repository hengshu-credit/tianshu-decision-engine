const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { fillCodeInput } = require('./support/codeInput.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const base = '/api/rule/test-runs'
const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'

test('批量明细合并输入输出，筛选后编辑只执行原行并刷新时段与详情', async ({ page }) => {
  const apiData = createOperationsApiData()
  const inputs = [{ trace_id: 'A-1', create_time: '2026-10-01 12:00:00', age: 21 },
    { trace_id: 'B-2', create_time: '2026-10-01 14:00:00', age: 15 }]
  const changes = []
  let runs = 0
  const batch = (id, rows) => ({
    id, targetType: 'RULE', targetId: 101, mode: 'OFFLINE', batch: true, status: 'COMPLETED',
    request: { rows }, rowCount: rows.length,
    schema: { inputs: ['trace_id', 'create_time', 'age'].map(scriptName => ({ scriptName })),
      outputs: [{ scriptName: 'adult', label: '成年' }] },
    results: rows.map(row => ({ success: true, executeTimeMs: 3, result: { adult: row.age >= 18 } })),
  })
  apiData.set('POST ' + base + '/parse', { rows: inputs, fileDigest: 'd'.repeat(64) })
  apiData.set('POST ' + base + '/execute', () => { runs++; return batch('original', inputs) })
  apiData.set('POST ' + base + '/original/rows/2', ({ request }) => {
    const change = request.postDataJSON()
    changes.push(change)
    return batch('updated', [inputs[0], change.input])
  })
  apiData.set(base + '/updated/rows/2/trace', { rowNo: 2, traceInfo: '' })
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(origin + '/#/test')
  const tab = name => page.getByRole('tab', { name, exact: true }).click()
  await tab('批量测试')
  await page.getByRole('combobox', { name: '规则', exact: true }).click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await page.locator('.batch-input input[type=file]').setInputFiles({ name: 'rows.xlsx',
    mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: Buffer.from('rows') })
  await page.getByRole('button', { name: '执行测试', exact: true }).click()
  const panel = page.locator('.batch-input')
  await expect(panel).toContainText('已完成 2 / 2 笔')
  await expect(panel).not.toContainText('输入预览')
  await tab('时段趋势')
  await expect(panel).not.toContainText('输入预览')
  await expect(panel).toContainText('2026-10-01 14:00')
  await tab('结果明细')
  await expect(panel.locator('.el-table')).toHaveCount(1)
  await expect(panel.locator('th')).toHaveText(['追踪号', '进件时间', /输出.*成年/, '状态', '耗时 (ms)', '结果说明', /输入.*age/, '操作'])
  await panel.getByRole('textbox', { name: '本批追踪号' }).fill('B-2')
  await panel.getByRole('button', { name: '编辑', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '编辑第 2 笔' })
  const input = { ...inputs[1], age: 18, create_time: inputs[0].create_time }
  await fillCodeInput(page, dialog, '本笔输入 JSON', JSON.stringify(input))
  await dialog.getByRole('button', { name: '确认并执行本笔' }).click()
  const updated = panel.getByRole('row').filter({ hasText: 'B-2' })
  await expect(updated).toContainText('true')
  await expect(updated).toContainText('18')
  await updated.getByRole('button', { name: '详情' }).click()
  const drawer = page.getByRole('dialog', { name: '第 2 笔 · 结果详情' })
  await drawer.getByRole('tab', { name: '表达式追踪树' }).click()
  await expect(drawer).toContainText('本笔未保存表达式追踪')
  await drawer.getByRole('tab', { name: '调用与费用' }).click()
  await expect(drawer).toContainText('未产生费用')
  await page.keyboard.press('Escape')
  await tab('时段趋势')
  await expect(panel.locator('tbody tr')).toHaveCount(1)
  await expect(panel).not.toContainText('2026-10-01 14:00')
  expect(runs).toBe(1)
  expect(changes).toEqual([{ action: 'EDIT', input }])
  harness.assertClean()
})

function tasks() {
  const common = { batch:true, targetType:'EXPERIMENT', projectId:8, applicant:'测试员', createdAt:'2026-12-18 11:30:00',
    rowCount:3, status:'COMPLETED', schema:{executionIdentity:{versionNo:3,revisionNo:2}} }
  const production = { pathId:'prod',kind:'stage',name:'生产组',site:'PRODUCTION',calls:2,rootCount:2,
    children:[{pathId:'a',kind:'variant',site:'2',name:'标准授信',calls:2,rootCount:2,ratio:100,failed:0,
      children:[{pathId:'credit',kind:'rule',modelType:'RULE_SET',name:'准入规则集',calls:2,rootCount:2,ruleVersion:3,revisionId:2,
        success:2,failed:0,matchedCalls:1,noHitCalls:1,children:[{pathId:'age',kind:'item',name:'年龄校验',
          calls:2,rootCount:2,hit:1,miss:1,evaluated:2,skip:0,hitRoots:1,children:[]}]}]}] }
  const offline = {...common, id:'offline-32',mode:'OFFLINE',targetName:'回溯准入分流',
    request:{mode:'OFFLINE',batch:true,rows:[
      {trace_id:'0000001',create_time:'2026-10-01 01:08:01',age:0},
      {trace_id:'0000002',create_time:'2026-10-02 15:00:12',age:27},
      {trace_id:'0000003',create_time:'2026-10-03 17:12:04',age:18}]},
    results:[{success:true,result:false,traceId:'0000001',executeTimeMs:0},
      {success:true,result:{credit:0},traceId:'0000002',executeTimeMs:12},
      {success:false,traceId:'0000003',executionStatus:'NO_ROUTE',errorMessage:'没有符合条件的分组'}],
    summary:{completed:3,success:2,failed:1,remaining:0},
    traceSummary:{root:{executions:3,childCalls:2,success:2,failed:1,avgMs:4,p95Ms:12},
      coverage:{ready:2,truncated:0,noTrace:1,invalid:0,pending:0},
      rootPaths:[{pathId:'exp',name:'准入分流',kind:'rule',modelType:'EXPERIMENT',calls:2,rootCount:2,success:2,failed:0,
        children:[production]}]} }
  const states = ['SUCCEEDED','WAITING_EXTERNAL','QUEUED']
  const prod = {...common,id:'production-18',targetName:'生产授信服务',targetType:'RULE',mode:'PRODUCTION',status:'INTERRUPTED',
    schema:{...common.schema,inputs:[{scriptName:'amount',label:'申请金额'}],outputs:[{scriptName:'limit',label:'授信额度'}]},
    request:{mode:'PRODUCTION',batch:true,rows:[{amount:3000},{amount:5000},{amount:9000}]},
    results:states.map((status,i)=>({traceId:'real-'+i,executionStatus:status,success:!i,executeTimeMs:!i?19:0,result:!i?{limit:3000}:null})),
    rowMeta:states.map((status,i)=>({rowNo:i+1,status,startedAt:i===2?null:'2026-12-18T11:3'+i+':11'})),
    recoveries:states.map((status,i)=>({rowNo:i+1,status,traceId:'real-'+i,attemptNo:[2,1,0][i],
      reason:['执行成功','按原外数任务继续查询','尚未派发'][i]})),
    summary:{completed:1,success:1,failed:0,remaining:2},
    traceSummary:{root:{executions:1,childCalls:0,success:1,failed:0,avgMs:19,p95Ms:19},
      coverage:{ready:1,truncated:0,noTrace:0,invalid:0,pending:0},
      rootPaths:[{pathId:'main',name:'生产准入',kind:'rule',modelType:'RULE_SET',calls:1,rootCount:1,success:1,failed:0,children:[]}]}}
  return [offline,prod]
}

test('批次结果 · 离线进件时间、分流汇总和生产首次执行时间、未完成明细按记录隔离',async ({page}, info) => {
  const apiData = createOperationsApiData()
  const records = tasks()
  apiData.set(base+'/list',{total:2,records})
  for (const record of records) apiData.set(base+'/'+record.id,record)
  const harness = await installDistRoutes(page,{origin,liveStatic:Boolean(process.env.E2E_DEV_BASE_URL),apiData})
  await page.setViewportSize({width:1640,height:1370})
  await page.goto(origin+'/#/test')
  await page.getByRole('tab',{name:'批量测试'}).click()
  await page.getByRole('button',{name:'测试记录',exact:true}).click()
  const dialog = name => page.getByRole('dialog',{name,exact:true})
  const list = dialog('测试记录')
  const inspect = name => list.getByRole('row').filter({hasText:name}).getByRole('button',{name:'查看'}).click()
  const detail = dialog('测试记录详情')
  const report = detail.locator('.run-summary')
  await inspect('回溯准入分流')
  await expect(report).toContainText('已完成 3 / 3 笔')
  await expect(report.locator('.run-progress span').first()).toHaveCSS('background-color','rgb(186, 220, 88)')
  await expect(report.locator('.run-progress span').last()).not.toHaveCSS('background-color','rgb(186, 220, 88)')
  await expect(report).toContainText('未执行空跑测试组')
  await expect(detail.getByRole('button',{name:'恢复执行'})).toHaveCount(0)
  await report.screenshot({path:info.outputPath('offline-summary.png'),animations:'disabled'})
  await report.locator('[data-path="credit"]').click()
  await expect(report.locator('.rule-hits')).toContainText('50%')
  await report.getByRole('tab',{name:'时段趋势'}).click()
  await report.getByRole('button',{name:'2026-10-01'}).click()
  const table = report.locator('.batch-detail')
  await expect(table).toContainText('0000001')
  await expect(table).not.toContainText('0000002')
  await table.getByRole('button',{name:'详情'}).click()
  const first = dialog('第 1 笔 · 结果详情')
  await expect(first).toContainText('2026-10-01 01:08:01')
  await expect(first).toContainText('"age": 0')
  await expect(first).toContainText('false')
  await page.keyboard.press('Escape')
  await expect(first).toBeHidden()
  await report.getByRole('button',{name:'失败 1',exact:true}).click()
  await expect(table).toContainText('未匹配分组')
  await table.getByRole('button',{name:'重置'}).click()
  await expect(table).toContainText('0000002')
  await report.screenshot({path:info.outputPath('offline-details.png'),animations:'disabled'})
  await detail.getByRole('button',{name:'关闭',exact:true}).click()
  await inspect('生产授信服务')
  await expect(report).toContainText('未完成 2')
  await expect(report.locator('.run-progress span').first()).toHaveCSS('background-color','rgb(186, 220, 88)')
  await expect(report).not.toContainText('0000001')
  await expect(report.locator('.trace-overview')).toContainText('100%')
  await report.getByRole('button',{name:'未完成 2'}).click()
  await expect(table).toContainText('等待外部结果')
  await expect(table).toContainText('未执行')
  await expect(table).not.toContainText('real-0')
  await table.getByRole('button',{name:'重置'}).click()
  await expect(table).toContainText('2026-12-18 11:30:11')
  await report.screenshot({path:info.outputPath('production-details.png'),animations:'disabled'})
  await table.getByRole('textbox',{name:'本批追踪号'}).fill('real-0')
  await table.getByRole('button',{name:'详情'}).click()
  await expect(first).toContainText('尝试 2 次')
  await expect(first.locator('dt')).toHaveText(['申请金额amount','授信额度limit'])
  await expect(first.locator('dd')).toHaveText(['3000','3000'])
  await expect(first).toContainText('"amount": 3000')
  await expect(first).toContainText('"limit": 3000')
  await page.setViewportSize({width:1640,height:720})
  await first.screenshot({path:info.outputPath('production-row.png'),animations:'disabled'})
  await page.setViewportSize({width:390,height:844})
  await expect.poll(() => first.locator('.el-drawer__body').evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1)
  await page.keyboard.press('Escape')
  await expect(first).toBeHidden()
  await expect.poll(() => detail.locator('.el-dialog__body').evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1)
  expect(harness.requests.filter(r=>/test-runs\/(execute|.*\/resume|.*\/replay)/.test(r.url))).toHaveLength(0)
  harness.assertClean()
})

test('深色模式批量进度条使用色卡黄绿色，成功文字保留可读的状态色',async ({page},info) => {
  await page.addInitScript(theme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme)),
    { ...DEFAULT_THEME_CONFIG, colorScheme:'DARK' })
  const apiData = createOperationsApiData()
  const [record] = tasks()
  apiData.set(base+'/list',{total:1,records:[record]})
  apiData.set(base+'/'+record.id,record)
  const harness = await installDistRoutes(page,{origin,liveStatic:Boolean(process.env.E2E_DEV_BASE_URL),apiData})
  await page.goto(origin+'/#/test')
  await expect(page.locator('html')).toHaveAttribute('data-theme','dark')
  await page.getByRole('button',{name:'测试记录',exact:true}).click()
  await page.getByRole('dialog',{name:'测试记录',exact:true}).getByRole('button',{name:'查看'}).click()
  const panel = page.locator('.run-summary')
  await expect(panel.locator('.run-progress span').first()).toHaveCSS('background-color','rgb(186, 220, 88)')
  await expect(panel.locator('.bucket.success')).toHaveCSS('color','rgb(167, 243, 208)')
  await panel.getByRole('tab',{name:'结果明细'}).click()
  await panel.screenshot({path:info.outputPath('dark-progress.png'),animations:'disabled'})
  harness.assertClean()
})
