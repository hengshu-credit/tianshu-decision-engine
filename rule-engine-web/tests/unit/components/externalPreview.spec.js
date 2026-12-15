import { flushPromises, mount } from '@vue/test-utils'
import ResourceVersionPreview from '@/components/common/ResourceVersionPreview.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import ExternalExchange from '@/components/external/ExternalExchange.vue'
import ExternalResponse from '@/components/external/ExternalResponse.vue'
import ApiExecutionEditor from '@/views/datasource/components/ApiExecutionEditor.vue'
import request from '@/api/request'
import { validateExecution } from '@/utils/apiExecution'
import fixtures from '../../e2e/support/externalPreviewFixtures.cjs'
import { apiBillingPreview, buildExternalPreview, compareExternalRows, externalFormSnapshot } from '@/utils/externalPreview'
import ExternalCallTrace from '@/components/common/ExternalCallTrace.vue'

const api = (fields, extra = {}) => ({
  apiCode: 'Report_A', apiName: '报告查询', datasourceId: '9007199254740993',
  requestMethod: 'POST', endpointUrl: '/Report', authMode: 'INHERIT',
  executionConfig: { version: 2, requestFields: fields, ...extra },
})
const field = (id, path, value) => ({ id, location: 'JSON', path, value })
const configRows = value => buildExternalPreview(value, 'EXTERNAL_API').sections.flatMap(s => s.externalRows || [])
const options = { global: { stubs: { VersionPreviewRegion: { template: '<div><slot /></div>' } } } }

test('同名字段按稳定 ID 配对，插入不造成连锁修改，零值和布尔假不丢失', () => {
  const left = api([field('a', 'User.ID', 0), field('b', 'Flag', false)])
  const right = api([field('new', 'X', ''), field('a', 'User.ID', 0), field('b', 'Flag', true)])
  const delta = compareExternalRows(configRows(left), configRows(right)).filter(r => r.status !== 'same')
  expect(delta.map(row => row.status).sort()).toEqual(['added', 'changed'])
  expect(delta.find(r => r.status === 'changed').left.value.value).toBe(false)
  expect(configRows(left).some(row => row.value?.path === 'User.ID' && row.value.value === 0)).toBe(true)
  expect(configRows(left).some(row => row.value === '9007199254740993')).toBe(true)
})

test('字段引用 ID 与 null、空字符串的变化可见，字段顺序不依赖配置对象键顺序', () => {
  const target = { kind: 'REFERENCE', refId: '36', refType: 'VARIABLE', code: 'same' }
  const before = api([field('a', 'User', target), field('b', 'z', null), field('c', 's', { x: 1, y: 2 })])
  const after = api([field('a', 'User', { ...target, refId: '42' }), field('b', 'z', ''), field('c', 's', { y: 2, x: 1 })])
  expect(compareExternalRows(configRows(before), configRows(after)).filter(r => r.status === 'changed')).toHaveLength(2)
})

test('凭据状态来自治理快照，敏感字段不进入展示结构，继承鉴权不补查实时数据源', () => {
  const data = { authType: 'TOKEN_API', authConfig: JSON.stringify({ tokenUrl: '/issue', password: 'never-show-this' }),
    _secretConfigured: { '/authConfig': true }, tokenCacheSeconds: 0 }
  const wrapper = mount(ResourceVersionPreview, { ...options, props: { resourceType: 'EXTERNAL_DATASOURCE', snapshot: data } })
  expect(wrapper.text()).toContain('已配置')
  expect(wrapper.text()).toContain('令牌缓存')
  expect(wrapper.text()).not.toContain('never-show-this')
  expect(wrapper.text()).not.toContain('_secretConfigured')
  wrapper.unmount()
})

function apiPreview(props, load) {
  return mount(ResourceVersionPreview, {
    global: { ...options.global, provide: { datasourceAuthPreview: load } },
    props: { resourceType: 'EXTERNAL_API', ...props },
  })
}

