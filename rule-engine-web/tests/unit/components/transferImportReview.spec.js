import { shallowMount } from '@test-utils'
import { getResourceVersions } from '@/api/resourceVersions'
import TransferImportReview from '@/components/transfer/TransferImportReview.vue'

vi.mock('@/api/resourceVersions', () => ({ getResourceVersions: vi.fn() }))
const existing = {
  member: 'credit', key: 'RULE:1', rowId: 'credit|RULE:1', resourceCode: 'Keep_Case', resourceName: '原规则',
  resourceType: 'RULE', sourceLatest: '是', sourceVersion: 7, sourceSnapshotId: '123', sourceDigest: 'source',
  targetId: '9007199254740992', targetCode: 'A', targetName: '目标甲', baselineVersion: 2,
  targetSnapshotId: '9007199254740994', targetDigest: 'current', canOverwriteVersion: true,
}
const candidate = { id: '9007199254740993', code: 'B', name: '目标乙' }
const versions = {
  data: {
    latestVersionId: '9007199254740996',
    versions: [
      { versionId: '9007199254740996', version: 5, revision: 8, status: 'ACTIVE' },
      { versionId: '9007199254740995', version: 1, revision: 7, status: 'PUBLISHED' },
      { versionId: '9007199254740997', version: 2, revision: 6, status: 'INACTIVE' },
      { versionId: '9007199254740998', version: 4, revision: 5, status: 'ACTIVE', deleted: true },
    ],
    history: [
      { id: '9007199254740996', snapshotDigest: 'current-B' },
      { id: '9007199254740995', snapshotDigest: 'source' },
    ],
  },
}
let wrapper
beforeEach(() => {
  getResourceVersions.mockReset().mockResolvedValue(versions)
  wrapper = shallowMount({ ...TransferImportReview, render: () => null })
})
afterEach(() => wrapper.unmount())

test('无论权限均不允许覆盖，已有资源默认自动比较且不切换，发布独立版后才能登记切换意向', () => {
  const vm = wrapper.vm
  vm.open([existing])
  expect(vm.actions(existing).map(entry => entry[0])).toEqual(['NEW_VERSION', 'REUSE', 'CREATE'])
  vm.submit()
  expect(wrapper.emitted('submit')[0][0]).toMatchObject([{
    targetId: existing.targetId, targetVersion: null, expectedTargetSnapshot: existing.targetSnapshotId,
    expectedTargetDigest: 'current', action: 'NEW_VERSION', delivery: 'DRAFT', latest: false,
  }])
  vm.setDelivery(existing, 'PUBLISH')
  vm.choices[existing.rowId].latest = true
  vm.submit()
  expect(wrapper.emitted('submit')[1][0][0]).toMatchObject({ latest: true, delivery: 'PUBLISH' })
  vm.setDelivery(existing, 'SUBMIT')
  expect(vm.choices[existing.rowId].latest).toBe(false)
  for (const action of ['OVERWRITE', 'OVERWRITE_FIXED']) {
    vm.choices[existing.rowId].action = action
    vm.submit()
    expect(wrapper.emitted('submit')).toHaveLength(2)
  }
})

test('同一目标的两个源项各自保留业务版本和治理快照，复用一致内容时绑定具体版本', async () => {
  const vm = wrapper.vm
  const second = { ...existing, member: 'other', rowId: 'other|RULE:1' }
  vm.open([existing, second])
  for (const row of [existing, second]) await vm.changeTarget(row, candidate)
  expect(getResourceVersions).toHaveBeenCalledWith('RULE', candidate.id)
  expect(vm.targets[existing.rowId].versions.map(item => item.version)).toEqual([5, 1])
  vm.selectVersion(existing, '9007199254740995')
  vm.changeAction(existing, 'REUSE')
  vm.selectVersion(second, '9007199254740996')
  vm.open([existing, second], true)
  vm.submit()
  expect(wrapper.emitted('submit')[0][0]).toMatchObject([
    { member: 'credit', targetId: candidate.id, targetCode: 'B', targetName: '目标乙', targetVersion: 1,
      expectedTargetSnapshot: '9007199254740995', expectedTargetDigest: 'source', action: 'REUSE', latest: false },
    { member: 'other', targetId: candidate.id, targetVersion: 5, expectedTargetSnapshot: '9007199254740996',
      expectedTargetDigest: 'current-B', action: 'NEW_VERSION', latest: false },
  ])
  vm.changeAction(existing, 'NEW_VERSION')
  vm.selectVersion(existing, 'AUTO')
  expect(vm.choices[existing.rowId]).toMatchObject({
    targetVersion: null, expectedTargetSnapshot: '9007199254740996', expectedTargetDigest: 'current-B',
  })
  await vm.changeTarget(existing, null)
  expect(vm.choices[existing.rowId]).toMatchObject({
    targetId: existing.targetId, targetVersion: null, expectedTargetSnapshot: existing.targetSnapshotId,
    expectedTargetDigest: 'current', targetCode: 'A', latest: false,
  })
})

