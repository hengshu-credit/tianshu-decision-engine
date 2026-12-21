import LocalAttachmentStore, { prepareImageFile } from '@deepseek-ai/dsh-attachment-local'
import { AttachmentId } from '@deepseek-ai/dsh-attachment'
import { createHash } from 'node:crypto'
import { join } from 'node:path'
import { root } from './index.mjs'

const limit = 10 << 20
const digest = bytes => AttachmentId('sha256:' + createHash('sha256').update(bytes).digest('hex'))
const directory = join(root, 'attachments')

function leaf(value) {
  return String(value || '').split(/[/\\]/u).at(-1).replace(/[\u0000-\u001f<>:"|?*%]/gu, '_').trim() || 'file'
}

function attachmentPath(ref) {
  const match = /^sha256:([a-f0-9]{64})$/u.exec(ref.attachmentId)
  if (!match) throw Error('附件标识无效')
  const extension = ref.mediaType?.split('/').at(-1) || leaf(ref.name).match(/\.([a-z0-9]{1,16})$/iu)?.[1] || 'bin'
  if (!/^[a-z0-9]{1,16}$/iu.test(extension)) throw Error('附件类型无效')
  return join(directory, match[1] + '.' + extension)
}

// 复用 DSH 的拖入、粘贴、摘要引用及图片归一化。正文只通过账户 SFTP 服务存取。
export default class SftpAttachments extends LocalAttachmentStore {
  static inject = ['fs']

  fileHostPath(ref) { return attachmentPath(ref) }
  imageHostPath(ref) { return attachmentPath(ref) }

  async store(ref, data, signal) {
    if (data.byteLength > limit) throw Error('附件超过 10 MiB 上限')
    const fs = this.ctx.fs
    const folder = await fs.resolve(directory)
    if (!await fs.info(folder, signal)) {
      try { await fs.mkdir(folder, signal) }
      catch (failure) { if (failure.code !== 'FS_ALREADY_EXISTS') throw failure }
    }
    const target = await fs.resolve(attachmentPath(ref))
    try {
      await fs.writeBytes(target, data, { kind: 'createIfAbsent' }, signal)
    } catch (failure) {
      if (failure.code !== 'FS_ALREADY_EXISTS') throw failure
      await this.verified(ref, signal)
    }
    return ref
  }

  async verified(ref, signal) {
    const fs = this.ctx.fs
    const data = await fs.readBytes(await fs.resolve(attachmentPath(ref)), signal)
    if (data.length !== ref.bytes || digest(data) !== ref.attachmentId) throw Error('SFTP 附件内容已变化，请重新选择')
    return data
  }

  async saveFile({ data, name, signal }) {
    return this.store({ name: leaf(name), attachmentId: digest(data), bytes: data.byteLength }, data, signal)
  }

  async saveFileStream({ data, name, signal }) {
    const chunks = []
    let size = 0
    for await (const chunk of data) {
      signal?.throwIfAborted()
      size += chunk.byteLength
      if (size > limit) throw Error('附件超过 10 MiB 上限')
      chunks.push(Buffer.from(chunk))
    }
    return this.saveFile({ data: Buffer.concat(chunks, size), name, signal })
  }

  async *readFileStream(ref, signal) {
    const data = await this.verified(ref, signal)
    for (let offset = 0; offset < data.length; offset += 65536) {
      signal?.throwIfAborted()
      yield data.subarray(offset, offset + 65536)
    }
  }

  async saveImages(inputs) {
    this.validateImageBatch(inputs)
    const prepared = []
    for (const input of inputs) prepared.push(await prepareImageFile(input, this.imageLimits, this.normalizationPolicy))
    const refs = []
    for (const { ref, data } of prepared) refs.push(await this.store(ref, data))
    return refs
  }

  async saveImage(input) {
    return (await this.saveImages([input]))[0]
  }

  async readImage(ref, signal) {
    return { ref, data: await this.verified(ref, signal) }
  }
}
