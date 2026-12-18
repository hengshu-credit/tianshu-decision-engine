<template>
  <svg
    class="tianshu-ai-logo"
    :class="{ 'is-animated': animated && !mono, 'is-mono': mono }"
    viewBox="0 0 128 128"
    aria-hidden="true"
    focusable="false"
    stroke-linecap="round"
  >
    <defs v-if="!mono">
      <linearGradient :id="flowId" class="flow" x1="12%" y1="8%" x2="88%" y2="92%">
        <stop offset="0%" />
        <stop offset="50%" />
        <stop offset="100%" />
      </linearGradient>
      <linearGradient :id="orbitId" class="orbit">
        <stop offset="0%" />
        <stop offset="50%" />
        <stop offset="100%" />
      </linearGradient>
    </defs>

    <!-- 前后半环分别绘制，同一条星轨的两段保持同角度摆动。 -->
    <g class="track rising" transform="rotate(-32 64 64)" :stroke="orbit" fill="none">
      <path d="M11 64 A53 20 0 0 1 117 64" stroke-width="4" stroke-opacity=".48" />
    </g>
    <g class="track falling" transform="rotate(32 64 64)" :stroke="orbit" fill="none">
      <path d="M11 64 A53 20 0 0 1 117 64" stroke-width="3.6" stroke-opacity=".42" />
      <circle cx="107.4" cy="52.5" r="3.3" fill="var(--ai-end)" stroke="none" opacity=".88" />
    </g>
    <path class="satellite" fill="var(--ai-start)"
      d="M25 15 C25 21.2 27.8 24 34 24 C27.8 24 25 26.8 25 33 C25 26.8 22.2 24 16 24 C22.2 24 25 21.2 25 15Z" />

    <g class="core">
      <!-- 在导航中镂空面罩，让选中态的底色自然透出。 -->
      <path :d="mono ? star + visor : star" fill-rule="evenodd" :fill="mono ? 'currentColor' : `url(#${flowId})`" />
      <template v-if="!mono">
        <path fill="white" opacity=".28" d="M64 8 C64 27.25 68.38 41.25 77.06 50.44 L64 64Z" />
        <path fill="white" opacity=".16" d="M116 64 C98.75 64 85.75 59.63 77.06 50.44 L64 64Z" />
        <path fill="#12092b" opacity=".2" d="M64 118 C64 99.75 68.38 86.25 77.06 77.31 L64 64Z" />
        <path fill="white" opacity=".22" d="M12 64 C29.25 64 42.25 59.63 50.94 50.44 L64 64Z" />
        <path :d="visor" fill="#130b2e" fill-opacity=".9" :stroke="orbit" stroke-opacity=".72" stroke-width="1.3" />
        <path d="M57.2 57.9 Q64 56.8 70.8 57.9" fill="none" stroke="white" stroke-opacity=".35" />
      </template>
      <g class="eyes" :fill="mono ? 'currentColor' : 'var(--ai-eye)'">
        <rect x="56.32" y="60.39" width="3.84" height="7.22" rx="1.92" />
        <path d="M69.08 58.92 C69.08 62.42 70.55 64 74.16 64 C70.55 64 69.08 65.58 69.08 69.08 C69.08 65.58 67.61 64 64 64 C67.61 64 69.08 62.42 69.08 58.92Z" />
        <circle v-if="!mono" cx="58.92" cy="62.08" r=".85" fill="white" />
        <circle v-if="!mono" cx="69.08" cy="64" r="1.07" fill="white" />
      </g>
    </g>

    <g class="track falling" transform="rotate(32 64 64)" :stroke="orbit" fill="none">
      <path d="M117 64 A53 20 0 0 1 11 64" stroke-width="4.6" />
      <circle cx="20.59" cy="75.47" r="4.5" fill="var(--ai-start)" stroke="none" />
      <circle v-if="!mono" cx="20.59" cy="75.47" r="1.9" fill="white" stroke="none" />
    </g>
    <g class="track rising" transform="rotate(-32 64 64)" :stroke="orbit" fill="none">
      <path d="M117 64 A53 20 0 0 1 11 64" stroke-width="5" />
      <circle cx="107.41" cy="75.47" r="4.8" fill="var(--ai-end)" stroke="none" />
      <circle v-if="!mono" cx="107.41" cy="75.47" r="2" fill="white" stroke="none" />
    </g>
  </svg>
