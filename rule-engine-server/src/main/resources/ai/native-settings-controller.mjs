import SettingsController from '__TIANSHU_SETTINGS_CONTROLLER__'

function nativeEditorAvailable() {
  if (process.env.TIANSHU_DSH_NATIVE_HEADLESS === '1') return false
  if (process.platform === 'win32' || process.platform === 'darwin') return true
  return Boolean(process.env.DISPLAY || process.env.WAYLAND_DISPLAY || process.env.WSL_INTEROP)
}

export default class TianshuSettingsController extends SettingsController {
  describe() {
    const value = super.describe()
    return { ...value, hasDocument: value.hasDocument && nativeEditorAvailable() }
  }
}
