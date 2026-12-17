import { describe, test, expect } from 'vitest'
import { catalogRows, coveredProducts, prepareSnapshot } from '@/views/billing/billingControl'
import { accountScopeAllowed } from '@/security/billingPermissions'
import { hasPermission, setCurrentUser, clearCurrentUser } from '@/security/permissionState'

const product = { projectId:7, productType:'RULE', id:22, linked:true, openEnabled:false }
const account = { id:10, projectId:7, code:'P', name:'项目' }
const institution = { id:11, projectId:0, allProjects:true, code:'I', name:'机构' }
const catalog = { projects:[{id:7}], accounts:[account,institution], products:[product],
  policies:[{id:2, projectId:7, scope:4, enabled:true, calls:3}], plans:[] }

describe('客户授权范围与实际执行保持一致', () => {
  test('机构使用全局规则实际归属，不能选择项目关联副本', () => {
    expect(catalogRows('pricing',catalog,{}).map(row=>row.authId)).toEqual([10])
    expect(coveredProducts({scope:2,authId:11},catalog)).toEqual([])
  })
  test('只配限额未配置价格时不能显示允许调用', () => {
    expect(catalogRows('pricing',catalog,{authId:10})[0]).toMatchObject({enabled:false,enabledLabel:'未配置价格'})
  })
  test('未开启开放接口的规则禁止授予 OPEN，仍可选择同步', () => {
    const grant = { projectId:7, apiId:22, productType:'RULE', channels:['OPEN'] }
    const config = { kind:'ACCOUNT', code:'P', name:'账户', projectId:7, authId:10, restricted:true, grants:[grant], warn:'0' }
    expect(()=>prepareSnapshot(config,catalog)).toThrow('入口')
    grant.channels=['SYNC']
    expect(prepareSnapshot(config,catalog).grants).toEqual([grant])
  })
  test('关掉清单仍要复核原项目，机构默认权限不覆盖项目拒绝', () => {
    const caller = { ...institution, restricted:true, grants:[{ projectId:7, apiId:1, channels:['SYNC'] }] }
    setCurrentUser({permissions:['billing:edit','project-auth:grant'],projectAccessMode:'ALL',
      projectPermissionOverrides:{7:{'project-auth:grant':'DENY'}}})
    try {
      expect(accountScopeAllowed(caller,'edit',{ ...caller, restricted:false })).toBe(false)
      expect(accountScopeAllowed(caller,'edit',{ ...caller, recipients:['a@example.test'] })).toBe(true)
    } finally { clearCurrentUser() }
  })
  test('部署制品属于全局写动作', () => {
    setCurrentUser({permissions:['rule:deploy'],globalAccessible:true,globalEditable:false,projectAccessMode:'ALL'})
    try {
      expect(hasPermission('rule:deploy',{projectId:0})).toBe(false)
      expect(hasPermission('rule:deploy',{projectId:7})).toBe(true)
    } finally { clearCurrentUser() }
  })
})