test('继承鉴权仅在点击时按两侧的接口修订和审批 ID 展开，标出对应数据源修订差异', async () => {
  const auth = fixtures.samples.EXTERNAL_API.inheritedAuth
  const load = vi.fn(async (id, params) => ({ data: { ...auth, datasourceId: id, tokenCacheSeconds: params.requestId ? 3600 : 1800,
    inputs: [{ path: 'body.client_secret', kind: 'LITERAL', value: 'never-expose' }], tokenResponseScript: 'never-expose' } }))
  const wrapper = apiPreview({ snapshot: api([]), original: { ...api([]), datasourceId: '27' }, comparing: true,
    originalVersion: { id: '9007199254740995' }, modifiedVersion: { id: '94', draftSnapshotJson: '{}' } }, load)
  expect(load).not.toHaveBeenCalled()
  await wrapper.get('.left .auth-toggle').trigger('click')
  await wrapper.get('.right .auth-toggle').trigger('click')
  await flushPromises()
  expect(load.mock.calls).toEqual([['27', { apiVersionId: '9007199254740995' }], ['9007199254740993', { requestId: '94' }]])
  expect(wrapper.get('.left .different').text()).toContain('1800 秒')
  expect(wrapper.get('.right .different').text()).toContain('3600 秒')
  expect(wrapper.get('.right .auth-details').text()).toContain('body.access_token')
  expect(wrapper.text()).toContain('client_secret')
  expect(wrapper.text()).not.toContain('never-expose')
  await wrapper.get('.left .auth-toggle').trigger('click')
  expect(wrapper.find('.left .auth-details').exists()).toBe(false)
  expect(wrapper.find('.right .different').exists()).toBe(false)
  wrapper.unmount()
})

test('接口版本切换会清空展开的鉴权配置，迟到的响应不得覆盖新数据源', async () => {
  let finish
  const load = vi.fn().mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    .mockResolvedValueOnce({ data: { datasourceId: '22', source: 'CURRENT', authType: 'API_KEY', name: 'X-Key', location: 'QUERY' } })
  const wrapper = apiPreview({ snapshot: api([]) }, load)
  await wrapper.get('.auth-toggle').trigger('click')
  expect(wrapper.text()).toContain('正在读取')
  await wrapper.setProps({ snapshot: { ...api([]), datasourceId: '22', authMode: undefined } })
  expect(wrapper.get('.auth-toggle').attributes('aria-expanded')).toBe('false')
  await wrapper.get('.auth-toggle').trigger('click')
  finish({ data: { datasourceId: '9007199254740993', source: 'DEPENDENCY', datasourceName: '旧数据源' } })
  await flushPromises()
  expect(wrapper.text()).toContain('当前数据源配置')
  expect(wrapper.text()).toContain('X-Key')
  expect(wrapper.text()).not.toContain('旧数据源')
  await wrapper.setProps({ snapshot: { ...api([]), authMode: 'NONE' } })
  expect(wrapper.find('.auth-toggle').exists()).toBe(false)
  expect(wrapper.text()).not.toContain('X-Key')
  expect(load).toHaveBeenCalledTimes(2)
  wrapper.unmount()
})

test('鉴权请求失败或返回其他数据源时只给出重试提示，不能串用配置', async () => {
  const load = vi.fn().mockRejectedValueOnce(new Error('private')).mockResolvedValueOnce({
    data: { datasourceId: '9007199254740992', datasourceName: '不可展示', source: 'CURRENT' },
  }).mockResolvedValueOnce({ data: { datasourceId: '9007199254740993', source: 'CURRENT', authType: 'NONE' } })
  const wrapper = apiPreview({ snapshot: api([]) }, load)
  await wrapper.get('.auth-toggle').trigger('click')
  await flushPromises()
  expect(wrapper.get('.auth-details [role=alert]').text()).not.toContain('private')
  await wrapper.get('.auth-details el-button-stub').trigger('click')
  await flushPromises()
  expect(wrapper.text()).not.toContain('不可展示')
  await wrapper.get('.auth-details el-button-stub').trigger('click')
  await flushPromises()
  expect(wrapper.text()).toContain('不附加鉴权信息')
  wrapper.unmount()
})

