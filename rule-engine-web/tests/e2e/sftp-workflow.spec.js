const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

test('文件目录平铺本人、授权项目和启用的外部连接，窄屏能从目录直接切换', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const permissions = ['builtin-sftp:view', 'builtin-sftp:download', 'sftp:view', 'sftp:download']
  const user = {
    userId: 21, username: 'reader', permissions, defaultPermissions: permissions,
    projectAccessMode: 'SELECTED', projectIds: [12, 13],
    projectPermissionOverrides: { 13: { 'builtin-sftp:download': 'DENY', 'sftp:download': 'DENY' } },
  }
  const listing = names => ({ writable: false, deletable: false, prefix: '', entries: names.map(name => ({ name, directory: true })) })
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', user],
    ['/api/auth/console/preferences/theme', { ...DEFAULT_THEME_CONFIG, colorScheme: 'DARK' }],
    ['POST /api/rule/console/activity', true],
    ['/api/rule/project/options', { records: [
      { id: 12, projectName: '授信项目' }, { id: 13, projectName: '已拒绝项目' }, { id: 14, projectName: '未分配项目' },
    ], total: 3 }],
    ['/api/rule/sftp/list', { records: [
      { id: 12, status: 1, scope: 'GLOBAL', datasourceName: '对账服务器' },
      { id: 15, status: 1, scope: 'PROJECT', projectId: 13, datasourceName: '未授权连接' },
      { id: 16, status: 0, scope: 'GLOBAL', datasourceName: '停用连接' },
    ], total: 3 }],
    ['/api/rule/sftp/files/ENGINE/list', ({ url }) => {
      if (!url.searchParams.has('projectId')) return listing(['私有资料'])
      expect(url.searchParams.get('projectId')).toBe('12')
      return url.searchParams.get('path') ? listing(['归档']) : listing(['进件'])
    }],
    ['/api/rule/sftp/files/12/list', ({ url }) => {
      expect(url.searchParams.has('projectId')).toBe(false)
      return listing(['外部对账单'])
    }],
  ]) })
  await page.goto(origin + '/#/sftp?tab=files')
  const directory = page.getByLabel('文件目录', { exact: true })
  const client = page.locator('.file-client')
  const entry = name => directory.getByRole('button', { name, exact: true })
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  await expect(page.getByLabel('文件空间')).toHaveCount(0)
  await expect(directory.getByRole('combobox')).toHaveCount(0)
  await expect(directory.locator('.root .directory-link small')).toHaveText(['项目', '外部'])
  await expect(directory).not.toContainText(/已拒绝项目|未分配项目|未授权连接|停用连接/)
  await expect(client).toContainText('私有资料')
  await entry('授信项目').click()
  await expect(directory).not.toContainText('私有资料')
  await entry('进入目录 进件').click()
  await expect(client).toContainText('归档')
  await entry('折叠进件').click()
  await expect(entry('进入目录 归档')).toHaveCount(0)
  await entry('展开进件').click()
  await expect(entry('进入目录 归档')).toBeVisible()
  await entry('对账服务器').click()
  await expect(client).toContainText('外部对账单')
  await expect(directory).not.toContainText('进件')
  await page.setViewportSize({ width: 420, height: 800 })
  await client.getByRole('button', { name: '目录', exact: true }).click()
  await entry('我的文件').click()
  await expect(directory).toBeHidden()
  await expect(client).toContainText('私有资料')
  expect(await page.locator('.sftp-workspace').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  harness.assertClean()
})

test('文件管理支持列表、网格和 mac 风格层级列视图', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const source = { id: 42, datasourceName: '层级文件库', datasourceCode: 'COLUMN_SFTP', scope: 'GLOBAL', status: 1 }
  const entry = (name, directory = false) => ({ name, directory, size: directory ? 0 : 24, modified: 1000 })
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/rule/sftp/list', { records: [source], total: 1 }],
    ['/api/rule/sftp/files/ENGINE/list', ({ url }) => {
      const path = url.searchParams.get('path') || ''
      return { writable: false, deletable: false, prefix: '', entries: path === '客户资料'
        ? [entry('身份证.json')]
        : [entry('客户资料', true), entry('说明.txt')] }
    }],
    ['/api/rule/sftp/files/42/list', ({ url }) => {
      const path = url.searchParams.get('path') || ''
      if (path === '客户资料') return { writable: false, deletable: false, prefix: '', entries: [entry('身份证.json')] }
      return { writable: false, deletable: false, prefix: '', entries: [entry('客户资料', true), entry('说明.txt')] }
    }],
  ]) })
  await page.goto(origin + '/#/sftp?tab=files')
  const client = page.locator('.file-client')
  await client.getByRole('button', { name: '层级视图' }).click()
  await expect(client.locator('.column-view')).toBeVisible()
  await expect(client.locator('.column-pane')).toHaveCount(1)
  await client.getByRole('button', { name: '客户资料', exact: true }).click()
  await expect(client.locator('.column-pane')).toHaveCount(2)
  await expect(client.getByText('身份证.json', { exact: true })).toBeVisible()
  await client.getByRole('button', { name: '网格视图' }).click()
  await expect(client.locator('.entries.tiles')).toBeVisible()
  await client.getByRole('button', { name: '列表视图' }).click()
  await expect(client.locator('.entries:not(.tiles)')).toBeVisible()
  harness.assertClean()
})

test('列表视图展开文件操作并支持表头按名称、类型、大小和修改日期排序', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const permissions = ['builtin-sftp:view', 'builtin-sftp:download', 'builtin-sftp:upload']
  const user = { userId: 7, username: 'reader', permissions, defaultPermissions: permissions }
  const entry = (name, size, modified, directory = false) => ({ name, size, modified, directory })
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/auth/console/me', user],
    ['/api/rule/sftp/list', { records: [], total: 0 }],
    ['/api/rule/sftp/files/ENGINE/list', { writable: true, deletable: true, prefix: '', entries: [
      entry('资料', 0, 3, true), entry('b.txt', 20, 1), entry('a.json', 10, 2),
    ] }],
  ]) })
  await page.goto(origin + '/#/sftp?tab=files')
  const client = page.locator('.file-client')
  await expect(client.getByRole('button', { name: '列表视图' })).toBeVisible()
  const jsonRow = client.locator('.file-row').filter({ hasText: 'a.json' })
  await expect(jsonRow.getByRole('button', { name: '预览' })).toBeVisible()
  await expect(jsonRow.getByRole('button', { name: '下载' })).toBeVisible()
  await expect(jsonRow.getByRole('button', { name: '复制路径' })).toBeVisible()
  await expect(jsonRow.getByRole('button', { name: '重命名' })).toBeVisible()
  await expect(jsonRow.getByRole('button', { name: '删除' })).toBeVisible()
  await client.getByRole('button', { name: '类型' }).click()
  expect(await client.locator('.file-row:not(.headings) .file-name span').allTextContents()).toEqual(['资料', 'a.json', 'b.txt'])
  await client.getByRole('button', { name: '类型' }).click()
  expect(await client.locator('.file-row:not(.headings) .file-name span').allTextContents()).toEqual(['资料', 'b.txt', 'a.json'])
  await client.getByRole('button', { name: '修改日期' }).click()
  expect(await client.locator('.file-row:not(.headings) .file-name span').allTextContents()).toEqual(['资料', 'a.json', 'b.txt'])
  harness.assertClean()
})

