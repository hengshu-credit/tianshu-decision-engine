// 非 HTTPS 的内网控制台可能没有 Clipboard API。临时输入框需位于当前抽屉的焦点范围内。
export async function copyPackageText(text) {
  if (navigator.clipboard?.writeText) return navigator.clipboard.writeText(text)
  const previous = document.activeElement
  const host = previous?.closest('[role="dialog"]') || document.body
  const input = document.createElement('textarea')
  input.value = text
  input.readOnly = true
  input.style.cssText = 'position:fixed;left:0;top:0;opacity:0;pointer-events:none'
  host.appendChild(input)
  try {
    input.select()
    if (!document.execCommand('copy')) throw new Error('浏览器无法写入剪贴板')
  } finally {
    input.remove()
    previous?.focus({ preventScroll: true })
  }
}
