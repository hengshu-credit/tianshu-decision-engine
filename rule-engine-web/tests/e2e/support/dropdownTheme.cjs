const { expect } = require('@playwright/test')

// 仅断言 option 的 CSS 会漏掉系统弹窗。打开后选项必须在页面上有可交互的实际尺寸。
async function checkNativeDropdown(page, select) {
  const [surface, active, text, hover] = await page.evaluate(() => {
    const probe = globalThis.document.createElement('span')
    globalThis.document.body.append(probe)
    try {
      return ['bg-elevated', 'bg-active', 'primary-text', 'primary-soft-hover-bg'].map(name => {
        probe.style.backgroundColor = 'var(--tianshu-' + name + ')'
        return globalThis.getComputedStyle(probe).backgroundColor
      })
    } finally {
      probe.remove()
    }
  })
  await select.click()
  const chosen = select.locator('option:checked')
  await expect(chosen).toBeVisible()
  expect(await select.evaluate(el => globalThis.getComputedStyle(el, '::picker(select)').backgroundColor)).toBe(surface)
  await expect(chosen).toHaveCSS('background-color', active)
  await expect(chosen).toHaveCSS('color', text)
  const other = select.locator('option:enabled:not(:checked)').last()
  await other.hover()
  await expect(other).toHaveCSS('background-color', hover)
  await page.keyboard.press('Escape')
  await expect(other).toBeHidden()
  await expect(select).toBeVisible()
}

module.exports = { checkNativeDropdown }
