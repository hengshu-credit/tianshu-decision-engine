import { shallowMount } from '@test-utils'
import DesignerTestDialog from '@/components/common/DesignerTestDialog.vue'
import * as definitionApi from '@/api/definition'
import { ElAlert } from 'element-plus/es/components/alert/index.mjs'
import fixtures from '../../e2e/support/rulePreviewFixtures.cjs'

const TraceTree = (await vi.importActual('../../../src/components/common/TraceTree.vue')).default

describe('DesignerTestDialog unified schema', () => {
  test('同草稿重开保留字段模式与编辑，切换规则后使用新样例和字段模式', async () => {
    definitionApi.getRuleTestSchema.mockResolvedValue({ data: { inputs: [{ scriptName: 'Amount', valueType: 'NUMBER' }], sampleParams: { Amount: 1 } } })
    const wrapper = shallowMount(DesignerTestDialog, { props: { definitionId: 7 } })
    try {
      await wrapper.vm.open()
      expect(wrapper.vm.inputMode).toBe('fields')
      wrapper.vm.editField(wrapper.vm.inputRows[0], 'VALUE', '99')
      await wrapper.vm.open()
      expect(wrapper.vm.inputMode).toBe('fields')
      expect(wrapper.vm.inputRows[0].text).toBe('99')
      wrapper.vm.changeInputMode('json')
      await wrapper.vm.open()
      expect(wrapper.vm.inputMode).toBe('json')
      expect(JSON.parse(wrapper.vm.paramsJson)).toEqual({ Amount: 99 })
      await wrapper.setProps({ definitionId: 8 })
      await wrapper.vm.open()
      expect(wrapper.vm.inputMode).toBe('fields')
      expect(wrapper.vm.inputRows[0].text).toBe('1')
    } finally { wrapper.unmount() }
  })
  test('带编辑过的样例重开弹窗后，JSON 仅保留一个编辑器并在切回字段时卸载', async () => {
    const schema = { data: { inputs: [{ scriptName: 'Amount', valueType: 'NUMBER' }], sampleParams: { Amount: 1 } } }
    definitionApi.getRuleTestSchema.mockResolvedValue(schema)
    const wrapper = shallowMount(DesignerTestDialog, {
      props: { definitionId: 7 },
      stubs: {
        'el-dialog': { template: '<div><slot /></div>' },
        MonacoEditor: { template: '<div class="input-editor-stub" />' },
      },
    })
    try {
      await wrapper.setProps({ visible: true })
      await vi.waitFor(() => expect(wrapper.vm.inputMode).toBe('fields'))
      wrapper.vm.editField(wrapper.vm.inputRows[0], 'VALUE', '99')
      wrapper.vm.changeInputMode('json')
      await wrapper.vm.$nextTick()
      await wrapper.setProps({ visible: false })
      let resolveSchema
      definitionApi.getRuleTestSchema.mockImplementationOnce(() => new Promise(resolve => { resolveSchema = resolve }))
      await wrapper.setProps({ visible: true })
      resolveSchema(schema)
      await vi.waitFor(() => expect(wrapper.vm.schemaLoading).toBe(false))
      expect(wrapper.findAll('.input-editor-stub')).toHaveLength(1)
      wrapper.vm.changeInputMode('fields')
      await wrapper.vm.$nextTick()
      expect(wrapper.findAll('.input-editor-stub')).toHaveLength(0)
    } finally { wrapper.unmount() }
  })
  test('执行问题定位携带本次测试的画布快照并关闭弹窗', async () => {
    const wrapper = shallowMount(DesignerTestDialog, { props: { definitionId: 7 } })
    await wrapper.setData({ testedModelJson: '{"rules":[{},{}]}' })
    wrapper.vm.locateExecutionIssue({ code: 'UNIQUE_CONFLICT', path: '$.rules[1]' })
    expect(wrapper.emitted('locate')).toBeUndefined()
    await wrapper.vm.emitPendingLocation()
    expect(wrapper.emitted('locate').at(-1)).toEqual([{ code: 'UNIQUE_CONFLICT', path: '$.rules[1]', checkedModelJson: '{"rules":[{},{}]}' }])
    expect(wrapper.emitted('update:visible').at(-1)).toEqual([false])
    wrapper.unmount()
  })
  test('来源提示复用业务版本标签，不把大ID或锁版本当成版本号', () => {
    const wrapper = shallowMount(DesignerTestDialog, { props: {
      definitionId: '7', executionSource: { sourceType: 'REVISION', sourceId: '9007199254740993', lockVersion: 7 },
      executionSourceName: '草稿 3',
    }, stubs: { 'el-dialog': { template: '<div><slot /></div>' }, 'el-alert': ElAlert } })
    try {
      expect(wrapper.find('.el-alert--info').text()).toContain('草稿 3（按已保存配置和当前依赖执行）')
      expect(wrapper.find('.el-alert--info').text()).not.toContain('9007199254740993')
      expect(wrapper.find('.el-alert--info').text()).not.toContain('锁版本')
    } finally { wrapper.unmount() }
  })
  test('历史版本测试使用不可变快照ID，不把当前画布重新编译伪装成历史执行', async () => {
    const source = { sourceType: 'VERSION', sourceId: '81' }
    definitionApi.getRuleTestSchema.mockResolvedValue({ data: { sampleParams: { frozenAge: 25 }, executionIdentity: { ...source, definitionId: '7' } } })
    definitionApi.executeRule.mockResolvedValue({ data: { success: true, result: 5, executionIdentity: { ...source, definitionId: '7' } } })
    const wrapper = shallowMount(DesignerTestDialog, { props: {
      definitionId: 7, executionSource: source, modelType: 'SCORE', modelJsonProvider: () => '{"currentCanvas":9}',
    } })
    try {
      await wrapper.vm.open()
      expect(definitionApi.getRuleTestSchema).toHaveBeenLastCalledWith(expect.objectContaining({ executionSource: source }))
      expect(definitionApi.getRuleTestSchema.mock.lastCall[0].modelJson).toBeUndefined()
      await wrapper.vm.execute()
      expect(definitionApi.executeRule).toHaveBeenLastCalledWith(expect.objectContaining({ executionSource: source, params: { frozenAge: 25 } }), 180000)
      expect(definitionApi.executeRule.mock.lastCall[0].modelJson).toBeUndefined()
      expect(wrapper.vm.result.output).toBe(5)
    } finally { wrapper.unmount() }
  })

  test('已保存的评分卡样例优先于字段模板并保留大整数', async () => {
    definitionApi.getRuleTestSchema.mockResolvedValueOnce({ data: { sampleParams: { amount: 0 } } })
    const wrapper = shallowMount(DesignerTestDialog, { props: {
      definitionId: 7, modelType: 'SCORE', savedSample: '{"amount":9007199254740993}',
    } })
    try {
      await wrapper.vm.open()
      expect(wrapper.vm.paramsJson).toContain('9007199254740993')
    } finally { wrapper.unmount() }
  })

  test('同一规则改选来源后迟到执行不能污染新来源', async () => {
    let finish
    definitionApi.getRuleTestSchema.mockResolvedValue({ data: { sampleParams: {}, executionIdentity: { sourceType: 'VERSION', sourceId: '81', definitionId: '7' } } })
    definitionApi.executeRule.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const wrapper = shallowMount(DesignerTestDialog, { props: { definitionId: 7, executionSource: { sourceType: 'VERSION', sourceId: '81' } } })
    try {
      await wrapper.vm.open()
      const executing = wrapper.vm.execute()
      await wrapper.setProps({ executionSource: { sourceType: 'VERSION', sourceId: '82' } })
      finish({ data: { success: true, result: 5, executionIdentity: { sourceType: 'VERSION', sourceId: '81' } } })
      await executing
      expect(wrapper.vm.result).toBeNull()
    } finally { wrapper.unmount() }
  })

  test('全局规则不向执行接口传入项目零值', async () => {
    definitionApi.getRuleTestSchema.mockResolvedValue({ data: { sampleParams: {} } })
    definitionApi.executeRule.mockResolvedValue({ data: { success: true } })
    const wrapper = shallowMount(DesignerTestDialog, { props: { definitionId: 45, projectId: 0, modelType: 'SCRIPT' } })
    await wrapper.vm.open()
    await wrapper.vm.execute()
    expect(definitionApi.executeRule.mock.calls[0][0].projectId).toBeUndefined()
    wrapper.unmount()
  })
  test('测试弹窗接入尺寸拖拽，显示状态传给拖拽控件', async () => {
    const wrapper = shallowMount(DesignerTestDialog, { props: { visible: true } })
    const resize = wrapper.findComponent({ name: 'DialogResizeHandle' })
    expect(resize.exists()).toBe(true)
    expect(resize.props('visible')).toBe(true)
    await wrapper.setProps({ visible: false })
    expect(resize.props('visible')).toBe(false)
    wrapper.unmount()
  })

  beforeEach(() => {
    vi.clearAllMocks()
  })

  test('延迟字段样例不能覆盖用户已输入的参数，关闭后的旧请求不能污染下一次打开', async () => {
    let resolveFirst
    let resolveSecond
    definitionApi.getRuleTestSchema
      .mockImplementationOnce(() => new Promise(resolve => { resolveFirst = resolve }))
      .mockImplementationOnce(() => new Promise(resolve => { resolveSecond = resolve }))
    const wrapper = shallowMount(DesignerTestDialog, { props: { definitionId: 7 } })
    const first = wrapper.vm.open()
    await wrapper.setData({ paramsJson: '{"客户":"用户刚输入"}' })
    wrapper.vm.close()
    const second = wrapper.vm.open()
    resolveSecond({ data: { sampleParams: { latest: true }, diagnostics: [] } })
    await second
    resolveFirst({ data: { sampleParams: { stale: true }, diagnostics: ['旧诊断'] } })
    await first
    expect(JSON.parse(wrapper.vm.paramsJson)).toEqual({ 客户: '用户刚输入' })
    expect(wrapper.vm.schemaDiagnostics).toEqual([])
    expect(wrapper.vm.resolvedTemplate).toEqual({ latest: true })
    wrapper.unmount()
  })

  test('加载字段样例或执行中不能重复发起测试', async () => {
    let resolveSchema
    definitionApi.getRuleTestSchema.mockImplementation(() => new Promise(resolve => { resolveSchema = resolve }))
    const wrapper = shallowMount(DesignerTestDialog, { props: { definitionId: 7 } })
    const opening = wrapper.vm.open()
    await wrapper.vm.execute()
    expect(definitionApi.executeRule).not.toHaveBeenCalled()
    resolveSchema({ data: { sampleParams: {}, diagnostics: [] } })
    await opening
    let finish
    definitionApi.executeRule.mockImplementation(() => new Promise(resolve => { finish = resolve }))
    const executing = wrapper.vm.execute()
    await wrapper.vm.execute()
    expect(definitionApi.executeRule).toHaveBeenCalledTimes(1)
    finish({ data: { success: true, result: 1 } })
    await executing
    wrapper.unmount()
  })

  test('未保存的决策流使用后端统一样例参数', async () => {
    definitionApi.getRuleTestSchema.mockResolvedValue({
      data: {
        sampleParams: {
          score_f1_fields: { HYBASE_X115: 0 },
          idcard_no: '',
          credit_time: ''
        },
        diagnostics: []
      }
    })
    const modelJson = {
      nodes: [{
        actionData: [{
          type: 'func-call',
          target: 'age',
          args: ['idcard_no', 'credit_time', 'DAY'],
          _argRefs: [{ _varId: 6 }, { _varId: 8 }, null]
        }, { type: 'rule-call', ruleId: 2, ruleCode: 'JCZR' }]
      }]
    }
    const wrapper = shallowMount(DesignerTestDialog, {
      props: {
        definitionId: 7,
        projectId: 1,
        modelType: 'FLOW',
        modelJson,
        paramsTemplate: { legacy: true }
      },
      stubs: {
        MonacoEditor: true,
        'el-alert': true,
        'el-button': true,
        'el-dialog': true,
        'el-input-number': true,
        'el-tab-pane': true,
        'el-tabs': true
      }
    })

    await wrapper.vm.open()

    expect(definitionApi.getRuleTestSchema).toHaveBeenCalledWith({
      targetType: 'RULE',
      targetId: 7,
      projectId: 1,
      modelType: 'FLOW',
      modelJson: JSON.stringify(modelJson)
    })
    expect(JSON.parse(wrapper.vm.paramsJson)).toEqual({
      score_f1_fields: { HYBASE_X115: 0 },
      idcard_no: '',
      credit_time: ''
    })
    expect(wrapper.vm.paramsJson).not.toContain('DAY')

    definitionApi.executeRule.mockResolvedValue({ data: { success: true, result: 101 } })
    await wrapper.vm.execute()
    expect(definitionApi.executeRule).toHaveBeenCalledWith({
      definitionId: 7,
      projectId: 1,
      modelType: 'FLOW',
      modelJson: JSON.stringify(modelJson),
      params: {
        score_f1_fields: { HYBASE_X115: 0 },
        idcard_no: '',
        credit_time: ''
      }
    }, 180000)
  })
})