test('单版预览按分支呈现字段来源，隐藏重复名称及默认收起样例，不丢失原值', () => {
  const wrapper = apiPreview({ snapshot: fixtures.samples.EXTERNAL_API.after }, vi.fn())
  const fields = wrapper.get('[data-section=executionConfig] table')
  expect(fields.findAll('th').map(th => th.text())).toEqual(['位置','请求字段','取值来源','必填'])
  expect(fields.findAll('tbody tr').map(tr => tr.findAll('td').at(-1).text())).toEqual(['是','否'])
  expect(fields.text().match(/customer_id/g)).toHaveLength(1)
  expect(wrapper.find('[data-section=connection]').exists()).toBe(false)
  const response = wrapper.get('[data-section=response]')
  expect(response.text().match(/正常返回/g)).toHaveLength(1)
  expect(response.get('details').element.open).toBe(false)
  expect(response.get('details').text()).toContain('"overdue": 0')
  expect(response.get('table').text()).toContain('response.body.data.score')
  wrapper.unmount()
})

test('逐步预览保留前一步引用、报文、鉴权、成功异常条件、响应分支和轮询结果', async () => {
  const sample = fixtures.samples.EXTERNAL_API
  const load = vi.fn().mockResolvedValue({ data: sample.inheritedAuth })
  const wrapper = apiPreview({ snapshot: sample.asyncConfig }, load)
  const steps = wrapper.get('[data-section=steps]')
  expect(steps.get('[data-step=submit] .bodies').text()).toContain('customer_id')
  expect(steps.get('[data-step=submit] .bodies').text()).toContain('"billable": true')
  expect(steps.get('.decisions').text()).toContain('REJECTED')
  expect(steps.get('.decisions').text()).toContain('body.taskId')
  await steps.get('.show-auth').trigger('click')
  await flushPromises()
  expect(steps.get('.auth-details').text()).toContain('body.access_token')
  await steps.findAll('nav button')[1].trigger('click')
  expect(steps.find('.auth-details').exists()).toBe(false)
  expect(steps.text()).toContain('steps.submit.body.taskId')
  expect(steps.text()).toContain('报告已生成')
  expect(steps.text()).toContain('等待生成')
  expect(steps.text()).toContain('轮询失败条件')
  expect(steps.text()).toContain('轮询完成条件')
  expect(steps.text()).not.toContain('步骤顺序')
  await steps.findAll('nav button').at(-1).trigger('click')
  expect(steps.findAll('.workflow-step')).toHaveLength(2)
  await wrapper.get('.billing-link').trigger('click')
  const billing = wrapper.get('[data-section=billing]')
  expect(billing.text()).toContain('步骤响应计费')
  expect(billing.text()).toContain('response.body.billable')
  expect(billing.text()).toContain('提交报告任务')
  expect(billing.get('.condition-leaf code').text()).toBe('true')
  wrapper.unmount()
})

test('独立步骤没有报文时明示缺失，回调按签名和状态值展示，不泄漏敏感字段', async () => {
  const wrapper = apiPreview({ snapshot: api([], { steps: [
    { id: 'a', type: 'HTTP', requestMethod: 'GET', endpointUrl: '/fetch', authMode: 'API', authApiConfigId: 239,
      requestFields: [{ id: 'q', path: 'query', location: 'QUERY', value: 0 }] },
    { id: 'b', type: 'CALLBACK', responseSample: { token: 'protected-token', state: 'READY' },
      callback: { signatureHeader: 'X-Sign', signatureSecret: 'secret-value', statusPath: 'body.state',
        successValue: 'READY', failureValue: 'REJECT', failureMode: 'CONTINUE' } },
  ] }) }, vi.fn())
  expect(wrapper.get('.step-content').text()).toContain('鉴权 API #239')
  expect(wrapper.get('.step-content').text()).toContain('未配置请求体字段')
  expect(wrapper.get('.step-content').text()).toContain('未保存响应样例')
  await wrapper.findAll('.step-selector button')[1].trigger('click')
  const second = wrapper.get('.step-content')
  expect(second.text()).toContain('X-Sign')
  expect(second.text()).toContain('继续等待回调')
  expect(second.get('.decisions').text()).toContain('REJECT')
  expect(second.get('.decisions').text()).toContain('READY')
  expect(second.text()).not.toContain('secret-value')
  expect(second.text()).not.toContain('protected-token')
  wrapper.unmount()
})

