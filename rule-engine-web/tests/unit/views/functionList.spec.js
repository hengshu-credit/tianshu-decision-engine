// tests/unit/views/functionList.spec.js
import { shallowMount } from '@test-utils'
import { h, nextTick } from 'vue'

// 直接 import API 模块（依赖 setup.js 的预置 mock）
import * as functionApi from '@/api/function'
import * as projectApi from '@/api/project'
import FunctionList from '@/views/function/FunctionList.vue'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import fs from 'fs'
import path from 'path'

afterEach(() => { vi.clearAllMocks() })

// ─── Mock 数据 ───────────────────────────────────────────
function mockFunctions() {
  return [
    { id: 1, funcCode: 'calculateTax', funcName: '计算税额', funcType: 'QL_EXPRESS', projectId: 1, projectName: '项目A', scope: 'PROJECT', status: 1 },
    { id: 2, funcCode: 'getRiskLevel', funcName: '获取风险等级', funcType: 'JAVA_CLASS', projectId: 1, projectName: '项目A', scope: 'PROJECT', status: 1 },
    { id: 3, funcCode: 'getCurrentTime', funcName: '获取当前时间', funcType: 'SPRING_BEAN', projectId: 0, projectName: '—', scope: 'GLOBAL', status: 0 }
  ]
}

function mockProjects() {
  return [
    { id: 1, projectName: '项目A', projectCode: 'project_a' },
    { id: 2, projectName: '项目B', projectCode: 'project_b' }
  ]
}

// ─── 工具函数 ─────────────────────────────────────────────


function makeStub(tag) {
  return { render: () => h(tag) }
}

async function mountWithCurrentMocks() {
  const wrapper = shallowMount(FunctionList, {
    mocks: {
      $route: { params: {} },
      $router: { push: vi.fn(), replace: vi.fn() },
      $confirm: vi.fn().mockResolvedValue(),
      $message: { success: vi.fn(), warning: vi.fn(), error: vi.fn() }
    },
    stubs: {
      'el-form': makeStub('form'), 'el-form-item': makeStub('div'),
      'el-select': makeStub('select'), 'el-option': makeStub('option'),
      'el-input': makeStub('input'), 'el-button': makeStub('button'),
      'el-tag': makeStub('span'), 'el-table': makeStub('table'),
      'el-table-column': makeStub('td'), 'el-tabs': makeStub('div'),
      'el-tab-pane': makeStub('div'), 'el-dialog': makeStub('div'),
      'el-card': makeStub('div'), 'el-pagination': makeStub('div'),
      'el-switch': makeStub('span'), 'el-loading': makeStub('div'),
      'el-textarea': makeStub('textarea'), 'el-divider': makeStub('hr'),
      'el-alert': makeStub('div'), 'el-radio': makeStub('span'),
      'el-radio-group': makeStub('div'), 'el-upload': makeStub('div'),
      'el-input-number': makeStub('input'), 'el-tooltip': makeStub('span'),
      'el-option-group': makeStub('optgroup')
    }
  })

  await nextTick()
  await new Promise(r => setTimeout(r, 100))
  return wrapper
}

async function mountAndWait() {
  projectApi.listProjects.mockResolvedValueOnce({ data: { records: mockProjects() } })
  functionApi.listFunctions.mockResolvedValueOnce({ data: { records: mockFunctions(), total: 3 } })
  return mountWithCurrentMocks()
}

// ─── 测试用例 ─────────────────────────────────────────────
describe('FunctionList — 初始化与数据加载', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('mounted 后调用 listProjects', () => {
    expect(projectApi.listProjects).toHaveBeenCalled()
  })

  test('mounted 后调用 listFunctions', () => {
    expect(functionApi.listFunctions).toHaveBeenCalled()
  })

  test('funcList 数据正确赋值', () => {
    expect(wrapper.vm.funcList).toBeInstanceOf(Array)
    expect(wrapper.vm.funcList.length).toBe(3)
  })

  test('total 正确赋值', () => {
    expect(wrapper.vm.total).toBe(3)
  })

  test('loading 初始值为 false', () => {
    expect(wrapper.vm.loading).toBe(false)
  })
})

