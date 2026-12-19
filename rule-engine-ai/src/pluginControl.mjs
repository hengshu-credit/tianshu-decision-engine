import net from 'node:net'

export const inject = ['pluginManager']

function send(socket, value) {
  if (socket.destroyed) return
  socket.write(JSON.stringify(value) + '\n')
}

async function execute(manager, command) {
  switch (command.action) {
    case 'list_plugins':
      {
        const entries = await manager.listPlugins()
        return { entries, total: entries.length }
      }
    case 'list_bundles':
      {
        const [entries, plugins] = await Promise.all([manager.listBundles(), manager.listPlugins()])
        const byEntryId = new Map(plugins.map((plugin) => [plugin.entryId, plugin]))
        for (const bundle of entries) {
          bundle.rows = bundle.rows.map((row) => {
            const plugin = row.entryId ? byEntryId.get(row.entryId) : undefined
            return plugin
              ? {
                  ...row,
                  enabled: plugin.enabled,
                  readOnlyReason: plugin.readOnlyReason,
                  fiberPhase: plugin.fiberPhase,
                  diagnostic: plugin.diagnostic,
                }
              : row
          })
        }
        return { entries, total: entries.length }
      }
    case 'list_version_exemptions':
      return manager.listVersionExemptions()
    case 'set_plugin':
      return manager.setPluginEnabled(command.target, command.enabled)
    case 'set_bundle':
      return manager.setBundleEnabled(command.target, command.enabled)
    case 'install_bundle':
      return manager.installBundle(command.target, {
        ...(command.enabled === undefined ? {} : { enabled: command.enabled }),
        ...(command.approvedBuilds === undefined ? {} : { approvedBuilds: command.approvedBuilds }),
        ...(command.registry === undefined ? {} : { registry: command.registry }),
      })
    case 'remove_bundle':
      return manager.removeBundle(command.target)
    case 'set_version_exemption':
      return manager.setVersionExemption(command.target, command.runtimeVersion, command.enabled, command.acceptRisk)
    default:
      throw new Error('不支持的插件管理操作')
  }
}

export function apply(ctx) {
  const port = Number(process.env.TIANSHU_PLUGIN_CONTROL_PORT || 0)
  const token = process.env.TIANSHU_PLUGIN_CONTROL_TOKEN || ''
  if (!Number.isInteger(port) || port < 1 || !token) return
  const socket = net.createConnection({ host: '127.0.0.1', port })
  socket.setEncoding('utf8')
  let buffer = ''
  socket.on('connect', () => send(socket, { kind: 'hello', token }))
  socket.on('data', (chunk) => {
    buffer += chunk
    for (;;) {
      const newline = buffer.indexOf('\n')
      if (newline < 0) break
      const line = buffer.slice(0, newline)
      buffer = buffer.slice(newline + 1)
      if (!line.trim()) continue
      let command
      try {
        command = JSON.parse(line)
      } catch {
        continue
      }
      void execute(ctx.pluginManager, command)
        .then((result) => send(socket, { id: command.id, result }))
        .catch((error) => send(socket, {
          id: command.id,
          code: typeof error?.code === 'string' ? error.code : undefined,
          error: error instanceof Error ? error.message : String(error),
        }))
    }
  })
  ctx.effect(() => () => socket.destroy())
}