test('SFTP 三个页签始终可达，日志往返和历史导航保留连接、目录和筛选', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const source = { id: 42, datasourceName: '征信文件库', datasourceCode: 'PBOC_TEST', projectId: 1, projectName: '示例项目', scope: 'PROJECT', status: 1 }
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/rule/sftp/list', { records: [source], total: 1 }],
    ['/api/rule/runtime-log/list', { records: [], total: 0 }],
    ['/api/rule/sftp/files/42/list', ({ url }) => ({
      writable: false, deletable: false, prefix: '', entries: url.searchParams.get('path')
        ? [{ name: '样本.json', size: 35, modified: 1000, directory: false }]
        : [{ name: 'reports', directory: true }],
    })],
  ]) })
  const tab = name => page.getByRole('tab', { name, exact: true })
  const client = page.locator('.file-client:visible')
  const files = client.locator('.entries')
  await page.goto(origin + '/#/sftp?projectId=1')
  await page.getByPlaceholder('编码', { exact: true }).fill('PBOC')
  await page.getByRole('row').filter({ hasText: source.datasourceName }).getByText('浏览文件').click()
  await files.getByRole('button', { name: 'reports', exact: true }).click()
  await client.getByPlaceholder('搜索当前目录').fill('样本')
  await tab('查询日志').click()
  await expect(tab('查询日志')).toHaveAttribute('aria-selected', 'true')
  await expect(tab('文件管理')).toBeVisible()
  await page.getByPlaceholder('规则或模块 trace_id').fill('TR-01')
  await tab('文件管理').click()
  await expect(tab('文件管理')).toHaveAttribute('aria-selected', 'true')
  await expect(page).toHaveURL(/tab=files/)
  expect(new URLSearchParams(page.url().split('?')[1]).get('projectId')).toBe('1')
  await expect(client.getByPlaceholder('搜索当前目录')).toHaveValue('样本')
  await expect(files.getByText('样本.json')).toBeVisible()
  await page.goBack()
  await expect(page.getByPlaceholder('规则或模块 trace_id')).toHaveValue('TR-01')
  await page.goForward()
  await expect(files.getByText('样本.json')).toBeVisible()
  await tab('数据源配置').click()
  await expect(page.getByPlaceholder('编码', { exact: true })).toHaveValue('PBOC')
  await tab('文件管理').click()
  await expect(files.getByText('样本.json')).toBeVisible()
  harness.assertClean()
})

test('从外部数据源进入只读文件管理，查看子目录、预览并返回配置', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const source = { id: 42, datasourceName: '财务收件箱', datasourceCode: 'files42', status: 1, scope: 'GLOBAL' }
  const paths = []
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/rule/sftp/list', { records: [source], total: 1 }],
    ['/api/rule/sftp/files/42/list', ({ url }) => {
      const path = url.searchParams.get('path') || ''
      paths.push(path)
      expect(url.searchParams.has('projectId')).toBe(false)
      return { writable: false, deletable: false, prefix: '', entries: path
        ? [{ name: '清单.json', size: 12, modified: 1000, directory: false }]
        : [{ name: '交件', directory: true }] }
    }],
  ]) })
  await page.route('**/api/rule/sftp/files/42/content?*', route => {
    const query = new URL(route.request().url()).searchParams
    expect(query.get('path')).toBe('交件/清单.json')
    expect(query.get('preview')).toBe('true')
    return route.fulfill({ contentType: 'application/octet-stream', body: '{"score":88}' })
  })
  await page.goto(origin + '/#/sftp')
  await page.getByRole('row').filter({ hasText: source.datasourceName }).getByText('浏览文件').click()
  await expect(page.getByRole('tab', { name: '文件管理' })).toHaveAttribute('aria-selected', 'true')
  const client = page.locator('.file-client')
  await expect(client.getByText('只读')).toBeVisible()
  await expect(client.getByText('新建目录')).toHaveCount(0)
  await expect(client.getByText('上传文件')).toHaveCount(0)
  await client.getByRole('button', { name: '交件', exact: true }).click()
  await client.getByRole('button', { name: '网格视图' }).click()
  await client.getByRole('button', { name: '清单.json', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: 'SFTP 文件预览' })
  await expect(dialog).toContainText('{"score":88}')
  await dialog.getByText('关闭', { exact: true }).click()
  await page.setViewportSize({ width: 560, height: 800 })
  await client.getByRole('button', { name: '返回上级' }).click()
  await expect(client.getByText('交件', { exact: true })).toBeVisible()
  expect(paths).toEqual(['', '交件', ''])
  expect(await client.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  await page.getByRole('tab', { name: '数据源配置' }).click()
  await expect(page.getByText(source.datasourceName)).toBeVisible()
  harness.assertClean()
})

test('SFTP 日志仅对可定位的成功文件读取显示预览', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const file = { remotePath: '/reports/example.txt' }
  const records = [
    ['TEST_CONNECTION', { operation: 'pwd' }, 1, 1, false],
    ['TEST_CONNECTION_DRAFT', { operation: 'pwd' }, 1, null, false],
    ['SFTP_VARIABLE_READ', file, 1, 1, true],
    ['QUERY', file, 1, 1, true],
    ['SFTP_VARIABLE_READ', { ...file, engineSftp: true }, 1, null, true],
    ['SFTP_VARIABLE_READ', file, 1, null, false],
    ['QUERY', { remotePath: '  ' }, 1, 1, false],
    ['QUERY', file, 0, 1, false],
  ].map(([actionType, body, success, targetRefId, previewable], index) => ({
    id: index + 1, projectId: 1, traceId: `sftp-preview-${index}`, actionType,
    requestBody: JSON.stringify(body), targetRefId, success, previewable,
  }))
  await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/rule/runtime-log/list', { records, total: records.length }],
  ]) })
  await page.route('**/api/rule/sftp/logs/3/content', route => route.fulfill({ contentType: 'text/plain', body: '文件内容示例' }))
  await page.goto(origin + '/#/sftp/logs')
  for (const record of records) {
    const row = page.getByRole('row').filter({ hasText: record.traceId })
    await expect(row).toBeVisible()
    await expect(row.getByRole('button', { name: '预览' })).toHaveCount(record.previewable ? 1 : 0)
  }
  await page.getByRole('row').filter({ hasText: 'sftp-preview-2' }).getByRole('button', { name: '预览' }).click()
  await expect(page.getByRole('dialog', { name: 'SFTP 文件预览' })).toContainText('文件内容示例')
})

