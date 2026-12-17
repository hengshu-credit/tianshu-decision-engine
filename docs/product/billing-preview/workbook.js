import { strToU8, zipSync } from 'fflate'

// 离线演示只导出文本与数值。业务输入始终写为 inlineStr，不允许转换成公式或超链接。
const xml = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
const ns = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
const rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const mime = 'application/vnd.openxmlformats-officedocument.spreadsheetml.'
function escapeXml(v) {
  return Array.from(String(v))
    .filter((c) => c.codePointAt(0) >= 32 || '\t\r\n'.includes(c))
    .join('')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
}
function relations(list) {
  return (
    '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' +
    list
      .map(
        ([kind, path], i) =>
          '<Relationship Id="rId' + (i + 1) + '" Type="' + rel + '/' + kind + '" Target="' + path + '"/>'
      )
      .join('') +
    '</Relationships>'
  )
}
const styles =
  '<styleSheet xmlns="' +
  ns +
  '">' +
  '<numFmts count="1"><numFmt numFmtId="164" formatCode="#,##0.00####"/></numFmts>' +
  '<fonts count="2"><font><sz val="11"/><name val="Microsoft YaHei"/></font><font><b/><sz val="11"/><color rgb="FFFFFFFF"/><name val="Microsoft YaHei"/></font></fonts>' +
  '<fills count="5"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill>' +
  ['FF5738AD', 'FFF1ECFF', 'FFF6F7FB']
    .map(
      (color) =>
        '<fill><patternFill patternType="solid"><fgColor rgb="' +
        color +
        '"/><bgColor indexed="64"/></patternFill></fill>'
    )
    .join('') +
  '</fills>' +
  '<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>' +
  '<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>' +
  '<cellXfs count="7">' +
  [
    [0, 0, 0],
    [2, 1, 0],
    [0, 0, 164],
    [3, 0, 0],
    [3, 0, 164],
    [4, 0, 0],
    [4, 0, 164],
  ]
    .map(
      ([fill, font, fmt]) =>
        '<xf xfId="0" numFmtId="' +
        fmt +
        '" fontId="' +
        font +
        '" fillId="' +
        fill +
        '" borderId="0" applyNumberFormat="1" applyFill="1" applyFont="1"><alignment vertical="center"/></xf>'
    )
    .join('') +
  '</cellXfs>' +
  '<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>'
const letter = (i) => String.fromCharCode(65 + i)
function worksheet(sheet) {
  const { name, title, headers, rows } = sheet
  const cols = headers.map((label, i) => {
    const width =
      label === '统计日期' && name === '月度账单' ? 44 : /名称|计费标准|单价|计费价格/.test(label) ? 25 : 16
    return '<col min="' + (i + 1) + '" max="' + (i + 1) + '" width="' + width + '" customWidth="1"/>'
  })
  const lines = [[title], headers, ...rows].map((values, r) => {
    const band = name === '月度账单' ? values[3] : null
    const base = band === '本期合计' ? 3 : band === '月度合计' ? 5 : 0
    const cells = values.map((v, i) => {
      const numeric = typeof v === 'number' && Number.isFinite(v)
      const currency = numeric && /费用|价格|单价/.test(headers[i])
      const style = r === 0 ? 3 : r === 1 ? 1 : currency ? (base ? base + 1 : 2) : base
      const address = letter(i) + (r + 1)
      return (
        '<c r="' +
        address +
        '" s="' +
        style +
        '" ' +
        (numeric
          ? 't="n"><v>' + v + '</v>'
          : 't="inlineStr"><is><t xml:space="preserve">' + escapeXml(v) + '</t></is>') +
        '</c>'
      )
    })
    return '<row r="' + (r + 1) + '" ht="' + (r < 2 ? 26 : 21) + '" customHeight="1">' + cells.join('') + '</row>'
  })
  return (
    '<worksheet xmlns="' +
    ns +
    '"><sheetViews><sheetView showGridLines="0" workbookViewId="0"><pane ySplit="2" topLeftCell="A3" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews><cols>' +
    cols.join('') +
    '</cols><sheetData>' +
    lines.join('') +
    '</sheetData><mergeCells count="1"><mergeCell ref="A1:' +
    letter(headers.length - 1) +
    '1"/></mergeCells></worksheet>'
  )
}
export function excelFile(sheets) {
  const files = {}
  function add(path, body) {
    files[path] = strToU8(xml + body)
  }
  const paths = sheets.map((_, i) => 'worksheets/sheet' + (i + 1) + '.xml')
  const types = [
    ['workbook.xml', 'sheet.main'],
    ['styles.xml', 'styles'],
    ...paths.map((path) => [path, 'worksheet']),
  ]
  add(
    '[Content_Types].xml',
    '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>' +
      types
        .map(([path, kind]) => '<Override PartName="/xl/' + path + '" ContentType="' + mime + kind + '+xml"/>')
        .join('') +
      '</Types>'
  )
  add('_rels/.rels', relations([['officeDocument', 'xl/workbook.xml']]))
  add(
    'xl/workbook.xml',
    '<workbook xmlns="' +
      ns +
      '" xmlns:r="' +
      rel +
      '"><sheets>' +
      sheets
        .map(
          (sheet, i) =>
            '<sheet name="' + escapeXml(sheet.name) + '" sheetId="' + (i + 1) + '" r:id="rId' + (i + 1) + '"/>'
        )
        .join('') +
      '</sheets></workbook>'
  )
  add(
    'xl/_rels/workbook.xml.rels',
    relations([...paths.map((path) => ['worksheet', path]), ['styles', 'styles.xml']])
  )
  add('xl/styles.xml', styles)
  sheets.forEach((sheet, i) => add('xl/' + paths[i], worksheet(sheet)))
  return new Blob([zipSync(files, { level: 6 })], { type: mime + 'sheet' })
}