test('计费按步骤响应、计费分支、查询或查得的实际优先顺序展示，不从单价推断', () => {
  const { after, asyncConfig } = fixtures.samples.EXTERNAL_API
  const billingBranches = [
    { id: 'empty', condition: { path: 'body.size', operator: '==', value: 0 }, bill: false },
    { id: 'ok', condition: { path: 'body.size', operator: '>', value: 0 }, bill: true },
  ]
  const spec = { ...asyncConfig.executionConfig, billingBranches }
  expect(apiBillingPreview(asyncConfig, spec).basis).toBe('STEP_RESPONSE')
  expect(apiBillingPreview(after, spec).basis).toBe('BRANCH')
  expect(apiBillingPreview({ billingCondition: '{"billingMode":"QUERY"}' }).basis).toBe('QUERY')
  expect(apiBillingPreview({ unitPrice: 1 }).basis).toBe('OFF')
  expect(apiBillingPreview({ billingItemCode: 'CALL' }).basis).toBe('QUERY')
  expect(apiBillingPreview({ billingCondition: { path: 'body.score', operator: '>', value: 0 } }).basis).toBe('HIT')
  expect(apiBillingPreview({ billingCondition: '{bad' }).basis).toBe('INVALID')
  const wrapper = apiPreview({ snapshot: { ...after, executionConfig: { version: 2, billingBranches } } }, vi.fn())
  const billing = wrapper.get('[data-section=billing]')
  expect(billing.text()).toContain('条件分支计费')
  expect(billing.text()).toContain('全部未命中时不计费')
  expect(billing.text()).not.toContain('查得计费')
  expect(billing.findAll('.entry').filter(row => row.text().includes('计费结果') && !row.find('.billing-mode').exists())
    .map(row => row.get('.right').text())).toEqual(['不计费','计费'])
  wrapper.unmount()
})

test('按条件组装响应与按条件返回异常兜底分开呈现，保留按顺序取首个匹配的含义', () => {
  const wrapper = apiPreview({ snapshot: fixtures.samples.EXTERNAL_API.after }, vi.fn())
  const response = wrapper.get('[data-section=response]')
  expect(response.text()).toContain('首个命中')
  expect(response.text()).toContain('未查得记录')
  expect(response.text()).toContain('response.body.message')
  const exceptions = wrapper.get('[data-section=exceptions]')
  expect(exceptions.text()).toContain('errorMessage')
  expect(exceptions.text()).toContain('稍后重试')
  expect(exceptions.text()).toContain('转人工复核')
  expect(exceptions.text()).not.toContain('重试间隔')
  expect(wrapper.get('[data-section=retryRules]').text()).toContain('服务繁忙')
  expect(wrapper.get('[data-section=billing]').text()).toContain('查得条件')
  wrapper.unmount()
})

test('分支重新排序按分支 ID 识别顺序变化，JSON 字符串与对象等价，损坏配置发出提示', () => {
  const a = { id: 'A', name: '通过', condition: { path: 'body.result', operator: '==', value: 'YES' } }
  const b = { id: 'B', name: '其他' }
  const data = api([], { responseBranches: [a,b] })
  const same = { ...data, executionConfig: JSON.stringify(data.executionConfig) }
  expect(compareExternalRows(configRows(data), configRows(same)).every(r => r.status === 'same')).toBe(true)
  const changed = compareExternalRows(configRows(data), configRows(api([], { responseBranches: [b,a] })))
  expect(changed.some(r => r.status === 'changed' && r.right.label.includes('顺序'))).toBe(true)
  expect(buildExternalPreview({ executionConfig: '{bad' }, 'EXTERNAL_API').warning).toBeTruthy()
})