test('项目调用鉴权在加载和切换页签时保持位置，拖拽后表格使用新的宽高', async ({ page }, testInfo) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  let release
  const pending = new Promise(resolve => { release = resolve })
  const auths = Array.from({ length: 16 }, (_, index) => ({
    id: index + 1, authCode: 'API_' + (index + 1), authName: '接口调用方 ' + (index + 1),
    authType: 'API_KEY', status: 1, identifierMasked: 'ab****', secretMasked: '****', tokenTtlSeconds: 7200,
  }))
  const { assertClean } = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([
      ['/api/rule/project/1/auth', async () => { await pending; return auths }],
      ['/api/rule/project/1/auth/1/tokens', { records: [], total: 0 }],
      ['/api/rule/project/1/auth/access-logs', { records: [], total: 0 }],
    ]),
  })
  await page.setViewportSize({ width: 1376, height: 586 })
  await page.goto(origin + '/#/project')
  const entry = page.getByRole('row').filter({ hasText: 'e2e_project' }).getByRole('button', { name: '鉴权', exact: true })
  const dialog = page.locator('.el-dialog.project-auth-dialog')
  const handle = dialog.getByRole('separator', { name: '拖拽调整弹窗大小' })
  const tab = name => dialog.getByRole('tab', { name, exact: true })
  const table = dialog.locator('.el-table:visible').first()
  const geometry = () => dialog.evaluate(el => {
    const rect = el.getBoundingClientRect()
    return [rect.x, rect.y, rect.width, rect.height, el.querySelector('.el-tabs__header').getBoundingClientRect().top]
  })
  const widthOverflow = () => dialog.evaluate(el => {
    const body = el.querySelector('.el-dialog__body')
    return Math.max(el.scrollWidth - el.clientWidth, body.scrollWidth - body.clientWidth)
  })
  await entry.click()
  let initial
  try {
    await expect(table).toHaveAttribute('aria-busy', 'true')
    await expect(handle).toBeVisible()
    await expect.poll(() => dialog.evaluate(el => el.getAnimations().length)).toBe(0)
    initial = await geometry()
    expect(initial[1]).toBe((page.viewportSize().height - initial[3]) / 2)
  } finally { release() }
  await expect(table.getByText('API_1', { exact: true })).toBeVisible()
  expect(await geometry()).toEqual(initial)
  const scroll = table.locator('.el-table__body-wrapper .el-scrollbar__wrap')
  expect(await scroll.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true)
  await tab('临时 Token').click()
  await expect(dialog.getByText('请选择鉴权配置查看临时 Token 记录')).toBeVisible()
  expect(await geometry()).toEqual(initial)
  await tab('访问审计').click()
  await expect(table.getByText('暂无访问记录')).toBeVisible()
  expect(await geometry()).toEqual(initial)
  await tab('鉴权配置').click()
  await table.getByRole('button', { name: 'Token 记录' }).first().click()
  await expect(table.getByText('该鉴权尚未签发临时 Token')).toBeVisible()
  expect(await geometry()).toEqual(initial)
  await tab('鉴权配置').click()
  const grip = await handle.boundingBox()
  await page.mouse.move(grip.x + grip.width / 2, grip.y + grip.height / 2)
  await page.mouse.down()
  await page.mouse.move(grip.x - 132, grip.y - 24, { steps: 8 })
  await page.mouse.up()
  const resized = await geometry()
  expect(resized[2]).toBeLessThan(initial[2] - 200)
  expect(resized[3]).toBeLessThan(initial[3] - 40)
  expect(await widthOverflow()).toBe(0)
  await expect(table.locator('td.table-operation-column').first()).toHaveCSS('position', 'relative')
  await tab('临时 Token').click()
  await expect(table.getByText('该鉴权尚未签发临时 Token')).toBeVisible()
  expect(await geometry()).toEqual(resized)
  await tab('鉴权配置').click()
  await handle.press('ArrowRight')
  await handle.press('ArrowDown')
  const expanded = await geometry()
  expect(expanded[2]).toBeGreaterThan(resized[2])
  expect(expanded[3]).toBeGreaterThan(resized[3])
  await page.setViewportSize({ width: 375, height: 780 })
  await tab('访问审计').click()
  const date = dialog.locator('.log-filter .el-range-editor')
  await expect(date).toBeVisible()
  await date.scrollIntoViewIfNeeded()
  await expect(date).toBeInViewport({ ratio: 1 })
  expect(await widthOverflow()).toBe(0)
  expect(await date.evaluate(el => el.getBoundingClientRect().right <= el.closest('form').getBoundingClientRect().right)).toBe(true)
  await dialog.getByRole('button', { name: '查询', exact: true }).click()
  await expect(table.getByText('暂无访问记录')).toBeVisible()
  await expect(dialog.getByRole('button', { name: '关闭', exact: true })).toBeInViewport()
  await dialog.screenshot({ path: testInfo.outputPath('project-auth-narrow.png') })
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await expect(dialog).toBeHidden()
  assertClean()
})

