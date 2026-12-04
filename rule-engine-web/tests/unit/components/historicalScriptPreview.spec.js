import { flushPromises, mount } from '@test-utils'
import { getRuleReferenceCatalog } from '@/api/definition'
import VersionSnapshotPanel from '@/components/common/VersionSnapshotPanel.vue'

function version(id) {
  return { id, definitionId: 40, modelType: 'SCRIPT', modelJson: JSON.stringify({
    script: 'return age + ' + id, scriptVarRefs: [{ refCode: 'age', refType: 'VARIABLE', varId: 7 }],
  }) }
}

function frozen(id, label) {
  return { data: {
    status: 'AVAILABLE', referenceNamespace: 'ARTIFACT_SOURCE',
    executionIdentity: { definitionId: '40', sourceType: 'VERSION', sourceId: String(id) },
    variables: [{ id: 7, varCode: 'age', varLabel: label, varType: 'INTEGER' }],
    functions: [], objectTree: [], models: [], apis: [],
  } }
}

test('左右同编码按各自冻结目录标注，切换途中返回的旧结果不会覆盖新版本', async () => {
  let finishOld
  getRuleReferenceCatalog.mockImplementationOnce(() => new Promise(resolve => { finishOld = resolve }))
    .mockResolvedValueOnce(frozen(2, '第二版年龄'))
    .mockResolvedValueOnce(frozen(3, '第三版年龄'))
  const wrapper = mount(VersionSnapshotPanel, { props: {
    resourceType: 'RULE', historical: true, comparing: true, modelType: 'SCRIPT', original: version(1), snapshot: version(2),
  }, stubs: { 'el-table': { template: '<div />' } } })
  try {
    await wrapper.setProps({ original: version(3) })
    await flushPromises()
    finishOld(frozen(1, '过期标签'))
    await flushPromises()
    const scripts = wrapper.findAll('pre.ql-script-preview__code')
    expect(scripts.map(item => item.text())).toEqual(['return age + 3', 'return age + 2'])
    expect(scripts.map(item => item.get('[data-content-part="name"]').attributes('data-label'))).toEqual(['第三版年龄', '第二版年龄'])

    getRuleReferenceCatalog.mockResolvedValueOnce(frozen(99, '错误来源'))
    await wrapper.setProps({ snapshot: version(4) })
    await flushPromises()
    const changed = wrapper.findAll('pre.ql-script-preview__code')[1]
    expect(changed.text()).toBe('return age + 4')
    expect(changed.find('[data-content-part="name"]').exists()).toBe(false)
  } finally { wrapper.unmount() }
})