test('历史记录不推测发送或计费，保留明确为零及未发送的证据', () => {
  const wrapper = mount(ExternalExchange, { props: { mode: 'history', data: { requestMethod: 'GET', costTimeMs: 0 } } })
  expect(wrapper.text()).toContain('0 ms')
  expect(wrapper.text()).not.toContain('已发送')
  expect(wrapper.text()).not.toContain('已计费')
  wrapper.unmount()
})

test('缓存键按取值顺序展示路径，保留大小写、数组下标及重复字段，不展示原始配置', () => {
  const cacheKeyConfig = JSON.stringify({ components: [
    { path: 'Applicant.ID', sourcePath: 'unused' }, { path: ' ', sourcePath: 'items[0].code' }, 'Applicant.ID',
  ] })
  const wrapper = mount(ResourceVersionPreview, { ...options, props: {
    resourceType: 'EXTERNAL_API', snapshot: { responseCacheSeconds: 600, cacheKeyConfig },
  } })
  const section = wrapper.get('[data-section="cache"]')
  expect(section.findAll('.cache-key-path').map(el => el.text())).toEqual(['Applicant.ID', 'items[0].code', 'Applicant.ID'])
  expect(section.text()).not.toContain('components')
  expect(section.text()).not.toContain('unused')
  expect(section.find('.structured').exists()).toBe(false)
  wrapper.unmount()
})

test('缓存键留空使用全部参数，已配置但不可用的路径不冒充默认键', async () => {
  const wrapper = mount(ResourceVersionPreview, { ...options, props: {
    resourceType: 'EXTERNAL_API', snapshot: { responseCacheSeconds: 600 },
  } })
  expect(wrapper.text()).toContain('全部请求参数')
  for (const cacheKeyConfig of [null, ' ', { components: [] }, { components: ['OK', {}] }, '{bad']) {
    await wrapper.setProps({ snapshot: { responseCacheSeconds: 600, cacheKeyConfig } })
    if (cacheKeyConfig == null || cacheKeyConfig === ' ') {
      expect(wrapper.text()).toContain('全部请求参数')
    } else {
      expect(wrapper.text()).not.toContain('全部请求参数')
      expect(wrapper.get('[data-section="cache"]').text()).toContain('缓存键配置异常')
      expect(wrapper.text()).not.toContain('{bad')
    }
  }
  wrapper.unmount()
})

test('不同缓存键写法按实际字段比较，调换顺序算作修改', () => {
  const keys = components => configRows({ responseCacheSeconds: 600, cacheKeyConfig: { components } })
  const left = keys([{ path: 'User.ID' }, 'region'])
  const same = keys(['User.ID', { sourcePath: 'region' }])
  const reversed = keys(['region', 'User.ID'])
  expect(compareExternalRows(left, same).map(row => row.status)).toEqual(['same', 'same'])
  expect(compareExternalRows(left, reversed).map(row => row.status)).toEqual(['same', 'changed'])
})

test('缓存键对比只标出增删路径，保留未变的重复字段', () => {
  const snapshot = components => ({ cacheKeyConfig: { components } })
  const wrapper = mount(ResourceVersionPreview, { ...options, props: {
    resourceType: 'EXTERNAL_API', comparing: true,
    original: snapshot(['Applicant.ID', 'channel', 'Applicant.ID']),
    snapshot: snapshot(['Applicant.ID', 'region', 'limit', 'Applicant.ID']),
  } })
  const cache = wrapper.get('[data-section="cache"]')
  expect(cache.findAll('.left del').map(el => el.text())).toEqual(['channel'])
  expect(cache.findAll('.right ins').map(el => el.text())).toEqual(['region', 'limit'])
  expect(cache.findAll('.right .cache-key-path').map(el => el.text())).toEqual(['Applicant.ID', 'region', 'limit', 'Applicant.ID'])
  wrapper.unmount()
})

