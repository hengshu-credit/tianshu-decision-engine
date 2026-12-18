<template>
  <div class="ts-rich" @click="action">
    <template v-for="(part, index) in parts" :key="index">
      <div v-if="part.type === 'markdown'" class="ts-markdown" v-html="part.html" />
      <img v-else-if="part.type === 'image'" :src="part.text" alt="回答图片" />
      <pre v-else-if="part.type === 'plain'">{{ part.text }}</pre>
      <ReplyPreview v-else :type="part.type" :text="part.text" />
    </template>
    <dialog v-if="image" ref="zoom" class="ts-image-zoom" @click.self="zoom.close()" @close="image = ''">
      <button type="button" @click="zoom.close()">关闭</button>
      <img v-if="image" :src="image" alt="图片大图" referrerpolicy="no-referrer" crossorigin="anonymous" />
    </dialog>
  </div>
</template>
<script setup>
import { computed, nextTick, ref } from 'vue'
import ReplyPreview from './ReplyPreview.vue'
import { renderReply } from './reply'
import './reply.css'

const props = defineProps({ text: { type: String, required: true }, htmlPage: Boolean })
const zoom = ref()
const image = ref('')
const parts = computed(() => {
  try {
    return props.htmlPage ? [{ type: 'html', text: props.text }] : renderReply(props.text)
  } catch {
    return [{ type: 'plain', text: props.text }]
  }
})
async function action(event) {
  const target = event.target
  if (target.closest('dialog')) return
  if (target.matches('button[data-copy]')) {
    const block = target.closest('.ts-code').querySelector('code')
    try {
      await navigator.clipboard.writeText(block.textContent)
      target.textContent = '已复制'
    } catch {
      window.getSelection()?.selectAllChildren(block)
      target.textContent = '已选中，请复制'
    }
    setTimeout(() => {
      target.textContent = '复制代码'
    }, 1800)
  } else if (target.matches('button[data-image]')) {
    const img = document.createElement('img')
    img.alt = target.textContent
    img.referrerPolicy = 'no-referrer'
    img.crossOrigin = 'anonymous'
    img.onerror = () => {
      target.textContent = '加载失败，点击重试'
      img.replaceWith(target)
    }
    img.src = target.dataset.image
    target.replaceWith(img)
  } else if (target.matches('img')) {
    image.value = target.src
    await nextTick()
    zoom.value?.showModal()
  }
}
</script>