</template>

<script setup>
import { computed, useId } from 'vue'

const props = defineProps({
  animated: { type: Boolean, default: true },
  mono: Boolean,
})
const uid = useId()
const flowId = `ai-flow-${uid}`
const orbitId = `ai-orbit-${uid}`
const orbit = computed(() => props.mono ? 'currentColor' : `url(#${orbitId})`)
const star = 'M64 8 C64 46.5 81.5 64 116 64 C81.5 64 64 81.5 64 118 C64 81.5 46.5 64 12 64 C46.5 64 64 46.5 64 8Z'
const visor = 'M59.8 55.2 H68.2 a8.8 8.8 0 0 1 0 17.6 H59.8 a8.8 8.8 0 0 1 0 -17.6Z'
</script>

<style scoped>
.tianshu-ai-logo {
  /* 保留原稿的青色高光，主星和星轨使用控制台的主题色与明暗对比色。 */
  --ai-start: color-mix(in srgb, #00f5ff 65%, var(--tianshu-primary-text));
  --ai-middle: color-mix(in srgb, var(--el-color-primary) 60%, var(--tianshu-primary-text));
  --ai-end: color-mix(in srgb, var(--tianshu-color-secondary) 80%, var(--tianshu-primary-text));
  --ai-eye: color-mix(in srgb, #00f5ff 65%, var(--el-color-primary-light-5));
  display: block;
  flex: none;
  width: 1em;
  height: 1em;
}
.tianshu-ai-logo.is-mono {
  --ai-start: currentColor;
  --ai-end: currentColor;
  width: 1.25em;
  height: 1.25em;
}
.is-mono .track path { stroke-width: 5; }
stop:first-child { stop-color: var(--ai-start); }
stop:nth-child(2) { stop-color: var(--ai-middle); }
stop:last-child { stop-color: var(--ai-end); }

@media (prefers-reduced-motion: no-preference) {
  .is-animated .flow stop { animation: flow 5.4s linear infinite; }
  .is-animated .flow stop:nth-child(2) { animation-delay: -1.8s; }
  .is-animated .flow stop:last-child { animation-delay: -3.6s; }
  .is-animated .track, .is-animated .core { transform-origin: center; }
  .is-animated .rising { animation: rise 6.5s ease-in-out infinite alternate; }
  .is-animated .falling { animation: fall 6.5s ease-in-out infinite alternate; }
  .is-animated .core { animation: breathe 3.6s ease-in-out infinite; }
  .is-animated .satellite, .is-animated .eyes {
    transform-box: fill-box;
    transform-origin: center;
  }
  .is-animated .satellite { animation: twinkle 3.2s ease-in-out infinite; }
  .is-animated .eyes { animation: blink 4.4s ease-in-out infinite; }
}
@keyframes flow {
  0%, 100% { stop-color: var(--ai-start); }
  33.333% { stop-color: var(--ai-middle); }
  66.667% { stop-color: var(--ai-end); }
}
@keyframes rise { from { transform: rotate(-34deg); } to { transform: rotate(-28deg); } }
@keyframes fall { from { transform: rotate(34deg); } to { transform: rotate(28deg); } }
@keyframes breathe { 50% { transform: scale(1.04); } }
@keyframes twinkle {
  0%, 100% { transform: scale(.88); opacity: .78; }
  50% { transform: scale(1.14); opacity: 1; }
}
@keyframes blink {
  44%, 50% { transform: scaleY(1); }
  47% { transform: scaleY(.15); }
}
</style>