test('回溯明确说明因缓存键不完整而跳过缓存', () => {
  const wrapper = mount(ExternalExchange, { props: { mode: 'history', data: { cacheStatus: 'CACHE_KEY_INCOMPLETE' } } })
  expect(wrapper.text()).toContain('缓存键不完整，已跳过缓存')
  expect(wrapper.text()).not.toContain('CACHE_KEY_INCOMPLETE')
  wrapper.unmount()
})

test('多步请求预览区分回调、待补样例和未发送，敏感报文不进入摘要', () => {
  const data = { networkCalled: false, steps: {
    submit: { type: 'HTTP', request: { method: 'POST', url: '/submit', headers: { Authorization: 'never-show-this' }, body: { a: false, b: 0 } } },
    poll: { type: 'HTTP', validationError: '缺少任务号样例' },
    notice: { type: 'CALLBACK', callback: { url: '/notify' }, sampleOnly: true },
  } }
  const wrapper = mount(ExternalExchange, { props: { mode: 'preview', data } })
  expect(wrapper.text()).toContain('未发送')
  expect(wrapper.text()).toContain('回调')
  expect(wrapper.text()).toContain('缺少任务号样例')
  expect(wrapper.text()).toContain('false')
  expect(wrapper.text()).not.toContain('never-show-this')
  wrapper.unmount()
})

test('演示的三个 V2 快照都符合页面的字段与分支校验', () => {
  const { after, asyncConfig, oldAsync } = fixtures.samples.EXTERNAL_API
  for (const config of [after, asyncConfig, oldAsync]) {
    expect(validateExecution(config.executionConfig, config.requestMode)).toBe('')
  }
})

test('响应按真实分支 ID 匹配，未命中、重名及整体输出保留原值', async () => {
  const branches = [
    { id: '1', name: '正常', mode: 'FIELDS', outputFields: [{ id: 'a', path: 'other', value: true }] },
    { id: '2', name: '正常', mode: 'VALUE', outputPath: 'actual', value: 0 },
  ]
  const wrapper = mount(ExternalResponse, { props: { branches, data: { responseBranchId: '2', networkCalled: false,
    response: { body: { AccessToken: 'hidden', score: 0 } }, body: false } } })
  expect(wrapper.find('.mapping-row').text()).toContain('actual')
  expect(wrapper.text()).not.toContain('other')
  expect(wrapper.text()).not.toContain('hidden')
  const output = () => wrapper.findAllComponents(PreviewCodeEditor).find(editor => editor.props('label') === '组装结果 · body')
  expect(output().props('value')).toBe('false')
  expect(output().props('language')).toBe('json')
  await wrapper.setProps({ data: { body: null } })
  expect(wrapper.text()).toContain('未记录命中分支')
  expect(wrapper.find('.mapping-row').exists()).toBe(false)
  expect(output().props('value')).toBe('null')
  expect(wrapper.findAllComponents(PreviewCodeEditor)).toHaveLength(1)
  expect(wrapper.get('.bodies').text()).toContain('未记录')
  wrapper.unmount()
})

test('组装结果从原始键和数组下标定位，零、假和空值不被当成缺失', () => {
  const paths = ['["field.with.dot"]', 'items[0].flag', 'items[1].flag', 'notThere']
  const wrapper = mount(ExternalResponse, { props: {
    branches: [{ id: 'a', mode: 'FIELDS', outputFields: paths.map(path => ({ path, value: 123 })) }],
    data: { responseBranchId: 'a', body: { 'field.with.dot': 0, items: [{ flag: false }, { flag: null }] } },
  } })
  expect(wrapper.findAll('.assembled-value').map(el => el.text())).toEqual(['= 0', '= false', '= null'])
  expect(wrapper.findAll('.unresolved')).toHaveLength(1)
  wrapper.unmount()
})

