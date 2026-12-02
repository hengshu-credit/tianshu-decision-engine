const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')

const root = path.resolve(__dirname, '../..')
const options = { cwd: root, stdio: 'inherit' }
function maven(args) {
  if (process.platform === 'win32') {
    // Windows provides mvn.cmd. All arguments below are fixed build options.
    execFileSync('cmd.exe', ['/d', '/c', 'mvn', ...args], options)
  } else {
    execFileSync('mvn', args, options)
  }
}

maven(['-q', '-pl', 'rule-engine-core', '-am', 'compile'])
maven(['-q', '-pl', 'rule-engine-core', 'dependency:build-classpath', '-Dmdep.outputFile=target/docs-classpath.txt'])
const core = 'rule-engine-core/target'
const cp = [core + '/classes', 'rule-engine-model/target/classes',
  fs.readFileSync(path.join(root, core, 'docs-classpath.txt'), 'utf8').trim()].join(path.delimiter)
execFileSync(process.execPath, ['scripts/docs/prepare-examples.cjs'], options)
execFileSync('java', ['-Dfile.encoding=UTF-8', '--class-path', cp, 'scripts/docs/CompileExamples.java',
  core + '/docs/examples.json', core + '/docs/executed-examples.json'], options)
execFileSync(process.execPath, ['scripts/docs/capture-readme.cjs'], options)

if (process.env.DOCS_DEMO_URL) {
  execFileSync(process.execPath, ['scripts/docs/capture-credit.cjs'], options)
} else {
  console.log('已更新文档夹具及九类规则示例。采集授信项目实景时请设置 DOCS_DEMO_URL、DOCS_CREDIT_TRACE 和演示控制台账号。')
}
