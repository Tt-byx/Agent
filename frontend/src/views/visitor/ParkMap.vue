<script setup>
import { computed, nextTick, onMounted, onBeforeUnmount, ref } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ArrowLeft, Search, Plus, Minus, Aim, Close, Van } from '@element-plus/icons-vue'
import { useMapViewport } from '@/utils/mapViewport'
import { width, height, nodes, walk } from '@/utils/park'
import { useChatStore } from '@/stores/chat'
import { useItinerary } from '@/stores/itinerary'

const router=useRouter(), route=useRoute(), chat=useChatStore(), trip=useItinerary()
const raw=String(route.query.map).split('-').map(s=>/^\d+$/.test(s)?Number(s):-1)
const ids=raw.length<=12 && raw.every(id=>nodes[id]) ? raw : [2,3]
const tour=ids.length>2
const pace=String(route.query.pace || '')
const paceLabel=[pace.includes('s')?'慢行':'',pace.includes('r')?'雨天':''].filter(Boolean).join(' · ')
const factor=(pace.includes('s')?1.3:1)*(pace.includes('r')?1.2:1)
const legs=ids.slice(1).map((id,i)=>({from:ids[i],to:id, ...walk(ids[i],id)}))
const times=String(route.query.at || '').split(',')
function legLabel(leg,i){
  const time=/^\d\d:\d\d$/.test(times[i])?times[i]:String(i+1)
  const name=leg.to===3 && route.query.shows?.[i]==='1'?'吉祥愿':nodes[leg.to].name
  return time+' '+(leg.to===0 && i===legs.length-1?'返程':name)
}
const currentLeg=ref(tour?0:-1)
const start=ref(ids.length===1?2:ids[0])
const target=ref(ids.at(1) ?? ids[0])
const source=computed(()=>nodes[start.value])
const selected=computed(()=>nodes[target.value])
const path=computed(()=>walk(start.value,target.value))
const duration=computed(()=>Math.ceil(path.value.minutes*(currentLeg.value>=0?factor:1)))
const canAdd=computed(()=>target.value>0 && target.value<=7)
const inTrip=computed(()=>trip.items.includes(selected.value.name))
const cats=['全部','景点','餐饮','交通','设施']
const category=ref('全部')
const panel=ref('')
const term=ref('')
const searchBox=ref(null)
const stage=ref(null)
const loaded=ref(false)
const failed=ref(false)
const reload=ref(0)
function retryMap(){
  failed.value=false
  reload.value++
}
const reducedMotion=window.matchMedia('(prefers-reduced-motion: reduce)').matches
const {pixels,zoom,scale,center,magnify,reset,down,move,end,click,wheel}=useMapViewport(stage)
const msg=ref('')
let messageTimer
function notify(text){
  msg.value=text
  clearTimeout(messageTimer)
  messageTimer=setTimeout(()=>{msg.value=''},2600)
}
function close(){
  if(panel.value){panel.value='';return}
  if(window.history.state?.parkOverlay) router.back()
  else router.replace({query:{...route.query,map:undefined,pace:undefined,at:undefined,shows:undefined}})
}
function escape(e){if(e.key==='Escape')close()}
onMounted(()=>window.addEventListener('keydown',escape))
onBeforeUnmount(()=>{clearTimeout(messageTimer);window.removeEventListener('keydown',escape)})
function group(n){
  if(n.kind==='景点')return '景点'
  if(n.kind==='餐厅')return '餐饮'
  if(['观光车站','出口'].includes(n.kind))return '交通'
  return '设施'
}
const places=nodes.filter(n=>n.kind!=='路口')
const visible=computed(()=>places.filter(n=>category.value==='全部'
  ? n.id<8 || [18,20].includes(n.id)
  : group(n)===category.value))
const filtered=computed(()=>[...visible.value].sort((a,b)=>walk(start.value,a.id).minutes-walk(start.value,b.id).minutes))
const results=computed(()=>places.filter(n=>[n.name,n.kind,...n.aliases||[],n.kind==='卫生间'?'厕所 洗手间':'']
  .join(' ').includes(term.value.trim())))