test('换目标时不得携带旧快照，加载期间、读取失败或无发布版本时不得提交，迟到结果不修改当前选择', async () => {
  const vm = wrapper.vm
  vm.open([existing])
  let resolve
  getResourceVersions.mockReturnValueOnce(new Promise(done => { resolve = done }))
  const pending = vm.changeTarget(existing, candidate)
  expect(vm.choices[existing.rowId]).toMatchObject({ expectedTargetSnapshot: null, expectedTargetDigest: null })
  vm.submit()
  expect(wrapper.emitted('submit')).toBeUndefined()
  await vm.changeTarget(existing, null)
  resolve(versions)
  await pending
  expect(vm.choices[existing.rowId].expectedTargetSnapshot).toBe(existing.targetSnapshotId)
  for (const result of [new Error('读取失败'), { data: { versions: [] } }]) {
    if (result instanceof Error) getResourceVersions.mockRejectedValueOnce(result)
    else getResourceVersions.mockResolvedValueOnce(result)
    await vm.changeTarget(existing, candidate)
    vm.submit()
    expect(wrapper.emitted('submit')).toBeUndefined()
    expect(vm.issues[0].field).toBe('targetVersion')
  }
})

test('另行新增清空旧目标，首次发布自动最新，已有项目只绑定，新项目必须先发布，内置配置只复用', () => {
  const vm = wrapper.vm
  const project = { ...existing, resourceType: 'PROJECT', key: 'PROJECT:1', rowId: 'credit|PROJECT:1' }
  const create = { ...project, member: 'other', rowId: 'other|PROJECT:1', targetId: null }
  const builtin = { ...existing, resourceType: 'VARIABLE', key: 'VARIABLE:8', rowId: 'credit|VARIABLE:8', builtin: '是' }
  vm.open([existing, project, create, builtin])
  vm.changeAction(existing, 'CREATE')
  vm.setDelivery(existing, 'PUBLISH')
  vm.setDelivery(create, 'DRAFT')
  vm.submit()
  expect(wrapper.emitted('submit')[0][0]).toMatchObject([
    { action: 'CREATE', targetId: null, targetVersion: null, expectedTargetSnapshot: null,
      expectedTargetDigest: null, latest: true, delivery: 'PUBLISH' },
    { action: 'REUSE', targetId: existing.targetId, latest: false },
    { action: 'CREATE', delivery: 'PUBLISH', latest: true },
    { action: 'REUSE', targetId: existing.targetId, latest: false },
  ])
})

test('同一目标可接收多个独立版本，但只能选择一个验证后切换的版本', async () => {
  const vm = wrapper.vm
  const second = { ...existing, rowId: 'credit|RULE:2', key: 'RULE:2' }
  vm.open([existing, second])
  for (const row of [existing, second]) await vm.changeTarget(row, candidate)
  vm.selectVersion(existing, '9007199254740995')
  vm.changeAction(existing, 'REUSE')
  vm.setDelivery(second, 'PUBLISH')
  vm.choices[existing.rowId].latest = true
  vm.choices[second.rowId].latest = true
  vm.submit()
  expect(wrapper.emitted('submit')).toBeUndefined()
  expect(vm.issues).toMatchObject([{ rowId: second.rowId, field: 'latest' }])
  vm.choices[second.rowId].latest = false
  vm.submit()
  expect(wrapper.emitted('submit')[0][0]).toMatchObject([
    { action: 'REUSE', latest: true, targetVersion: 1 },
    { action: 'NEW_VERSION', latest: false, targetVersion: null },
  ])
})

