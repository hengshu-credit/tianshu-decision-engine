import { flushPromises, mount } from '@test-utils'
import { analyzeModelImpact } from '@/api/model'
import ModelImpactDialog from '@/components/model/ModelImpactDialog.vue'

function reportJson(id, action, fields = {}) {
  const startNode = { id: 'MODEL:' + id, type: 'MODEL', refId: id, label: '信用评分模型', code: 'credit_score' }
  return JSON.stringify({
    resourceType: 'MODEL', resourceId: id, action,
    lineage: { startNode, nodes: [startNode, ...(fields.nodes || [])] },
    revisionReferences: fields.revisions || [], frozenArtifactReferences: fields.copies || [],
  })
}

function openImpact(data) {
  analyzeModelImpact.mockResolvedValueOnce({ data })
  return mount(ModelImpactDialog, { props: { modelValue: true, modelId: 10, action: 'REPLACE' } })
}

describe('ModelImpactDialog', () => {
  test('大模型ID保持字符串进入影响分析且不产生属性类型告警', async () => {
    const id = '9007199254740993'
    const warn = vi.fn()
    analyzeModelImpact.mockResolvedValueOnce({ data: { analysisToken: 'large-id-token', impactDigest: 'digest', reportJson: reportJson(id, 'REPLACE') } })
    const wrapper = mount(ModelImpactDialog, { props: { modelValue: true, modelId: id, action: 'REPLACE' }, global: { config: { warnHandler: warn } } })
    await Promise.resolve(); await wrapper.vm.$nextTick()
    expect(analyzeModelImpact).toHaveBeenCalledWith(id, 'REPLACE')
    expect(warn.mock.calls.map(([message]) => message).filter(message => message.includes('modelId'))).toEqual([])
    wrapper.vm.confirmed = true; wrapper.vm.confirm()
    expect(wrapper.emitted('confirmed')[0][0].impactToken).toBe('large-id-token')
    wrapper.unmount()
  })

  test('完成分析并人工确认后才返回一次性令牌', async () => {
    analyzeModelImpact.mockResolvedValueOnce({ data: {
      analysisToken: 'impact-token',
      impactDigest: 'impact-digest',
      reportJson: reportJson(10, 'DELETE', { revisions: [{ definitionId: 1, revisionId: 11, revisionNo: 1, state: 'DRAFT' }] })
    } })
    const wrapper = mount(ModelImpactDialog, { props: { modelValue: true, modelId: 10, action: 'DELETE' } })
    await Promise.resolve()
    await wrapper.vm.$nextTick()

    expect(analyzeModelImpact).toHaveBeenCalledWith(10, 'DELETE')
    expect(wrapper.vm.confirmed).toBe(false)
    expect(wrapper.text()).toContain('规则 #1')
    expect(wrapper.text()).toContain('未发布的模型草稿会直接删除')
    wrapper.vm.confirm()
    expect(wrapper.emitted('confirmed')).toBeUndefined()
    wrapper.vm.confirmed = true
    wrapper.vm.confirm()
    expect(wrapper.emitted('confirmed')[0][0].impactToken).toBe('impact-token')
    wrapper.vm.confirm()
    expect(wrapper.emitted('confirmed')).toHaveLength(1)
    wrapper.unmount()
  })

  test('按规则 ID 汇总多个修订，区分同号模型和间接关联，按制品去重', async () => {
    const wrapper = openImpact({
      analysisToken: 'token', impactDigest: 'technical-hash',
      reportJson: reportJson(10, 'REPLACE', {
        nodes: [
          { id: 'RULE:10', type: 'RULE', refId: 10, label: '授信准入' },
          { id: 'VARIABLE:10', type: 'VARIABLE', refId: 10, label: '授信分数' },
        ],
        revisions: [
          { definitionId: 10, revisionId: 18, revisionNo: 1, state: 'PUBLISHED', paths: ['$.a', '$.b'] },
          { definitionId: '10', revisionId: 19, revisionNo: 2, state: 'REVIEW', paths: ['$.c'] },
        ],
        copies: [{ artifactId: 18, sourceVersion: 1 }, { artifactId: 18, sourceVersion: 1 }, { artifactId: 20, sourceVersion: 1 }],
      }),
    })
    await flushPromises()
    expect(wrapper.text()).toContain('替换模型文件 · 信用评分模型')
    expect(wrapper.text()).toContain('1 条规则的 2 个修订')
    expect(wrapper.get('[href="#/rule/10"]').text()).toBe('授信准入')
    expect(wrapper.text()).toContain('修订 v1 · 已发布 · 2 处引用')
    expect(wrapper.text()).toContain('修订 v2 · 评审中')
    expect(wrapper.get('.related').text()).toContain('另有 1 项下游关联')
    expect(wrapper.get('.related').text()).toContain('变量 · 授信分数')
    expect(wrapper.text()).toContain('2 份决策制品已保存模型副本')
    expect(wrapper.text()).toContain('制品 #18、#20')
    expect(wrapper.text()).not.toContain('technical-hash')
    expect(wrapper.find('pre').exists()).toBe(false)
    wrapper.unmount()
  })

  test('副本不算作规则引用，保留报告中超过安全整数的制品 ID', async () => {
    const raw = reportJson(10, 'REPLACE', { copies: [{ artifactId: 'large', sourceVersion: 3 }] })
    const wrapper = openImpact({ analysisToken: 'copy', reportJson: raw.replace('"large"', '9007199254740993') })
    await flushPromises()
    expect(wrapper.text()).toContain('未发现引用此模型的规则修订')
    expect(wrapper.text()).toContain('模型 v3')
    expect(wrapper.text()).toContain('制品 #9007199254740993')
    expect(wrapper.text()).toContain('本次操作不会改写它们')
    wrapper.unmount()
  })

  test.each(['{', '{}', reportJson(11, 'REPLACE'), reportJson(10, 'DELETE')])('异常或不匹配的报告不能当作零引用继续操作 %s', async raw => {
    const wrapper = openImpact({ analysisToken: 'invalid', reportJson: raw })
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('重新分析')
    expect(wrapper.text()).not.toContain('未发现')
    wrapper.vm.confirmed = true
    wrapper.vm.confirm()
    expect(wrapper.emitted('confirmed')).toBeUndefined()
    wrapper.unmount()
  })

  test('切换模型立即清除勾选，忽略旧响应，失败后重试只返回新令牌', async () => {
    const wrapper = openImpact({ analysisToken: 'old', reportJson: reportJson(10, 'REPLACE') })
    await flushPromises()
    wrapper.vm.confirmed = true
    let finish
    analyzeModelImpact.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    await wrapper.setProps({ modelId: 11 })
    expect(wrapper.vm.confirmed).toBe(false)
    expect(wrapper.vm.analysis).toBeNull()
    analyzeModelImpact.mockRejectedValueOnce(new Error('请求超时'))
    await wrapper.setProps({ modelId: 12 })
    finish({ data: { analysisToken: 'late', reportJson: reportJson(11, 'REPLACE') } })
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('请求超时')
    expect(wrapper.vm.analysis).toBeNull()
    analyzeModelImpact.mockResolvedValueOnce({ data: { analysisToken: 'current', reportJson: reportJson(12, 'REPLACE') } })
    await wrapper.get('[role="alert"] el-button-stub').trigger('click')
    await flushPromises()
    expect(wrapper.vm.canConfirm).toBe(false)
    wrapper.vm.confirmed = true
    wrapper.vm.confirm()
    expect(wrapper.emitted('confirmed')[0][0].impactToken).toBe('current')
    wrapper.unmount()
  })
})
