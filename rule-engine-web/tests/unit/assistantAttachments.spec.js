import { attachmentError, clipboardAttachments, clipboardFileItems } from '@/assistant/attachments'

function clipboardData(files) {
  return {
    items: files.map((file) => ({ kind: 'file', getAsFile: () => file })),
    files,
  }
}

test('读取剪贴板中的截图和文档并补齐可提交文件名', async () => {
  const image = new File(['png'], '', { type: 'image/png' })
  const document = new File(['内容'], '资料.docx', {
    type: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  })
  const data = clipboardData([image, document])

  expect(clipboardFileItems(data)).toEqual([image, document])
  const result = await clipboardAttachments(data)

  expect(result.rejected).toEqual([])
  expect(result.files.map((file) => file.name)).toEqual(['粘贴图片.png', '资料.docx'])
  expect(result.files[0].file).toBeInstanceOf(File)
  expect(result.files[0].file.type).toBe('image/png')
})

test('多次粘贴无文件名截图时保持附件名称唯一', async () => {
  const images = [
    new File(['png-1'], '', { type: 'image/png' }),
    new File(['png-2'], '', { type: 'image/png' }),
  ]
  const result = await clipboardAttachments(clipboardData(images), ['粘贴图片.png'])

  expect(result.files.map((file) => file.name)).toEqual(['粘贴图片-2.png', '粘贴图片-3.png'])
})

test('粘贴同名文件时保留每份内容并自动区分文件名', async () => {
  const files = [
    new File(['第一份'], '截图.png', { type: 'image/png' }),
    new File(['第二份'], '截图.png', { type: 'image/png' }),
    new File(['第一份'], '截图.png', { type: 'image/png' }),
  ]
  const result = await clipboardAttachments(clipboardData(files))

  expect(result.rejected).toEqual([])
  expect(result.files.map((file) => file.name)).toEqual(['截图.png', '截图-2.png', '截图-3.png'])
  await expect(result.files[0].file.text()).resolves.toBe('第一份')
  await expect(result.files[1].file.text()).resolves.toBe('第二份')
  await expect(result.files[2].file.text()).resolves.toBe('第一份')
  expect(attachmentError(result.files)).toBe('')
})

test('剪贴板中的不支持类型不会绕过附件边界', async () => {
  const archive = new File(['zip'], '资料.zip', { type: 'application/zip' })
  const result = await clipboardAttachments(clipboardData([archive]))

  expect(result.files).toEqual([])
  expect(result.rejected).toEqual(['资料.zip'])
})