test('内外两处关联面板使用同一资源、字段及固定版本绑定，切换生产比较版本不会清除外部引用', async () => {
  const vm = wrapper.vm
  const row = {
    ...existing, associations: [{ targetKey: 'DATA_OBJECT:1', referenceKey: 'edge', sameCodeCandidateCount: 1, suggestedTargetId: '11' }],
    versionAssociations: [{ referenceKey: 'ref' }],
    bindings: {
      resourceBindings: { 'DATA_OBJECT:1': '9007199254740993' },
      fieldBindings: { edge: '9007199254740994' },
      versionBindings: { ref: { resourceId: '13', versionId: '15', expectedSnapshotId: '9007199254740996' } },
    },
  }
  vm.open([row])
  await vm.changeTarget(row, candidate)
  vm.selectVersion(row, '9007199254740995')
  vm.submit()
  expect(wrapper.emitted('submit')[0][0][0]).toMatchObject(row.bindings)
})

const primary = { id: 'a'.repeat(64), projectId: null, name: '标准库', exact: true, extraCount: 0 }
const other = { id: 'b'.repeat(64), projectId: '7', name: '项目环境', exact: false, extraCount: 1 }
const pythonRow = (member, fields = {}) => ({
  member, rowId: member + '|MODEL:1', key: 'MODEL:1', resourceCode: 'score', resourceType: 'MODEL',
  pythonDraftOnly: true, pythonEnvironment: { active: true, availableVersion: primary.id, runtimeEnabled: true,
    projectId: '7', candidates: [primary, other], envDigest: 'c'.repeat(64) }, ...fields,
})

test('按成员隔离同号 Python 模型，锁定推荐和手选版本，未勾选和整模型复用均不绑定环境', () => {
  const vm = wrapper.vm
  const first = pythonRow('A'), second = pythonRow('B'), skipped = pythonRow('C', { initiallySelected: false })
  const reuse = pythonRow('D', { targetId: '99', baselineVersion: 2, targetSnapshotId: '77', targetDigest: 'snapshot' })
  const rows = [first, second, skipped, reuse]
  vm.open(rows)
  expect(vm.pythonRows.map(row => row.member)).toEqual(['A', 'B'])
  vm.pythonSelections[second.rowId].id = other.id
  vm.setDelivery(first, 'PUBLISH')
  vm.open(rows, true)
  vm.submit()
  const selected = wrapper.emitted('submit')[0][0]
  expect(selected).toMatchObject([
    { member: 'A', action: 'CREATE', delivery: 'DRAFT', pythonEnvironmentVersionId: primary.id },
    { member: 'B', action: 'CREATE', delivery: 'DRAFT', pythonEnvironmentVersionId: other.id },
    { member: 'D', action: 'REUSE' },
  ])
  expect(selected[2]).not.toHaveProperty('pythonEnvironmentVersionId')
  expect(selected[0]).not.toHaveProperty('pythonEnvironment')
  vm.changeAction(reuse, 'CREATE')
  expect(vm.pythonRows.map(row => row.member)).toEqual(['A', 'B', 'D'])
})

test('选择新建、等待发布或已选环境失效时不回落推荐版本，重新预检确认所选 ID 后才能送审', () => {
  const vm = wrapper.vm
  const row = pythonRow('A')
  vm.open([row])
  vm.pythonSelections[row.rowId].id = ''
  vm.submit()
  expect(vm.issues).toMatchObject([{ rowId: row.rowId, field: 'pythonEnvironmentVersionId' }])
  const built = { id: 'd'.repeat(64), name: '独立评分', projectId: '7', exact: false, extraCount: 0 }
  vm.pythonSelections[row.rowId] = { id: built.id, pending: built }
  vm.open([row])
  vm.submit()
  expect(wrapper.emitted('submit')).toBeUndefined()
  vm.open([{ ...row, pythonEnvironment: { ...row.pythonEnvironment, candidates: [primary, built] } }])
  vm.submit()
  expect(wrapper.emitted('submit')[0][0][0].pythonEnvironmentVersionId).toBe(built.id)
  vm.open([row])
  vm.submit()
  expect(wrapper.emitted('submit')).toHaveLength(1)
  vm.resetPythonSelections()
  vm.open([row])
  vm.submit()
  expect(wrapper.emitted('submit')[1][0][0].pythonEnvironmentVersionId).toBe(primary.id)
})