test('项目管理统一配置全局项目鉴权，支持多机构、项目授权、SFTP 和脱敏编辑', async ({ page }) => {
  test.setTimeout(90000)
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const base = '/api/rule/institution-auth'
  const permissions = ['project:view', 'project:edit', 'rule:view', 'experiment:view', 'institution-auth:view', 'institution-auth:create', 'institution-auth:edit', 'institution-auth:reveal', 'institution-auth:status', 'institution-auth:delete', 'project-auth:view', 'project-auth:create', 'project-auth:grant']
  const configurations = [
    { institution: '甲机构', authType: 'BASIC', identifier: 'partner_1' },
    { institution: '甲机构', authType: 'BASIC', identifier: 'partner_2', projectId: 1, existing: true, mode: 'SELECTED', ids: [2, 3] },
    { institution: '乙机构', authType: 'HMAC_SHA256', identifier: 'partner_AK', projectId: 1, mode: 'ALL' },
    { institution: '乙机构', authType: 'API_KEY', identifier: '', existing: true },
  ]
  const auths = []
  let reveals = 0
  const apiData = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 1, username: 'operator', permissions, defaultPermissions: permissions, globalEditable: true }],
    ['/api/auth/console/preferences/theme', {}],
    ['POST /api/rule/console/activity', null],
    ['/api/rule/experiment/list', { records: [], total: 0 }],
    ['/api/rule/project/1/auth', []],
    ['/api/rule/project/2', { id: 2, projectCode: 'auth_b', projectName: '授权项目乙' }],
    ['/api/rule/project/3', { id: 3, projectCode: 'auth_c', projectName: '授权项目丙' }],
    ['/api/rule/project/list', { total: 3, records: [
      { id: 1, projectCode: 'e2e_project', projectName: '归属项目', status: 1 },
      { id: 2, projectCode: 'auth_b', projectName: '授权项目乙', status: 1 },
      { id: 3, projectCode: 'auth_c', projectName: '授权项目丙', status: 1 },
    ] }],
    [base, () => auths],
    ['POST ' + base, ({ request }) => {
      const { identifier, secret, ...data } = request.postDataJSON()
      const expected = configurations[auths.length]
      expect(identifier).toBe(expected.identifier)
      expect(secret).toBe('test-only-password')
      expect(data.authType).toBe(expected.authType)
      expect(data.managementProjectId ?? null).toBe(expected.projectId ?? null)
      expect(data.projectAccessMode).toBe(expected.mode || 'GLOBAL_ONLY')
      expect(data.accessProjectIds).toEqual(expected.ids || [])
      expect(data).not.toHaveProperty('projectId')
      expect(data).not.toHaveProperty('sftpPublicKey')
      expect(data.sftpEnabled).toBe(true)
      const existing = auths.find(row => row.institutionId === data.institutionId)
      if (expected.existing) expect(existing?.institutionName).toBe(expected.institution)
      const row = { ...data, id: auths.length + 1, institutionId: existing?.institutionId || auths.length + 10,
        institutionName: existing?.institutionName || data.institutionName, identifierMasked: 'p****', secretMasked: '****' }
      auths.push(row)
      return row
    }],
    ['PUT ' + base + '/2', ({ request }) => {
      expect(request.postDataJSON()).toMatchObject({ id: 2, institutionId: 10, identifier: '', secret: '', authName: '备用账号',
        projectAccessMode: 'SELECTED', accessProjectIds: [2, 3] })
      expect(request.postDataJSON()).not.toHaveProperty('managementProjectId')
      auths[1].authName = request.postDataJSON().authName
      return auths[1]
    }],
    ['PUT ' + base + '/2/status', ({ url }) => {
      expect(url.searchParams.get('status')).toBe('0')
      auths[1].status = 0
      return auths[1]
    }],
    [base + '/2/full', () => {
      reveals++
      return { ...auths[1], sftpLogin: 'partner_2', identifier: 'partner_2', secret: 'test-only-password' }
    }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  for (const [route, button] of [['rule', '草稿与审批'], ['experiment', '草稿与审批']]) {
    await page.goto(origin + '/#/' + route)
    await expect(page.getByRole('button', { name: button, exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: /^(机构鉴权|全局项目鉴权)$/ })).toHaveCount(0)
  }
  await page.goto(origin + '/#/project')
  await page.getByRole('button', { name: '全局项目鉴权', exact: true }).click()
  const list = page.getByRole('dialog', { name: '全局项目鉴权', exact: true })
  await expect(list.getByRole('separator', { name: '拖拽调整弹窗大小' })).toBeVisible()
  for (const [index, { institution, authType, identifier, existing, projectId, mode }] of configurations.entries()) {
    await list.getByRole('button', { name: '新增鉴权', exact: true }).click()
    const form = page.getByRole('dialog', { name: '新增鉴权', exact: true })
    await expect(form.getByRole('separator', { name: '拖拽调整弹窗大小' })).toBeVisible()
    if (existing) {
      await form.getByRole('combobox', { name: '所属机构' }).click()
      await page.getByRole('option', { name: institution, exact: true }).click()
    } else {
      await form.getByRole('textbox', { name: /新机构名称/ }).fill(institution)
    }
    if (projectId) {
      await form.getByRole('combobox', { name: '管理归属项目' }).click()
      await page.getByRole('option', { name: /归属项目/ }).click()
    }
    if (mode) {
      await form.locator('.el-form-item').filter({ hasText: '项目访问范围' }).locator('.el-select').click()
      await page.getByRole('option', { name: mode === 'SELECTED' ? '全局及指定项目' : '全局及全部项目', exact: true }).click()
    }
    if (mode === 'SELECTED') {
      await form.locator('.el-form-item').filter({ has: page.getByText('授权项目', { exact: true }) }).locator('.el-select').click()
      await page.getByRole('option', { name: /授权项目乙/ }).click()
      await page.getByRole('option', { name: /授权项目丙/ }).click()
      await form.getByRole('combobox', { name: '授权项目' }).press('Escape')
    }
    await form.getByRole('textbox', { name: /鉴权编码/ }).fill('PARTNER_' + (index + 1))
    await form.getByRole('textbox', { name: /显示名称/ }).fill('账号 ' + (index + 1))
    if (authType !== 'BASIC') {
      await form.locator('.el-form-item').filter({ hasText: '鉴权方式' }).locator('.el-select').click()
      await page.getByRole('option', { name: authType === 'API_KEY' ? 'API Key' : 'HMAC-SHA256', exact: true }).click()
    }
    if (identifier) await form.getByLabel(authType === 'BASIC' ? /账号$/ : 'Access Key', { exact: true }).fill(identifier)
    const secretLabel = { BASIC: /密码$/, HMAC_SHA256: 'Secret', API_KEY: 'API Key' }[authType]
    await form.getByLabel(secretLabel, { exact: true }).fill('test-only-password')
    await form.locator('.el-form-item').filter({ hasText: '开通 SFTP' }).locator('.el-switch').click()
    await expect(form.getByText('SSH 公钥', { exact: true })).toHaveCount(0)
    await form.getByRole('button', { name: '保存', exact: true }).click()
    await expect(form).toBeHidden()
  }
  await list.getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('button', { name: '全局项目鉴权', exact: true }).click()
  await expect(list.getByRole('row').filter({ hasText: '甲机构' })).toHaveCount(2)
  await expect(list.getByRole('row').filter({ hasText: '乙机构' })).toHaveCount(2)
  const row = list.getByRole('row').filter({ hasText: 'PARTNER_2' })
  await page.setViewportSize({ width: 550, height: 830 })
  expect(await list.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  const edit = page.getByRole('dialog', { name: '编辑鉴权', exact: true })
  expect(await edit.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
  await expect(edit.getByRole('combobox', { name: '管理归属项目' })).toBeDisabled()
  await expect(edit.locator('.el-form-item').filter({ hasText: '项目访问范围' })).toContainText('全局及指定项目')
  await expect(edit.getByLabel(/密码$/)).toHaveValue('')
  await edit.getByRole('textbox', { name: /显示名称/ }).fill('备用账号')
  await edit.getByRole('button', { name: '保存', exact: true }).click()
  await expect(row).toContainText('备用账号')
  expect(reveals).toBe(0)
  await row.getByRole('button', { name: '完整值', exact: true }).click()
  const full = page.getByRole('dialog', { name: '完整鉴权值', exact: true })
  await expect(full.getByText('SFTP 登录名', { exact: true })).toBeVisible()
  await expect(full.getByText('test-only-password', { exact: true })).toBeVisible()
  await full.getByRole('button', { name: '关闭', exact: true }).click()
  await expect(page.getByText('test-only-password', { exact: true })).toHaveCount(0)
  await row.getByRole('button', { name: '停用', exact: true }).click()
  await expect(row.getByRole('button', { name: '启用', exact: true })).toBeVisible()
  await list.getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('row').filter({ hasText: 'e2e_project' }).getByRole('button', { name: '鉴权', exact: true }).click()
  await page.getByRole('dialog', { name: '项目调用鉴权', exact: true }).getByRole('button', { name: '新增鉴权', exact: true }).click()
  const projectForm = page.getByRole('dialog', { name: '新增鉴权', exact: true })
  await expect(projectForm.getByRole('textbox', { name: /鉴权编码/ })).toBeVisible()
  await expect(projectForm.getByRole('combobox', { name: '项目访问范围' })).toHaveCount(0)
  harness.assertClean()
})

test('全局项目鉴权独立查看权限与逐项目授权在统一入口生效', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const base = '/api/rule/institution-auth'
  let permissions = ['institution-auth:view']
  const global = { id: 12, institutionId: 7, institutionName: '机构甲', authCode: 'AUTH_A', authName: '旧版机构账号', authType: 'BASIC', status: 1 }
  const rows = [global, { ...global, id: 13, authCode: 'AUTH_B', authName: '跨项目账号', projectAccessMode: 'SELECTED', accessProjectIds: [1, 2] },
    { ...global, id: 14, authCode: 'AUTH_C', authName: '全项目账号', projectAccessMode: 'ALL' }]
  const projects = [{ id: 1, projectName: '可选项目', projectCode: 'P1' }, { id: 2, projectName: '不可管理项目', projectCode: 'P2' }]
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', () => ({ userId: 1, username: 'operator', projectAccessMode: 'SELECTED', projectIds: [1, 2],
      projectPermissionOverrides: { 2: { 'project:edit': 'DENY', 'project-auth:grant': 'DENY' } }, permissions, defaultPermissions: permissions })],
    ['/api/auth/console/preferences/theme', {}], ['POST /api/rule/console/activity', null],
    ['/api/rule/project/list', { records: projects, total: 2 }], [base, () => rows],
    ['PUT ' + base + '/12', ({ request }) => {
      const input = request.postDataJSON()
      expect(input).toMatchObject({ projectAccessMode: 'SELECTED', accessProjectIds: [1] })
      expect(input).not.toHaveProperty('managementProjectId')
      Object.assign(global, { projectAccessMode: input.projectAccessMode, accessProjectIds: input.accessProjectIds })
      return global
    }],
  ]) })
  await page.goto(origin + '/#/project')
  const open = page.getByRole('button', { name: '全局项目鉴权', exact: true })
  await open.click()
  const list = page.getByRole('dialog', { name: '全局项目鉴权' })
  await expect(list.getByRole('row').filter({ hasText: '旧版机构账号' })).toContainText('仅全局')
  await expect(list.getByRole('button', { name: '新增鉴权', exact: true })).toBeHidden()
  expect(harness.requests.filter(item => new URL(item.url).pathname === '/api/rule/project/list')).toHaveLength(0)
  permissions = [...permissions, 'institution-auth:edit', 'project-auth:grant', 'project:edit']
  await page.reload()
  await open.click()
  for (const name of ['跨项目账号', '全项目账号']) {
    const restricted = list.getByRole('row').filter({ hasText: name })
    await expect(restricted).toBeVisible()
    await expect(restricted.getByRole('button')).toHaveCount(0)
  }
  const row = list.getByRole('row').filter({ hasText: '旧版机构账号' })
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  const edit = page.getByRole('dialog', { name: '编辑鉴权' })
  await edit.locator('.el-form-item').filter({ hasText: '项目访问范围' }).locator('.el-select').click()
  await expect(page.getByRole('option', { name: '全局及全部项目', exact: true })).toBeDisabled()
  await page.getByRole('option', { name: '全局及指定项目', exact: true }).click()
  await edit.getByRole('button', { name: '保存', exact: true }).click()
  await expect(edit.getByText('请至少选择一个授权项目', { exact: true })).toBeVisible()
  await edit.locator('.el-form-item').filter({ has: page.getByText('授权项目', { exact: true }) }).locator('.el-select').click()
  await expect(page.getByRole('option', { name: /不可管理项目/ })).toBeDisabled()
  await page.getByRole('option', { name: /可选项目/ }).click()
  await edit.getByRole('combobox', { name: '授权项目' }).press('Escape')
  await edit.getByRole('button', { name: '保存', exact: true }).click()
  await expect(edit).toBeHidden()
  await expect(row).toContainText('全局及指定项目（#1）')
  harness.assertClean()
})

