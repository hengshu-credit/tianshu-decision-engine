<template>
  <section class="ts-reply-preview">
    <div class="ts-preview-tools">
      <strong>{{ title }}</strong>
      <button type="button" @click="source = !source">{{ source ? '预览' : '源码' }}</button>
      <button v-if="!source" type="button" @click="expanded = true">放大</button>
    </div>
    <pre v-if="source">{{ text }}</pre>
    <iframe
      v-else-if="documentText"
      :title="title"
      :sandbox="diagram ? 'allow-scripts' : ''"
      referrerpolicy="no-referrer"
      :srcdoc="documentText"
    />
    <p v-else>正在加载图表…</p>
    <dialog v-if="expanded" ref="dialog" @close="expanded = false">
      <div class="ts-preview-tools">
        <strong>{{ title }}</strong
        ><button type="button" @click="dialog.close()">关闭</button>
      </div>
      <iframe
        :title="title + '大图'"
        :sandbox="diagram ? 'allow-scripts' : ''"
        referrerpolicy="no-referrer"
        :srcdoc="documentText"
      />
    </dialog>
  </section>
</template>
<script setup>
import { computed, ref, watch, nextTick } from 'vue'
import { pageDocument } from './reply'

const props = defineProps({ text: String, type: String })
const diagram = computed(() => props.type === 'mermaid')
const title = computed(() => (diagram.value ? 'Mermaid 图表' : props.type === 'svg' ? 'SVG 图片' : '网页预览'))
const source = ref(false)
const expanded = ref(false)
const dialog = ref()
const documentText = ref('')
watch(expanded, async (on) => {
  if (on) {
    await nextTick()
    dialog.value?.showModal()
  }
})
watch(
  () => [props.text, props.type],
  async ([text], _, onCleanup) => {
    let active = true
    onCleanup(() => {
      active = false
    })
    documentText.value = ''
    source.value = false
    try {
      if (!diagram.value) {
        documentText.value = pageDocument(text)
        return
      }
      if (text.length > 16000 || /%%\{|^---|\bclick\s/im.test(text)) {
        source.value = true
        documentText.value = pageDocument('请简化图表或移除配置和交互指令。')
        return
      }
      // 复用控制台自带的 Mermaid，仅离线脚本具有执行权限。用户图表仅作为文本进入无同源权限的沙箱。
      const { default: library } = await import('vditor/dist/js/mermaid/mermaid.min.js?raw')
      if (!active) return
      const nonce = Array.from(crypto.getRandomValues(new Uint8Array(16)), (n) =>
        n.toString(16).padStart(2, '0'),
      ).join('')
      const data = text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
      const run =
        "mermaid.initialize({theme:matchMedia('(prefers-color-scheme: dark)').matches?'dark':'default',startOnLoad:false,securityLevel:'strict',maxEdges:250,flowchart:{htmlLabels:false}});" +
        "mermaid.run({querySelector:'.mermaid'}).catch(()=>document.body.textContent='图表无法解析，请查看源码。')"
      documentText.value =
        "<!doctype html><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-" +
        nonce +
        "'; img-src data:; base-uri 'none'; form-action 'none'\">" +
        '<style>body{margin:12px;text-align:center}svg{max-height:90vh;max-width:100%}a{pointer-events:none}</style>' +
        '<div class="mermaid">' +
        data +
        '</div><script nonce="' +
        nonce +
        '">' +
        library.replace(/<\/script/gi, '<\\/script') +
        '\n;' +
        run +
        '</' + 'script>'
    } catch {
      if (active) {
        source.value = true
        documentText.value = pageDocument('无法加载预览，请查看源码。')
      }
    }
  },
  { immediate: true },
)
</script>
