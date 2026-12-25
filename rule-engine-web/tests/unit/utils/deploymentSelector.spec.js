import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { JSDOM, VirtualConsole } from 'jsdom'

const html = readFileSync(resolve(__dirname, '../../../../docs/deployment-selector.html'), 'utf8')

describe('离线部署清单的配置记忆', () => {
  const errors = []
  let dom

  function open(saved = {}, source = html) {
    dom?.window.close()
    const virtualConsole = new VirtualConsole()
    virtualConsole.on('jsdomError', error => errors.push(error.message))
    dom = new JSDOM(source, {
      url: 'https://docs.example.org/DEPLOY.html',
      runScripts: 'dangerously',
      virtualConsole,
      beforeParse(window) {
        window.confirm = () => true
        for (const [key, value] of Object.entries(saved)) window.localStorage.setItem(key, value)
      }
    })
  }

  const field = id => dom.window.document.getElementById(id)
  function edit(id, value) {
    field(id).value = value
    field(id).dispatchEvent(new dom.window.Event('input', { bubbles: true }))
  }

  afterEach(() => {
    dom.window.close()
    expect(errors.splice(0)).toEqual([])
  })

  test('独立页使用手册页头切换部署内容，沿用阅读主题和已填配置', () => {
    open({ 'tianshu-manual-theme': 'dark' })
    const doc = dom.window.document
    const header = doc.querySelector('.site-header .site-header-inner')
    expect(header).not.toBeNull()
    expect(header.querySelector('.brand-logo').getAttribute('src')).toMatch(/^data:image\/svg\+xml/)
    expect(header.querySelector('.brand-copy strong').textContent).toBe('天枢决策引擎')
    expect(doc.querySelector('.reading-progress span')).not.toBeNull()
    expect(doc.documentElement.classList.contains('dark')).toBe(true)
    expect(field('theme-toggle').textContent).toBe('☾')
    field('theme-toggle').click()
    expect(dom.window.localStorage.getItem('tianshu-manual-theme')).toBe('light')
    edit('project', 'test-project')
    const links = header.querySelectorAll('#toc.header-menu a')
    expect([...links].map(link => link.hash)).toEqual(['#configuration', '#installation', '#monitoring', '#update'])
    for (const link of links) {
      link.click()
      expect(header.querySelectorAll('.active')).toHaveLength(1)
      expect(link.getAttribute('aria-current')).toBe('location')
      expect([...doc.querySelectorAll('.panel:not([hidden])')].map(panel => panel.id)).toEqual([link.hash.slice(1)])
    }
    expect(field('project').value).toBe('test-project')
  })

  test('重新打开后恢复所选服务和两份配置，清除时保留手册其他设置', () => {
    open({ 'tianshu-manual-theme': 'dark' })
    edit('project', 'site-a')
    edit('destination', '/srv/site-a')
    edit('redis', 'local')
    edit('sdk', 'local')
    field('fill').click()
    const password = field('setting-REDIS_PASSWORD').value
    expect(password).toHaveLength(32)
    edit('setting-FRONTEND_PORT', '28085')
    dom.window.document.querySelector('[data-file="sdkEnv"]').click()
    edit('setting-RUNTIME_RULE_PROJECT_ID', '120')
    edit('setting-RUNTIME_PROJECT_ACCESS_TOKEN', 'private-credential')
    edit('setting-SDK_CACHE_MAX_SIZE', '2400')
    const saved = { ...dom.window.localStorage }
    expect(JSON.stringify(saved)).not.toContain(password)
    expect(JSON.stringify(saved)).not.toContain('private-credential')
    open(saved)
    expect(field('destination').value).toBe('/srv/site-a')
    expect(field('env').textContent).toContain('ENGINE_NETWORK=site-a-engine')
    expect(field('env').textContent).toContain('CORS_ALLOWED_ORIGIN_PATTERNS=http://127.0.0.1:28085')
    expect(field('setting-REDIS_HOST').value).toBe('redis')
    expect(field('setting-REDIS_PASSWORD').value).toBe('')
    expect(field('sdkEnv').textContent).toContain('RUNTIME_RULE_PROJECT_ID=120')
    expect(field('sdkEnv').textContent).toContain('SDK_CACHE_MAX_SIZE=2400')
    field('reset').click()
    expect({ ...dom.window.localStorage }).toEqual({ 'tianshu-manual-theme': 'dark' })
  })

  test('仅在演示步骤单独展示预热重启，选择 SDK 后沿用两份环境文件', () => {
    open()
    expect(field('credit').disabled).toBe(true)
    field('local-core').click()
    edit('clamd', 'local')
    expect(field('credit').disabled).toBe(false)
    edit('credit', 'local')
    edit('sdk', 'local')
    expect(field('credit-step').hidden).toBe(false)
    expect(field('creditWarmup').textContent).toBe('docker compose --env-file .env.client --env-file .env.server -f docker/compose.yaml restart server')
    expect(field('creditImport').textContent).toContain('run --rm example-data-import')
    expect(field('creditImport').textContent).not.toContain('restart')
    edit('mysql', 'external')
    expect(field('credit-step').hidden).toBe(true)
    expect(field('creditWarmup').textContent).toBe('')
    expect(field('creditImport').textContent).toBe('')
  })

  test('同版记住自定义文件名，新版采用随包文件名并保留服务选择', () => {
    open()
    edit('archive', 'custom.zip')
    edit('python', 'local')
    const saved = { ...dom.window.localStorage }
    open(saved)
    expect(field('archive').value).toBe('custom.zip')
    open(saved, html.replace('tianshu-deployment-VERSION.zip', 'tianshu-deployment-next.zip'))
    expect(field('upgrade').textContent).toBe('bash install-release.sh tianshu-deployment-next.zip')
    expect(field('python').value).toBe('local')
  })
})
