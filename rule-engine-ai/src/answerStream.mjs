// SDK 的 session.event 只提交完整消息。在 Harness 内订阅实时正文，沿同一 JSON-RPC 通道按序通知本会话。
export function apply(ctx) {
  ctx.on('agent/assistant-stream', ({ agent, frame }) => {
    if (frame.type !== 'chunk' || frame.chunk.type !== 'text-delta' || !frame.chunk.text) return
    const params = { sessionId: agent.session.id, attempt: frame.attemptId, text: frame.chunk.text }
    process.stdout.write(JSON.stringify({ jsonrpc: '2.0', method: 'tianshu.answer', params }) + '\n')
  })
}
