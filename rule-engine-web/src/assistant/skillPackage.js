import { parseDocument } from 'yaml'
import { sha256 } from '@noble/hashes/sha2.js'
import { bytesToHex } from '@noble/hashes/utils.js'
import { Unzip, UnzipInflate } from 'fflate'
import { endpoint, checkedFetch, readLimited } from './http.js'

const maxPackage = 5 * 1024 * 1024
const maxManifest = 256 * 1024

export function sourceURL(input) {
  const url = endpoint(input)
  if (url.hostname === 'github.com') {
    const [, owner, repo, mode, ...path] = url.pathname.split('/')
    if (!owner || !repo) throw Error('请填写 GitHub 仓库、目录或 SKILL.md 链接')
    if (!mode) path.push('HEAD', 'SKILL.md')
    else if (mode === 'tree' && path.length) path.push('SKILL.md')
    else if (mode !== 'blob' || path.length < 2 || path.at(-1) !== 'SKILL.md')
      throw Error('请使用 GitHub 仓库、目录或 SKILL.md 文件链接。')
    return 'https://raw.githubusercontent.com/' + [owner, repo, ...path].filter(Boolean).join('/')
  }
  return url.href
}
export async function loadRemote(input, signal) {
  const address = sourceURL(input)
  const blob = await readLimited(await checkedFetch(address, { signal }), maxPackage)
  return inspectSkill(blob, address)
}
function unzipManifest(bytes) {
  let manifest,
    files = 0,
    total = 0
  const paths = new Set()
  const unzip = new Unzip((file) => {
    const path = file.name
    if (
      !path ||
      /^[/\\]|^[a-z]:/i.test(path) ||
      path.includes('\\') ||
      path.includes('\0') ||
      path.split('/').some((x) => x === '..' || x === '.') ||
      paths.has(path)
    )
      throw Error('压缩包路径不安全或重复。')
    paths.add(path)
    if (paths.size > 200) throw Error('压缩包最多包含 200 个条目。')
    if (path.endsWith('/')) return
    files++
    const isManifest = path.split('/').at(-1) === 'SKILL.md'
    if (isManifest && manifest) throw Error('每次只安装一个 Skill，压缩包内存在多个 SKILL.md。')
    const parts = []
    let size = 0
    file.ondata = (error, data, final) => {
      if (error) throw Error('无法解压技能文件。')
      total += data.length
      size += data.length
      if (total > 10 * 1024 * 1024 || (isManifest && size > maxManifest))
        throw Error('技能解压后超过大小限制。')
      if (isManifest) parts.push(data)
      if (isManifest && final) manifest = new Blob(parts)
    }
    file.start()
  })
  unzip.register(UnzipInflate)
  for (let pos = 0; pos < bytes.length; pos += 1024)
    unzip.push(bytes.subarray(pos, pos + 1024), pos + 1024 >= bytes.length)
  if (!manifest) throw Error('压缩包内未找到 SKILL.md。')
  return { manifest, files }
}
export async function inspectSkill(blob, source) {
  if (blob.size > maxPackage || !blob.size) throw Error('请选择非空且不超过 5 MB 的文件。')
  const bytes = new Uint8Array(await blob.arrayBuffer())
  const zip = bytes[0] === 80 && bytes[1] === 75
  const { manifest, files } = zip ? unzipManifest(bytes) : { manifest: blob, files: 1 }
  if (manifest.size > maxManifest) throw Error('SKILL.md 最多 256 KB。')
  const raw = (await manifest.text()).replace(/^\uFEFF/, '').replaceAll('\r\n', '\n')
  const match = raw.match(/^---[ \t]*\n([\s\S]*?)\n---[ \t]*\n([\s\S]+)$/)
  if (!match || !match[2].trim()) throw Error('SKILL.md 需要 YAML 头和说明正文。')
  const doc = parseDocument(match[1], { schema: 'core', uniqueKeys: true })
  if (doc.errors.length || doc.warnings.length) throw Error('SKILL.md 的 YAML 头无法解析。')
  const data = doc.toJS({ maxAliasCount: 0 })
  if (typeof data?.name !== 'string' || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(data.name) || data.name.length > 64)
    throw Error('name 需为 1–64 个小写字母、数字或单连字符，不能以连字符开头或结尾。')
  if (typeof data.description !== 'string' || !data.description.trim() || data.description.length > 1024)
    throw Error('请提供非空且不超过 1024 字符的 description。')
  const version = data.metadata?.version ?? data.version ?? '未标版本'
  const digest = bytesToHex(sha256(bytes))
  return {
    name: data.name,
    description: data.description.trim(),
    version: String(version).slice(0, 48),
    tools: String(data['allowed-tools'] ?? '未声明'),
    source,
    digest,
    files,
    body: match[2].trim(),
    manifest: raw,
    blob,
    enabled: true,
  }
}