describe('FunctionList — 标签方法', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('implTypeLabel 返回正确的标签', () => {
    expect(wrapper.vm.implTypeLabel('SCRIPT')).toBe('脚本')
    expect(wrapper.vm.implTypeLabel('JAVA')).toBe('Java类')
    expect(wrapper.vm.implTypeLabel('BEAN')).toBe('Bean')
    expect(wrapper.vm.implTypeLabel('UNKNOWN')).toBe('UNKNOWN')
    expect(wrapper.vm.implTypeLabel(null)).toBe(null)
  })

  test('scopeLabel 返回正确的范围标签', () => {
    expect(wrapper.vm.scopeLabel('GLOBAL')).toBe('全局')
    expect(wrapper.vm.scopeLabel('PROJECT')).toBe('项目级')
    expect(wrapper.vm.scopeLabel('UNKNOWN')).toBe('项目级')
  })

  test('parseParams 正确解析 JSON', () => {
    expect(wrapper.vm.parseParams('[{"a":1}]')).toEqual([{ a: 1 }])
    expect(wrapper.vm.parseParams('not json')).toEqual([])
  })

  test('函数列表格式化并展示更新时间', () => {
    expect(wrapper.vm.formatUpdateTime('2026-07-19T20:30:45')).toBe('2026-07-19 20:30:45')
    expect(wrapper.vm.formatUpdateTime(null)).toBe('—')

    const source = fs.readFileSync(path.resolve(process.cwd(), 'src/views/function/FunctionList.vue'), 'utf8')
    const functionTableStart = source.lastIndexOf('<el-table', source.indexOf(':data="funcList"'))
    const functionTable = source.slice(functionTableStart, source.indexOf('</el-table>', functionTableStart))
    expect(functionTable).toContain('label="更新时间"')
    expect(functionTable).toContain('formatUpdateTime(row.updateTime)')
  })
})

describe('FunctionList 项目筛选交互', () => {
  test('顶部注册并绑定项目编码和项目名称筛选组件', () => {
    const source = fs.readFileSync(path.resolve(__dirname, '../../../src/views/function/FunctionList.vue'), 'utf8')

    expect(FunctionList.components.ProjectFilterSelect).toBe(ProjectFilterSelect)
    expect(source).toContain('field="projectCode"')
    expect(source).toContain('field="projectName"')
  })
})

describe('FunctionList — 筛选与搜索', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('queryProjectCode 模糊匹配', () => {
    wrapper.vm.projectList = mockProjects()
    wrapper.vm.queryProjectCode('project_a')
    expect(wrapper.vm.filteredProjectCodes.length).toBe(1)
  })

  test('queryProjectCode 空查询返回全部', () => {
    wrapper.vm.projectList = mockProjects()
    wrapper.vm.queryProjectCode('')
    expect(wrapper.vm.filteredProjectCodes.length).toBe(2)
  })

  test('queryProjectName 模糊匹配', () => {
    wrapper.vm.projectList = mockProjects()
    wrapper.vm.queryProjectName('项目A')
    expect(wrapper.vm.filteredProjectNames.length).toBe(1)
  })

  test('handleQuery 重置页码并重新加载', async () => {
    wrapper.vm.qp.pageNum = 5
    functionApi.listFunctions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    wrapper.vm.handleQuery()
    await nextTick()
    expect(wrapper.vm.qp.pageNum).toBe(1)
  })

  test('resetQuery 重置所有查询条件', () => {
    wrapper.vm.qp.scope = 'GLOBAL'
    wrapper.vm.qp.implType = 'SCRIPT'
    functionApi.listFunctions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    wrapper.vm.resetQuery()
    expect(wrapper.vm.qp.scope).toBe('')
    expect(wrapper.vm.qp.implType).toBe('')
    expect(wrapper.vm.qp.funcCode).toBe('')
  })
})

