// 单文件评审页没有控制台的 /vs/ 目录。编辑器、JSON 语法和工作线程一起内联。
import * as monaco from 'monaco-editor/esm/vs/editor/edcore.main.js'
import 'monaco-editor/esm/vs/language/json/monaco.contribution.js'
import EditorWorker from 'monaco-editor/esm/vs/editor/editor.worker.js?worker&inline'
import JsonWorker from 'monaco-editor/esm/vs/language/json/json.worker.js?worker&inline'

window.MonacoEnvironment = {
  getWorker: (_, label) => label === 'json' ? new JsonWorker() : new EditorWorker(),
}
window.monaco = { ...monaco }
