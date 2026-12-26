const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')

function sample() {
  const n = (pathId,kind,name,calls,extra={},children=[]) => ({
    pathId,kind,name,calls,rootCount:calls,skip:0,unknown:0,children,...extra,
  })
  const rule = (type,name,calls,children,extra={}) => n(type,'rule',name,calls,{
    modelType:type,ruleVersion:3,revisionId:2,success:calls,failed:0,...extra,
  },children)
  const leaf = (code,label,operator,threshold) => ({
    field:{ kind:'REFERENCE',refType:'VARIABLE',refId:{ creditScore:11, overdue:12, debtRatio:13 }[code], label,code,valueType:'INTEGER',version:2 },
    operator,threshold,
  })
  const counts = (evaluated,hit,skip=0) => ({ evaluated,hit,miss:evaluated-hit,skip,hitRoots:hit })
  const score = leaf('creditScore','信用分','>=',680)
  const due = leaf('overdue','逾期次数','>',0)
  const debt = leaf('debtRatio','负债率','>=',60)
  const set = rule('RULE_SET','风险规则集',10,[
    n('high','item','高负债',10,{...counts(10,5),priority:90,predicate:{ op:'AND', children:[debt,{ op:'OR',children:[due,leaf('creditScore','信用分','<',600)] }] }}),
    n('due','item','逾期拦截',10,{...counts(10,4),priority:60,predicate:due}),
    n('low','item','低分拦截',10,{...counts(10,2),priority:30,predicate:leaf('creditScore','信用分','<',500)}),
  ],{focused:true,site:'风险筛查',hitPolicy:'PARALLEL',matchedCalls:8,noHitCalls:2,multipleHitCalls:3})
  const table = rule('TABLE','信用准入策略',10,[
    n('t1','item','逾期拦截',10,{...counts(10,4),order:1,predicate:due}),
    n('t2','item','自动审批',6,{...counts(6,4,4),order:2,predicate:score}),
    n('t3','item','补充资料',2,{...counts(2,1,8),order:3,predicate:debt}),
  ],{hitPolicy:'FIRST',matchedCalls:9,noHitCalls:1})
  const task = (key,name,num,nodeType='task') => n(key,'action',name,num,{nodeType})
  const branch = (key,name,num,target,predicate,tasks) => n(key,'branch',name+' → '+target,num,{targetName:target,predicate,fallback:!predicate},tasks)
  const gate = n('g','gate','准入判断',10,{},[
    branch('e1','高信用分',6,'自动授信',score,[task('a1','自动授信',6)]),
    branch('e2','逾期',1,'拒绝申请',due,[task('a2','拒绝申请',1)]),
    branch('e3','其他情况',3,'人工复核',null,[task('a3','人工复核',3)]),
  ])
  const flow = rule('FLOW','授信审批流程',10,[task('s','开始',10,'start'),task('pre','风险筛查',10),gate,task('end','返回',10,'end'),set,table])
  const income = n('income','gate','负债判断',4,{},[
    branch('e4','负债过高',1,'转人工',debt,[task('a4','转人工',1,'end')]),
    branch('e5','其他情况',3,'通过',null,[task('a5','通过',3,'end')]),
  ])
  const tree = rule('TREE','新客准入判断',5,[task('tree-start','开始',5,'start'),n('tg','gate','信用判断',5,{},[
    branch('e6','信用达标',4,'负债判断',score,[income]),branch('e7','其他情况',1,'拒绝',null,[task('a6','拒绝',1,'end')]),
  ])])
  function matrix(type,advanced) {
    const cells = (advanced ? [[2,1,0,1],[0,1,0,0],[2,1,1,0],[1,0,1,2]] : [[5,3],[4,1]]).flatMap((row,r) =>
      row.map((hits,c) => n(type+r+'-'+c,'cell','第 '+(r+1)+' 行 · 第 '+(c+1)+' 列',15,{
        rowIndex:r,columnIndex:c,rowLabel:'第 '+(r+1)+' 行',columnLabel:'第 '+(c+1)+' 列',configured:1000*(r+c),
        landed:hits,...counts(15,hits),
      })))
    const levels = values => values.map(value => ({value}))
    return rule(type,advanced?'客户授信矩阵':'额度交叉表',15,cells,{
      rowFields:advanced?['客户等级','客群']:['客户等级'], colFields:advanced?['渠道','申请期数']:['申请期数'],
      rowLevels:advanced?[levels(['A','B']),levels(['新客','老客'])]:[levels(['A','B'])],
      colLevels:advanced?[levels(['线上','线下']),levels([6,12])]:[levels([6,12])],
      located:13,unmatched:2,
    })
  }
  tree.children.push(rule('RULE_SET','风险规则集',5,[
    n('tree-due','item','逾期拦截',5,{...counts(5,2),priority:60,predicate:due}),
  ],{pathId:'tree-set',focused:true,revisionId:1,hitPolicy:'SERIAL',matchedCalls:2,noHitCalls:3}))
  const script = rule('SCRIPT','额度核定脚本',15,[
    n('script-if','gate','第 1 行 · 判断',15,{...counts(15,11),operation:'判断',identifier:'creditScore',operator:'>=',line:1,column:1},[
      n('yes','branch','条件成立',11,{skip:4},[n('write','line','第 2 行 · 赋值',11,{operation:'赋值',identifier:'limit',operator:'=',line:2,column:5,skip:4})]),
      n('no','branch','条件不成立',4,{skip:11},[n('fallback','line','第 4 行 · 赋值',4,{operation:'赋值',identifier:'limit',operator:'=',line:4,column:5,skip:11})]),
    ]),n('return','line','第 6 行 · 返回',15,{line:6,column:1,operation:'返回'}),
  ])
  const variant = (key,name,child,ratio) => n(key,'variant',name,child.calls,{site:key,ratio,success:child.calls,failed:0},[child])
  const experiment = rule('EXPERIMENT','准入策略分流',15,[
    n('route','stage','分流条件',15,{site:'ROUTE',success:15,failed:0},[n('check','condition','新客条件',15,counts(15,5))]),
    n('prod','stage','生产组',15,{site:'PRODUCTION'},[variant('v1','基准策略',flow,70),variant('v2','挑战策略',tree,30)]),
    n('test','stage','测试组',15,{site:'TEST'},[
      variant('v3','额度观察',matrix('CROSS',false)),variant('v4','新矩阵观察',matrix('CROSS_ADV',true)),variant('v5','脚本观察',script),
    ]),
  ])
  return {root:{executions:15,childCalls:85,success:15,failed:0,avgMs:18.3,p95Ms:38},
    coverage:{ready:15,noTrace:0,invalid:0,truncated:0,pending:0},rootPaths:[experiment]}
}

