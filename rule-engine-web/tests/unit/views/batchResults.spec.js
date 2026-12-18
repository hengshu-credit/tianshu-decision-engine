import { batchCounts, batchPeriods, batchRows, batchTiming, statusLabel } from '@/views/test/batchResults'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'

const input = [
  { trace_id:'00012', create_time:'2026-12-05 09:30:00', amount:0 },
  { trace_id:'00013', create_time:'2026-12-05 10:45:00', amount:null },
  { trace_id:'00014', create_time:'2026-12-05 10:46:00', amount:30 },
]

test('离线按原行号匹配进件时间、输入和结果，取消空缺行不补失败和耗时', () => {
  const rows = batchRows({ mode:'OFFLINE',status:'CANCELLED',rowCount:3,request:{rows:input},
    rowMeta:[{rowNo:1,status:'SUCCEEDED'},{rowNo:3,status:'NO_ROUTE'}],
    results:[{traceId:'00012',result:false,success:true,executeTimeMs:0},{traceId:'00014',success:false,executeTimeMs:0}] })
  expect(rows.map(r=>r.status)).toEqual(['SUCCEEDED','CANCELLED','NO_ROUTE'])
  expect(rows[0].result.result).toBe(false)
  expect(rows[1].input.amount).toBeNull()
  expect(rows[1].traceId).toBe('00013')
  expect(rows[2].input.amount).toBe(30)
  expect(statusLabel(rows[2].status)).toBe('未匹配分组')
  expect(batchCounts(rows)).toEqual({total:3,completed:2,success:1,failed:1,remaining:1})
  expect(batchTiming(rows)).toEqual({count:1,avgMs:0,p95Ms:0})
  expect(batchPeriods(rows).map(p => [p.period,p.completed,p.remaining])).toEqual([
    ['2026-12-05 09:00',1,0],['2026-12-05 10:00',1,1],
  ])
})

test('生产按服务端原单和首次执行时间统计，恢复次数不累加为多笔，未交接的结果不参与耗时', () => {
  const states = ['SUCCEEDED','FAILED_FINAL','UNKNOWN','WAITING_EXTERNAL','INTERRUPTED','QUEUED']
  const rows = batchRows({mode:'PRODUCTION',status:'INTERRUPTED',rowCount:6,request:{rows:input},
    results:states.map((status,i)=>({success:i===0,executeTimeMs:i===0 ? 12 : i===1 ? 8 : 0})),
    rowMeta:states.map((status,i)=>({rowNo:i+1,startedAt:i<5?'2026-12-18T12:00:00':null,status})),
    recoveries:states.map((status,i)=>({rowNo:i+1,status,traceId:'server-'+i,attemptNo:i===0?2:1})) })
  expect(rows[0]).toMatchObject({traceId:'server-0',time:'2026-12-18 12:00:00',attempt:2})
  expect(rows[5].time).toBe('')
  expect(batchCounts(rows)).toEqual({total:6,completed:2,success:1,failed:1,remaining:4})
  expect(batchTiming(rows)).toEqual({count:2,avgMs:10,p95Ms:12})
  expect(batchPeriods(rows).find(p=>p.period==='时间未记录').remaining).toBe(1)
})

test('旧记录无行元数据时保留原结果顺序、数值精度及缺失标记', () => {
  const record = parseExactJson('{"results":[{"success":true,"result":90071992547409931234},{"success":false}]}')
  const rows = batchRows({...record,rowCount:3,status:'COMPLETED',mode:'OFFLINE',request:{rows:input}})
  expect(rows.map(r=>r.status)).toEqual(['SUCCEEDED','FAILED_FINAL','MISSING'])
  expect(stringifyExactJson(rows[0].result.result)).toBe('90071992547409931234')
  expect(rows[0].traceId).toBe('00012')
  expect(batchTiming(rows).count).toBe(0)
})