function focusRoute(){
  reset()
  center((source.value.x+selected.value.x)/2,(source.value.y+selected.value.y)/2)
}
function choose(id){
  if(panel.value==='origin'){
    start.value=id
    notify('已设模拟起点 · '+nodes[id].name)
  } else target.value=id
  currentLeg.value=-1
  panel.value=''
  category.value='全部'
  focusRoute()
}
function changeLeg(i){
  currentLeg.value=i
  start.value=legs[i].from
  target.value=legs[i].to
  category.value='全部'
  panel.value=''
  focusRoute()
}
async function open(which){
  term.value=''
  panel.value=which
  if(which==='search'){await nextTick();searchBox.value?.focus()}
}
function filter(c){
  category.value=c
  panel.value=''
  reset()
  if(c==='设施'||c==='交通'||c==='餐饮')open('list')
}
function add(){
  if(!inTrip.value && trip.items.length>=7)return notify('清单已达 7 站，请先调整行程')
  trip.toggle(selected.value.name)
  notify(inTrip.value?'已加入游园清单':'已移出游园清单')
}
function ask(kind){
  if(chat.loading)return notify('导游正在回复，请稍后再问')
  const a=source.value.name,b=selected.value.name
  const conditions=currentLeg.value>=0 && paceLabel?'我按'+paceLabel+'方案出行，行程预留了'+duration.value+'分钟。':''
  const question=kind==='walk'?'从'+a+'步行去'+b+'怎么走？'+conditions+'请按园区路网指路。':
    kind==='plan'?'请从游客中心出发，按清单中的场次日期规划游览顺序：'+trip.items.join('、')+'。没有指定日期时按明天安排，下午4点前返回，先不要预订。':
    selected.value.kind==='餐厅'?'请介绍'+b+'的位置和餐饮特色。':'请讲讲'+b+'的看点和游览建议。'
  chat.sendTextMessage(question)
  router.replace('/chat')
}
const positions=[[367,1435],[362,1156],[373,884],[761,653],[703,982],[422,693],[424,518],[426,220]]
const at=([x,y])=>({left:(100*x/width)+'%',top:(100*y/height)+'%'})
const point=n=>at([n.x,n.y])
const thumb=computed(()=>{
  const [x,y]=positions[target.value]||[selected.value.x,selected.value.y]
  return {backgroundPosition:(100*(3.15*x/width-.5)/2.15)+'% '+(100*(6.5*y/height-.5)/5.5)+'%'}
})
const line=pts=>pts.map(pair=>pair.join(',')).join(' ')
const same=computed(()=>start.value===target.value)
let gripY, swiped=false
function beginSwipe(e){
  swiped=false
  gripY=e.clientY
  e.target.setPointerCapture(e.pointerId)
}
function endSwipe(e){
  if (gripY==null) return
  const dy=e.clientY-gripY
  gripY=null
  swiped=Math.abs(dy)>14
  if (swiped) panel.value=dy<0?'details':''
}
function tapGrip(e) {
  if (!swiped || !e.detail) panel.value=expanded.value?'':'details'
  swiped=false
}
const expanded=computed(()=>panel.value==='details')
</script>