describe('DesignerTestDialog expression trace', () => {
  function mountDialog() {
    return shallowMount(DesignerTestDialog, {
      props: { definitionId: 7, modelType: 'SCRIPT' },
      stubs: { TraceTree, ContentReference: false }
    })
  }

  function traceFrame(status = 'SUCCESS') {
    return {
      schemaVersion: 2,
      traceKind: 'RULE',
      traceId: 'designer-test-trace',
      ruleName: '设计器测试规则',
      ruleCode: 'designer_test',
      modelType: 'SCRIPT',
      modelJson: JSON.stringify({ script: 'return age >= 21;' }),
      status,
      durationMs: 12,
      expressionTrace: [{
        type: 'OPERATOR', token: '>=', evaluated: true, value: false,
        children: [
          { type: 'VARIABLE', token: 'age', evaluated: true, value: 20 },
          { type: 'VALUE', token: '21', evaluated: true, value: 21 }
        ]
      }],
      children: []
    }
  }

  beforeEach(() => {
    vi.clearAllMocks()
  })

  test('容量拒绝在真实Alert正文说明稍后重试，普通失败与成功仍保持原语义', async () => {
    const wrapper = shallowMount(DesignerTestDialog, {
      props: { definitionId: 7 },
      stubs: { 'el-alert': ElAlert },
    })
    try {
      definitionApi.executeRule.mockResolvedValueOnce({ data: {
        success: false, executionStatus: 'THROTTLED', errorMessage: '模型会话已满', executeTimeMs: 1,
      } })
      await wrapper.vm.execute()
      expect(wrapper.find('.el-alert--warning').text()).toContain('容量受限')
      expect(wrapper.find('.el-alert--warning .el-alert__description').text()).toContain('执行资源暂时不足，本次未完成决策，请稍后重试。')
      expect(wrapper.find('[name="error"]').attributes('label')).toBe('容量提示')
      expect(wrapper.find('.capacity-pre').text()).toBe('模型会话已满')
      expect(wrapper.find('.error-pre').exists()).toBe(false)

      definitionApi.executeRule.mockResolvedValueOnce({ data: { success: false, errorMessage: 'THROTTLED仅是错误文案' } })
      await wrapper.vm.execute()
      expect(wrapper.find('.el-alert--error').text()).toContain('执行失败')
      expect(wrapper.find('[name="error"]').attributes('label')).toBe('错误信息')
      expect(wrapper.find('.error-pre').text()).toBe('THROTTLED仅是错误文案')
      expect(wrapper.find('.capacity-pre').exists()).toBe(false)

      definitionApi.executeRule.mockResolvedValueOnce({ data: { success: true, result: 165 } })
      await wrapper.vm.execute()
      expect(wrapper.find('.el-alert--success').text()).toContain('执行成功')
    } finally {
      wrapper.unmount()
    }
  })

  test('测试后展示追踪树，并保持本次执行的输入和模型快照', async () => {
    const frame = traceFrame()
    definitionApi.executeRule.mockResolvedValue({ data: {
      success: true, result: false, executeTimeMs: 12, traces: [frame]
    } })
    const wrapper = mountDialog()
    expect(wrapper.find('[name="tree"]').exists()).toBe(false)
    await wrapper.setData({ paramsJson: '{"age":20}' })
    await wrapper.vm.execute()

    const pane = wrapper.find('[name="tree"]')
    expect(pane.attributes('label')).toBe('表达式追踪树')
    expect(pane.find('.rule-trace-identity .content-ref__name').text()).toBe('设计器测试规则')
    expect(pane.text()).toContain('规则执行过程')
    const tree = wrapper.findComponent(TraceTree)
    expect(JSON.parse(tree.props('traceInfo'))).toEqual([frame])
    expect(tree.props('inputParams')).toBe('{"age":20}')
    expect(tree.props('outputResult')).toBe('false')
    expect(wrapper.vm.activeTab).toBe('output')

    await wrapper.setData({ paramsJson: '{"age":16}' })
    expect(tree.props('inputParams')).toBe('{"age":20}')
    expect(tree.vm.ruleDefinitionModel).toEqual({ script: 'return age >= 21;' })
    wrapper.unmount()
  })

  test('执行失败时仍能查看已返回的追踪树', async () => {
    definitionApi.executeRule.mockResolvedValue({ data: {
      success: false, errorMessage: '执行中断', traces: [traceFrame('FAILED')]
    } })
    const wrapper = mountDialog()
    await wrapper.vm.execute()

    expect(wrapper.vm.activeTab).toBe('error')
    expect(wrapper.find('[name="error"]').text()).toContain('执行中断')
    expect(wrapper.find('[name="tree"] .rule-trace-identity .content-ref__name').text()).toBe('设计器测试规则')
    expect(wrapper.findComponent(TraceTree).props('outputResult')).toBe('')
    wrapper.unmount()
  })

  test.each(['SCORE', 'SCORE_ADV', 'CROSS', 'CROSS_ADV', 'FLOW', 'TREE', 'TABLE', 'RULE_SET', 'SCRIPT'])(
    '%s 无模型追踪使用点击执行时的配置，后续修改不影响已展示的结果', async modelType => {
      const { after, before, run } = fixtures.samples[modelType]
      let draft = after
      const wrapper = shallowMount(DesignerTestDialog, {
        props: { definitionId: 7, modelType, modelJsonProvider: () => JSON.stringify(draft) },
        stubs: { TraceTree, ScorePreview: false, ContentReference: false },
      })
      try {
        definitionApi.executeRule.mockResolvedValueOnce({ data: { success: true, result: run.output, traces: run.trace } })
        await wrapper.setData({ paramsJson: JSON.stringify(run.input) })
        await wrapper.vm.execute()
        draft = before
        await wrapper.vm.$nextTick()
        const tree = wrapper.getComponent(TraceTree)
        expect(tree.props('definitionModel')).toEqual(after)
        expect(tree.props('modelData')).toEqual(after)
        if (modelType.startsWith('SCORE')) {
          expect(wrapper.get('.score-formula .formula-total').text()).toBe(modelType === 'SCORE' ? '= 600' : '= 400')
        }
      } finally { wrapper.unmount() }
    })

  test.each([{ traces: undefined }, { traces: [] }])('无追踪数据 $traces 时显示空态，重新执行不残留上次追踪', async ({ traces }) => {
    definitionApi.executeRule
      .mockResolvedValueOnce({ data: { success: true, traces: [traceFrame()] } })
      .mockResolvedValueOnce({ data: { success: false, errorMessage: '编译失败', traces } })
    const wrapper = mountDialog()
    await wrapper.vm.execute()
    expect(wrapper.find('.rule-trace-session').exists()).toBe(true)

    await wrapper.vm.execute()
    expect(wrapper.find('.rule-trace-session').exists()).toBe(false)
    expect(wrapper.find('[name="tree"]').text()).toContain('暂无追踪信息')
    wrapper.unmount()
  })
})