test('仅获解封权限的账户可进入内置服务，不请求外部数据源或账户列表', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const permissions = ['system:sftp-unblock']
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 9, username: 'operator', permissions, defaultPermissions: permissions }],
    ['/api/auth/console/preferences/theme', {}], ['POST /api/rule/console/activity', null],
    ['/api/rule/sftp/engine/bans', { records: [], total: 0 }],
  ]) })
  await page.goto(origin + '/#/sftp')
  await page.getByRole('button', { name: '服务配置' }).click()
  const panel = page.getByRole('dialog', { name: '引擎 SFTP 服务配置' })
  await expect(panel.getByRole('tab')).toHaveText(['封禁记录'])
  await expect(panel.getByText('当前没有生效的封禁')).toBeVisible()
  expect(harness.requests.map(item => new URL(item.url).pathname)).not.toContain('/api/rule/sftp/list')
  harness.assertClean()
})

test('其他项目的模型编辑权不会显示本项目的替换按钮或加载编辑草稿', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = require('./support/detailFixtures.cjs').createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 9, username: 'operator', permissions: ['model:view', 'model:edit', 'model:replace'],
    defaultPermissions: ['model:view'], projectAccessMode: 'SELECTED', projectIds: [1, 2],
    projectPermissionOverrides: { 2: { 'model:edit': 'ALLOW', 'model:replace': 'ALLOW' } } })
  apiData.set('/api/auth/console/preferences/theme', {})
  apiData.set('POST /api/rule/console/activity', null)
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(origin + '/#/model/41')
  await expect(page.getByRole('heading', { name: '信用评分模型', exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '替换模型文件' })).toBeHidden()
  await expect(page.getByRole('button', { name: '从 SFTP 替换' })).toBeHidden()
  expect(harness.requests.map(item => new URL(item.url).pathname)).not.toContain('/api/rule/governance/workspaces/MODEL/41')
})