<template>
<section class="park" aria-label="灵山景区地图">
  <header>
    <button aria-label="返回" @click="close"><ArrowLeft/></button>
    <h1>灵山地图</h1>
    <button aria-label="搜索地点" @click="open('search')"><Search/></button>
  </header>
  <div class="scene" :inert="!!panel">
    <div ref="stage" class="stage" @pointerdown="down" @pointermove="move" @pointerup="end"
      @pointercancel="end" @lostpointercapture="end" @wheel.prevent="wheel" @click.capture="click"
      @dblclick.self="magnify(1.5)">
      <div v-if="scale" class="land" :style="pixels">
        <img :key="reload" @load="loaded=true" @error="failed=true" src="/scenery/park-map.webp" draggable="false" alt="灵山胜境园内游览示意图" fetchpriority="high"/>
        <template v-if="loaded">
        <svg class="roads" preserveAspectRatio="none" :viewBox="'0 0 '+width+' '+height" aria-hidden="true">
          <defs><marker id="tip" viewBox="0 0 10 10" :markerWidth="22/(scale||1)" :markerHeight="22/(scale||1)"
            markerUnits="userSpaceOnUse" refX="8" refY="5" orient="auto">
            <path d="M1 1 9 5 1 9 3 5Z" fill="#1672ff" stroke="white" stroke-width="1"/>
          </marker></defs>
          <g v-if="currentLeg>=0" stroke="#2653a1" stroke-dasharray="6 5">
            <polyline v-for="(leg,i) in legs" :key="i" :points="line(leg.points)" stroke-width="3"/>
          </g>
          <g v-if="!same" stroke-linejoin="round">
            <polyline :points="line(path.points)" stroke="white" stroke-width="9"/>
            <polyline :points="line(path.points)" stroke="#1672ff" stroke-width="5" marker-end="url(#tip)"/>
          </g>
          <circle v-if="!same && !reducedMotion" :r="1.8/(scale||1)" fill="white">
            <animateMotion :path="'M'+line(path.points)" dur="3.6s" repeatCount="indefinite"/>
          </circle>
        </svg>
        <button v-for="n in visible" :key="n.id" :aria-label="n.name" :class="['label',{icon:!n.label && n.kind!=='餐厅'}]"
          :style="at(n.label||[n.x,n.y])" @click="choose(n.id)">
          <template v-if="n.label">{{ n.name }}</template>
          <template v-else-if="n.kind==='餐厅'">{{ n.name }}</template>
          <Van v-else-if="n.kind==='观光车站'"/>
          <span v-else>{{ n.kind==='卫生间'?'WC':n.kind.slice(0,2) }}</span>
        </button>
        <button v-for="n in visible.filter(n=>n.id<8)" :key="'building'+n.id" tabindex="-1" class="building"
          :style="at(positions[n.id])" @click="choose(n.id)" :aria-label="'选择'+n.name"></button>
        <div class="origin" :style="point(source)"></div>
        <div v-if="!same" class="pin" :style="point(selected)"></div>
        </template>
      </div>
    </div>
    <div v-if="!loaded" class="loading" role="status">
      <button v-if="failed" @click="retryMap">底图加载失败，点击重试</button>
      <span v-else>正在加载灵山地图…</span>
    </div>
    <nav>
      <button v-for="c in cats" :key="c" :aria-pressed="category===c" @click="filter(c)">{{c}}</button>
    </nav>
    <aside>
      <button :disabled="zoom>=4" aria-label="放大" @click="magnify(1.35)"><Plus/></button>
      <button :disabled="zoom<=1" aria-label="缩小" @click="magnify(1/1.35)"><Minus/></button>
      <button aria-label="选择模拟起点" @click="open('origin')"><Aim/></button>
    </aside>
    <button class="hint" @click="open('origin')">{{currentLeg>=0 && paceLabel ? paceLabel : '模拟起点'}} · {{source.name}}</button>
    
  </div>
  <div v-if="panel" class="shade" @click="panel=''"></div>
  <section v-if="panel && !expanded" class="sheet choices">
    <div class="row"><b>{{panel==='origin'?'选择模拟起点':panel==='search'?'搜索园内地点':category}}</b>
      <button aria-label="关闭" @click="panel=''"><Close/></button></div>
    <input v-if="panel!=='list'" ref="searchBox" v-model="term" placeholder="搜索景点、餐厅、卫生间" type="search"/>
    <p v-if="panel==='origin'">选择一个地点体验园内路线，不读取手机位置。</p>
    <div class="results">
      <button v-for="n in panel==='list'?filtered:results" :key="n.id" @click="choose(n.id)">
        <span>{{n.name}}</span><small>{{n.kind}} · {{walk(start,n.id).minutes}} 分钟</small>
      </button>
      <p v-if="!results.length">没有匹配的地点，试试“梵宫”或“厕所”。</p>
    </div>
  </section>
  <section v-else class="sheet" :class="{expanded}">
    <button class="grip" @pointerdown="beginSwipe" @pointerup="endSwipe" @pointercancel="gripY=null" :aria-label="expanded?'收起详情':'展开详情'" @click="tapGrip"></button>
    <div class="heroRow">
      <button class="place" @click="panel=expanded?'':'details'">
        <span class="thumb" :style="thumb"></span>
        <span class="name"><b>{{selected.name}}</b>
          <small>{{same?(currentLeg>=0?'同一地点 · 无需步行':'当前模拟位置'):'从'+source.name+'步行约 '+duration+' 分钟'}}</small></span>
      </button>
      <button class="black" @click="panel=expanded?'':'details'">{{ expanded?'收起':same?'详情':'去这里' }}</button>
    </div>
    <div v-if="tour" class="legs" aria-label="切换行程路段">
      <button v-for="(leg,i) in legs" :key="i" :aria-pressed="currentLeg===i" @click="changeLeg(i)">
        {{legLabel(leg,i)}}</button>
    </div>
    <div v-if="expanded" class="more">
      <div class="row"><button @click="open('origin')"><Aim/>切换起点</button>
        <button v-if="!same" @click="start=target;panel='';notify('已设为模拟起点')">设这里为起点</button></div>
      <div class="steps">
        <div v-for="(n,i) in path.steps" :key="n.id"><i></i>{{n.name}}
          <small v-if="i">约 {{walk(path.steps[i-1].id,n.id).minutes}} 分钟</small></div>
      </div>
      <p v-if="currentLeg>=0 && paceLabel">行程按{{paceLabel}}预留 {{duration}} 分钟。</p>
      <p>园内示意路线，分段时间按普通步速估算。请以现场指引为准。</p>
      <div class="actions">
        <button v-if="canAdd" @click="add">{{inTrip?'移出行程':'加入行程'}}</button>
        <button @click="router.replace('/orders')">我的行程 {{trip.items.length || ''}}</button>
        <button v-if="!same" @click="ask('walk')">问导游怎么走</button>
        <button v-if="selected.kind==='景点'||selected.kind==='餐厅'" @click="ask('tell')">讲讲这里</button>
        <button v-if="trip.items.length" class="black" @click="ask('plan')">让导游规划</button>
      </div>
    </div>
  </section>
  <div v-if="msg" class="toast" role="status">{{msg}}</div>
