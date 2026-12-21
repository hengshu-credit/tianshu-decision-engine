const { strToU8, zipSync } = require('fflate')

// 最小 OOXML 测试文档。两页使用不同文字，以便检查预览确实读取和呈现了文件。
const ns = 'http://schemas.openxmlformats.org'
const relations = ns + '/officeDocument/2006/relationships'
const content = 'application/vnd.openxmlformats-officedocument.'
const relationships = rows => '<Relationships xmlns="' + ns + '/package/2006/relationships">' +
  rows.map(([type, path], index) => `<Relationship Id="rId${index + 1}" Type="${relations}/${type}" Target="${path}"/>`).join('') +
  '</Relationships>'

function officeFile(name, type, entry, parts) {
  const files = {
    '_rels/.rels': relationships([['officeDocument', entry]]),
    '[Content_Types].xml': `<Types xmlns="${ns}/package/2006/content-types">
      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
      <Default Extension="xml" ContentType="application/xml"/>
      ${parts.filter(([, kind]) => kind).map(([path, kind]) =>
        `<Override PartName="/${path}" ContentType="${content}${kind}+xml"/>`).join('')}
    </Types>`,
    ...Object.fromEntries(parts.map(([path, , body]) => [path, body])),
  }
  return {
    name, mimeType: content + type,
    buffer: Buffer.from(zipSync(Object.fromEntries(Object.entries(files).map(([path, xml]) => [path, strToU8(xml)])))),
  }
}

function wordFile() {
  return officeFile('评审报告.docx', 'wordprocessingml.document', 'word/document.xml', [
    ['word/document.xml', 'wordprocessingml.document.main', `<w:document xmlns:w="${ns}/wordprocessingml/2006/main"><w:body>
      <w:p><w:r><w:t>Report overview</w:t><w:br w:type="page"/><w:t>Report conclusion</w:t></w:r></w:p>
    </w:body></w:document>`],
  ])
}

function slidesFile() {
  const slides = ['Presentation overview', 'Presentation conclusion']
  return officeFile('演示文稿.pptx', 'presentationml.presentation', 'ppt/presentation.xml', [
    ['ppt/presentation.xml', 'presentationml.presentation.main', `<p:presentation xmlns:p="${ns}/presentationml/2006/main" xmlns:r="${relations}">
      <p:sldIdLst><p:sldId id="256" r:id="rId1"/><p:sldId id="257" r:id="rId2"/></p:sldIdLst>
      <p:sldSz cx="9144000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/>
    </p:presentation>`],
    ['ppt/_rels/presentation.xml.rels', null, relationships(slides.map((_, i) => ['slide', `slides/slide${i + 1}.xml`]))],
    ...slides.map((title, i) => [`ppt/slides/slide${i + 1}.xml`, 'presentationml.slide',
      `<p:sld xmlns:p="${ns}/presentationml/2006/main" xmlns:a="${ns}/drawingml/2006/main">
        <p:cSld><p:spTree>
          <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>
          <p:sp><p:nvSpPr><p:cNvPr id="2" name="Title"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>
            <p:spPr><a:xfrm><a:off x="500000" y="500000"/><a:ext cx="8000000" cy="1200000"/></a:xfrm>
              <a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>
            <p:txBody><a:bodyPr/><a:p><a:r><a:t>${title}</a:t></a:r></a:p></p:txBody>
          </p:sp>
        </p:spTree></p:cSld>
      </p:sld>`]),
  ])
}

module.exports = { wordFile, slidesFile }