test('编辑预览只保留公开鉴权协议，不在抽屉状态存储密钥或嵌套凭据', () => {
  const form = {
    authType: 'TOKEN_API', authConfig: JSON.stringify({ tokenUrl: 'https://demo.test/auth?token=private-1',
      tokenPath: 'payload.Token', tokenResponseScript: 'private-2', body: { value: 'private-3' } }),
    headerConfig: '{"X-Credential":"private-4"}',
    executionConfig: JSON.stringify({ version: 2, steps: [{ id: 'post', type: 'HTTP',
      authApiConfig: '{"password":"private-5"}', responseSample: { score: 0, token: 'private-6' } }] }),
  }
  const before = JSON.stringify(form)
  const preview = externalFormSnapshot(form)
  expect(JSON.stringify(preview)).not.toContain('private-')
  expect(preview.authConfig.tokenPath).toBe('payload.Token')
  expect(preview._secretConfigured['/authConfig']).toBe(true)
  expect(preview.executionConfig.steps[0].responseSample.score).toBe(0)
  expect(JSON.stringify(form)).toBe(before)
})

test('步骤预览按步骤 ID 隔离同名分支结果，保留样例中的零值、空值和布尔假', async () => {
  let finish
  const post = vi.spyOn(request, 'post').mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    .mockResolvedValueOnce({ data: { stepId: 'second', responseBranchId: 'same', body: false } })
  try {
    const vm = { config: { version: 2 }, apiConfig: { id: 10 }, responseSequence: 0 }
    const preview = ApiExecutionEditor.methods.previewResponse.bind(vm)
    const first = preview(null, { id: 'first', responseSample: 0 })
    await preview({ id: 'same', sample: null }, { id: 'second', responseSample: { score: 9 } })
    finish({ data: { stepId: 'first', responseBranchId: 'same', body: 123 } })
    await first
    expect(post.mock.calls.map(args => [args[1].stepId, args[1].sample.body])).toEqual([['first',0],['second',null]])
    expect(vm.responseStepId).toBe('second')
    expect(JSON.parse(vm.responsePreview)).toEqual({ stepId: 'second', responseBranchId: 'same', body: false })
  } finally { post.mockRestore() }
})

test('后返回的旧样例预览不能覆盖刚选择的分支', async () => {
  let finish
  const post = vi.spyOn(request, 'post').mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    .mockResolvedValueOnce({ data: { responseBranchId: 'second', body: 0 } })
  try {
    const vm = { config: { version: 2 }, apiConfig: { id: 9 }, responseSequence: 0 }
    const preview = ApiExecutionEditor.methods.previewResponse.bind(vm)
    const first = preview({ sample: { source: 1 } })
    await preview({ sample: false })
    finish({ data: { responseBranchId: 'first' } })
    await first
    expect(JSON.parse(vm.responsePreview)).toEqual({ responseBranchId: 'second', body: 0 })
    expect(post.mock.calls[1][1].sample.body).toBe(false)
  } finally { post.mockRestore() }
})

test('外数阶段按保留顺序定位，赋值可读，切换记录后不残留旧值', async () => {
  const wrapper = mount(ExternalCallTrace, { props: { steps: [
    { type: 'REQUEST_INPUT', label: '规则请求入参', status: 'SUCCESS' },
    { type: 'API_ASSIGNMENT', label: '写入评分', refType: 'VARIABLE', refId: 33, refCode: 'Score', value: 0, status: 'SUCCESS' },
  ] } })
  const buttons = wrapper.findAll('.external-stages button')
  expect(buttons).toHaveLength(2)
  await buttons[1].trigger('click')
  expect(buttons[1].attributes('aria-pressed')).toBe('true')
  expect(wrapper.find('.external-call-trace-step.is-current').text()).toContain('写入评分')
  await wrapper.setProps({ steps: [] })
  expect(wrapper.text()).not.toContain('写入评分')
  wrapper.unmount()
})
