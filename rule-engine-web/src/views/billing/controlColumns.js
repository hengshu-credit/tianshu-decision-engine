import { orderStatus, pricingTypes, settlements, standards, channels } from './billingControl'
const scope = ['scopeName','作用范围',100]
const project = [['projectCode','项目编码'],['projectName','项目名称']]
const auth = [['authCode','鉴权编码'],['authName','鉴权名称']]
const product = [['productType','产品类型',96],['apiCode','产品编码'],['apiName','产品名称']]
const plan = [['planCode','方案编码'],['planName','方案名称']]
const price = [...plan,['planVersion','方案版本',94],['method','计价方式'],['standard','计费标准'],['prices','价格明细（元 / 笔）',240],['discount','折扣',190]]
const policy = [['code','策略编码'],['name','策略名称']]
const approval = ['approval','审批状态',152]
const contract = ['contract','账户定价',158]
const payment = ['settlement','结算方式',104]
const time = ['occurTime','发生时间',172]
const trace = ['traceId','关联 ID',230]
const columns = {
  pricing: [scope,...project,...auth,...product,...price,contract,payment,...policy,approval,['access','调用范围'],['enabledLabel','策略状态与阻断原因',205]],
  accounts: [...auth,...project,['institutionId','机构 ID'],['authStatus','凭据状态',98],['access','调用范围'],['stop','余额不足'],['warn','预警余额（元）'],approval],
  plans: [scope,...project,...price,['bindingCount','绑定策略'],approval],
  policies: [scope,...project,...policy,...auth,...product,...plan,contract,payment,approval,['calls','调用上限'],['paid','计费上限'],['people','人数上限'],['period','可调用日期',200],['hard','超限处理'],['enabledLabel','状态'],['version','版本',80]],
  wallets: [...auth,...plan,['available','可用余额（元）'],['balance','账面余额（元）'],['frozen','冻结（元）'],['updateTime','更新时间',172]],
  entries: [time,...auth,['id','流水号'],['type','资金操作'],...plan,['ref','收款凭证'],['delta','余额变动（元）'],['frozenDelta','冻结变动（元）'],['balance','余额（元）'],['frozen','冻结（元）'],trace],
  alerts: [time,...auth,['kind','预警类型'],['content','预警内容',330],...plan,trace],
  orders: [time,...project,...auth,...product,...plan,['planVersion','方案版本'],['standard','计费标准'],['policyCode','策略编码'],['policyName','策略名称'],['id','订单号 / 拦截号',176],['policyId','策略 ID'],payment,['status','结算状态'],['unitPrice','单价（元）'],['amount','金额（元）'],['reason','计费依据',230],['channel','入口'],['success','执行结果'],['hit','查得结果'],['apiCharged','命中计费标记'],['reserved','受理冻结（元）'],['settledTime','结算时间',172],['requestNo','业务请求编号',210],trace],
  summary: [['start','账期开始',172],['until','账期结束（不含）',172],...project,...auth,...product,payment,['calls','调用次数'],['hits','查得次数'],['paid','计费次数'],['people','查询人数'],['total','费用（元）'],['lines','方案明细',230],['billNo','账单编号',260]],
}
export const controlColumns = section => columns[section].map(([key,label,width = 144]) => ({
  key,label,width,required: key === 'scopeName',fixed: key === 'scopeName' ? 'left' : undefined,
  align: ['available','balance','amount','total','paid','calls','hits','people','delta','frozenDelta','unitPrice','frozen'].includes(key) ? 'right' : undefined,
}))
const labels = { kind: { QUOTA: '额度预警', BALANCE: '余额预警' }, status: orderStatus, settlement: settlements, method: pricingTypes, standard: standards, channel: channels,
  type: { CREDIT: '充值', FREEZE: '冻结', SETTLE: '结算' }, productType: { RULE: '规则', EXPERIMENT: '实验' } }
export function cell(row,key) {
  if (key === 'people' && row.peopleLabel != null) return row.peopleLabel
  if (key === 'authStatus') return row.status == null ? '—' : Number(row.status) === 1 ? '启用' : '停用'
  if (key === 'apiName') return row.apiName || row.productName || row.apiId || '—'
  if (key === 'apiCode') return row.apiCode || row.productCode || '—'
  if (key === 'planName' && String(row.planId) === '0') return '通用资金'
  if (key === 'period') return row.period?.join(' 至 ') || '不限'
  if (key === 'lines') return row.lines?.map(s => s.planName + ' V' + s.planVersion + ' · ' + s.total + ' 元').join('，')
  const value = row[key]
  if (value == null) return '—'
  if (['stop','hard'].includes(key)) return value ? '停止调用' : '仅预警'
  if (key === 'success') return Number(value) ? '成功' : '失败'
  if (key === 'hit' || key === 'apiCharged') return Number(value) ? '是' : '否'
  if (key.endsWith('Time')) return String(value).replace('T',' ')
  return labels[key]?.[value] ?? value
}
