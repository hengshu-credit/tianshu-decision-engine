import { describe, expect, test } from 'vitest'
import { canFormatPackageFile, formatPackageFile } from '@/utils/packageFileFormatter'
import { pythonFileLanguage } from '@/utils/pythonEditor'

const format = (path, text) => formatPackageFile(pythonFileLanguage(path), path, text)

describe('模型包代码格式化', () => {
  test('常用脚本、配置文件和文档按扩展名识别，纯文本及二进制不提供格式化', () => {
    for (const ext of ['py', 'json', 'JSONC', 'yml', 'yaml', 'toml', 'sql', 'xml', 'md', 'markdown',
      'js', 'cjs', 'mjs', 'jsx', 'ts', 'tsx', 'htm', 'html', 'css', 'less', 'scss']) {
      expect(canFormatPackageFile(pythonFileLanguage('dir/file.' + ext)), ext).toBe(true)
    }
    for (const ext of ['csv', 'txt', 'ini', 'cfg', 'lock', 'bin', 'onnx', 'constructor']) {
      expect(canFormatPackageFile(pythonFileLanguage('file.' + ext)), ext).toBe(false)
    }
  })

  test('只改 JSON 的空白，保留重复键、原始转义、数字原文和末尾换行', async () => {
    const input = '{"B":1.2300e-8,"2":9007199254740993123,"B":"\\u0041"}\r\n'
    const result = await format('fields.JSON', input)
    expect(result).toBe('{\r\n  "B": 1.2300e-8,\r\n  "2": 9007199254740993123,\r\n  "B": "\\u0041"\r\n}\r\n')
    expect(await format('fields.JSON', result)).toBe(result)
    expect(await format('list.json', '[1,2,3]')).toBe('[\n  1,\n  2,\n  3\n]')
  })

  test('JSONC 支持注释和尾逗号，普通 JSON 报出语法错误的位置', async () => {
    const config = '{"fields":[1,2,],// 说明\n"b":3,}'
    const text = await format('config.jsonc', config)
    expect(text).toContain('// 说明')
    expect(text).toContain('"b": 3,')
    await expect(format('config.json', config)).rejects.toMatchObject({ position: { lineNumber: 1 } })
    await expect(format('config.json', '{\n "x":}')).rejects.toMatchObject({ position: { lineNumber: 2, column: 6 } })
  })

  test('长数组的顺序不变，超过在线编辑上限时不生成无法重开的文件', async () => {
    const names = Array.from({ length: 20000 }, (_, i) => 'long_key_name_' + i)
    expect(await format('names.json', JSON.stringify(names))).toBe(JSON.stringify(names, null, 2))
    const large = JSON.stringify(Array(40000).fill('字段名'))
    await expect(format('data.json', large)).rejects.toThrow('512 KiB')
  })

  test('YAML 保留注释、别名和精确字面量，解析错误带行号', async () => {
    const result = await format('config.yaml', '# 模型\nspec: &data\n    keys: [a,b,9007199254740993123]\nuse: *data')
    expect(result).toContain('# 模型')
    expect(result).toContain('  keys: [a, b, 9007199254740993123]')
    expect(result).toContain('use: *data')
    await expect(format('config.yml', 'a: [1, 2')).rejects.toMatchObject({ position: { lineNumber: 1 } })
  })

  test('SQL 中的参数标记与标识符不变', async () => {
    const result = await format('query.sql', 'select userId,user_code from log where x=:id and y=%(value)s and z=#{code}')
    expect(result).toContain('  userId,\n  user_code')
    expect(result).toContain('x = :id')
    expect(result).toContain('y = %(value)s')
    expect(result).toContain('z = #{code}')
  })

  test('XML 保留混合内容和显式保留的空格，拒绝不配对的标签', async () => {
    const text = '<root><p>a <b>b</b> c</p><n xml:space="preserve">  </n></root>'
    expect(await format('data.xml', text)).toBe('<root>\n  <p>a <b>b</b> c</p>\n  <n xml:space="preserve">  </n>\n</root>')
    await expect(format('data.xml', '<root><a></b></root>')).rejects.toThrow()
  })
})
