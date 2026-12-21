import SandboxProvider from '@deepseek-ai/dsh-sandbox'

// 仅由配套虚拟终端解析。即使在完全访问模式下也不调用操作系统 shell。
export default class SftpSandbox extends SandboxProvider {
  async confine(argv, policy, signal) {
    signal?.throwIfAborted()
    return {
      argv: ['tianshu-sftp', policy.mode, ...argv],
      enforcement: 'full', denialSignatures: ['SFTP 只读'], runnerFailureRules: [],
    }
  }
}