async function expectCompactSftpLayout(page) {
  await expect.poll(async () => {
    const tabs = await page.locator('.sftp-tabs').boundingBox()
    const filter = await page.locator('.uiue-filter-toolbar').boundingBox()
    return filter.y - tabs.y
  }).toBeLessThan(100)
  const filter = await page.locator('.uiue-filter-toolbar').boundingBox()
  const table = await page.locator('.management-table').boundingBox()
  expect(table.y - filter.y - filter.height).toBeGreaterThanOrEqual(0)
  expect(table.y - filter.y - filter.height).toBeLessThanOrEqual(20)
}

test('SFTP 未保存配置取消关闭后完整保留，确认放弃后清空且不产生草稿', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const harness = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([['/api/rule/sftp/list', { records: [], total: 0 }]]),
  })
  await page.goto(`${origin}/#/sftp`)
  await page.getByRole('button', { name: '新建 SFTP 数据源', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建 SFTP 数据源', exact: true })
  await dialog.getByRole('textbox', { name: /数据源名称/ }).fill('保留我的配置')
  await dialog.getByRole('textbox', { name: '密码', exact: true }).fill('test-only-unsaved')
  await dialog.getByRole('button', { name: '关闭此对话框' }).click()
  const reminder = page.getByRole('dialog', { name: '未保存提醒', exact: true })
  await expect(reminder).toBeVisible()
  await reminder.getByRole('button', { name: '继续编辑', exact: true }).click()
  await expect(dialog.getByRole('textbox', { name: /数据源名称/ })).toHaveValue('保留我的配置')
  await expect(dialog.getByRole('textbox', { name: '密码', exact: true })).toHaveValue('test-only-unsaved')
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  await reminder.getByRole('button', { name: '继续离开', exact: true }).click()
  await expect(dialog).toBeHidden()
  await page.getByRole('button', { name: '新建 SFTP 数据源', exact: true }).click()
  await expect(dialog.getByRole('textbox', { name: /数据源名称/ })).toHaveValue('')
  await expect(dialog.getByRole('textbox', { name: '密码', exact: true })).toHaveValue('')
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  await expect(dialog).toBeHidden()
  expect(harness.requests.filter(item => item.method === 'POST' && item.url.includes('/governance/drafts'))).toEqual([])
  harness.assertClean()
})

test('SFTP 配置与日志字段设置位于操作区首位，可隐藏字段并保持操作可用', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const harness = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([['/api/rule/sftp/list', { records: [], total: 0 }], ['/api/rule/runtime-log/list', { records: [], total: 0 }]]),
  })
  await page.goto(`${origin}/#/sftp`)
  for (const field of ['认证用户', '文件链接地址']) {
    const actions = page.locator('.uiue-filter-toolbar .btn-right')
    await expect(actions.getByRole('button').first()).toHaveAccessibleName('设置表格显示字段')
    await actions.getByRole('button', { name: '设置表格显示字段' }).click()
    await page.getByRole('button', { name: `隐藏${field}`, exact: true }).click()
    if (field === '认证用户') {
      await page.locator('.table-column-settings__item').filter({ hasText: 'SFTP 地址' }).getByRole('button', { name: '上移字段', exact: true }).click()
    }
    await page.locator('.table-column-settings__panel').getByRole('button', { name: '应用', exact: true }).click()
    await expect(page.getByRole('columnheader', { name: field, exact: true })).toBeHidden()
    if (field === '认证用户') {
      const headers = await page.getByRole('columnheader').allTextContents()
      expect(headers.indexOf('SFTP 地址')).toBeLessThan(headers.indexOf('数据源名称'))
    }
    await page.reload()
    await expect(page.getByRole('button', { name: '设置表格显示字段' })).toBeVisible()
    await expect(page.getByRole('columnheader', { name: field, exact: true })).toBeHidden()
    await expect(actions.getByRole('button', { name: '刷新', exact: true })).toBeVisible()
    if (field === '认证用户') await page.getByRole('tab', { name: '查询日志', exact: true }).click()
  }
  harness.assertClean()
})

test('SFTP 往返切换、工作区页签和浏览器历史保持选中项与页面内容一致', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const harness = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([['/api/rule/sftp/list', { records: [], total: 0 }]]),
  })
  const expectPage = async (path, title, selected) => {
    await expect(page).toHaveURL(`${origin}/#${path}`)
    await expect(page.locator('.dismissible-guidance .guidance-heading')).toHaveText(title)
    await expect(page.getByRole('tab', { name: selected, exact: true })).toHaveAttribute('aria-selected', 'true')
  }
  await page.goto(`${origin}/#/sftp`)
  await expectPage('/sftp', 'SFTP 数据源配置', '数据源配置')
  await page.getByPlaceholder('编码', { exact: true }).fill('keep-datasource-filter')
  await page.getByRole('tab', { name: '查询日志', exact: true }).click()
  await expectPage('/sftp/logs', 'SFTP 查询日志', '查询日志')
  await page.getByPlaceholder('规则或模块 trace_id').fill('keep-log-filter')
  await page.getByRole('tab', { name: '数据源配置', exact: true }).click()
  await expectPage('/sftp', 'SFTP 数据源配置', '数据源配置')
  await expect(page.getByPlaceholder('编码', { exact: true })).toHaveValue('keep-datasource-filter')
  const workspace = page.getByRole('navigation', { name: '工作区页签' })
  await workspace.getByRole('button', { name: 'SFTP查询日志', exact: true }).click()
  await expectPage('/sftp/logs', 'SFTP 查询日志', '查询日志')
  await expect(page.getByPlaceholder('规则或模块 trace_id')).toHaveValue('keep-log-filter')
  await workspace.getByRole('button', { name: 'SFTP数据源配置', exact: true }).click()
  await expectPage('/sftp', 'SFTP 数据源配置', '数据源配置')
  await page.goBack()
  await expectPage('/sftp/logs', 'SFTP 查询日志', '查询日志')
  await page.goForward()
  await expectPage('/sftp', 'SFTP 数据源配置', '数据源配置')
  await page.reload()
  await expectPage('/sftp', 'SFTP 数据源配置', '数据源配置')
  harness.assertClean()
})