</section>
</template>

<style scoped>
.park{position:absolute;inset:0;z-index:12;background:white;display:flex;flex-direction:column;line-height:1.4;color:#171719;font-size:15px;overflow:hidden}
.park button{border:0;background:none;color:inherit;font:inherit;cursor:pointer;display:flex;align-items:center;justify-content:center;gap:5px;touch-action:manipulation}
button:disabled{opacity:.4}
button:active{opacity:.75}
button svg{width:22px;stroke:currentColor;stroke-width:20px}
header,.row,.heroRow,.place,.actions,.legs{display:flex;align-items:center}
header,.row{justify-content:space-between}
header{padding:env(safe-area-inset-top) 4px 0;z-index:2}
header button,.row button{min-height:44px;min-width:44px}
h1{font-size:19px}
.scene{position:relative;flex:1;min-height:0;background:#b9d7cf}
.stage{position:absolute;inset:0;overflow:hidden;touch-action:none;user-select:none;-webkit-user-select:none;-webkit-touch-callout:none}
.stage button{touch-action:none}
.stage .label:focus-visible{z-index:3}
.loading{position:absolute;inset:0;background:#f4f5f6;display:grid;place-items:center;color:var(--color-muted-text);font-size:14px}
.land{position:absolute;top:0;left:0;will-change:transform;pointer-events:none}
.land img,.roads{position:absolute;inset:0;width:100%;height:100%;pointer-events:none}
.land img{filter:saturate(.85)}
.roads polyline{fill:none;stroke-linejoin:round;stroke-linecap:round;vector-effect:non-scaling-stroke}
.land button,.pin,.origin{position:absolute;transform:translate(-50%,-50%)}
.land button{pointer-events:auto}
.park .label{z-index:2;background:#fffffff5;border-radius:16px;box-shadow:0 2px 5px #26282d3d;padding:2px 8px;font-size:clamp(12px,3.55vw,15px);white-space:nowrap;font-weight:650}
.label::before{content:"";position:absolute;inset:-8px -2px}
.park .icon{background:#222324;color:white;border:2px solid white;font:600 10px var(--font-body);min-width:24px;height:24px;border-radius:8px;padding:2px}
.icon svg{width:16px}
.building{width:58px;height:48px}
.origin{width:17px;height:17px;background:#1672ff;border:2px solid white;border-radius:50%;box-shadow:0 0 0 8px #1672ff35,0 1px 5px #191a1c55}
.pin{width:19px;height:19px;background:#171719;transform:translate(-50%,-112%) rotate(-45deg);border:2px solid white;border-radius:50% 50% 50% 0;box-shadow:0 1px 4px #0006}
.pin:before{content:'';position:absolute;inset:4px;background:white;border-radius:50%}
nav,aside, .park .hint{position:absolute;box-shadow:0 3px 14px #071b301c}
nav{top:14px;left:6%;right:6%;display:flex;background:white;border-radius:26px;padding:3px}
nav button{flex:1;font-size:14px;min-height:34px;border-radius:20px;position:relative}
.park [aria-pressed=true],.park .black{background:#191a1c;color:white}
aside{bottom:36px;right:14px;display:grid;border-radius:12px}
aside button{background:white!important;width:40px;height:42px;border-radius:12px}
aside button:first-child{border-radius:12px 12px 0 0;border-bottom:1px solid #eee}
aside button:nth-child(2){border-radius:0 0 12px 12px}
aside button:disabled{opacity:1;color:#909196}
aside button:last-child{margin-top:10px}
.park .hint{bottom:18px;left:12px;background:#fffe;border-radius:12px;color:#45474c;padding:6px 10px;font-size:11px}
.toast{pointer-events:none;position:absolute;top:18%;left:50%;transform:translateX(-50%);font-size:13px;color:white;background:#191a1cec;border-radius:10px;white-space:nowrap;padding:10px 14px;z-index:8}
.shade{position:absolute;inset:0;background:#10121630;z-index:4}
.sheet{position:relative;z-index:5;background:white;border-radius:22px 22px 0 0;margin-top:-12px;padding:0 16px calc(14px + env(safe-area-inset-bottom));box-shadow:0 -3px 16px #1011130d}
.sheet.expanded,.choices{position:absolute;bottom:0;width:100%;max-height:80%;overflow:auto;overscroll-behavior:contain}
.park .grip{width:100%;height:24px;touch-action:none}
.grip:before{content:'';height:4px;width:36px;border-radius:3px;background:#dadbdd}
.heroRow{gap:8px}
.park .place{justify-content:flex-start;flex:1;min-width:0;text-align:left;gap:11px}
.thumb{flex:none;width:clamp(50px,17vw,78px);height:60px;border-radius:10px;background:url('/scenery/park-map.webp') no-repeat;background-size:315% auto}
.name{min-width:0}
b{font-size:18px}
.name small{display:block;margin-top:4px}
small,p{font-size:12px;color:#60646a}
.heroRow .black{border-radius:12px;padding:0 15px;height:44px;font-weight:600}
.legs,.actions{gap:7px;padding-top:12px}
.legs{overflow:auto}
.legs button,.actions button{white-space:nowrap;font-size:13px;background:#f4f5f6;border-radius:9px;min-height:38px;padding:0 12px}
.actions{flex-wrap:wrap}
.more{margin-top:10px;border-top:1px solid var(--color-line)}
.more .row button{font-size:13px}
.steps{margin:6px 0 10px}
.steps div{display:flex;align-items:center;gap:10px;min-height:32px}
.steps small,.results small{margin-left:auto}
.steps i{width:9px;height:9px;border-radius:50%;background:#1672ff}
.choices{padding-top:10px}
.choices input{margin:4px 0 8px;width:100%;border:0;border-radius:10px;background:#f4f5f6;padding:12px;font-size:16px}
.choices .results{padding-bottom:12px}
.results button{width:100%;border-bottom:1px solid var(--color-line);min-height:48px}
@media(max-width:355px){.sheet{padding-inline:11px}.name b{font-size:16px}.heroRow .black{padding:0 12px}.name small{font-size:11px}}
@media(max-height:700px) {
  nav{top:6px}
  nav button{min-height:29px;font-size:13px}
  aside{bottom:20px;right:7px}
  aside button{width:34px;height:35px}
  .park .grip{height:17px}
  .thumb{height:48px}
  .park .hint{bottom:14px;font-size:10px}
  .label{font-size:12px}
}
</style>
