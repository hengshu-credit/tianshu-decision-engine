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

  function offlineCore() {
    open()
    field('local-core').click()
    edit('archive', 'tianshu-deployment-20261225T122233000Z.zip')
    edit('delivery', 'offline')
    field('fill').click()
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

  test('离线镜像计划对齐准备、导入及更新目录，拒绝离线工具无法接收的标签和端口冲突', () => {
    offlineCore()
    edit('clamd', 'local')
    edit('credit', 'local')
    edit('ai', 'local')
    edit('es', 'local')
    const images = [...field('image-list').children].map(item => item.textContent)
    expect(images).toEqual(expect.arrayContaining(['tianshu-credit-example:20261225T122233000Z',
      'tianshu-ai-server:20261225T122233000Z', 'python:3.12-alpine', 'tianshu-clamav:20261225T122233000Z']))
    expect(field('creditImport').textContent).toContain('run --rm --pull never example-data-import')
    expect(field('creditImport').textContent).not.toContain('build')
    expect(field('composeYaml').textContent).toContain('build: !reset null')
    expect(field('extract').textContent).toContain("'docs/*'")
    const bundle = 'tianshu-deployment-20261225T122233000Z-images'
    for (const id of ['prepare-images','load-images','upgrade-images']) {
      const names = [...field(id).textContent.matchAll(/--bundle (\S+)/g)].map(match => match[1])
      expect(names.length).toBeGreaterThan(0)
      expect([...new Set(names)]).toEqual([bundle])
    }
    for (const image of ['repo:0/base:1','repo:65536/base:1','repo:123456/base:1','bad..host:443/base:1', 'x'.repeat(385) + ':1']) {
      edit('setting-JAVA_IMAGE', image)
      expect(field('save-plan').disabled).toBe(true)
      expect(field('image-error').textContent).toContain('JAVA_IMAGE')
    }
    edit('setting-JAVA_IMAGE', 'registry.internal:5000/java:17')
    expect(field('save-plan').disabled).toBe(false)
    edit('setting-JAVA_IMAGE', 'docker.io/library/python:3.12-alpine')
    expect(field('save-plan').disabled).toBe(true)
    expect(field('image-error').textContent).toContain('重复')
    edit('setting-JAVA_IMAGE', 'registry.internal:5000/java:17')
    edit('setting-FRONTEND_PORT', '8080')
    expect(field('image-error').textContent).toContain('8080')
    expect(field('save-plan').disabled).toBe(true)
    edit('setting-FRONTEND_PORT', '28085')
    expect(field('save-plan').disabled).toBe(false)
  })

  test('断网强制本机 ClamD 关闭在线更新，联网切换与浏览器恢复不能把旧值带入', () => {
    open()
    edit('clamd', 'local')
    edit('setting-CLAMAV_NO_FRESHCLAMD', 'false')
    edit('delivery', 'offline')
    expect(field('setting-CLAMAV_NO_FRESHCLAMD').readOnly).toBe(true)
    expect(field('env').textContent).toContain('CLAMAV_NO_FRESHCLAMD=true')
    open({ ...dom.window.localStorage })
    expect(field('env').textContent).toContain('CLAMAV_NO_FRESHCLAMD=true')
    edit('delivery', 'online')
    expect(field('env').textContent).toContain('CLAMAV_NO_FRESHCLAMD=false')
    edit('clamd', 'external')
    expect(field('env').textContent).not.toContain('CLAMAV_NO_FRESHCLAMD')
    expect(field('supplement').textContent).not.toContain('clamdscan')
  })

  test('已导入的 Python 镜像使用发布版本，切换来源和项目时同步镜像与网络别名', () => {
    offlineCore()
    edit('python','local')
    edit('gpu','local')
    edit('project','site_demo')
    expect(field('error').textContent).toContain('下划线')
    edit('project','site-demo')
    expect(field('setting-RULE_PYTHON_ENDPOINTS').readOnly).toBe(true)
    expect(field('setting-RULE_PYTHON_ENDPOINTS').value).toBe('site-demo-python-api:50051')
    expect(field('composeYaml').textContent).toContain('docker-compose.python-gpu.yml')
    expect(field('composeYaml').textContent).toContain('compose.python-offline.yml')
    expect(field('commands').textContent).not.toContain('--build ')
    edit('delivery','online')
    expect(field('setting-PYTHON_RUNTIME_IMAGE').value).toBe('site-demo-python-runtime:1')
    edit('pythonImage','offline')
    expect(field('setting-PYTHON_RUNTIME_IMAGE').value).toBe('tianshu-python-runtime:20261225T122233000Z')
    expect(field('upgrade').textContent).toContain('--python-offline')
    edit('python','external')
    expect(field('setting-RULE_PYTHON_ENDPOINTS').readOnly).toBe(false)
    expect(field('composeYaml').textContent).not.toContain('python-gpu')
    expect(field('upgrade').textContent).not.toContain('--python-offline')
  })

  test('外部 ES 私有 CA 需要宿主机绝对路径和 HTTPS；统一与分项目均挂载，切回本地自动移除', () => {
    offlineCore()
    edit('kibana','local')
    edit('esCA','local')
    edit('setting-KIBANA_PUBLIC_URL','https://logs.intra/es')
    edit('setting-KIBANA_SERVICE_ACCOUNT_TOKEN','service-token')
    edit('setting-RULE_SEARCH_API_KEY','intra-key')
    edit('setting-RULE_SEARCH_URL','http://es.intra:9200')
    edit('setting-KIBANA_ES_CA_FILE','./es.crt')
    expect(field('issues').textContent).toContain('绝对路径')
    expect(field('issues').textContent).toContain('HTTPS')
    expect(download('env').disabled).toBe(true)
    edit('setting-KIBANA_ES_CA_FILE','/opt/certs/es.crt')
    edit('setting-RULE_SEARCH_URL','https://es.intra:9200')
    expect(download('env').disabled).toBe(false)
    edit('setting-KIBANA_ELASTICSEARCH_URL','http://other.intra:9200')
    expect(download('env').disabled).toBe(true)
    edit('setting-KIBANA_ELASTICSEARCH_URL','')
    expect(field('composeYaml').textContent).toContain('compose.es-ca.yml')
    expect(field('composeYaml').textContent).toContain('ELASTICSEARCH_SSL_CERTIFICATEAUTHORITIES')
    edit('topology','split')
    expect(field('commands').textContent).toContain('docker-compose.kibana.ca.yml')
    expect(field('commands').textContent).toContain('compose.es-ca.yml')
    edit('kibana','off')
    expect(field('setting-KIBANA_ES_CA_FILE').value).toBe('/opt/certs/es.crt')
    edit('kibana','local')
    edit('es','local')
    expect(field('esCA').value).toBe('off')
    expect(field('env').textContent).not.toContain('/opt/certs/es.crt')
    expect(field('commands').textContent).not.toContain('compose.es-ca.yml')
  })

  test('先按实际端口核对 Web 和 API，再准备全部绑定的 Kafka 主/死信主题，并在 SDK 启动前完成项目配置', () => {
    offlineCore()
    edit('sdk','local')
    edit('kafka','local')
    edit('setting-FRONTEND_PORT','28085')
    edit('setting-SERVER_PUBLIC_PORT','28080')
    edit('setting-APP_BIND_ADDRESS','0.0.0.0')
    edit('setting-KAFKA_SERVER_APPLICATION_JSON','{"rule-engine.kafka.topic-projects":{"risk":23,"order":24}}')
    const commands = field('commands').textContent
    for (const probe of ['http://127.0.0.1:28085/', 'http://127.0.0.1:28080/actuator/health/readiness']) {
      expect(commands.indexOf(probe)).toBeGreaterThan(commands.indexOf(' ps --all server web'))
      expect(commands.indexOf(probe)).toBeLessThan(commands.indexOf('# runtime-sdk'))
    }
    for (const topic of ['risk','order']) {
      expect(field('supplement').textContent).toContain('--topic ' + topic + '\n')
      expect(field('supplement').textContent).toContain('--topic ' + topic + '.DLT')
    }
    expect(field('supplement').textContent).not.toContain('--topic rule-execution-log')
    edit('setting-KAFKA_SERVER_APPLICATION_JSON','{"rule-engine.kafka.topic-projects":{"$(invalid)":23}}')
    expect(field('supplement').textContent).not.toContain('$(invalid)')
  })

  test('分项目日志采集同步 SDK 开关，关闭采集后不残留，AI 配置仅在现场注入凭据', () => {
    offlineCore()
    edit('topology','split')
    edit('sdk','local')
    edit('collector','local')
    edit('ai','local')
    edit('setting-TIANSHU_TRUST_REQUEST_ID','false')
    expect(field('env').textContent).toContain('SERVER_REPLICAS=1')
    expect(field('env').textContent).not.toContain('TIANSHU_AI_DEEPSEEK_KEY=')
    expect(field('commands').textContent).toContain('TIANSHU_AI_DEEPSEEK_KEY')
    expect(field('sdkEnv').textContent).toContain('TIANSHU_SERVICE_LOGS=true')
    expect(field('sdkEnv').textContent).toContain('TIANSHU_TRUST_REQUEST_ID=false')
    expect(field('extract').textContent).toContain('service-logs/*')
    edit('es','off')
    expect(field('collector').value).toBe('off')
    expect(field('sdkEnv').textContent).not.toContain('TIANSHU_SERVICE_LOGS')
    expect(field('extract').textContent).not.toContain('service-logs/*')
  })

  test('仅在启用 AI 时填写内部端口池，拒绝超出范围的端口和数量', () => {
    offlineCore()
    expect(field('env').textContent).not.toContain('TIANSHU_DSH_NATIVE_PORT_')
    edit('ai', 'local')
    expect(field('env').textContent).toContain('TIANSHU_DSH_NATIVE_PORT_COUNT=10')
    edit('setting-TIANSHU_DSH_NATIVE_PORT_COUNT', '129')
    expect(field('setting-TIANSHU_DSH_NATIVE_PORT_COUNT').getAttribute('aria-invalid')).toBe('true')
    edit('setting-TIANSHU_DSH_NATIVE_PORT_COUNT', '16')
    edit('setting-TIANSHU_DSH_NATIVE_PORT_BASE', '65521')
    expect(field('issues').textContent).toContain('工作台端口池')
    expect(download('env').disabled).toBe(true)
    edit('setting-TIANSHU_DSH_NATIVE_PORT_BASE', '65520')
    expect(field('issues').textContent).not.toContain('工作台端口池')
    expect(field('env').textContent).toContain('TIANSHU_DSH_NATIVE_PORT_BASE=65520')
    expect(field('env').textContent).toContain('TIANSHU_DSH_NATIVE_PORT_COUNT=16')
  })
})
