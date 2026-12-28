import { describe, it, expect, vi, beforeEach } from 'vitest'
import { shallowMount, flushPromises } from '@vue/test-utils'
import { pickerVersionLabel, resourceVersionIdentity } from '@/utils/resourceVersion'
import FieldVersionSelect from '@/components/common/FieldVersionSelect.vue'
import { listFieldVersions, getFieldVersion, getFieldVersionFields } from '@/api/fieldPickerVersion'

vi.mock('@/api/fieldPickerVersion', () => ({ listFieldVersions: vi.fn(), getFieldVersion: vi.fn(), getFieldVersionFields: vi.fn() }))
const VarPicker = (await vi.importActual('@/components/common/VarPicker.vue')).default
const item = { id: '19', _varId: '19', _refType: 'VARIABLE', varCode: 'now', varType: 'STRING' }
const fixed = { versionMode: 'FIXED', versionId: '9007199254740993', version: 2, versionOwnerId: '19', code: 'old', label: '历史名称', valueType: 'STRING' }

describe('字段版本选择', () => {
  beforeEach(() => vi.clearAllMocks())
  it('打开字段前显示目录生产业务号，查看历史后仍跟随生产指针', async () => {
    const field = { ...item, varObj: { displayVersion: 2 } }
    const wrapper = shallowMount(FieldVersionSelect, { props: { item: field } })
    expect(wrapper.vm.latestLabel).toBe('最新版 · v2')
    expect(listFieldVersions).not.toHaveBeenCalled()
    listFieldVersions.mockResolvedValue({ data: [
      { versionId: '6', displayVersion: 5, version: 8, latest: false, versionSource: 'BUSINESS_VERSION' },
      { versionId: '7', displayVersion: 3, version: 9, latest: true, versionSource: 'BUSINESS_VERSION' },
    ] })
    await wrapper.vm.load(true)
    expect(wrapper.vm.latestLabel).toBe('最新版 · v3')
    await wrapper.vm.change('LATEST')
    expect(wrapper.emitted('change')[0][0]).toEqual({ versionMode: 'LATEST', version: 3, versionOwnerId: '19', versionId: null })
    wrapper.unmount()
  })
  it('区分父对象生产版本、指定业务版本、冻结目录和无独立版本的字段', () => {
    const field = { _refType: 'DATA_OBJECT', _varId: '13', _ref: { objectId: '9007199254740993', objectVersion: 3 } }
    expect(pickerVersionLabel(field)).toBe('最新 · v3')
    expect(resourceVersionIdentity(field).ownerId).toBe('9007199254740993')
    expect(resourceVersionIdentity({ _refType: 'DATA_OBJECT', _varId: '13' })).toBeNull()
    expect(pickerVersionLabel({ ...field, versionMode: 'FIXED', versionSource: 'BUSINESS_VERSION', displayVersion: 1, version: 5 })).toBe('v1')
    expect(pickerVersionLabel({ ...field, catalogMode: 'FROZEN' })).toBe('v3')
    expect(pickerVersionLabel({ _refType: 'API_CONTEXT', id: '13' })).toBe('—')
    expect(pickerVersionLabel(item)).toBe('最新')
  })
  it('按同一资源的业务号回显覆盖后的头修订，不改写引用锚点或固定快照', async () => {
    const selection = { ...fixed, versionSource: 'BUSINESS_VERSION', displayVersion: 1 }
    listFieldVersions.mockResolvedValueOnce({ data: [
      { versionId: '51', versionOwnerId: '7', versionSource: 'BUSINESS_VERSION', displayVersion: 1, version: 4 },
      { versionId: '52', versionOwnerId: '19', versionSource: 'BUSINESS_VERSION', displayVersion: 1, version: 6 },
    ] })
    const wrapper = shallowMount(FieldVersionSelect, { props: { item, selection } })
    await wrapper.vm.load(true)
    expect(wrapper.vm.selected).toBe('BUSINESS_VERSION:52')
    expect(wrapper.vm.selectedEntry.version).toBe(6)
    expect(wrapper.vm.title).toContain('指定业务版本 v1')
    expect(wrapper.vm.title).not.toMatch(/记录|修订/)
    expect(selection.versionId).toBe('9007199254740993')
    expect(wrapper.emitted('change')).toBeUndefined()
    await wrapper.setProps({ selection: fixed })
    expect(wrapper.vm.selected).toBeUndefined()
    expect(wrapper.vm.selectionNotice).toBe('沿用原配置')
    expect(wrapper.vm.title).toContain('原引用保持不变')
    expect(wrapper.props('selection').versionId).toBe('9007199254740993')
    expect(wrapper.emitted('change')).toBeUndefined()
    wrapper.unmount()
  })
  it('再次打开下拉会读取新发布的版本', async () => {
    const first = { versionId: '11', version: 1, displayVersion: 1, versionSource: 'BUSINESS_VERSION' }
    listFieldVersions.mockResolvedValueOnce({ data: [first] }).mockResolvedValueOnce({ data: [{ ...first, versionId: '12', version: 2, displayVersion: 2 }, first] })
    const wrapper = shallowMount(FieldVersionSelect, { props: { item } })
    await wrapper.vm.load(true); await wrapper.vm.load(false); await wrapper.vm.load(true)
    expect(wrapper.vm.versions.map(version => version.versionId)).toEqual(['12', '11'])
    wrapper.unmount()
  })
  it('重新打开业务版本字段时保留来源，并区分同号历史快照缓存', async () => {
    const modelItem = { id: '2', _varId: '2', _refType: 'MODEL_OUTPUT', varCode: 'm.current', varType: 'NUMBER', _ref: { category: 'model', modelId: '7', modelCode: 'm' } }
    const value = { kind: 'REFERENCE', refType: 'MODEL_OUTPUT', refId: '1', code: 'm.old', valueType: 'NUMBER', versionMode: 'FIXED', versionId: '8', versionOwnerId: '7', versionSource: 'BUSINESS_VERSION' }
    getFieldVersionFields.mockResolvedValue({ data: { ...value, fields: [{ refId: '1', refType: 'MODEL_OUTPUT', code: 'm.old', valueType: 'NUMBER' }] } })
    const wrapper = shallowMount(VarPicker, { props: { vars: [modelItem], operandMode: true, value } })
    await wrapper.setData({ groupVersions: { 'model:7': { versionId: '8', versionMode: 'FIXED' } }, popoverVisible: true })
    await flushPromises()
    expect(getFieldVersionFields).toHaveBeenCalledWith({ module: 'model', ownerId: '7' }, '8', 'BUSINESS_VERSION')
    expect(wrapper.vm.groupVersions['model:7'].versionSource).toBe('BUSINESS_VERSION')
    wrapper.unmount()
  })
  it('打开下拉才读取目录，选择业务版本时按原始长 ID 取字段，切回最新时移除固定 ID', async () => {
    const business = { ...fixed, versionSource: 'BUSINESS_VERSION', displayVersion: 2, version: 7, refId: '19', refType: 'VARIABLE' }
    listFieldVersions.mockResolvedValue({ data: [{ ...business, latest: true }] })
    getFieldVersion.mockResolvedValue({ data: business })
    const wrapper = shallowMount(FieldVersionSelect, { props: { item } })
    expect(listFieldVersions).not.toHaveBeenCalled()
    await wrapper.vm.load(true)
    await wrapper.vm.load(true)
    expect(listFieldVersions).toHaveBeenCalledTimes(1)
    await wrapper.vm.change('BUSINESS_VERSION:' + fixed.versionId)
    expect(getFieldVersion).toHaveBeenCalledWith(expect.objectContaining({ refId: '19' }), fixed.versionId, 'BUSINESS_VERSION')
    expect(wrapper.emitted('change')[0][0]).toMatchObject(business)
    await wrapper.vm.change('LATEST')
    expect(wrapper.emitted('change')[1][0]).toMatchObject({ versionMode: 'LATEST', versionId: null, version: 2 })
    wrapper.unmount()
  })
  it('未选字段只暂存版本，已选字段修改版本直接同步输入框', async () => {
    const wrapper = shallowMount(VarPicker, { props: { vars: [item], operandMode: true, value: null } })
    wrapper.vm.openPopover()
    await flushPromises()
    wrapper.vm.changeFieldVersion(item, fixed)
    expect(wrapper.emitted('input')).toBeUndefined()
    wrapper.vm.onItemClick(wrapper.vm.panelItems[0])
    expect(wrapper.emitted('input')[0][0]).toMatchObject({ ...fixed, refId: '19' })
    await wrapper.setProps({ value: wrapper.emitted('input')[0][0] })
    wrapper.vm.changeFieldVersion(item, { versionMode: 'LATEST', versionId: null, version: 3 })
    expect(wrapper.emitted('input').at(-1)[0]).toMatchObject({ code: 'now', versionMode: 'LATEST', versionId: null, version: 3 })
    wrapper.unmount()
  })
  it('模型切换历史版本使用历史子字段 ID，并能重新定位已选历史字段', async () => {
    const modelItem = { id: '2', _varId: '2', _refType: 'MODEL_OUTPUT', varCode: 'm.current', varType: 'NUMBER', _ref: { category: 'model', modelId: '7', modelCode: 'm' } }
    const value = { kind: 'REFERENCE', refType: 'MODEL_OUTPUT', refId: '1', code: 'm.old', valueType: 'NUMBER', ...fixed, versionOwnerId: '7' }
    getFieldVersionFields.mockResolvedValue({ data: { versionId: fixed.versionId, version: 2, versionOwnerId: '7', ownerCode: 'm', fields: [{ refId: '1', refType: 'MODEL_OUTPUT', code: 'm.old', valueType: 'NUMBER' }] } })
    const wrapper = shallowMount(VarPicker, { props: { vars: [modelItem], operandMode: true, value } })
    await wrapper.setData({ popoverVisible: true })
    await flushPromises()
    expect(wrapper.vm.panelItems.map(row => row._varId)).toEqual(['1', '7'])
    expect(wrapper.vm.panelItems[1]).toMatchObject({ _refType: 'MODEL', rootReference: true, versionMode: 'FIXED' })
    expect(wrapper.vm.panelSelectedKey).toBe('MODEL_OUTPUT:1')
    expect(wrapper.vm.panelItems[0]).toMatchObject({ versionMode: 'FIXED', versionId: fixed.versionId })
    wrapper.unmount()
  })
  it('函数当前签名改变后，仍显示并选择所绑定版本的名称、返回类型和参数', async () => {
    const value = { kind: 'FUNCTION', ...fixed, functionId: '19', functionCode: 'oldFn', label: '旧函数', valueType: 'NUMBER', parameters: [{ name: 'n', type: 'NUMBER' }], args: [] }
    const wrapper = shallowMount(VarPicker, { props: { operandMode: true, allowedKinds: ['FUNCTION'], expectedType: 'NUMBER', value,
      functions: [{ id: '19', funcCode: 'newFn', funcName: '新函数', returnType: 'STRING', paramsJson: '[]' }] } })
    wrapper.vm.openPopover()
    await flushPromises()
    expect(wrapper.vm.panelItems[0]).toMatchObject({ varCode: 'oldFn', varLabel: '旧函数', varType: 'NUMBER' })
    wrapper.vm.onItemClick(wrapper.vm.panelItems[0])
    expect(wrapper.emitted('input')[0][0]).toMatchObject({ versionId: fixed.versionId, functionCode: 'oldFn', valueType: 'NUMBER', parameterCount: 1 })
    wrapper.unmount()
  })
  it('同号旧函数、精确快照和已覆盖记录不进入目录，旧引用仅在明确选择业务版本后替换', async () => {
    const legacy = { ...fixed, versionId: '19', versionSource: 'FUNCTION_HISTORY' }
    const business = { ...legacy, version: 6, displayVersion: 1, versionSource: 'BUSINESS_VERSION', refId: '19', refType: 'FUNCTION' }
    listFieldVersions.mockResolvedValue({ data: [
      { versionId: '19', version: 1 }, legacy, business, { ...business, versionId: '17', version: 2 },
      { ...business, versionId: '20', displayVersion: 2, deleted: true },
    ] })
    getFieldVersion.mockResolvedValue({ data: business })
    const wrapper = shallowMount(FieldVersionSelect, { props: { item: { _function: true, function: { id: '19' } }, selection: legacy } })
    await wrapper.vm.load(true)
    expect(wrapper.vm.versions.map(wrapper.vm.versionKey)).toEqual(['BUSINESS_VERSION:19'])
    await wrapper.vm.change('FUNCTION_HISTORY:19')
    await wrapper.vm.change('19')
    expect(getFieldVersion).not.toHaveBeenCalled()
    expect(wrapper.emitted('change')).toBeUndefined()
    expect(wrapper.props('selection')).toMatchObject(legacy)
    await wrapper.vm.change('BUSINESS_VERSION:19')
    expect(getFieldVersion).toHaveBeenCalledWith(expect.objectContaining({ refType: 'FUNCTION' }), '19', 'BUSINESS_VERSION')
    expect(wrapper.emitted('change')[0][0]).toMatchObject({ versionSource: 'BUSINESS_VERSION', versionMode: 'FIXED' })
    wrapper.unmount()
  })
  it('外数接口切换时解除旧版本的忙碌状态，迟到响应不能覆盖新选择或提前解锁', async () => {
    const first = { versionId: '7', versionSource: 'BUSINESS_VERSION', displayVersion: 1, versionOwnerId: '11', refId: '11', refType: 'EXTERNAL_API' }
    const second = { ...first, versionId: '8', versionOwnerId: '12', refId: '12' }
    listFieldVersions.mockResolvedValueOnce({ data: [first] }).mockResolvedValueOnce({ data: [second] })
    let completeFirst, completeSecond
    getFieldVersion.mockReturnValueOnce(new Promise(resolve => { completeFirst = resolve }))
      .mockReturnValueOnce(new Promise(resolve => { completeSecond = resolve }))
    const wrapper = shallowMount(FieldVersionSelect, { props: { item: { _refType: 'EXTERNAL_API', _varId: '11' } } })
    await wrapper.vm.load(true)
    const pendingFirst = wrapper.vm.change('BUSINESS_VERSION:7')
    await wrapper.setProps({ item: { _refType: 'EXTERNAL_API', _varId: '12' } })
    expect(wrapper.emitted('loading')).toEqual([[true], [false]])
    await wrapper.vm.load(true)
    const pendingSecond = wrapper.vm.change('BUSINESS_VERSION:8')
    completeFirst({ data: first })
    await pendingFirst
    expect(wrapper.emitted('change')).toBeUndefined()
    expect(wrapper.emitted('loading')).toEqual([[true], [false], [true]])
    completeSecond({ data: second })
    await pendingSecond
    expect(wrapper.emitted('loading')).toEqual([[true], [false], [true], [false]])
    expect(wrapper.emitted('change')).toEqual([[{ ...second, versionMode: 'FIXED' }]])
    wrapper.unmount()
  })
  it('历史元信息加载期间不允许双击提交旧值', async () => {
    const wrapper = shallowMount(VarPicker, { props: { operandMode: true, vars: [item] } })
    wrapper.vm.openPopover()
    await flushPromises()
    wrapper.vm.pendingVersions[wrapper.vm.pendingVersionKey(item)] = true
    wrapper.vm.onItemClick(item)
    expect(wrapper.emitted('input')).toBeUndefined()
    wrapper.vm.pendingVersions[wrapper.vm.pendingVersionKey(item)] = false
    wrapper.vm.changeFieldVersion(item, fixed)
    wrapper.vm.onItemClick(wrapper.vm.panelItems[0])
    expect(wrapper.emitted('input')[0][0]).toMatchObject({ versionId: fixed.versionId, code: 'old' })
    wrapper.unmount()
  })
})
