<template>
  <section class="ts-pdf" aria-label="PDF 预览">
    <div class="ts-pdf-tools">
      <strong :title="name">{{ name }}</strong>
      <button type="button" :disabled="page <= 1" @click="page--" aria-label="上一页">‹</button>
      <label
        ><input
          type="number"
          min="1"
          :max="count"
          :value="page"
          :disabled="!count"
          aria-label="PDF 页码"
          @change="jump"
        />
        / {{ count }}</label
      >
      <button type="button" :disabled="page >= count" @click="page++" aria-label="下一页">›</button>
      <button type="button" :disabled="zoom <= 0.5" @click="zoom -= 0.25" aria-label="缩小">−</button>
      <button type="button" @click="zoom = 1" title="适合宽度">{{ Math.round(zoom * 100) }}%</button>
      <button type="button" :disabled="zoom >= 3" @click="zoom += 0.25" aria-label="放大">+</button>
      <button
        v-if="allowQuote"
        type="button"
        :disabled="!excerpt || loading"
        @click="emit('quote', excerpt, page)"
      >
        引用本页文字
      </button>
      <a v-if="url" :href="url" :download="name">下载 PDF</a>
    </div>
    <div ref="area" class="ts-pdf-page" :aria-busy="loading">
      <div v-if="error" role="alert">{{ error }}</div>
      <div v-else-if="loading" role="status">正在渲染第 {{ page }} 页…</div>
      <canvas ref="canvas" v-show="!error" :aria-label="'第 ' + page + ' 页'" />
    </div>
  </section>
</template>
<script setup>
import { ref, watch, onMounted, onBeforeUnmount } from 'vue'
import { getDocument, GlobalWorkerOptions } from 'pdfjs-dist'
import worker from 'pdfjs-dist/build/pdf.worker.min.mjs?url'

const props = defineProps({ name: String, file: Blob, allowQuote: Boolean })
const emit = defineEmits(['quote'])
const page = ref(1)
const count = ref(0)
const zoom = ref(1)
const loading = ref(true)
const error = ref('')
const excerpt = ref('')
const canvas = ref()
const area = ref()
const url = ref('')
let task,
  pdf,
  paint,
  generation = 0,
  disposed = false,
  width = 0
GlobalWorkerOptions.workerSrc = worker

function jump(event) {
  page.value = Math.max(1, Math.min(count.value, Math.trunc(Number(event.target.value)) || 1))
  event.target.value = page.value
}
async function draw() {
  if (!pdf || disposed || !area.value?.clientWidth) return
  const id = ++generation
  loading.value = true
  error.value = ''
  excerpt.value = ''
  paint?.cancel()
  try {
    const current = await pdf.getPage(page.value)
    if (disposed || id !== generation) return
    const real = current.getViewport({ scale: 1 })
    const scale = (Math.max(120, area.value.clientWidth - 40) * zoom.value) / real.width
    const view = current.getViewport({ scale })
    const density = Math.min(
      devicePixelRatio || 1,
      2,
      Math.sqrt(10000000 / (view.width * view.height)),
      8192 / Math.max(view.width, view.height),
    )
    const node = canvas.value
    node.width = Math.ceil(view.width * density)
    node.height = Math.ceil(view.height * density)
    node.style.width = view.width + 'px'
    node.style.height = view.height + 'px'
    area.value.scrollTop = 0
    paint = current.render({ canvas: node, viewport: view, transform: [density, 0, 0, density, 0, 0] })
    await paint.promise
    if (!disposed && id === generation && props.allowQuote) {
      const { items } = await current.getTextContent()
      if (id === generation)
        excerpt.value = items
          .map((i) => i.str || '')
          .join(' ')
          .trim()
    }
  } catch {
    if (id === generation && !disposed) error.value = '本页无法呈现，可下载原文件查看。'
  } finally {
    if (id === generation) loading.value = false
  }
}
const observer = new ResizeObserver(() => {
  if (area.value && width !== area.value.clientWidth) {
    width = area.value.clientWidth
    draw()
  }
})
watch([page, zoom], draw)
onMounted(async () => {
  observer.observe(area.value)
  try {
    url.value = URL.createObjectURL(props.file)
    const data = new Uint8Array(await props.file.arrayBuffer())
    if (disposed) return
    const base = new URL(import.meta.env.BASE_URL + 'vendor/pdfjs/', location.href).href
    task = getDocument({
      data,
      isEvalSupported: false,
      enableXfa: false,
      maxImageSize: 16000000,
      cMapUrl: base + 'cmaps/',
      cMapPacked: true,
      standardFontDataUrl: base + 'standard_fonts/',
      wasmUrl: base + 'wasm/',
    })
    task.onPassword = () => {
      error.value = '此 PDF 有密码保护，请先解密再打开。'
      task.destroy()
    }
    pdf = await task.promise
    count.value = pdf.numPages
    await draw()
  } catch {
    if (!disposed && !error.value) error.value = '无法读取 PDF，请检查文件是否损坏。'
    loading.value = false
  }
})
onBeforeUnmount(() => {
  disposed = true
  observer.disconnect()
  paint?.cancel()
  task?.destroy()
  if (url.value) URL.revokeObjectURL(url.value)
})
</script>
<style scoped>
.ts-pdf {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  min-width: 0;
  height: 100%;
}
.ts-pdf-tools {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 14px 0;
}
.ts-pdf-tools strong {
  flex: 1;
  min-width: 100px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ts-pdf-tools button,
.ts-pdf-tools a,
.ts-pdf-tools input {
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-primary-text);
  border: 1px solid var(--tianshu-border);
  padding: 5px 10px;
  border-radius: 7px;
  cursor: pointer;
  font: inherit;
  text-decoration: none;
}
.ts-pdf-tools button:disabled {
  opacity: 0.5;
  cursor: default;
}
.ts-pdf-tools input {
  width: 68px;
  text-align: center;
  cursor: text;
}
.ts-pdf-page {
  flex: 1;
  overflow: auto;
  background: var(--tianshu-bg-muted);
  min-height: 150px;
  padding: 15px;
  border-radius: 8px;
  text-align: center;
}
.ts-pdf-page canvas {
  display: block;
  max-width: none;
  margin: auto;
  box-shadow: var(--tianshu-shadow-small);
}
</style>
