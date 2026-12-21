import { access, constants, readFile, rename, unlink, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { parse, parseDocument } from 'yaml'

type PnpmModules = {
  storeDir?: unknown
}

function missingFile(error: unknown) {
  return error instanceof Error && 'code' in error && error.code === 'ENOENT'
}

function singleQuoted(value: string) {
  return "'" + value.replaceAll("'", "''") + "'"
}

/**
 * Keep a profile's pnpm resolution tied to the store recorded by its existing
 * node_modules. A relocated profile can otherwise make every package operation
 * fail before pnpm gets a chance to inspect the requested package.
 */
export async function repairPnpmStore(profileHome: string): Promise<string | undefined> {
  const modulesPath = join(profileHome, 'node_modules', '.modules.yaml')
  let modulesText: string
  try {
    modulesText = await readFile(modulesPath, 'utf8')
  } catch (error) {
    if (missingFile(error)) return undefined
    throw error
  }

  let modules: PnpmModules | null
  try {
    modules = parse(modulesText) as PnpmModules | null
  } catch (error) {
    throw new Error('无法读取 profile 的 node_modules/.modules.yaml', { cause: error })
  }
  const recorded = typeof modules?.storeDir === 'string' ? modules.storeDir.trim() : ''
  if (!recorded) return undefined

  // Never pin a profile to a store that was deleted during a disk migration.
  // In that case pnpm must be allowed to report the reinstall requirement.
  try {
    await access(recorded, constants.F_OK)
  } catch {
    return undefined
  }

  const workspacePath = join(profileHome, 'pnpm-workspace.yaml')
  let workspace = ''
  try {
    workspace = await readFile(workspacePath, 'utf8')
  } catch (error) {
    if (!missingFile(error)) throw error
  }

  const newline = workspace.includes('\r\n') ? '\r\n' : '\n'
  const storeLine = `storeDir: ${singleQuoted(recorded)}`
  const rootStoreDir = /^storeDir[ \t]*:[^\r\n]*$/m
  let next = rootStoreDir.test(workspace)
    ? workspace.replace(rootStoreDir, storeLine)
    : workspace + (workspace && !/\r?\n$/.test(workspace) ? newline : '') + storeLine + newline

  // Validate the final document. This also repairs the common Windows case
  // where a previous double-quoted path made the workspace YAML unreadable.
  const document = parseDocument(next)
  if (document.errors.length > 0) {
    throw new Error('profile 的 pnpm-workspace.yaml 不是有效的 YAML', { cause: document.errors[0] })
  }
  if (next === workspace) return recorded

  const temporaryPath = `${workspacePath}.codex-${process.pid}-${Date.now()}.tmp`
  await writeFile(temporaryPath, next, { encoding: 'utf8', mode: 0o600 })
  try {
    await rename(temporaryPath, workspacePath)
  } catch (renameError) {
    try {
      await writeFile(workspacePath, next, { encoding: 'utf8', mode: 0o600 })
    } catch {
      await unlink(temporaryPath).catch(() => undefined)
      throw renameError
    }
    await unlink(temporaryPath).catch(() => undefined)
  }
  return recorded
}
