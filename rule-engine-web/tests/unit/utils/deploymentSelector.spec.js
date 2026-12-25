import { readFileSync } from 'node:fs'
import { generateKeyPairSync, webcrypto } from 'node:crypto'
import { resolve } from 'node:path'
import { JSDOM, VirtualConsole } from 'jsdom'

const html = readFileSync(resolve(__dirname, '../../../../docs/deployment-selector.html'), 'utf8')

describe('离线部署清单的配置、记忆与导出', () => {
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
        Object.defineProperty(window.crypto, 'subtle', { value: webcrypto.subtle })
        for (const [key, value] of Object.entries(saved)) window.localStorage.setItem(key, value)
      }
    })
  }

  const field = id => dom.window.document.getElementById(id)
  const file = name => dom.window.document.querySelector(`[data-file="${name}"]`).click()
  const download = name => dom.window.document.querySelector(`[data-download="${name}"]`)
  function edit(id, value) {
    field(id).value = value
    field(id).dispatchEvent(new dom.window.Event('input', { bubbles: true }))
  }

  function localSdk() {
    open()
    field('local-core').click()
    edit('sdk', 'local')
    field('fill').click()
    file('sdkEnv')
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

  test('初装允许导出待回填的本机指纹和项目授权，外接缺项与非法内容拦截复制与下载', () => {
    open()
    expect(download('env').disabled).toBe(true)
    expect(field('copy-file').disabled).toBe(true)
    field('local-core').click()
    edit('sdk', 'local')
    field('fill').click()
    expect(download('env').disabled).toBe(false)
    expect(field('env').textContent).toMatch(/^# .*待回填.*ENGINE_SFTP_HOST_FINGERPRINT/m)
    expect(field('remaining').textContent).toContain('待回填')
    edit('setting-ENGINE_SFTP_HOST_FINGERPRINT', 'bad-fingerprint')
    expect(download('env').disabled).toBe(true)
    expect(field('copy-file').disabled).toBe(true)
    file('sdkEnv')
    expect(download('sdkEnv').disabled).toBe(false)
    expect(field('sdkEnv').textContent).toMatch(/^# .*待回填.*RUNTIME_PROJECT_ACCESS_TOKEN/m)
    edit('setting-RUNTIME_RULE_PROJECT_ID', '23')
    expect(download('sdkEnv').disabled).toBe(true)
    expect(field('issues').textContent).toContain('RUNTIME_PROJECT_ACCESS_TOKEN')
    edit('setting-RUNTIME_RULE_PROJECT_ID', '9223372036854775808')
    expect(download('sdkEnv').disabled).toBe(true)
    field('preview').click()
    expect(field('copy-file').disabled).toBe(true)
    file('composeYaml')
    expect(download('composeYaml').disabled).toBe(false)
  })

  test('忽略旧浏览器记录里的自定义挂载和非法选项，分项目启动前须完整填写客户端授权', () => {
    localSdk()
    edit('topology', 'split')
    edit('python', 'local')
    const saved = { ...dom.window.localStorage }
    const key = 'tianshu-deployment-selector-v1'
    const prior = JSON.parse(saved[key])
    prior.env.RUNTIME_DIR = './app-override'
    prior.env.PYTHON_RUNTIME_SOURCE = './other'
    prior.sdkEnv.RUNTIME_DIR = './client-override'
    prior.sdkEnv.RULE_AUTH_TYPE = 'typo'
    open({ [key]: JSON.stringify(prior) })
    expect(field('env').textContent).toContain('RUNTIME_DIR=./runtime\n')
    expect(field('env').textContent).toContain('PYTHON_RUNTIME_SOURCE=./runtime/python-runtime\n')
    field('fill').click()
    file('sdkEnv')
    expect(field('setting-RULE_AUTH_TYPE').value).toBe('LEGACY_TOKEN')
    expect(field('sdkEnv').textContent).toContain('RUNTIME_DIR=./runtime\n')
    expect(download('sdkEnv').disabled).toBe(true)
    expect(field('remaining').textContent).toContain('4 项待填写')
  })

  test('锁定统一和分项目的实际挂载目录，校验外部 Python 每个节点的主机与端口', () => {
    localSdk()
    edit('python', 'local')
    file('env')
    expect(field('setting-RUNTIME_DIR').readOnly).toBe(true)
    expect(field('setting-PYTHON_RUNTIME_SOURCE').readOnly).toBe(true)
    edit('topology', 'split')
    file('sdkEnv')
    expect(field('setting-RUNTIME_DIR').readOnly).toBe(true)
    file('env')
    edit('python', 'external')
    for (const value of ['bad_name:50051', 'node:0', 'node:80,node2:65536', 'host:50051,', 'https://node:50051']) {
      edit('setting-RULE_PYTHON_ENDPOINTS', value)
      expect(field('setting-RULE_PYTHON_ENDPOINTS').getAttribute('aria-invalid')).toBe('true')
    }
    edit('setting-RULE_PYTHON_ENDPOINTS', 'node-1.lan:50051, 10.0.0.1:50052')
    expect(field('setting-RULE_PYTHON_ENDPOINTS').getAttribute('aria-invalid')).toBe('false')
  })

  test('delivery 要求独立订单密钥、身份、白名单与有效期限，切换模式不导出未使用的凭据', () => {
    localSdk()
    edit('setting-SDK_RUNTIME_PROFILE', 'delivery')
    edit('setting-RUNTIME_PROJECT_ACCESS_TOKEN', 'issued-token')
    edit('setting-SDK_RULE_ALLOWED_CODES', 'OrderRule')
    expect(field('remaining').textContent).toContain('2 项待填写')
    expect(download('sdkEnv').disabled).toBe(true)
    edit('setting-DELIVERY_CALLER_SCOPE', 'orders-a')
    for (const value of [field('random').textContent, '_'.repeat(43) + '=', 'AQ==', 'A'.repeat(44)]) {
      edit('setting-DELIVERY_STORE_KEY', value)
      expect(field('issues').textContent).toContain('DELIVERY_STORE_KEY')
      expect(download('sdkEnv').disabled).toBe(true)
    }
    edit('setting-DELIVERY_STORE_KEY', '')
    field('fill').click()
    const key = field('setting-DELIVERY_STORE_KEY').value
    expect(key).toMatch(/^[A-Za-z0-9+/]{43}=$/)
    expect(Buffer.from(key, 'base64')).toHaveLength(32)
    expect(field('remaining').textContent).toBe('已填写')
    dom.window.document.querySelector('[aria-label="生成 DELIVERY_STORE_KEY"]').click()
    const next = field('setting-DELIVERY_STORE_KEY').value
    expect(next).not.toBe(key)
    expect(Buffer.from(next, 'base64')).toHaveLength(32)
    for (const [name, max] of [['DELIVERY_HTTP_TIMEOUT_MS', 10000], ['DELIVERY_MAX_AGE_SECONDS', 604800]]) {
      for (const bad of ['0', '1.1', String(max + 1)]) {
        edit('setting-' + name, bad)
        expect(download('sdkEnv').disabled).toBe(true)
      }
      edit('setting-' + name, String(max))
      expect(download('sdkEnv').disabled).toBe(false)
    }
    edit('setting-SDK_RUNTIME_PROFILE', 'sdk')
    expect(field('sdkEnv').textContent).not.toContain(next)
    expect(JSON.stringify({ ...dom.window.localStorage })).not.toContain(next)
  })

  test('项目鉴权仅导出所选模式，保留令牌交换设置并区分 SDK 入口', () => {
    localSdk()
    edit('setting-RUNTIME_RULE_PROJECT_ID', '9007199254740993')
    edit('setting-RUNTIME_RULE_PROJECT_CODE', 'Risk_A')
    edit('setting-SDK_RULE_ALLOWED_CODES', ' , ')
    expect(download('sdkEnv').disabled).toBe(true)
    edit('setting-SDK_RULE_ALLOWED_CODES', 'Rule_A')
    edit('setting-RUNTIME_PROJECT_ACCESS_TOKEN', field('setting-SDK_ACCESS_TOKEN').value)
    expect(download('sdkEnv').disabled).toBe(true)
    edit('setting-RUNTIME_PROJECT_ACCESS_TOKEN', 'issued')
    const secrets = ['issued']
    for (const [type, credentials] of [
      ['BASIC', { RULE_USERNAME:'acct', RULE_PASSWORD:'basic-secret' }],
      ['API_KEY', { RULE_API_KEY:'api-secret', RULE_API_KEY_PLACEMENT:'QUERY', RULE_API_KEY_NAME:'key' }],
      ['HMAC_SHA256', { RULE_ACCESS_KEY:'access-code', RULE_HMAC_SECRET:'signature-secret' }],
    ]) {
      edit('setting-RULE_AUTH_TYPE', type)
      expect(field('remaining').textContent).not.toBe('已填写')
      edit('setting-RULE_TOKEN_EXCHANGE_ENABLED', 'false')
      for (const [name, value] of Object.entries(credentials)) edit('setting-' + name, value)
      expect(field('remaining').textContent).toBe('已填写')
      const lines = field('sdkEnv').textContent.split('\n')
      for (const [name, value] of Object.entries(credentials)) expect(lines).toContain(name + '=' + value)
      expect(lines).toContain('RULE_TOKEN_EXCHANGE_ENABLED=false')
      for (const secret of secrets) expect(field('sdkEnv').textContent).not.toContain(secret)
      secrets.push(...Object.values(credentials).filter(value => value.includes('-')))
    }
    for (const secret of secrets) expect(JSON.stringify({ ...dom.window.localStorage })).not.toContain(secret)
  })

  test('全局签名校验开关、密钥格式、标识及 Ed25519 配对，HTTP 无需项目字段', async () => {
    const keys = () => {
      const { privateKey, publicKey } = generateKeyPairSync('ed25519')
      return {
        privateKey: privateKey.export({ format:'der', type:'pkcs8' }).toString('base64'),
        publicKey: publicKey.export({ format:'der', type:'spki' }).toString('base64'),
      }
    }
    const pair = keys()
    localSdk()
    edit('setting-RULE_AUTH_TYPE', 'GLOBAL_KEY')
    expect(field('issues').textContent).toContain('RULE_GLOBAL_ACCESS_ENABLED')
    file('env')
    edit('setting-RULE_GLOBAL_ACCESS_ENABLED', 'true')
    expect(field('issues').textContent).toContain('RULE_GLOBAL_ACCESS_PUBLIC_KEY')
    expect(download('env').disabled).toBe(true)
    edit('setting-RULE_GLOBAL_ACCESS_PUBLIC_KEY', 'invalid')
    expect(download('env').disabled).toBe(true)
    edit('setting-RULE_GLOBAL_ACCESS_PUBLIC_KEY', pair.publicKey)
    edit('setting-RULE_GLOBAL_ACCESS_TIME_WINDOW_SECONDS', '86401')
    expect(field('issues').textContent).toContain('RULE_GLOBAL_ACCESS_TIME_WINDOW_SECONDS')
    edit('setting-RULE_GLOBAL_ACCESS_TIME_WINDOW_SECONDS', '86400')
    file('sdkEnv')
    expect(field('issues').textContent).toContain('RULE_GLOBAL_PRIVATE_KEY')
    expect(field('setting-RUNTIME_PROJECT_ACCESS_TOKEN')).toBeNull()
    edit('setting-RULE_GLOBAL_PRIVATE_KEY', keys().privateKey)
    await vi.waitFor(() => expect(field('issues').textContent).toContain('不匹配'))
    expect(download('sdkEnv').disabled).toBe(true)
    edit('setting-RULE_GLOBAL_PRIVATE_KEY', pair.privateKey)
    edit('setting-RULE_GLOBAL_KEY_ID', 'other')
    expect(field('issues').textContent).toContain('RULE_GLOBAL_KEY_ID')
    edit('setting-RULE_GLOBAL_KEY_ID', 'default')
    await vi.waitFor(() => expect(field('remaining').textContent).toBe('已填写'))
    expect(download('sdkEnv').disabled).toBe(false)
    expect(field('env').textContent).not.toContain(pair.privateKey)
    expect(JSON.stringify({ ...dom.window.localStorage })).not.toContain(pair.privateKey)
    edit('kafka', 'local')
    edit('setting-SDK_LOG_REPORT_TRANSPORT', 'KAFKA')
    expect(field('issues').textContent).toContain('SDK_KAFKA_HTTP_FALLBACK_ENABLED')
    expect(field('setting-RUNTIME_RULE_PROJECT_ID')).not.toBeNull()
  })

  test('仅开启 SDK Kafka 上报时核对 broker、消费开关、主题与真实项目 ID 的绑定', () => {
    localSdk()
    edit('setting-RUNTIME_PROJECT_ACCESS_TOKEN', 'issued')
    edit('setting-RUNTIME_RULE_PROJECT_CODE', 'risk')
    edit('setting-RUNTIME_RULE_PROJECT_ID', '23')
    edit('setting-SDK_RULE_ALLOWED_CODES', 'Rule')
    edit('setting-SDK_LOG_REPORT_TRANSPORT', 'KAFKA')
    expect(download('sdkEnv').disabled).toBe(true)
    edit('kafka', 'local')
    edit('setting-SDK_LOG_REPORT_TRANSPORT', 'KAFKA')
    expect(field('issues').textContent).toContain('RULE_KAFKA_ENABLED')
    file('env')
    field('fill').click()
    edit('setting-KAFKA_SERVER_APPLICATION_JSON', '{"rule-engine":{"kafka":{"topic-projects":{"log.DLT":23}}}}')
    expect(download('env').disabled).toBe(true)
    edit('setting-KAFKA_SERVER_APPLICATION_JSON', '{"rule-engine":{"kafka":{"topic-projects":{"log":23}}}}')
    expect(download('env').disabled).toBe(false)
    file('sdkEnv')
    expect(download('sdkEnv').disabled).toBe(true)
    edit('setting-SDK_KAFKA_LOG_TOPIC', 'log')
    expect(download('sdkEnv').disabled).toBe(false)
    edit('setting-RUNTIME_RULE_PROJECT_ID', '24')
    expect(download('sdkEnv').disabled).toBe(true)
    edit('setting-SDK_LOG_REPORT_ENABLED', 'false')
    expect(download('sdkEnv').disabled).toBe(false)
    edit('kafka', 'external')
    file('env')
    edit('setting-KAFKA_BOOTSTRAP_SERVERS', 'broker:9092,broken')
    expect(download('env').disabled).toBe(true)
    edit('setting-KAFKA_BOOTSTRAP_SERVERS', 'broker-a:9092,broker-b:9092')
    expect(download('env').disabled).toBe(false)
  })
})
