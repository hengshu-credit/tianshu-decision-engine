import SettingsController from '@deepseek-ai/dsh-api-settings-controller'

/**
 * The official settings page can offer a native editor only when the Harness
 * host owns a desktop session. TianShu usually serves that page from a
 * headless server, where the upstream controller still advertises the action
 * and the later xdg-open/Explorer call fails.
 */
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
