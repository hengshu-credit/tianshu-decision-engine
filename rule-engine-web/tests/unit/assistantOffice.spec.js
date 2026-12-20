import { isOffice, releaseDocuments, addOffice } from '@/assistant/office'
import { generatedFiles, historyFiles, fileStatus, transcript, linkedIds, conversationLink } from '@/assistant/conversationFiles'
import { officeImport, officeClose, officeCloseKeepalive } from '@/api/aiOffice'

vi.mock('@/api/aiOffice', () => ({
  officeClose: vi.fn().mockResolvedValue({}),
  officeCloseKeepalive: vi.fn().mockResolvedValue({}),
  officeImport: vi.fn(),
}))

test('Office 只导入已有文件，回答和生成要求不会创建新文档', async () => {
  const s = { documents: [], conversation: 'first' }
  expect(isOffice('汇总.xlsx')).toBe(true)
  await addOffice(s, { format: 'xlsx', message: { answer: '请生成 Excel、Word 和 PPT' } }, () => true)
  expect(officeImport).not.toHaveBeenCalled()
  expect(s.documents).toEqual([])
  expect(generatedFiles('```file:表格.xlsx\n不生成\n```')).toEqual([])
  expect(generatedFiles('```file:../report.md\n不生成\n```')).toEqual([])
  const item = { name: '汇总.docx', file: new File(['existing'], '汇总.docx') }
  officeImport.mockResolvedValueOnce({ data: { id: 'imported' } })
  expect(await addOffice(s, item, () => true)).toBe('imported')
  expect(officeImport).toHaveBeenCalledWith(item, { maxBytes: 10 * 1024 * 1024, cleanupMinutes: 30 })
})

test('会话导出保留全部轮次、Markdown 表格和代码，文件仅按显式文件名生成', async () => {
  const answer = '## 审批情况\n\n| **原字段** | raw_code |\n|---|---|\n|001|88%|\n\n- 持续复核'
  const questions = Array.from({ length: 12 }, (_, i) => ({ text: '问题' + i, answer }))
  const md = transcript({ title: '报告', messages: questions })
  expect(md.match(/## 用户/g)).toHaveLength(12)
  expect(md).toContain('问题0')
  expect(md).toContain('问题11')
  expect(md).toContain(answer)
  expect(generatedFiles(answer)).toEqual([])
  const files = generatedFiles('```file:结果.md\n' + answer + '\n```')
  expect(files[0].name).toBe('结果.md')
  expect(await files[0].file.text()).toBe(answer)
  const link = conversationLink('abcdef123456')
  expect(linkedIds(link + ' 与 ' + link)).toEqual(['abcdef123456'])
  expect(linkedIds('https://example.org/#/ai?conversation=abcdef123456')).toEqual([])
})

test('历史仅重建已保存上传件的个人引用，生成件按顺序关联同名回执且不重复写入', async () => {
  const answer = '```file:输出.csv\n1,2\n```\n```file:输出.csv\n3,4\n```'
  const files = historyFiles({
    answer,
    deliveries: [
      { kind: 'UPLOAD', name: '原件.xlsx', savedName: '原件-bc.xlsx', size: 301, status: 'SAVED' },
      { kind: 'UPLOAD', name: '只读.csv', status: 'NO_ACCESS' },
      { kind: 'GENERATED', name: '输出.csv', savedName: '输出-a.csv', status: 'SAVED' },
      { kind: 'GENERATED', name: '输出.csv', status: 'FAILED' },
    ],
  })
  expect(files).toHaveLength(3)
  expect(files[0].sftp).toEqual({ source: 'ENGINE', projectId: null, path: 'ai/原件-bc.xlsx' })
  expect(files[0].file).toBeUndefined()
  expect(fileStatus(files[1])).toContain('/ai/输出-a.csv')
  expect(fileStatus(files[2])).toContain('自动保存失败')
  expect(await files[2].file.text()).toBe('3,4')
  expect(fileStatus(historyFiles({ answer })[0])).toBe('')
  expect(fileStatus({ delivery: { status: 'READ_ONLY' } })).toContain('只读模式')
})

test('用户关闭会话后没有迟到的文档，主动清理服务端副本', async () => {
  const s = { documents: [{ id: 'existing' }], conversation: 'first' }
  officeImport.mockImplementationOnce(async () => {
    s.conversation = 'next'
    return { data: { id: 'late' } }
  })
  const id = await addOffice(s, { name: '表格.xlsx', file: new File(['existing'], '表格.xlsx') }, () => true)
  expect(id).toBeUndefined()
  expect(officeClose).toHaveBeenCalledWith('late')
  expect(s.documents).toHaveLength(1)
  releaseDocuments(s)
  expect(officeClose).toHaveBeenCalledWith('existing')
  expect(s.documents).toHaveLength(0)
})

test('页面卸载使用 keepalive 释放 Office 文档会话', async () => {
  const s = { documents: [{ id: 'pagehide' }], officeId: 'pagehide' }
  releaseDocuments(s, { keepalive: true })
  expect(officeCloseKeepalive).toHaveBeenCalledWith('pagehide')
  expect(officeClose).not.toHaveBeenCalledWith('pagehide')
  expect(s.documents).toEqual([])
  expect(s.officeId).toBe('')
})
