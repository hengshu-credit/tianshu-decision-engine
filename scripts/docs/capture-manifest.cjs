const fs = require('node:fs')
const path = require('node:path')
const { screenshotRoot, screenshotViewport } = require('./screenshot-files.cjs')

// Each group can be refreshed independently without reclassifying other images.
function recordCapture(group, source, images, details = {}) {
  const file = path.join(screenshotRoot, 'capture-manifest.json')
  const current = JSON.parse(fs.readFileSync(file, 'utf8'))
  const groups = current.groups || {}
  groups[group] = { source, capturedAt: new Date().toISOString(), ...details, images: [...images].sort() }
  fs.writeFileSync(file, JSON.stringify({ viewport: screenshotViewport, groups }, null, 2) + '\n')
}
module.exports = { recordCapture }