test('SFTP 标签切换保留显式项目范围，键盘切换也能跳转', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const harness = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([['/api/rule/sftp/list', { records: [], total: 0 }]]),
  })
  await page.goto(`${origin}/#/sftp?projectId=1`)
  await expect(page.getByRole('tab', { name: '查询日志', exact: true }).locator('a')).toHaveAttribute('href', '#/sftp/logs?projectId=1')
  await page.getByRole('tab', { name: '查询日志', exact: true }).click()
  await expect(page).toHaveURL(`${origin}/#/sftp/logs?projectId=1`)
  await expect(page.getByRole('tab', { name: '数据源配置', exact: true }).locator('a')).toHaveAttribute('href', '#/sftp?projectId=1')
  await expect(page.getByRole('tab', { name: '查询日志', exact: true })).toHaveAttribute('aria-selected', 'true')
  await page.getByRole('tab', { name: '查询日志', exact: true }).focus()
  await page.keyboard.press('ArrowLeft')
  await expect(page).toHaveURL(`${origin}/#/sftp?projectId=1`)
  await expect(page.getByRole('tab', { name: '数据源配置', exact: true })).toHaveAttribute('aria-selected', 'true')
  await page.getByRole('tab', { name: '数据源配置', exact: true }).focus()
  await page.keyboard.press('ArrowRight')
  await expect(page).toHaveURL(`${origin}/#/sftp/logs?projectId=1`)
  harness.assertClean()
})