describe('FunctionList — 函数操作', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('脚本目录独立于分页筛选，切换作用域后丢弃上个项目迟到的声明', async () => {
    let finishProjectRead
    const builtin = { id: '51', funcCode: 'numMax', funcName: '两数最大值', returnType: 'NUMBER' }
    functionApi.listAllFunctionsByProject
      .mockImplementationOnce(() => new Promise(resolve => { finishProjectRead = resolve }))
      .mockResolvedValueOnce({ data: [builtin] })
    wrapper.vm.handleEdit({ id: '1', implType: 'SCRIPT', projectId: '17', scope: 'PROJECT' })
    await nextTick()
    expect(functionApi.listAllFunctionsByProject).toHaveBeenCalledWith('17')
    wrapper.vm.editForm.scope = 'GLOBAL'
    await nextTick()
    await nextTick()
    expect(functionApi.listAllFunctionsByProject).toHaveBeenCalledWith(0)
    finishProjectRead({ data: [{ id: '66', funcCode: 'projectOnly', funcName: '仅项目可见', returnType: 'STRING' }] })
    await nextTick()
    expect(wrapper.vm.scriptFunctions).toEqual([builtin])
    expect(wrapper.vm.funcList.map(fn => fn.funcCode)).not.toContain('numMax')
  })

  test('handleCreate 打开创建弹窗并设置默认值', () => {
    wrapper.vm.handleCreate()
    expect(wrapper.vm.dialogVisible).toBe(true)
    expect(wrapper.vm.editForm.implType).toBe('SCRIPT')
    expect(wrapper.vm.editForm.status).toBe(1)
  })

  test('handleEdit 填充编辑表单', () => {
    const row = { id: 1, funcCode: 'calculateTax', funcName: '计算税额', implType: 'SCRIPT', scope: 'PROJECT' }
    wrapper.vm.handleEdit(row)
    expect(wrapper.vm.dialogVisible).toBe(true)
    expect(wrapper.vm.editForm.id).toBe(1)
    expect(wrapper.vm.editForm.funcName).toBe('计算税额')
  })

  test('handleEdit 解析 paramsJson', () => {
    const row = { id: 1, funcName: '测试函数', implType: 'SCRIPT', paramsJson: '[{"name":"x","type":"STRING"}]' }
    wrapper.vm.handleEdit(row)
    expect(wrapper.vm.editParams.length).toBe(1)
    expect(wrapper.vm.editParams[0].name).toBe('x')
  })

  test('handleEdit 空 paramsJson 时有默认参数行', () => {
    const row = { id: 1, funcName: '测试函数', implType: 'SCRIPT' }
    wrapper.vm.handleEdit(row)
    expect(wrapper.vm.editParams.length).toBeGreaterThan(0)
    expect(wrapper.vm.editParams[0].name).toBe('')
  })

  test('handleTestFunction 生成测试入参并调用测试 API', async () => {
    const row = {
      id: 5,
      funcCode: 'calculateTax',
      funcName: '计算税额',
      paramsJson: '[{"name":"amount","type":"NUMBER"},{"name":"enabled","type":"BOOLEAN"},{"name":"tags","type":"LIST"}]'
    }
    wrapper.vm.handleTestFunction(row)

    expect(wrapper.vm.functionTestVisible).toBe(true)
    expect(JSON.parse(wrapper.vm.functionTestParamsText)).toEqual({
      amount: 0,
      enabled: false,
      tags: []
    })

    functionApi.testFunction.mockResolvedValueOnce({ data: { success: true, result: 12.3 } })
    await wrapper.vm.doTestFunction()

    expect(functionApi.testFunction).toHaveBeenCalledWith(5, { amount: 0, enabled: false, tags: [] })
    expect(JSON.parse(wrapper.vm.functionTestResultText).result).toBe(12.3)
  })

  test('编辑弹窗测试未保存脚本时传入当前正文和参数，不更新生效版本', async () => {
    wrapper.vm.handleEdit({ id: 7, scope: 'GLOBAL', implType: 'SCRIPT', funcName: '回显', funcCode: 'sampleEcho',
      implScript: 'return value;', paramsJson: '[{"name":"value","type":"NUMBER"}]' })
    wrapper.vm.editForm.implScript = 'return value + 2;'
    wrapper.vm.testCurrentScript()
    wrapper.vm.functionTestParamsText = '{"value":3}'
    functionApi.testFunctionScript.mockResolvedValueOnce({ data: { success: true, result: 5 } })
    await wrapper.vm.doTestFunction()
    expect(functionApi.testFunctionScript).toHaveBeenCalledWith(expect.objectContaining({ implScript: 'return value + 2;' }), { value: 3 })
    expect(JSON.parse(wrapper.vm.functionTestResultText).result).toBe(5)
    expect(functionApi.updateFunction).not.toHaveBeenCalled()
  })

  test('handleTestFunction 优先使用参数 example 生成复杂函数测试入参', () => {
    const row = {
      id: 6,
      funcCode: 'jsonSum',
      funcName: 'JSONPath 求和',
      paramsJson: JSON.stringify([
        {
          name: 'json',
          type: 'OBJECT',
          example: {
            orders: [
              { status: 'SUCCESS', amount: 12.5 },
              { status: 'FAIL', amount: 3 },
              { status: 'SUCCESS', amount: 7.5 }
            ]
          }
        },
        { name: 'path', type: 'STRING', example: "$.orders[?(@.status='SUCCESS')].amount" }
      ])
    }

    wrapper.vm.handleTestFunction(row)

    expect(JSON.parse(wrapper.vm.functionTestParamsText)).toEqual({
      json: {
        orders: [
          { status: 'SUCCESS', amount: 12.5 },
          { status: 'FAIL', amount: 3 },
          { status: 'SUCCESS', amount: 7.5 }
        ]
      },
      path: "$.orders[?(@.status='SUCCESS')].amount"
    })
  })

  test('随机函数在线测试省略开闭参数时按闭区间传递', async () => {
    const row = {
      id: 7,
      funcCode: 'randomInt',
      funcName: '随机整数'
    }
    wrapper.vm.handleTestFunction(row)
    wrapper.vm.functionTestParamsText = JSON.stringify({ lower: 1, upper: 3 })
    functionApi.testFunction.mockResolvedValueOnce({ data: { success: true, result: 2 } })

    await wrapper.vm.doTestFunction()

    expect(functionApi.testFunction).toHaveBeenCalledWith(7, {
      lower: 1,
      upper: 3,
      includeLower: true,
      includeUpper: true
    })
  })

  test('随机函数在线测试不传参数时使用默认闭区间', async () => {
    const row = {
      id: 8,
      funcCode: 'randomDecimal',
      funcName: '随机小数'
    }
    wrapper.vm.handleTestFunction(row)
    wrapper.vm.functionTestParamsText = '{}'
    functionApi.testFunction.mockResolvedValueOnce({ data: { success: true, result: 0.5 } })

    await wrapper.vm.doTestFunction()

    expect(functionApi.testFunction).toHaveBeenCalledWith(8, {
      lower: 0,
      upper: 1,
      includeLower: true,
      includeUpper: true
    })
  })

  test('handleDelete 调用删除 API', async () => {
    functionApi.deleteFunction.mockResolvedValueOnce({ data: true })
    const row = { id: 99, funcName: '测试函数' }
    // $confirm 必须 resolve，handleDelete 是 async 并 await 它
    wrapper.vm.$confirm = vi.fn().mockResolvedValue()
    wrapper.vm.handleDelete(row)
    await nextTick()
    await new Promise(r => setTimeout(r, 50)) // 等待 async handleDelete 完成
    expect(functionApi.deleteFunction).toHaveBeenCalledWith(99)
  })

  test('保存失败展示后端错误信息并保留编辑弹窗', async () => {
    wrapper.vm.handleCreate()
    wrapper.vm.editForm.funcCode = 'badFunction'
    wrapper.vm.editForm.funcName = '错误函数'
    functionApi.createFunction.mockRejectedValueOnce(new Error('函数编码已存在'))

    await wrapper.vm.handleSave()

    expect(wrapper.vm.$message.error).toHaveBeenCalledWith('函数编码已存在')
    expect(wrapper.vm.dialogVisible).toBe(true)
  })

  test('损坏的旧参数JSON不能在编辑后静默保存为零参函数', async () => {
    wrapper.vm.handleEdit({ id: 9, scope: 'GLOBAL', funcCode: 'bad', funcName: '参数损坏', implType: 'SCRIPT', paramsJson: 'not-json' })
    await wrapper.vm.handleSave()
    expect(functionApi.updateFunction).not.toHaveBeenCalled()
    expect(wrapper.vm.dialogVisible).toBe(true)
  })

  test('只填了类型或中文名的参数不能被过滤成零参', async () => {
    wrapper.vm.handleCreate()
    wrapper.vm.editForm.funcCode = 'probe'; wrapper.vm.editForm.funcName = '金额函数'
    wrapper.vm.editParams = [{ name: '', type: 'NUMBER', label: '金额' }]
    await wrapper.vm.handleSave()
    expect(functionApi.createFunction).not.toHaveBeenCalled()
    expect(wrapper.vm.dialogVisible).toBe(true)
  })

  test('已部署实现不存在所选精确签名时不生成审批草稿', async () => {
    wrapper.vm.handleCreate()
    Object.assign(wrapper.vm.editForm, { funcCode: 'probe', funcName: '金额函数', implType: 'JAVA', implClass: 'example.Methods', implMethod: 'choose' })
    wrapper.vm.editParams = [{ name: 'amount', type: 'NUMBER', javaType: 'long', label: '金额' }]
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: { status: 'AVAILABLE', valid: false, message: '不存在 choose(long)', methods: [] } })
    await wrapper.vm.handleSave()
    expect(functionApi.createFunction).not.toHaveBeenCalled()
    expect(wrapper.vm.dialogVisible).toBe(true)
  })

  test('保存失败优先保留后端响应错误信息', async () => {
    wrapper.vm.handleCreate()
    wrapper.vm.editForm.funcCode = 'referencedFunction'
    wrapper.vm.editForm.funcName = '被引用函数'
    functionApi.createFunction.mockRejectedValueOnce({
      message: 'Request failed with status code 409',
      response: { data: { message: '函数编码已被项目规则占用' } }
    })

    await wrapper.vm.handleSave()

    expect(wrapper.vm.$message.error).toHaveBeenCalledWith('函数编码已被项目规则占用')
  })

  test('删除 API 失败展示后端错误，用户取消不报错', async () => {
    const row = { id: 99, funcName: '测试函数' }
    wrapper.vm.$confirm = vi.fn().mockResolvedValue()
    functionApi.deleteFunction.mockRejectedValueOnce(new Error('函数仍被规则引用'))

    await wrapper.vm.handleDelete(row)

    expect(wrapper.vm.$message.error).toHaveBeenCalledWith('函数仍被规则引用')

    wrapper.vm.$message.error.mockClear()
    wrapper.vm.$confirm = vi.fn().mockRejectedValue('cancel')
    await wrapper.vm.handleDelete(row)
    expect(wrapper.vm.$message.error).not.toHaveBeenCalled()
  })

  test('快速切换为单版本预览后不被迟到的对比结果覆盖', async () => {
    let finish
    functionApi.compareVersions.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const old = { version: 1, functionJson: '{"funcName":"旧函数"}' }
    const current = { version: 2, functionJson: '{"funcName":"现行函数"}' }
    functionApi.listVersions.mockResolvedValueOnce({ data: [current, old] })
    await wrapper.vm.openVersionDialog({ id: 1 })
    const comparing = wrapper.vm.compareSelectedVersions()
    wrapper.vm.viewVersion(old)
    finish({ data: { left: old, right: current } })
    await comparing
    expect(wrapper.vm.versionCompare).toBeNull()
    expect(wrapper.vm.versionPreview).toEqual(old)
  })

  test('函数版本可以任意选择左右版本并显示具体内容差异', async () => {
    functionApi.listVersions.mockResolvedValueOnce({ data: [{ version: 2, functionJson: '{"a":2}' }, { version: 1, functionJson: '{"a":1}' }] })
    functionApi.compareVersions.mockResolvedValueOnce({ data: {
      left: { version: 1, functionJson: '{"a":1}' },
      right: { version: 2, functionJson: '{"a":2}' },
      functionChanged: true
    } })

    await wrapper.vm.openVersionDialog({ id: 1 })
    wrapper.vm.versionCompareLeft = 1
    wrapper.vm.versionCompareRight = 2
    await wrapper.vm.compareSelectedVersions()

    expect(wrapper.vm.versionVisible).toBe(true)
    expect(functionApi.listVersions).toHaveBeenCalledWith(1)
    expect(functionApi.compareVersions).toHaveBeenCalledWith(1, 1, 2)
    expect(wrapper.vm.versionCompare.functionChanged).toBe(true)
    expect(wrapper.vm.versionCompare.left.functionJson).toBe('{"a":1}')
  })
})

