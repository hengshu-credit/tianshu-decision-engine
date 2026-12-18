import { createApp } from 'vue'
import { ElIcon } from 'element-plus'
import '@/styles/theme-tokens.scss'
import AppIcon from '@/components/common/AppIcon.vue'
import Prototype from './Prototype.vue'
import SparkIcon from './SparkIcon.vue'
import './preview.css'
import { WorkerMessageHandler } from 'pdfjs-dist/build/pdf.worker.min.mjs'

// 单文件离线模式无独立的同源 Worker 地址，使用 PDF.js 的内置本地处理器。
globalThis.pdfjsWorker = { WorkerMessageHandler }

createApp(Prototype)
  .component('ElIcon', ElIcon)
  .component('AppIcon', AppIcon)
  .component('SparkIcon', SparkIcon)
  .mount('#app')
