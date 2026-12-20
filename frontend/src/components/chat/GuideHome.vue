<script setup>
import { openMap } from '@/utils/park'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { Ticket, Location, MapLocation, Camera, ArrowRight, Clock } from '@element-plus/icons-vue'
import { getSpotShows } from '@/api/spot'
import { familyTrip, places } from '@/utils/places'
import { serverNow } from '@/utils/serverTime'

const emit = defineEmits(['ask', 'camera', 'photo'])
const gallery = ref(null)
const photoError = ref('')
const busy = ref(false)
async function sample(place) {
  if (busy.value) return
  busy.value = true
  photoError.value = ''
  try {
    const response = await fetch(place.image)
    if (!response.ok) throw new Error()
    const blob = await response.blob()
    if (!gallery.value?.open) return
    gallery.value.close()
    emit('photo', new File([blob], place.name+'.jpg', {type:'image/jpeg'}))
  } catch { photoError.value = '示例图片暂时无法载入，请再试一次' }
  finally { busy.value = false }
}
const questions = [
  '明天订两张成人票，再约中午12点灵山素食馆两位',
  familyTrip,
  '明天看两场演出，中午吃素食，16点离园',
]
const clock = ref(serverNow())
const local = computed(() => new Date(clock.value + 8 * 3600000).toISOString())
const schedule = ref(null)
const date = computed(() => local.value.slice(0,10))
const next = computed(() => schedule.value?.shows?.filter(s => s.status !== 'OFF' && s.time.slice(0,5) > local.value.slice(11,16))
  .sort((a,b) => a.time.localeCompare(b.time))[0])
const minutes = computed(() => Math.ceil((Date.parse(date.value+'T'+next.value.time.slice(0,5)+':00+08:00')-clock.value)/60000))
async function load() {
  schedule.value = null
  try { schedule.value = await getSpotShows(date.value) } catch { /* 在探索页提供参考时间表 */ }
}
let timer
onMounted(() => {
  load()
  timer = setInterval(() => {
    const previous = date.value
    clock.value = serverNow()
    if (previous !== date.value) load()
  }, 15000)
})
onUnmounted(() => clearInterval(timer))
</script>
<template>
  <main>
    <section class="hero">
      <img fetchpriority="high" src="/scenery/palace.jpg" alt="夕照中的灵山梵宫"/>
      <div>
        <small>江苏 · 无锡</small>
        <h1>灵山胜境</h1>
        <p>开放 07:30 – 17:30　16:30 停止入园</p>
      </div>
    </section>
    <button class="show" @click="$router.replace('/spot')">
      <img :src="next?.name === '吉祥愿' ? '/scenery/palace.jpg' : '/scenery/fountain.jpg'" alt=""/>
      <span><small><Clock/> {{ next ? '下一场 · 约 '+minutes+' 分钟后' : '游园指南' }}</small>
        <strong>{{ next ? next.time+'　'+next.name : schedule ? '今天已无后续场次' : '查看演出时间表' }}</strong>
      </span><ArrowRight/>
    </button>
    <nav aria-label="游园服务">
      <button @click="openMap($router)"><MapLocation/>景区地图</button>
      <button @click="$emit('ask','有哪些门票，分别多少钱？')"><Ticket/>门票查询</button>
      <button @click="$emit('ask','从入口出发，半天可以逛哪些景点？')"><Location/>游玩路线</button>
      <button @click="gallery.showModal()"><Camera/>拍照识景</button>
    </nav>
    <h2>让导游帮你安排</h2>
    <button class="question" v-for="q in questions" :key="q" @click="$emit('ask',q)">{{ q }}<ArrowRight/></button>
    <p class="note">免登录提问 · 预订和支付仅供演示</p>
    <dialog ref="gallery" aria-label="体验拍照识景">
      <button class="close" aria-label="关闭" @click="gallery.close()">×</button>
      <h2>拍照识景</h2>
      <p>选择示例查看讲解。演示版按文件名或图片指纹匹配景点，上传实拍图可能不准确。</p>
      <div class="samples">
        <button v-for="place in places" :key="place.name" :disabled="busy" @click="sample(place)">
          <img :src="place.image" alt="" loading="lazy">{{ place.name }}
        </button>
      </div>
      <p role="status">{{ photoError }}</p>
      <button class="upload" @click="gallery.close(); emit('camera')">拍照或从相册选择</button>
    </dialog>
  </main>
</template>
<style scoped>
main{color:var(--color-ink);padding-bottom:8px}
.hero{position:relative;height:clamp(166px,27svh,260px);border-radius:12px;overflow:hidden;background:#414247;color:white}
.hero img,.hero div{position:absolute;width:100%;height:100%;object-fit:cover;inset:0}
.hero div{display:flex;flex-direction:column;justify-content:flex-end;background:linear-gradient(0deg,#0d1017ce,transparent 72%);padding:20px}
.hero small{letter-spacing:3px;font-size:12px}
h1,h2{font-family:var(--font-display);font-weight:600}
h1{font-size:32px;letter-spacing:4px;margin:3px 0 8px;color:white;line-height:1.3}
p{margin:0;font-size:12px}
button{border:0;background:transparent;color:inherit;padding:0;cursor:pointer;font:inherit;display:flex;align-items:center;text-align:left}
button:active{opacity:.65}
svg{width:16px;flex:none}
.show{margin:14px 0;width:100%;gap:14px;background:var(--color-bg-tint);border-radius:10px;padding:10px 14px 10px 10px}
.show img{width:62px;height:56px;object-fit:cover;border-radius:9px}
.show span{flex:1}
.show small{display:flex;align-items:center;gap:5px;color:var(--color-brand);font-size:12px;margin-bottom:5px}
.show small svg{width:14px}
.show strong{font-size:16px}
nav{display:flex;margin:20px 0 24px}
nav button{flex:1;flex-direction:column;gap:7px;font-size:14px}
nav button+button{border-left:1px solid var(--color-line)}
nav svg{width:25px;color:var(--color-brand)}
h2{font-size:19px;letter-spacing:1px;margin:0 0 6px}
.question{width:100%;justify-content:space-between;gap:8px;min-height:50px;padding:11px 0;border-bottom:1px solid var(--color-line);font-size:14px;line-height:1.55}
.question svg,.show>svg{color:var(--color-muted-text)}
.note{margin-top:16px;color:var(--color-muted-text);text-align:center}
dialog{width:min(92%,420px);border:0;border-radius:18px;margin:auto;padding:20px;color:var(--color-ink)}
dialog::backdrop{background:#11271f80}
dialog p{color:var(--color-muted-text);line-height:1.7}
.close{float:right;font-size:24px;justify-content:center;width:40px;height:40px}
.samples{display:grid;grid-template-columns:1fr 1fr;gap:14px;margin:16px 0}
.samples button{flex-direction:column;gap:6px;font-size:14px}
.samples img{width:100%;height:clamp(65px,15svh,128px);object-fit:cover;border-radius:10px}
.upload{width:100%;justify-content:center;background:var(--color-brand);color:white;border-radius:10px;min-height:46px}
@media(max-height:680px) {
  .hero {height:134px}
  .hero div {padding:12px 16px}
  h1 {font-size:25px;margin:2px 0}
  .show {margin:9px 0;padding:7px 10px}
  .show img {height:44px;width:50px}
  nav {margin:12px 0}
  nav button {gap:3px}
  h2 {font-size:17px;margin:0}
  .question {min-height:44px;padding:8px 0}
}
</style>