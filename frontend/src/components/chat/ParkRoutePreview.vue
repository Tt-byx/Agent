<script setup>
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { height, width, openMap, parkId, walk } from '@/utils/park'

const props=defineProps({from:String,to:String})
const router=useRouter()
const points=computed(()=>walk(parkId(props.from),parkId(props.to)).points)
const view=computed(()=>{
  const x=points.value.map(p=>p[0]), y=points.value.map(p=>p[1])
  const left=Math.min(...x),top=Math.min(...y)
  const w=Math.max(...x)-left,h=Math.max(...y)-top
  const size=Math.max(w+210,Math.min(width,(h+180)*1.9),480)
  const boxWidth=Math.min(width,Math.max(size,(h+165)*1.9))
  const boxHeight=Math.max(h+165,boxWidth/1.9)
  const clamp=(v,max)=>Math.max(0,Math.min(v,max))
  return [clamp(left+(w-boxWidth)/2,width-boxWidth),clamp(top+(h-boxHeight)/2,height-boxHeight),boxWidth,boxHeight].join(' ')
})
</script>
<template>
<button class="preview" @click="openMap(router,[from,to])" aria-label="在灵山地图查看路线">
  <svg :style="{aspectRatio:view.split(' ')[2]+'/'+view.split(' ')[3]}" :viewBox="view" preserveAspectRatio="xMidYMid meet" aria-hidden="true">
    <image href="/scenery/park-map.webp" :width="width" :height="height" style="filter:saturate(.85)"/>
    <polyline v-for="(color,i) in ['white','#1672ff']" :key="color" :points="points.map(p=>p.join(',')).join(' ')"
      :stroke="color" :stroke-width="i ? 4 : 7" stroke-linejoin="round" fill="none" vector-effect="non-scaling-stroke"/>
    <circle v-for="(p,i) in [points[0],points.at(-1)]" :key="i" :cx="p[0]" :cy="p[1]" :r="i?19:16"
      :fill="i?'#191a1c':'#1672ff'" stroke="white" stroke-width="2" vector-effect="non-scaling-stroke"/>
  </svg>
  <span>在灵山地图查看路线　↗</span>
</button>
</template>
<style scoped>
.preview{width:100%;display:block;border:0;background:#e8eee1;cursor:pointer;color:var(--color-ink)}
svg{display:block;width:100%;max-height:300px}
span{display:block;background:#fff;padding:12px;font-weight:600;font-size:14px}
</style>
