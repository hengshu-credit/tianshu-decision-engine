export const sftpAuthModes = {
  CONSOLE_PASSWORD: '跟随控制台密码',
  INDEPENDENT_PASSWORD: '独立 SFTP 密码',
  PUBLIC_KEY: 'SSH 公钥',
}

export function sftpCredentials(currentMode) {
  return { authMode: currentMode || 'CONSOLE_PASSWORD', password: '', publicKey: '' }
}

export function sftpCredentialError(draft, currentMode) {
  if (draft.authMode === 'PUBLIC_KEY' && !draft.publicKey.trim() && currentMode !== draft.authMode) {
    return '请填写上传方 SSH 公钥'
  }
  if (draft.authMode === 'INDEPENDENT_PASSWORD' && !draft.password && currentMode !== draft.authMode) {
    return '请填写独立 SFTP 密码'
  }
  if (draft.authMode === 'INDEPENDENT_PASSWORD' && draft.password) return independentPasswordError(draft.password)
  return ''
}

function independentPasswordError(password) {
  if (!password.trim()) return '请填写独立 SFTP 密码'
  return password.length < 8 || password.length > 256 ? '独立 SFTP 密码长度须为 8 至 256 个字符' : ''
}

export function sftpCredentialPayload({ authMode, password, publicKey }) {
  return {
    authMode,
    ...(authMode === 'INDEPENDENT_PASSWORD' && password ? { password } : {}),
    ...(authMode === 'PUBLIC_KEY' && publicKey.trim() ? { publicKey: publicKey.trim() } : {}),
  }
}

export function hasSftpPassword(mode) {
  return mode === 'CONSOLE_PASSWORD' || mode === 'INDEPENDENT_PASSWORD'
}

export function sftpPasswordChange(mode) {
  return { action: mode === 'INDEPENDENT_PASSWORD' ? 'KEEP' : 'FOLLOW', password: '' }
}

export function sftpChangePayload({ action, password }) {
  return { sftpPasswordAction: action, ...(action === 'INDEPENDENT' ? { sftpPassword: password } : {}) }
}

export function sftpChangeError({ action, password }) {
  return action === 'INDEPENDENT' ? independentPasswordError(password) : ''
}
