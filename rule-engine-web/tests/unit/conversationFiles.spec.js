import { describe, expect, test } from 'vitest'
import { parseTsv } from '@/assistant/conversationFiles'

describe('会话文件 TSV 解析', () => {
  test('解析表头、CRLF、空单元格和引号内 Tab', () => {
    expect(parseTsv('类型\t说明\r\nTABLE\t"条件\t动作"\r\n')).toEqual({
      headers: ['类型', '说明'],
      rows: [['TABLE', '条件\t动作']],
    })
  })

  test('数据列多于表头时补齐列名和空单元格', () => {
    expect(parseTsv('名称\n规则\t已启用')).toEqual({
      headers: ['名称', '列 2'],
      rows: [['规则', '已启用']],
    })
  })
})
