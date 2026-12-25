import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { createConverter } from '@deepseek-ai/libreoffice-kit'
import { strToU8, zipSync } from 'fflate'

// 在最终镜像内禁网执行。新账户应直接得到两个插件，已有账户保留自己的配置。
const home = mkdtempSync(join(tmpdir(), 'ai-image-'))
const cli = join(process.cwd(), 'node_modules/@deepseek-ai/dsh/lib/bin.js')
const key = 'local-build-fixture'
const dump = (args, credential) => execFileSync('offline/node.sh', [cli, 'tianshu-web', ...args, '--dump-config'], {
  encoding: 'utf8', timeout: 30000, env: { PATH: process.env.PATH, HOME: home, DSH_HOME: home,
    DO_NOT_TRACK: '1', TIANSHU_AI_DEEPSEEK_KEY: credential },
})
try {
  const first = dump(['--from-default-profile', 'web'], key)
  assert.match(first, /name: dshmarket/)
  assert.match(first, /name: dsh-tianshu-context/)
  assert.match(first, /provider: tianshu-intranet/)
  assert.match(first, /baseURL: https:\/\/inference\.example\.invalid\/v1/)
  assert.ok(!first.includes(key))
  const patch = join(home, 'profiles/tianshu-web/cordis.patch.yml')
  writeFileSync(patch, '# user preference\n[]\n')
  assert.doesNotMatch(dump([], ''), /provider: tianshu-intranet/)
  assert.equal(readFileSync(patch, 'utf8'), '# user preference\n[]\n')

  const inputPath = join(home, 'test.docx')
  const outputPath = join(home, 'test.pdf')
  const schemas = 'http://schemas.openxmlformats.org'
  writeFileSync(inputPath, zipSync({
    '[Content_Types].xml': strToU8(`<Types xmlns="${schemas}/package/2006/content-types">
      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
      <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
    </Types>`),
    '_rels/.rels': strToU8(`<Relationships xmlns="${schemas}/package/2006/relationships">
      <Relationship Id="rId1" Type="${schemas}/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
    </Relationships>`),
    'word/document.xml': strToU8(`<w:document xmlns:w="${schemas}/wordprocessingml/2006/main">
      <w:body><w:p><w:r><w:t>Offline Office</w:t></w:r></w:p></w:body>
    </w:document>`),
  }))
  const converter = await createConverter({ timeoutMs: 60000 })
  try {
    const result = await converter.render({ inputPath, outputPath })
    assert.equal(result.pageCount, 1)
    assert.equal(readFileSync(outputPath).subarray(0, 5).toString(), '%PDF-')
  } finally {
    await converter.dispose()
  }
  console.log('禁网检查通过，首次加载、模型路由、账户配置保留和 DOCX 转 PDF 均正常')
} finally {
  rmSync(home, { recursive: true, force: true })
}
