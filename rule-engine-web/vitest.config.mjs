import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

const resolveFromRoot = path => fileURLToPath(new URL(path, import.meta.url))
const assistantScenarios = resolveFromRoot('../docs/product/2026-12-17-tianshu-ai-scenarios.md')

export default defineConfig({
  plugins: [vue()],
  // 测试与控制台读取同一份场景清单，仅允许这一个前端目录外的文件。
  server: {
    fs: {
      allow: [resolveFromRoot('./'), assistantScenarios, assistantScenarios + '?raw']
    }
  },
  resolve: {
    alias: [
      { find: '@test-utils', replacement: resolveFromRoot('./tests/vueTestUtils.js') },
      { find: /^monaco-editor$/, replacement: resolveFromRoot('./tests/__mocks__/monaco-editor.js') },
      { find: /^@logicflow\/core$/, replacement: resolveFromRoot('./tests/__mocks__/empty.js') },
      { find: /^@logicflow\/extension$/, replacement: resolveFromRoot('./tests/__mocks__/empty.js') },
      { find: /^@logicflow\/layout(?:\/es\/dagre\/index\.js)?$/, replacement: resolveFromRoot('./tests/__mocks__/empty.js') },
      { find: '@', replacement: resolveFromRoot('./src') }
    ],
    extensions: ['.mjs', '.js', '.mts', '.ts', '.jsx', '.tsx', '.json', '.vue']
  },
  test: {
    globals: true,
    environment: 'jsdom',
    setupFiles: [
      resolveFromRoot('./tests/setup.js'),
      resolveFromRoot('./tests/setupAfterEnv.js')
    ],
    include: ['tests/unit/**/*.spec.js'],
    css: false,
    coverage: {
      provider: 'v8',
      include: [
        'src/utils/**/*.js',
        'src/constants/**/*.js'
      ],
      exclude: ['src/**/*.spec.js']
    }
  }
})
