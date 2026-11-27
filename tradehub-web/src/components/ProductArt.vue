<script setup>
import { computed } from 'vue'

/**
 * 商品主图。
 *
 * 没有真实商品照片（也不该把别人的图扒下来放进仓库），所以用几何线稿画五类商品。
 * 好处是：离线可用、不依赖任何图片 CDN、任意分辨率不糊，而且同一套线条风格
 * 让一排卡片看起来是"一个品牌做的"，而不是五张风格各异的截图。
 *
 * 底色由调用方的 accent 决定（见后端 Merchandising），这里只负责线稿。
 */
const props = defineProps({
  category: { type: String, default: '' },
})

const SHAPES = {
  phone: [
    { t: 'rect', x: 41, y: 10, w: 38, h: 100, rx: 10 },
    { t: 'line', x1: 53, y1: 18, x2: 67, y2: 18 },
    { t: 'line', x1: 54, y1: 102, x2: 66, y2: 102 },
  ],
  laptop: [
    { t: 'rect', x: 26, y: 18, w: 68, h: 47, rx: 4 },
    { t: 'poly', points: '16,74 104,74 112,88 8,88' },
    { t: 'line', x1: 52, y1: 81, x2: 68, y2: 81 },
  ],
  tablet: [
    { t: 'rect', x: 29, y: 14, w: 62, h: 92, rx: 8 },
    { t: 'dot', cx: 60, cy: 22, r: 2 },
    { t: 'line', x1: 50, y1: 99, x2: 70, y2: 99 },
  ],
  audio: [
    { t: 'path', d: 'M26 66V54a34 34 0 0 1 68 0v12' },
    { t: 'rect', x: 18, y: 62, w: 17, h: 32, rx: 8 },
    { t: 'rect', x: 85, y: 62, w: 17, h: 32, rx: 8 },
  ],
  wearable: [
    { t: 'rect', x: 37, y: 33, w: 46, h: 54, rx: 13 },
    { t: 'poly', points: '50,33 50,16 70,16 70,33' },
    { t: 'poly', points: '50,87 50,104 70,104 70,87' },
    { t: 'line', x1: 60, y1: 50, x2: 60, y2: 62 },
    { t: 'line', x1: 60, y1: 62, x2: 68, y2: 66 },
  ],
}

const shapes = computed(() => SHAPES[props.category] || SHAPES.tablet)
</script>

<template>
  <svg class="art" viewBox="0 0 120 120" aria-hidden="true">
    <circle cx="60" cy="58" r="45" fill="rgba(255, 255, 255, 0.55)" />
    <circle cx="60" cy="58" r="45" fill="none" stroke="rgba(0, 0, 0, 0.06)" stroke-width="1" />

    <g class="art-line">
      <template v-for="(s, i) in shapes" :key="i">
        <rect
          v-if="s.t === 'rect'"
          :x="s.x" :y="s.y" :width="s.w" :height="s.h" :rx="s.rx"
        />
        <line v-else-if="s.t === 'line'" :x1="s.x1" :y1="s.y1" :x2="s.x2" :y2="s.y2" />
        <circle v-else-if="s.t === 'dot'" :cx="s.cx" :cy="s.cy" :r="s.r" />
        <polygon v-else-if="s.t === 'poly'" :points="s.points" />
        <path v-else :d="s.d" />
      </template>
    </g>
  </svg>
</template>
