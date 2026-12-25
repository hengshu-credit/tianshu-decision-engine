import { existsSync, mkdirSync, readFileSync, renameSync, symlinkSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { initProfile } from '@deepseek-ai/dsh-app-boot'
import { PROFILE_TEMPLATES } from '@deepseek-ai/dsh-official-bundles'
import { stringify } from 'yaml'

const readJson = path => JSON.parse(readFileSync(path, 'utf8'))
const home = process.env.DSH_HOME
const profile = join(home, 'profiles', 'tianshu-web')
const manifest = join(profile, 'package.json')
const plugins = {
  dshmarket: join(import.meta.dirname, 'node_modules/dshmarket'),
  'dsh-tianshu-context': join(import.meta.dirname, '../plugins/dsh-tianshu-context'),
}

// 沿用官方 Web 模板和用户已有配置。插件链接指向随镜像更新的同版安装目录。
initProfile(profile, PROFILE_TEMPLATES.web.bundles)
const pkg = readJson(manifest)
const bundles = pkg.dsh.profile.bundles
pkg.dependencies ??= {}
mkdirSync(join(profile, 'node_modules'), { recursive: true })
for (const [name, source] of Object.entries(plugins)) {
  const link = join(profile, 'node_modules', name)
  if (!existsSync(link)) symlinkSync(source, link, 'dir')
  if (!bundles.includes(name)) bundles.push(name)
  pkg.dependencies[name] ??= 'link:' + source
}
const content = JSON.stringify(pkg, null, 2) + '\n'
if (readFileSync(manifest, 'utf8') !== content) {
  const tmp = manifest + '.' + process.pid
  writeFileSync(tmp, content, { mode: 0o600 })
  renameSync(tmp, manifest)
}

// 原生页面与 Java 工作台读取同一份只读模型清单。补丁仅持有变量名。
const { models } = readJson('/opt/tianshu/ai.json')
const active = models.filter(({ keyEnv }) => !keyEnv ||
  (keyEnv === 'TIANSHU_AI_DEEPSEEK_KEY' && process.env[keyEnv]?.trim()))
const providers = active.map(({ id, provider, keyEnv, api, baseUrl, model, maxTokens }) => ({
  id: 'tianshu-provider-' + id,
  name: '@deepseek-ai/dsh-llm-pi-ai/provider',
  config: {
    provider: 'tianshu-' + id, displayName: provider || id, apiKeyEnv: keyEnv, api, baseURL: baseUrl,
    models: [{ id: model, name: model, contextWindow: 65536, maxTokens: maxTokens || 4096 }],
  },
}))
const patch = providers.length ? [
  { insert: providers },
  { id: 'agent-default-model', config: { provider: providers[0].config.provider, model: active[0].model } },
] : []
mkdirSync(join(home, 'tmp'), { recursive: true })
writeFileSync(join(home, 'tmp/tianshu-intranet.yml'), stringify(patch), { mode: 0o600 })
