const { expect } = require('@playwright/test')

function editorFor(scope, label) {
  return scope.locator(`.code-input[data-label=${JSON.stringify(label)}] .monaco-editor[data-uri]`)
}

// 无障碍输入框仅保存光标附近的一段，按当前编辑器的 URI 核对完整内容。
async function readCodeInput(scope, label) {
  return editorFor(scope, label).evaluate(editor =>
    globalThis.monaco.editor.getModels().find(model => model.uri.toString() === editor.dataset.uri)?.getValue())
}

async function fillCodeInput(page, scope, label, text) {
  const editor = editorFor(scope, label)
  await editor.locator('.view-lines').click()
  await page.keyboard.press('ControlOrMeta+Home')
  await page.keyboard.press('ControlOrMeta+Shift+End')
  if (text) {
    // 粘贴事件不会逐字符触发括号补全，也不覆盖系统剪贴板。
    await editor.locator('textarea.inputarea').evaluate((field, value) => {
      const clipboardData = new globalThis.DataTransfer()
      clipboardData.setData('text/plain', value)
      field.dispatchEvent(new globalThis.ClipboardEvent('paste', { clipboardData, bubbles: true, cancelable: true }))
    }, text)
  } else await page.keyboard.press('Backspace')
  await expect.poll(async () => (await readCodeInput(scope, label))?.replaceAll('\r\n', '\n')).toBe(text.replaceAll('\r\n', '\n'))
}

module.exports = { fillCodeInput, readCodeInput }