for (const width of [1440, 560]) test(`SFTP ${width}px 查询、连接测试与保存草稿`, async ({ page }, testInfo) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const queries = []
  const logQueries = []
  const warnings = []
  page.on('console', message => { if (message.type() === 'warning' && message.text().includes('Failed to resolve component')) warnings.push(message.text()) })
  let saved, tested
  const row = { id: 51, scope: 'GLOBAL', datasourceCode: 'Existing_Sftp', datasourceName: '已有文件源', host: 'sftp.example.com', port: 22, minIdle: 0, maxPoolSize: 8, status: 1 }
  const apiData = new Map([
    ['/api/rule/sftp/list', ({ url }) => { queries.push(Object.fromEntries(url.searchParams)); return { records: [row], total: 40 } }],
    ['POST /api/rule/sftp/test', ({ request }) => { tested = request.postDataJSON(); return 'SFTP连接成功' }],
    ['POST /api/rule/governance/drafts', ({ request }) => { saved = request.postDataJSON(); return { id: 81, status: 'DRAFT' } }],
    ['/api/rule/runtime-log/list', ({ url }) => { logQueries.push(Object.fromEntries(url.searchParams)); return { records: [], total: 40 } }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.setViewportSize({ width, height: 1000 })
  await page.goto(`${origin}/#/sftp`)
  await expect(page.getByRole('row').filter({ hasText: 'Existing_Sftp' })).toContainText('0 / 8')
  await expectCompactSftpLayout(page)
  await page.locator('.el-pagination .btn-next').click()
  await expect.poll(() => queries.at(-1)?.pageNum).toBe('2')
  await expect(page.locator('.management-table .el-table__body tr').first()).toContainText('引擎内置 SFTP')
  await page.getByPlaceholder('编码', { exact: true }).fill('Existing_Sftp')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect.poll(() => queries.at(-1)).toMatchObject({ pageNum: '1', datasourceCode: 'Existing_Sftp' })
  await page.getByRole('button', { name: '新建 SFTP 数据源', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建 SFTP 数据源', exact: true })
  await dialog.locator('.scope-project-fields .el-select').first().click()
  await page.getByRole('option', { name: '🌐 全局（所有项目可用）', exact: true }).click()
  for (const [label, value] of [['数据源编码', 'Audit_Sftp_MixedCase'], ['数据源名称', '审查文件源'], ['主机', 'sftp.example.com'], ['用户名', 'audit'], ['密码', 'fixture-only']]) {
    await dialog.locator('.el-form-item').filter({ has: page.locator('.el-form-item__label', { hasText: new RegExp(`^${label}$`) }) }).locator('input').fill(value)
  }
  await dialog.getByRole('button', { name: '测试连接', exact: true }).click()
  await expect(page.getByText('SFTP 连接成功', { exact: true })).toBeVisible()
  expect(tested.datasourceCode).toBe('Audit_Sftp_MixedCase')
  await page.screenshot({ path: testInfo.outputPath(`sftp-form-${width}.png`), fullPage: true })
  for (const input of await dialog.getByRole('spinbutton').all()) expect((await input.boundingBox()).width).toBeGreaterThan(60)
  await dialog.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(dialog).toBeHidden()
  await expect(page.getByText('草稿已保存，可继续编辑；点击行内“发布”或“草稿与审批”提交审批')).toBeVisible()
  expect(saved).toMatchObject({ resourceType: 'SFTP', action: 'CREATE', projectId: 0 })
  expect(JSON.parse(saved.snapshotJson)).toMatchObject({ datasourceCode: 'Audit_Sftp_MixedCase', datasourceName: '审查文件源' })
  expect(harness.requests.filter(item => /\/submit$/.test(new URL(item.url).pathname))).toEqual([])
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.getByRole('tab', { name: '查询日志', exact: true }).click()
  await expect(page).toHaveURL(/#\/sftp\/logs$/)
  await expect(page.getByRole('textbox', { name: '项目编码', exact: true })).toBeVisible()
  await expectCompactSftpLayout(page)
  await page.locator('.el-pagination .btn-next').click()
  await expect.poll(() => logQueries.at(-1)?.pageNum).toBe('2')
  await page.getByPlaceholder('规则或模块 trace_id').fill('audit-trace')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect.poll(() => logQueries.at(-1)).toMatchObject({ pageNum: '1', traceId: 'audit-trace', moduleType: 'SFTP' })
  expect(warnings).toEqual([])
  harness.assertClean()
})

for (const width of [560, 1440]) test(`引擎 SFTP ${width}px 首行测试与服务配置切换、保存和解封`, async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const permissions = ['sftp:view', 'sftp:edit', 'builtin-sftp:view', 'builtin-sftp:test', 'system:sftp-accounts', 'system:sftp-policy', 'system:sftp-unblock']
  let releasePolicy
  const policyReady = new Promise(resolve => { releasePolicy = resolve })
  let account = { id: 24, username: 'supplier', displayName: '上传方', active: true, mode: 'READ_WRITE', authMode: 'PUBLIC_KEY', revision: 7 }
  let newAccount = { id: 25, username: 'newuser', displayName: '新上传方', active: true, mode: null, authMode: null, revision: 1 }
  let policy = { ipAttemptsPerMinute: 120, fileRequestsPerSecond: 256, failureThreshold: 8, failureWindowSeconds: 300, banSeconds: 900, revision: 2 }
  const ban = { subject: 'USER:24', reason: 'FAILURE', failures: 8, blockedUntil: Date.now() + 600000 }
  let blocks = [ban]
  const apiData = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 1, username: 'operator', permissions, defaultPermissions: permissions, globalEditable: true }],
    ['/api/rule/sftp/list', { records: [{ id: 51, scope: 'GLOBAL', datasourceCode: 'EXTERNAL', datasourceName: '外部文件源', status: 1 }], total: 1 }],
    ['POST /api/rule/sftp/engine/test', null],
    ['/api/rule/sftp/engine/accounts', () => ({ records: [account, newAccount], total: 2 })],
    ['PUT /api/rule/sftp/engine/accounts/24', ({ request }) => {
      expect(request.postDataJSON()).toEqual({ mode: 'READ_ONLY', authMode: 'PUBLIC_KEY', revoke: false, revision: 7 })
      account = { ...account, mode: 'READ_ONLY', revision: 8 }
      return null
    }],
    ['PUT /api/rule/sftp/engine/accounts/25', ({ request }) => {
      const body = request.postDataJSON()
      expect(body).toEqual({ mode: 'READ_WRITE', authMode: 'CONSOLE_PASSWORD', revoke: false, revision: 1 })
      newAccount = { ...newAccount, mode: body.mode, authMode: body.authMode, revision: 2 }
      return null
    }],
    ['/api/rule/sftp/engine/policy', async () => { await policyReady; return policy }],
    ['PUT /api/rule/sftp/engine/policy', ({ request }) => {
      expect(request.postDataJSON()).toEqual({ ...policy, failureThreshold: 4 })
      policy = { ...request.postDataJSON(), revision: 3 }
      return policy
    }],
    ['/api/rule/sftp/engine/bans', () => ({ records: blocks, total: blocks.length })],
    ['POST /api/rule/sftp/engine/unblock', ({ request }) => {
      expect(request.postDataJSON()).toEqual({ subject: ban.subject, blockedUntil: ban.blockedUntil })
      blocks = []
      return null
    }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.setViewportSize({ width, height: 850 })
  await page.goto(origin + '/#/sftp')
  const rows = page.locator('.management-table .el-table__body tr')
  await expect(rows.nth(1)).toContainText('外部文件源')
  await expect(page.locator('.el-pagination__total')).toHaveText('共 1 个外部数据源')
  const engine = rows.first()
  await expect(engine).toContainText('引擎内置 SFTP')
  await expect(engine.getByRole('button')).toHaveText(['服务配置', '测试'])
  await engine.getByRole('button', { name: '测试', exact: true }).click()
  await expect(page.getByText('引擎内置 SFTP 连接成功', { exact: true })).toBeVisible()
  expect(harness.requests.filter(r => r.method === 'POST' && new URL(r.url).pathname === '/api/rule/sftp/engine/test')).toHaveLength(1)
  await engine.getByRole('button', { name: '服务配置', exact: true }).click()
  const settings = page.getByRole('dialog', { name: '引擎 SFTP 服务配置' })
  const row = settings.getByRole('row').filter({ hasText: 'supplier' })
  const newRow = settings.getByRole('row').filter({ hasText: 'newuser' })
  await newRow.getByRole('button', { name: '开通' }).click()
  const signup = page.getByRole('dialog', { name: '开通 SFTP 上传账户' })
  await expect(signup.getByText('跟随控制台密码', { exact: true })).toBeVisible()
  await expect(signup.locator('input[type="password"],textarea')).toHaveCount(0)
  await signup.getByRole('button', { name: '保存', exact: true }).click()
  await expect(newRow).toContainText('跟随控制台密码')
  await row.getByRole('button', { name: '管理' }).click()
  const edit = page.getByRole('dialog', { name: '管理 SFTP 上传账户' })
  await edit.locator('.el-form-item').filter({ hasText: '账户权限' }).locator('.el-select').click()
  await page.getByRole('option', { name: '只读', exact: true }).click()
  await edit.getByRole('button', { name: '保存', exact: true }).click()
  await expect(row).toContainText('只读')
  const tabBar = settings.getByRole('tablist')
  const footer = settings.getByRole('button', { name: '关闭', exact: true }).last()
  const geometry = async () => {
    const box = await settings.locator('.el-dialog').boundingBox()
    return [box.x, box.y, box.width, box.height, (await tabBar.boundingBox()).y, (await footer.boundingBox()).y]
  }
  const initial = await geometry()
  await settings.getByRole('tab', { name: '限流与熔断' }).click()
  await expect(settings.getByRole('status')).toContainText('正在加载策略')
  expect(await geometry()).toEqual(initial)
  releasePolicy()
  const limit = settings.getByRole('spinbutton', { name: '封禁前允许尝试的失败次数' })
  await expect(limit).toBeVisible()
  expect(await geometry()).toEqual(initial)
  await limit.fill('4')
  await limit.press('Tab')
  await settings.getByRole('button', { name: '保存策略' }).click()
  await expect(settings.getByRole('button', { name: '保存策略' })).toBeDisabled()
  await settings.getByRole('tab', { name: '封禁记录' }).click()
  await settings.getByRole('button', { name: '解封', exact: true }).click()
  await page.locator('.el-message-box:visible').getByRole('button', { name: '确定' }).click()
  await expect(settings.getByText('当前没有生效的封禁')).toBeVisible()
  expect(await geometry()).toEqual(initial)
  expect(await settings.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
})

for (const builtin of [true, false]) test(`SFTP 来源可独立授权：${builtin ? '仅内置' : '仅外部'}`, async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const permissions = [builtin ? 'builtin-sftp:view' : 'sftp:view']
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 21, username: 'reader', permissions, defaultPermissions: permissions }],
    ['/api/rule/sftp/list', { records: [{ id: 9, datasourceCode: 'BUSINESS', datasourceName: '业务文件源', scope: 'PROJECT', projectId: 1, status: 1 }], total: 1 }],
  ]) })
  await page.goto(origin + '/#/sftp')
  const table = page.locator('.management-table')
  await expect(table).toContainText(builtin ? '引擎内置 SFTP' : '业务文件源')
  await expect(table).not.toContainText(builtin ? '业务文件源' : '引擎内置 SFTP')
  const reads = harness.requests.filter(r => new URL(r.url).pathname === '/api/rule/sftp/list')
  expect(reads.length > 0).toBe(!builtin)
})
