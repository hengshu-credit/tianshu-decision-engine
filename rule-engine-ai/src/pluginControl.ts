import { createServer, type Server, type Socket } from 'node:net'
import { randomUUID } from 'node:crypto'

export type PluginManagerCommand = {
  action: string
  target?: string
  enabled?: boolean
  runtimeVersion?: string
  acceptRisk?: boolean
  approvedBuilds?: string[]
  registry?: string
  offset?: number
  limit?: number
}

type PluginControlResponse = { id: string; result?: unknown; error?: string; code?: string }

export type PluginControl = {
  port: number
  token: string
  call(command: PluginManagerCommand, timeoutMs?: number): Promise<unknown>
  close(): Promise<void>
}

/**
 * Parent-side bridge for console operations. The operation itself runs inside
 * the Harness profile and calls the native pluginManager service there.
 */
export async function createPluginControl(): Promise<PluginControl> {
  const token = randomUUID()
  const pending = new Map<string, { resolve: (value: unknown) => void; reject: (error: Error) => void }>()
  const waiters: { resolve: (socket: Socket) => void; reject: (error: Error) => void; timer: NodeJS.Timeout }[] = []
  let active: Socket | undefined
  let server: Server | undefined
  let closed = false

  function rejectPending(error: Error) {
    for (const item of pending.values()) item.reject(error)
    pending.clear()
  }

  function expose(socket: Socket) {
    active = socket
    for (const waiter of waiters.splice(0)) {
      clearTimeout(waiter.timer)
      waiter.resolve(socket)
    }
  }

  function handle(socket: Socket, message: Record<string, unknown>) {
    if (message.kind === 'hello') {
      if (message.token !== token) {
        socket.destroy(new Error('invalid plugin control token'))
        return
      }
      expose(socket)
      return
    }
    if (socket !== active || typeof message.id !== 'string') return
    const response = message as unknown as PluginControlResponse
    const item = pending.get(response.id)
    if (!item) return
    pending.delete(response.id)
    if (response.error) item.reject(new Error(response.code ? `${response.code}: ${response.error}` : response.error))
    else item.resolve(response.result)
  }

  server = createServer((socket) => {
    socket.setEncoding('utf8')
    let buffer = ''
    socket.on('data', (chunk) => {
      buffer += chunk
      for (;;) {
        const newline = buffer.indexOf('\n')
        if (newline < 0) break
        const line = buffer.slice(0, newline)
        buffer = buffer.slice(newline + 1)
        if (!line.trim()) continue
        try {
          const message = JSON.parse(line) as Record<string, unknown>
          handle(socket, message)
        } catch {
          socket.destroy(new Error('invalid plugin control response'))
          return
        }
      }
    })
    socket.on('close', () => {
      if (active !== socket) return
      active = undefined
      rejectPending(new Error('plugin manager runtime disconnected'))
    })
    socket.on('error', (error) => {
      if (active === socket) {
        active = undefined
        rejectPending(error instanceof Error ? error : new Error(String(error)))
      }
    })
  })
  await new Promise<void>((resolve, reject) => {
    server!.once('error', reject)
    server!.listen(0, '127.0.0.1', () => {
      server!.off('error', reject)
      resolve()
    })
  })
  const port = (server.address() as { port: number }).port

  async function socketFor(timeoutMs: number) {
    if (active?.writable) return active
    if (closed) throw new Error('plugin control is closed')
    return await new Promise<Socket>((resolve, reject) => {
      const timer = setTimeout(() => {
        const index = waiters.findIndex((item) => item.resolve === resolve)
        if (index >= 0) waiters.splice(index, 1)
        reject(new Error('plugin manager runtime did not connect'))
      }, timeoutMs)
      waiters.push({ resolve, reject, timer })
    })
  }

  return {
    port,
    token,
    async call(command, timeoutMs = 30000) {
      const socket = await socketFor(timeoutMs)
      const id = randomUUID()
      const result = new Promise<unknown>((resolve, reject) => pending.set(id, { resolve, reject }))
      socket.write(JSON.stringify({ id, ...command }) + '\n')
      const timer = setTimeout(() => {
        const item = pending.get(id)
        if (!item) return
        pending.delete(id)
        item.reject(new Error('plugin manager operation timed out'))
      }, timeoutMs)
      try {
        return await result
      } finally {
        clearTimeout(timer)
      }
    },
    async close() {
      closed = true
      const error = new Error('plugin control closed')
      rejectPending(error)
      for (const waiter of waiters.splice(0)) {
        clearTimeout(waiter.timer)
        waiter.reject(error)
      }
      active?.destroy()
      await new Promise<void>((resolve) => server!.close(() => resolve()))
    },
  }
}