describe('FunctionList — 边界情况', () => {
  test('没有项目上下文时也展示真正的函数空状态', async () => {
    projectApi.listProjects.mockResolvedValueOnce({ data: { records: [] } })
    functionApi.listFunctions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    const wrapper = await mountWithCurrentMocks()

    expect(wrapper.vm.currentProjectId).toBe(null)
    expect(wrapper.text()).toContain('暂无自定义函数')
    wrapper.unmount()
  })

  test('已设置筛选但无结果时提示调整或重置而不误报系统无函数', async () => {
    projectApi.listProjects.mockResolvedValueOnce({ data: { records: [] } })
    functionApi.listFunctions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    const wrapper = await mountWithCurrentMocks()

    wrapper.vm.qp.funcCode = 'NO_SUCH_FUNCTION'
    await wrapper.vm.$nextTick()

    expect(wrapper.text()).toContain('未找到符合当前筛选条件的函数')
    expect(wrapper.text()).not.toContain('暂无自定义函数')
    wrapper.unmount()
  })

  test('项目和函数加载失败分别保留可见错误信息', async () => {
    projectApi.listProjects.mockRejectedValueOnce(new Error('项目服务不可用'))
    functionApi.listFunctions.mockRejectedValueOnce(new Error('函数服务不可用'))
    const wrapper = await mountWithCurrentMocks()

    expect(wrapper.vm.projectLoadError).toBe('项目服务不可用')
    expect(wrapper.vm.functionLoadError).toBe('函数服务不可用')
    expect(wrapper.text()).toContain('项目服务不可用')
    expect(wrapper.text()).toContain('函数服务不可用')
    wrapper.unmount()
  })

  test('无错误详情时加载和操作使用安全兜底文案', async () => {
    projectApi.listProjects.mockRejectedValueOnce({})
    functionApi.listFunctions.mockRejectedValueOnce({})
    const wrapper = await mountWithCurrentMocks()

    expect(wrapper.vm.projectLoadError).toBe('加载项目列表失败')
    expect(wrapper.vm.functionLoadError).toBe('加载函数列表失败')

    wrapper.vm.handleCreate()
    wrapper.vm.editForm.funcCode = 'fallbackFunction'
    wrapper.vm.editForm.funcName = '兜底函数'
    functionApi.createFunction.mockRejectedValueOnce({})
    await wrapper.vm.handleSave()
    expect(wrapper.vm.$message.error).toHaveBeenCalledWith('保存函数失败')
    wrapper.unmount()
  })

  test('funcList 为空数组不报错', async () => {
    projectApi.listProjects.mockResolvedValueOnce({ data: { records: [] } })
    functionApi.listFunctions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    const wrapper = shallowMount(FunctionList, {
      mocks: {
        $route: { params: {} },
        $router: { push: vi.fn(), replace: vi.fn() },
        $confirm: vi.fn().mockResolvedValue(),
        $message: { success: vi.fn(), warning: vi.fn(), error: vi.fn() }
      },
      stubs: {
        'el-form': makeStub('form'), 'el-form-item': makeStub('div'),
        'el-select': makeStub('select'), 'el-option': makeStub('option'),
        'el-input': makeStub('input'), 'el-button': makeStub('button'),
        'el-tag': makeStub('span'), 'el-table': makeStub('table'),
        'el-table-column': makeStub('td'), 'el-dialog': makeStub('div'),
        'el-pagination': makeStub('div'), 'el-loading': makeStub('div'),
        'el-textarea': makeStub('textarea')
      }
    })
    await nextTick()
    await new Promise(r => setTimeout(r, 100))
    expect(wrapper.vm.funcList).toEqual([])
    wrapper.unmount()
  })

  test('initial loading is false', async () => {
    const wrapper = await mountAndWait()
    expect(wrapper.vm.loading).toBe(false)
    wrapper.unmount()
  })

  test('initial funcList is empty array before load', async () => {
    projectApi.listProjects.mockResolvedValueOnce({ data: { records: [] } })
    functionApi.listFunctions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    const wrapper = shallowMount(FunctionList, {
      mocks: {
        $route: { params: {} },
        $router: { push: vi.fn(), replace: vi.fn() },
        $confirm: vi.fn().mockResolvedValue(),
        $message: { success: vi.fn(), warning: vi.fn(), error: vi.fn() }
      },
      stubs: {
        'el-form': makeStub('form'), 'el-form-item': makeStub('div'),
        'el-select': makeStub('select'), 'el-option': makeStub('option'),
        'el-input': makeStub('input'), 'el-button': makeStub('button'),
        'el-tag': makeStub('span'), 'el-table': makeStub('table'),
        'el-table-column': makeStub('td'), 'el-dialog': makeStub('div'),
        'el-pagination': makeStub('div'), 'el-loading': makeStub('div'),
        'el-textarea': makeStub('textarea'), 'el-radio': makeStub('span'),
        'el-radio-group': makeStub('div'), 'el-switch': makeStub('span'),
        'el-divider': makeStub('hr'), 'el-tabs': makeStub('div'),
        'el-tab-pane': makeStub('div'), 'el-card': makeStub('div')
      }
    })
    await nextTick()
    await new Promise(r => setTimeout(r, 100))
    expect(wrapper.vm.funcList).toEqual([])
    wrapper.unmount()
  })
})

