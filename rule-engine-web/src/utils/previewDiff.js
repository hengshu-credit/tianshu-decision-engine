import DiffMatchPatch from 'diff-match-patch'

// 以每个条目的完整 text 为比较单位，重复项仍按原顺序配对。
export function alignPreviewTokens(before, after) {
  const ids = new Map()
  const encode = items => items.map(item => {
    if (!ids.has(item.text)) ids.set(item.text, String.fromCharCode(ids.size + 1))
    return ids.get(item.text)
  }).join('')
  // 过长序列按位置对比，避免词元编号碰撞。
  if (before.length + after.length > 60000) return Array.from({ length: Math.max(before.length, after.length) },
    (_, i) => ({ before: before[i], after: after[i], changed: before[i]?.text !== after[i]?.text }))
  const ops = new DiffMatchPatch().diff_main(encode(before), encode(after), false)
  const output = []
  let l = 0, r = 0, a = 0, b = 0
  function flush() {
    while (a < l || b < r) output.push({ changed: true, before: a < l ? before[a++] : null, after: b < r ? after[b++] : null })
  }
  for (const [op, sequence] of ops) {
    if (op === -1) l += sequence.length
    else if (op === 1) r += sequence.length
    else {
      flush()
      for (let i = 0; i < sequence.length; i++) output.push({ before: before[l++], after: after[r++] })
      a = l
      b = r
    }
  }
  flush()
  return output
}
