import { mount, flushPromises } from '@vue/test-utils'
import { listFiles } from '@/api/sftpFiles'
import { fileRows, acceptFile, previewType, validPath, fileType } from '@/components/sftp/fileDisplay'
import SftpClient from '@/components/sftp/SftpClient.vue'

vi.mock('@/api/sftpFiles', () => ({ listFiles: vi.fn(), getFile: vi.fn(), uploadFile: vi.fn(), changeFile: vi.fn() }))

const file = { name: '申请.json', size: 28, modified: 1000, directory: false }
const folder = { name: '档案', directory: true, modified: 500 }
const listing = (entries, prefix = '') => ({ data: { entries, prefix, writable: false, deletable: false } })

describe('SFTP 网页客户端', () => {
  beforeEach(() => vi.resetAllMocks())
  it('切换项目时中断旧请求，过期响应不能覆盖新目录', async () => {
    let finish
    listFiles.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce(listing([file], 'u7/'))
    const panel = mount(SftpClient, { props: { source: 'ENGINE', projectId: 11 }, shallow: true })
    expect(listFiles.mock.calls[0][2].aborted).toBe(false)
    await panel.setProps({ projectId: 12 })
    expect(listFiles.mock.calls[0][2].aborted).toBe(true)
    finish(listing([folder]))
    await flushPromises()
    expect(panel.get('.file-name').text()).toBe(file.name)
    expect(panel.find('input[type=file]').exists()).toBe(false)
    panel.unmount()
  })

  it('只在选择时拼接项目上传者前缀，浏览子目录继续传相对路径', async () => {
    listFiles.mockResolvedValueOnce(listing([folder], 'u7/')).mockResolvedValueOnce(listing([file], 'u7/'))
    const panel = mount(SftpClient, { props: { source: 'ENGINE', projectId: 12, picker: true }, shallow: true })
    await flushPromises()
    await panel.get('.file-name').trigger('click')
    await flushPromises()
    expect(listFiles.mock.calls[1][1]).toBe('档案')
    const select = panel.get('.actions > el-button-stub')
    expect(select.text()).toBe('选择')
    await select.trigger('click')
    expect(panel.emitted('select')).toEqual([['u7/档案/申请.json']])
    panel.unmount()
  })

  it('只读引用模式即使目录可写也禁止文件操作，只返回相对路径及稳定来源', async () => {
    const response = { data: { entries: [file], prefix: 'u7/', writable: true, deletable: true } }
    listFiles.mockResolvedValueOnce(response)
    const panel = mount(SftpClient, {
      props: { source: 'ENGINE', projectId: 12, initialPath: '档案', referencePicker: true, accept: '.json' },
      shallow: true,
    })
    await flushPromises()
    expect(panel.find('input[type=file]').exists()).toBe(false)
    expect(panel.find('el-dropdown-stub').exists()).toBe(false)
    expect(panel.text()).toContain('只读')
    await panel.get('.file-name').trigger('click')
    expect(panel.emitted('pick')).toEqual([[{
      name: file.name, size: file.size, sftp: { source: 'ENGINE', projectId: '12', path: '档案/申请.json' },
    }]])
    panel.unmount()
  })

  it('层级列视图按根目录到当前目录展开，并沿用文件相对路径', async () => {
    listFiles.mockResolvedValueOnce(listing([folder]))
      .mockResolvedValueOnce(listing([file], 'u7/'))
    const panel = mount(SftpClient, { props: { source: 'ENGINE', projectId: 12 }, shallow: true })
    await flushPromises()
    await panel.get('[aria-label="层级视图"]').trigger('click')
    await flushPromises()
    expect(panel.find('.column-view').exists()).toBe(true)
    expect(panel.findAll('.column-pane')).toHaveLength(1)
    await panel.get('.column-entry').trigger('click')
    await flushPromises()
    expect(listFiles.mock.calls.at(-1)[1]).toBe('档案')
    expect(panel.findAll('.column-pane')).toHaveLength(2)
    panel.unmount()
  })

  it('文件夹优先，按名称搜索，不会把脚本或矢量图片作为活动网页打开', () => {
    expect(fileRows([file, folder], '', 'modified')).toEqual([folder, file])
    expect(fileRows([file, folder], '.JSON', 'name')).toEqual([file])
    expect(previewType('恶意.html')).toBe('text/plain')
    expect(previewType('文件.svg')).toBe('')
    expect(previewType('截图.PNG')).toBe('image/png')
    expect(acceptFile('模型.tar.gz', '.pmml,.tar.gz')).toBe(true)
    expect(acceptFile('模型.pmml.exe', '.pmml')).toBe(false)
    for (const path of ['../其他账户', '/managed', '目录//文件', 'a\\b', '*.json']) expect(validPath(path)).toBe(false)
    expect(validPath('资料/Report_2026.json')).toBe(true)
  })

  it('支持按类型和方向排序，类型名称来自文件扩展名', () => {
    const rows = [
      { name: '报告.json', size: 8, modified: 2, directory: false },
      { name: '照片.png', size: 12, modified: 1, directory: false },
      { name: '资料', size: 0, modified: 3, directory: true },
    ]
    expect(fileType(rows[0])).toBe('JSON 文件')
    expect(fileRows(rows, '', 'type', 'asc').map(item => item.name)).toEqual(['资料', '报告.json', '照片.png'])
    expect(fileRows(rows, '', 'size', 'desc').map(item => item.name)).toEqual(['资料', '照片.png', '报告.json'])
  })
})