describe('FunctionList — 精确方法签名', () => {
  let wrapper
  const method = (javaType = 'double') => ({
    signature: `choose(${javaType})`, name: 'choose', displaySignature: `choose(${javaType}) → java.lang.String`,
    available: true, parameters: [{ name: 'amount', javaType, suggestedType: 'NUMBER' }],
  })
  const catalog = (signature = 'choose(double)', extra = {}) => ({
    status: 'AVAILABLE', valid: true, signature, message: '方法已核对', legacySignature: false,
    methods: [method(), method('java.lang.Object')], ...extra,
  })
  beforeEach(async () => {
    functionApi.inspectFunctionMethods.mockReset()
    wrapper = await mountAndWait()
    wrapper.vm.handleCreate()
    Object.assign(wrapper.vm.editForm, { funcCode: 'probe', funcName: '金额函数', implType: 'JAVA', implClass: 'example.Methods' })
  })
  afterEach(() => { wrapper.unmount() })

  test('选择实际重载带出精确类型，保存保留业务参数名和说明', async () => {
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: catalog(null, { valid: false }) })
    await wrapper.vm.loadFunctionMethods()
    wrapper.vm.selectFunctionMethod('choose(double)')
    expect(wrapper.vm.editParams).toEqual([{ name: 'amount', label: '', type: 'NUMBER', javaType: 'double' }])
    wrapper.vm.editParams[0].name = 'Loan_Amount'
    wrapper.vm.editParams[0].label = '贷款金额'
    expect(wrapper.vm.nativeMethodChoices).toHaveLength(2)
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: catalog() })
    functionApi.createFunction.mockResolvedValueOnce({ data: { id: 91 } })
    await wrapper.vm.handleSave()
    expect(JSON.parse(functionApi.createFunction.mock.calls[0][0].paramsJson)).toEqual([
      { name: 'Loan_Amount', label: '贷款金额', type: 'NUMBER', javaType: 'double' },
    ])
    expect(wrapper.vm.$router.push).not.toHaveBeenCalled()
    expect(wrapper.vm.$message.success).toHaveBeenCalledWith(expect.stringContaining('草稿已保存'))
  })

  test('实现未提供参数名时仍显示已选签名，不虚构参数名或当作零参', async () => {
    const selected = { signature: 'max(int,int)', name: 'max', displaySignature: 'max(int, int) → int', available: true,
      parameters: [{ name: null, javaType: 'int', suggestedType: 'NUMBER' }, { name: null, javaType: 'int', suggestedType: 'NUMBER' }] }
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: catalog(null, { valid: false, methods: [selected] }) })
    await wrapper.vm.loadFunctionMethods(); wrapper.vm.selectFunctionMethod(selected.signature)
    expect(wrapper.vm.editParams.map(param => param.name)).toEqual(['', ''])
    expect(wrapper.vm.selectedNativeSignature).toBe('max(int,int)')
    await wrapper.vm.handleSave()
    expect(functionApi.createFunction).not.toHaveBeenCalled()
  })

  test('旧DOUBLE绑定Object明确展示且改说明时不自动迁移重载', async () => {
    const params = [{ name: 'amount', type: 'DOUBLE', label: '金额' }]
    const legacy = catalog('choose(java.lang.Object)', { legacySignature: true })
    functionApi.inspectFunctionMethods.mockResolvedValue({ data: legacy })
    await wrapper.vm.handleEdit({ id: 9, scope: 'GLOBAL', implType: 'JAVA', implClass: 'example.Methods', implMethod: 'choose', funcCode: 'old', funcName: '旧函数', paramsJson: JSON.stringify(params) })
    expect(functionApi.inspectFunctionMethods).toHaveBeenCalledTimes(1)
    expect(wrapper.vm.selectedNativeSignature).toBe('choose(java.lang.Object)')
    expect(wrapper.vm.methodParameterType(0)).toBe('java.lang.Object')
    wrapper.vm.editParams[0].label = '修改后的业务说明'
    functionApi.updateFunction.mockResolvedValueOnce({ data: { id: 92 } })
    await wrapper.vm.handleSave()
    expect(JSON.parse(functionApi.updateFunction.mock.calls[0][0].paramsJson)).toEqual([{ ...params[0], label: '修改后的业务说明' }])
  })

  test('新参数只给业务DOUBLE不能被默认映射到Object后送审', async () => {
    wrapper.vm.editForm.implMethod = 'choose'
    wrapper.vm.editParams = [{ name: 'amount', type: 'DOUBLE', label: '金额' }]
    await wrapper.vm.handleSave()
    expect(functionApi.createFunction).not.toHaveBeenCalled()
    expect(wrapper.vm.$message.error).toHaveBeenCalledWith(expect.stringContaining('实际方法类型'))
  })

  test('旧零参函数改编码时必须明确方法，不能跟着编码静默换实现', async () => {
    wrapper.vm.handleEdit({ id: 9, scope: 'GLOBAL', implType: 'JAVA', implClass: 'example.Methods', implMethod: '', funcCode: 'first', funcName: '旧函数', paramsJson: '[]' })
    wrapper.vm.editForm.funcCode = 'second'
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: catalog('second()', { methods: [] }) })
    functionApi.updateFunction.mockResolvedValueOnce({ data: { id: 94 } })
    await wrapper.vm.handleSave()
    expect(functionApi.updateFunction).not.toHaveBeenCalled()
  })

  test('上一实现的迟到方法目录不会覆盖后选实现', async () => {
    let finishA
    functionApi.inspectFunctionMethods.mockReturnValueOnce(new Promise(resolve => { finishA = resolve }))
    const a = wrapper.vm.loadFunctionMethods()
    wrapper.vm.editForm.implClass = 'example.Second'
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: catalog('other()', { methods: [{ signature: 'other()', name: 'other', available: true, parameters: [] }] }) })
    await wrapper.vm.loadFunctionMethods()
    finishA({ data: catalog() }); await a
    expect(wrapper.vm.nativeMethodChoices.map(item => item.signature)).toEqual(['other()'])
  })

  test('签名核对期间项目或内容改变不把旧配置送审', async () => {
    wrapper.vm.editForm.implMethod = 'choose'
    wrapper.vm.editParams = [{ name: 'amount', type: 'NUMBER', javaType: 'double' }]
    let finish
    functionApi.inspectFunctionMethods.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const save = wrapper.vm.handleSave()
    wrapper.vm.editForm.scope = 'PROJECT'; wrapper.vm.editForm.projectId = 7
    finish({ data: catalog() }); await save
    expect(functionApi.createFunction).not.toHaveBeenCalled()
    expect(wrapper.vm.$message.warning).toHaveBeenCalledWith(expect.stringContaining('配置已变化'))
    expect(wrapper.vm.editForm.projectId).toBe(7)
  })

  test('核对响应的签名不同于选择时保持编辑并拒绝提交', async () => {
    wrapper.vm.editForm.implMethod = 'choose'
    wrapper.vm.editParams = [{ name: 'amount', type: 'NUMBER', javaType: 'double' }]
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: catalog('choose(java.lang.Object)') })
    await wrapper.vm.handleSave()
    expect(functionApi.createFunction).not.toHaveBeenCalled()
    expect(wrapper.vm.dialogVisible).toBe(true)
  })

  test('目标运行端专有实现保留明确未验证状态与完整手工签名', async () => {
    wrapper.vm.editForm.implClass = 'sdk.only.Methods'; wrapper.vm.editForm.implMethod = 'choose'
    wrapper.vm.editParams = [{ name: 'amount', type: 'NUMBER', javaType: 'double', example: 12 }]
    const unverified = { status: 'UNAVAILABLE', valid: false, signature: null, message: '目标运行端尚未验证', methods: [] }
    functionApi.inspectFunctionMethods.mockResolvedValueOnce({ data: unverified })
    functionApi.createFunction.mockResolvedValueOnce({ data: { id: 93 } })
    await wrapper.vm.handleSave()
    expect(JSON.parse(functionApi.createFunction.mock.calls[0][0].paramsJson)[0]).toMatchObject({ javaType: 'double', example: 12 })
    expect(wrapper.vm.methodCatalog.valid).toBe(false)
  })

  test('方法目录请求失败不伪装成无参数且保留原配置', async () => {
    wrapper.vm.editParams = [{ name: 'amount', type: 'NUMBER', javaType: 'double' }]
    functionApi.inspectFunctionMethods.mockRejectedValueOnce(new Error('服务暂不可用'))
    await wrapper.vm.loadFunctionMethods()
    expect(wrapper.vm.currentMethodCatalog.status).toBe('ERROR')
    expect(wrapper.vm.currentMethodCatalog.message).toContain('服务暂不可用')
    expect(wrapper.vm.editParams[0].javaType).toBe('double')
  })
})