test('分流嵌套 · 从规则集进入不同规则统计并切换路径、指标和窄屏', async ({ page },info) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createOperationsApiData()
  Object.assign(apiData.get('/api/rule/log/rule-set-stats').ruleSets[0],{
    traceKey:'ID:123', evaluationCount:15, hitCount:10, hitRate:10/15,
  })
  apiData.set('/api/rule/log/rule-set-trace',sample())
  const harness = await installDistRoutes(page,{origin,liveStatic:Boolean(process.env.E2E_DEV_BASE_URL),apiData})
  await page.setViewportSize({width:1620,height:1530})
  await page.goto(origin+'/#/log')
  await page.getByRole('tab',{name:'规则集命中统计'}).click()
  await page.getByRole('button',{name:'执行追踪树'}).first().click()
  const panel = page.locator('.batch-trace')
  const report = panel.locator('.trace-detail')
  const pick = id => panel.locator('[data-path="'+id+'"]').click()
  const capture = async name => {
    await expect.poll(() => panel.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await panel.screenshot({path:info.outputPath('summary-'+name+'.png'),animations:'disabled'})
  }
  await expect(report.locator('.predicate-cell').first()).toContainText('负债率')
  await expect(report.locator('.logic')).toHaveText(['且','或'])
  const overview = panel.locator('.trace-overview')
  const help = panel.locator('.help-popover__panel[role="dialog"]')
  const offset = () => report.evaluate(el => el.getBoundingClientRect().top - el.closest('.batch-trace').getBoundingClientRect().top)
  const top = await offset()
  await panel.getByRole('button', { name: '统计口径' }).hover()
  await expect(help).toBeVisible()
  await expect(help).toContainText('根执行按笔去重')
  await expect(help).toContainText('无追踪 0')
  await expect(panel.locator('.trace-guidance')).toHaveCount(0)
  expect(Math.abs(await offset() - top)).toBeLessThan(1)
  await overview.hover()
  await expect(help).toBeHidden()
  await capture('RULE_SET')
  await pick('TABLE')
  await expect(report.locator('.rule-hits tbody tr').last()).toContainText('50%')
  await capture('TABLE')
  await pick('EXPERIMENT')
  await expect(report.locator('.experiment-table')).toHaveCount(2)
  await expect(report.locator('.experiment-table').first()).toContainText('66.67%')
  await expect(report.locator('.experiment-table').last()).not.toContainText('实际入组率')
  await capture('EXPERIMENT')
  await report.locator('.variant-rule').filter({hasText:'授信审批流程'}).click()
  await expect(report.locator('.trace-map svg')).toBeVisible()
  await expect(report.locator('.trace-rate').first()).toHaveText('60%')
  await capture('FLOW')
  await report.locator('.trace-map .script-task').filter({hasText:'自动授信'}).click()
  await expect(report.locator('.breadcrumb')).toContainText('高信用分')
  await pick('TREE')
  await expect(report.locator('.trace-map .exclusive-gateway')).toHaveCount(2)
  await expect(report.locator('.trace-table').filter({hasText:'分支去向'})).toHaveCount(2)
  await expect(report.locator('.trace-table').filter({hasText:'规则 / 模块'})).toContainText('修订 1')
  await capture('TREE')
  await pick('CROSS')
  await expect(report.locator('.matrix button').first()).toContainText('配置 0')
  await capture('CROSS')
  await pick('CROSS_ADV')
  await expect(report.locator('.matrix button')).toHaveCount(16)
  await report.getByRole('button',{name:'占比',exact:true}).click()
  await expect(report.locator('.matrix button').first()).toContainText('13.33%')
  await capture('CROSS_ADV')
  await report.locator('.matrix button').first().click()
  await expect(report).toContainText('成功落格 2 次')
  await expect(report).toContainText('客群 新客')
  await expect(report).toContainText('申请期数 6')
  const search = panel.getByRole('textbox',{name:'搜索调用路径'})
  await search.fill('线下')
  await expect(panel.locator('.path-list [data-path^="CROSS_ADV0-"]')).toHaveCount(2)
  await search.clear()
  await pick('SCRIPT')
  await expect(report.locator('.script-trace tbody tr')).toHaveCount(6)
  await expect(report.locator('.script-trace')).toContainText('creditScore >= …')
  await capture('SCRIPT')
  await page.setViewportSize({width:390,height:880})
  for (const path of ['EXPERIMENT','FLOW','CROSS_ADV','TABLE','SCRIPT']) {
    await pick(path)
    await expect.poll(() => panel.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  }
  harness.assertClean()
})
