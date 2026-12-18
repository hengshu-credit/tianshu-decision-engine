import { strToU8, zipSync } from 'fflate'
import bridge from '../../../rule-engine-ai/src/local-mcp.mjs?raw'
import runtime from '../../../rule-engine-ai/package.json'

export function bridgePackage(origin) {
  const dependency = '@modelcontextprotocol/sdk'
  const manifest = {
    name: 'tianshu-local-mcp',
    private: true,
    type: 'module',
    engines: {node: '>=20.19.0'},
    dependencies: { [dependency]: runtime.dependencies[dependency] },
  }
  const guide = [
    '# 天枢本机 MCP 桥接',
    '',
    '在运行浏览器的电脑上使用 Node.js 20.19 或更新版本。解压后在当前目录执行 npm install --ignore-scripts。',
    '下列命令选用一条。将示例地址或程序路径替换为本机已信任的 MCP 服务，不要执行陌生人提供的命令。',
    '',
    '    node local-mcp.mjs ' + origin + ' --http http://127.0.0.1:8000/mcp',
    '    node local-mcp.mjs ' + origin + ' --stdio node ./your-mcp-server.mjs',
    '',
    '只允许上面指定的控制台来源。若控制台在远程服务器，需要使用 HTTPS。HTTP 上游需要令牌时，通过本机环境变量 TIANSHU_LOCAL_MCP_TOKEN 提供。',
    '在天枢助手设置的 MCP 页面点添加 MCP，填 http://127.0.0.1:18762/mcp，选择 Bearer Token，输入终端显示的临时令牌。发现工具并保存连接。',
    '在会话中选择工具并填写参数，按提示输入令牌。仅公开标记为只读的工具。确认执行后，工具结果会发给当前模型。',
    '按 Ctrl+C 停止服务。再次启动会生成新令牌。不要公开端口或分享令牌。',
  ].join('\n')
  return zipSync({
    'local-mcp.mjs': strToU8(bridge),
    'package.json': strToU8(JSON.stringify(manifest, null, 2)),
    'README.md': strToU8(guide),
  })
}

export function downloadBridge() {
  const url = URL.createObjectURL(new Blob([bridgePackage(location.origin)], { type: 'application/zip' }))
  const a = document.createElement('a')
  a.download = 'tianshu-local-mcp.zip'
  a.href = url
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 30000)
}
