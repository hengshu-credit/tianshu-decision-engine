import { shallowMount, flushPromises } from '@vue/test-utils'
import Login from '@/views/Login.vue'
import { getConsoleAuthConfig, getConsoleRecoveryOptions } from '@/api/auth'
import AdminRecovery from '@/views/AdminRecovery.vue'

vi.mock('@/api/auth', () => ({ getConsoleAuthConfig: vi.fn(), consoleLogin: vi.fn(), getConsoleRecoveryOptions: vi.fn(), emergencyResetConsolePassword: vi.fn() }))

test('切换恢复码忽略旧请求的认证方式，公钥账户重置不会提交密码策略', async () => {
  let resolveOld
  getConsoleRecoveryOptions.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve }))
    .mockResolvedValueOnce({ data: { sftpAuthMode: 'PUBLIC_KEY' } })
  const wrapper = shallowMount(AdminRecovery, { global: { stubs: { RouterLink: true } } })
  const vm = wrapper.vm
  vm.form.recoveryKey = 'first'
  vm.form.password = 'new-console-password'
  const oldRequest = vm.loadRecoveryOptions()
  vm.form.recoveryKey = 'second'
  await vm.loadRecoveryOptions()
  resolveOld({ data: { sftpAuthMode: 'CONSOLE_PASSWORD' } })
  await oldRequest
  expect(vm.showSftpChoice).toBe(false)
  expect(await vm.recoverySftpPayload()).toEqual({})
  expect(vm.sftpAuthMode).toBe('PUBLIC_KEY')
  wrapper.unmount()
})

test('无效恢复码无法提交，换用有效凭证后按独立密码模式展示选择', async () => {
  getConsoleRecoveryOptions.mockRejectedValueOnce(new Error('链接无效或已过期'))
    .mockResolvedValueOnce({ data: { sftpAuthMode: 'INDEPENDENT_PASSWORD' } })
  const wrapper = shallowMount(AdminRecovery, { global: { stubs: { RouterLink: true } } })
  const vm = wrapper.vm
  vm.form.recoveryKey = 'invalid'
  vm.form.password = 'new-console-password'
  expect(await vm.recoverySftpPayload()).toBeNull()
  expect(vm.optionsState).toBe('error')
  vm.form.recoveryKey = 'valid'
  expect(await vm.recoverySftpPayload()).toBeNull()
  expect(vm.showSftpChoice).toBe(true)
  expect(await vm.recoverySftpPayload()).toEqual({ sftpPasswordAction: 'KEEP' })
  wrapper.unmount()
})

test('未配置邮件时，已启用的管理员应急恢复仍有登录页入口', async () => {
  getConsoleAuthConfig.mockResolvedValue({ data: { registrationEnabled: false, passwordRecoveryEnabled: false, breakGlassRecoveryEnabled: true } })
  const wrapper = shallowMount(Login, { global: { stubs: { RouterLink: { props: ['to'], template: '<a :href="to"><slot /></a>' } } } })
  await flushPromises()
  expect(wrapper.find('a[href="/admin-recovery"]').exists()).toBe(true)
  expect(wrapper.find('a[href="/forgot-password"]').exists()).toBe(false)
  wrapper.unmount()
})

test('登录配置不可用时静默显示默认表单，刷新后按已恢复的配置展示入口', async () => {
  getConsoleAuthConfig.mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce({ data: { loginEnabled: true, passwordRecoveryEnabled: true } })
  const mountLogin = () => shallowMount(Login, { global: { stubs: {
    'el-alert': { template: '<div role="alert"><slot /></div>' },
    'el-form': { template: '<form><slot /></form>' },
    'el-form-item': { template: '<div><slot /></div>' },
    'el-button': { template: '<button><slot /></button>' },
    RouterLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
  } } })
  const first = mountLogin()
  await flushPromises()
  expect(first.find('[role="alert"]').exists()).toBe(false)
  expect(first.get('form button').text()).toBe('登录')
  expect(first.find('.login-links').exists()).toBe(false)
  first.unmount()

  const wrapper = mountLogin()
  await flushPromises()
  expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  expect(wrapper.find('a[href="/forgot-password"]').exists()).toBe(true)
  wrapper.unmount()
})
